package io.thingslink.sdk.bridge.core;

import io.thingslink.sdk.bridge.spi.BridgeUplinkMessage;
import io.thingslink.sdk.bridge.spi.DeviceIdentityResolver;
import io.thingslink.sdk.bridge.spi.ProtocolConverter;
import io.thingslink.sdk.device.MqttTransportAdapter;
import io.thingslink.sdk.device.ThingsLinkMqttDevice;
import io.thingslink.sdk.device.UplinkFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 存量设备单设备 MQTT 会话池桥接内核（模式 A：零改底座支持属性与逐次独立事件全闭环）。
 *
 * <p>串联「原始帧 → {@link DeviceIdentityResolver} 身份解析 → {@link ProtocolConverter} 编解码 →
 * {@link DualDimensionRateLimiter} 双维度限流防打爆 PAYG 钱包 → {@link ThingsLinkMqttDevice} 上行」全链路。
 */
public final class MqttSessionPoolBridge implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MqttSessionPoolBridge.class);
    /** 默认单桥接实例允许同时维持的最大北向设备 MQTT 活跃会话数。 */
    public static final int DEFAULT_MAX_ACTIVE_SESSIONS = 1000;

    private final DeviceIdentityResolver identityResolver;
    private final ProtocolConverter converter;
    private final DualDimensionRateLimiter rateLimiter;
    private final Function<DeviceIdentityResolver.ResolvedDeviceIdentity, ThingsLinkMqttDevice> deviceFactory;
    private final int maxActiveSessions;
    private final Object sessionCreationLock = new Object();
    private final Map<String, ThingsLinkMqttDevice> activeSessions = new ConcurrentHashMap<>();

    /**
     * 使用默认公网 MQTTS 配置构造桥接会话池（默认最大活跃会话数 1000）。
     *
     * @param brokerUri        目标设备 Broker 地址（如 {@code ssl://api.thingslink.io:8883}）
     * @param identityResolver 设备身份解析器
     * @param converter        存量协议转换器
     * @param rateLimiter      双维度速率整形与熔断器
     */
    public MqttSessionPoolBridge(
            String brokerUri,
            DeviceIdentityResolver identityResolver,
            ProtocolConverter converter,
            DualDimensionRateLimiter rateLimiter) {
        this(brokerUri, identityResolver, converter, rateLimiter, DEFAULT_MAX_ACTIVE_SESSIONS);
    }

    /**
     * 使用默认公网 MQTTS 配置构造支持自定义活跃会话数上限的桥接会话池。
     *
     * @param brokerUri         目标设备 Broker 地址（如 {@code ssl://api.thingslink.io:8883}）
     * @param identityResolver  设备身份解析器
     * @param converter         存量协议转换器
     * @param rateLimiter       双维度速率整形与熔断器
     * @param maxActiveSessions 最大活跃北向会话数（必须大于等于 1）
     */
    public MqttSessionPoolBridge(
            String brokerUri,
            DeviceIdentityResolver identityResolver,
            ProtocolConverter converter,
            DualDimensionRateLimiter rateLimiter,
            int maxActiveSessions) {
        this(identityResolver, converter, rateLimiter, identity -> {
            ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                    .brokerUri(brokerUri)
                    .projectKey(identity.projectKey())
                    .projectSecret(identity.projectSecret())
                    .deviceKey(identity.deviceKey())
                    .accessToken(identity.accessToken())
                    .modelVersion(identity.modelVersion())
                    .build();
            device.connectAndAwaitReady(Duration.ofSeconds(10));
            return device;
        }, maxActiveSessions);
    }

    /**
     * 构造支持自定义设备工厂的桥接会话池（默认最大活跃会话数 1000，便于单元测试注入模拟 {@link MqttTransportAdapter}）。
     *
     * @param identityResolver 设备身份解析器
     * @param converter        协议转换器
     * @param rateLimiter      双维度限流器
     * @param deviceFactory    设备会话创建工厂
     */
    public MqttSessionPoolBridge(
            DeviceIdentityResolver identityResolver,
            ProtocolConverter converter,
            DualDimensionRateLimiter rateLimiter,
            Function<DeviceIdentityResolver.ResolvedDeviceIdentity, ThingsLinkMqttDevice> deviceFactory) {
        this(identityResolver, converter, rateLimiter, deviceFactory, DEFAULT_MAX_ACTIVE_SESSIONS);
    }

    /**
     * 构造支持自定义设备工厂与活跃会话数上限的桥接会话池。
     *
     * @param identityResolver  设备身份解析器
     * @param converter         协议转换器
     * @param rateLimiter       双维度限流器
     * @param deviceFactory     设备会话创建工厂
     * @param maxActiveSessions 最大活跃北向会话数（必须大于等于 1）
     */
    public MqttSessionPoolBridge(
            DeviceIdentityResolver identityResolver,
            ProtocolConverter converter,
            DualDimensionRateLimiter rateLimiter,
            Function<DeviceIdentityResolver.ResolvedDeviceIdentity, ThingsLinkMqttDevice> deviceFactory,
            int maxActiveSessions) {
        this.identityResolver = Objects.requireNonNull(identityResolver, "identityResolver 不能为空");
        this.converter = Objects.requireNonNull(converter, "converter 不能为空");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter 不能为空");
        this.deviceFactory = Objects.requireNonNull(deviceFactory, "deviceFactory 不能为空");
        if (maxActiveSessions < 1) {
            throw new IllegalArgumentException("maxActiveSessions 必须大于等于 1");
        }
        this.maxActiveSessions = maxActiveSessions;
    }

    /**
     * 受理来自南向连接器的一帧存量设备报文并转发至 ThingsLink。
     *
     * @param rawDeviceId 硬件原始标识
     * @param rawFrame    单帧完整载荷字节
     * @return 处理结果统计
     */
    public ForwardResult handleSouthboundFrame(String rawDeviceId, byte[] rawFrame) {
        Optional<DeviceIdentityResolver.ResolvedDeviceIdentity> resolvedOpt = identityResolver.resolve(rawDeviceId);
        if (resolvedOpt.isEmpty()) {
            log.warn("拒绝未授权存量设备帧 [rawDeviceId={}]", rawDeviceId);
            return new ForwardResult(0, 1, DualDimensionRateLimiter.Decision.ALLOWED);
        }
        DeviceIdentityResolver.ResolvedDeviceIdentity identity = resolvedOpt.get();
        List<BridgeUplinkMessage> messages = converter.decodeUplink(rawDeviceId, identity.deviceKey(), rawFrame);
        int forwarded = 0;
        int rejected = 0;
        DualDimensionRateLimiter.Decision lastDecision = DualDimensionRateLimiter.Decision.ALLOWED;

        for (BridgeUplinkMessage msg : messages) {
            DualDimensionRateLimiter.Decision decision = rateLimiter.tryAcquire(msg.deviceKey(), msg.datapointCount());
            lastDecision = decision;
            if (decision != DualDimensionRateLimiter.Decision.ALLOWED) {
                rejected++;
                log.warn("存量设备上行触发本地速率保护，保护云端配额/PAYG 钱包 [deviceKey={}, decision={}]",
                        msg.deviceKey(), decision);
                continue;
            }
            ThingsLinkMqttDevice session = getOrCreateSession(identity);
            if (session == null) {
                rejected++;
                continue;
            }
            UplinkFuture future;
            if (msg instanceof BridgeUplinkMessage.PropertyTelemetry prop) {
                future = session.reportPropertiesWithId(prop.messageId(), prop.occurredAt(), prop.properties());
            } else {
                BridgeUplinkMessage.EventReport evt = (BridgeUplinkMessage.EventReport) msg;
                future = session.reportEventWithId(evt.messageId(), evt.eventKey(), evt.occurredAt(), evt.params());
            }
            if (future.isBrokerAcked()) {
                forwarded++;
            }
        }
        return new ForwardResult(forwarded, rejected, lastDecision);
    }

    private ThingsLinkMqttDevice getOrCreateSession(DeviceIdentityResolver.ResolvedDeviceIdentity identity) {
        ThingsLinkMqttDevice existing = activeSessions.get(identity.deviceKey());
        if (existing != null) {
            return existing;
        }
        synchronized (sessionCreationLock) {
            existing = activeSessions.get(identity.deviceKey());
            if (existing != null) {
                return existing;
            }
            if (activeSessions.size() >= maxActiveSessions) {
                log.warn("北向设备会话池已达上限，拒绝为新设备建立连接 [deviceKey={}, maxActiveSessions={}]",
                        identity.deviceKey(), maxActiveSessions);
                return null;
            }
            ThingsLinkMqttDevice created = Objects.requireNonNull(
                    deviceFactory.apply(identity), "deviceFactory 不能返回 null");
            activeSessions.put(identity.deviceKey(), created);
            return created;
        }
    }

    /**
     * 获取当前活跃的北向设备 MQTT 会话数量。
     *
     * @return 活跃会话数
     */
    public int activeSessionCount() {
        return activeSessions.size();
    }

    /**
     * 获取当前桥接会话池配置的最大活跃会话数上限。
     *
     * @return 最大活跃会话数
     */
    public int maxActiveSessions() {
        return maxActiveSessions;
    }

    /**
     * 关闭全部北向设备会话并擦除凭据。
     */
    @Override
    public void close() {
        for (ThingsLinkMqttDevice device : activeSessions.values()) {
            try {
                device.close();
            } catch (RuntimeException ignored) {
            }
        }
        activeSessions.clear();
    }

    /**
     * 单帧南向报文桥接转发结果。
     *
     * @param forwardedCount 成功发往云端的标准消息数
     * @param rejectedCount  被限流/未授权拦截的消息数
     * @param lastDecision   最近一次速率裁决状态
     */
    public record ForwardResult(
            int forwardedCount,
            int rejectedCount,
            DualDimensionRateLimiter.Decision lastDecision) {
    }
}
