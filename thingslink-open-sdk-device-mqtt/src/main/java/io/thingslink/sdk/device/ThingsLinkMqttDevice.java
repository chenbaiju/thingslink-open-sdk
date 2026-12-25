package io.thingslink.sdk.device;

import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * ThingsLink 设备端与网关侧 MQTT 3.1.1 TLS/WSS 直连客户端。
 *
 * <p>严格内置并强制执行平台 6 条设备通信铁律：
 * <ol>
 *     <li>支持双认证模式（推荐 v2 连接令牌 {@code accessToken + projectSecret} 与经典 {@code projectKey/deviceKey + accessToken}），
 *     Topic 路由永不拼接密钥，关闭时自动清零内存密码；</li>
 *     <li>自动生成密码学安全标准 UUIDv7 {@code messageId}；</li>
 *     <li>自动校验 {@code occurredAt} 不超前当前 UTC 超过 5 分钟，并提供平台认证授时（{@code up/time/request}）；</li>
 *     <li>严格区分 Broker {@code PUBACK} 与平台数据库提交 {@code PERSISTED}（{@code down/uplink/receipt}），
 *     支持超时自动补查（{@code up/uplink/receipt/query}）与断线重连原样原 ID 重传；</li>
 *     <li>独立事件上报严格封闭 4 字段信封（不超过 64 KiB、不超过 100 参数、拒绝显式 null）；</li>
 *     <li>下行命令与属性设置强校验 {@code targetDeviceKey} 并经 {@link CommandDeduplicationStore} 去重，
 *     重投直接重发首次保存的业务回复，绝不重复触发物理副作用。</li>
 * </ol>
 */
public final class ThingsLinkMqttDevice implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ThingsLinkMqttDevice.class);
    /** 平台允许设备采集时刻领先接入时刻的最大窗口（5 分钟）。 */
    public static final Duration MAX_FUTURE_CLOCK_SKEW = Duration.ofMinutes(5);
    /** 独立事件原始 JSON 最大允许字节数（64 KiB）。 */
    public static final int MAX_EVENT_PAYLOAD_BYTES = 65_536;
    /** 独立事件参数最大允许项数。 */
    public static final int MAX_EVENT_PARAMS = 100;
    /** 运行日志批次原始 UTF-8 JSON 最大允许字节数（12 KiB）。 */
    public static final int MAX_RUNTIME_LOG_BATCH_BYTES = 12_288;
    /** 默认在途未确认上行消息最大追踪容量。 */
    public static final int DEFAULT_MAX_INFLIGHT_UPLINKS = 1024;
    /** 默认在途未确认上行消息最长存活窗口（10 分钟）。 */
    public static final Duration DEFAULT_INFLIGHT_TTL = Duration.ofMinutes(10);
    /** 默认单条在途消息断线重连最大原样重传次数。 */
    public static final int DEFAULT_MAX_REPLAY_ATTEMPTS = 3;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final String projectKey;
    private final String deviceKey;
    private final String modelVersion;
    private final String username;
    private final char[] password;
    private final String clientId;
    private final DeviceMqttTopics topics;
    private final MqttTransportAdapter transport;
    private final CommandDeduplicationStore deduplicationStore;
    private final Map<String, Consumer<CommandContext>> commandHandlers;
    private final Consumer<CommandContext> defaultCommandHandler;
    private final Consumer<PropertySetContext> propertySetHandler;
    private final Clock clock;
    private final int keepAliveSeconds;
    private final int maxInflightUplinks;
    private final Duration inflightTtl;
    private final int maxReplayAttempts;

    private final AtomicBoolean ready = new AtomicBoolean(false);
    private final AtomicLong inflightSequence = new AtomicLong(0);
    private final Object inflightLock = new Object();
    private final Map<UUID, UplinkFuture> inflightUplinks = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<DeviceProvisioningDtos.DeviceTimeResponse>> pendingTimeRequests =
            new ConcurrentHashMap<>();

    private ThingsLinkMqttDevice(Builder builder) {
        this.projectKey = UuidV7Generator.requireProtocolKey(builder.projectKey, "projectKey");
        this.deviceKey = UuidV7Generator.requireProtocolKey(builder.deviceKey, "deviceKey");
        this.modelVersion = builder.modelVersion == null || builder.modelVersion.isBlank()
                ? null : UuidV7Generator.requireSemVer(builder.modelVersion);
        this.topics = new DeviceMqttTopics(this.projectKey, this.deviceKey);

        if (builder.accessToken == null || builder.accessToken.isBlank()) {
            throw new IllegalArgumentException("设备 accessToken 不能为空");
        }
        if (builder.authMode == MqttAuthMode.V2_TOKEN) {
            String secret = builder.projectSecret != null && !builder.projectSecret.isBlank()
                    ? builder.projectSecret : builder.projectKey;
            this.username = builder.accessToken.trim();
            this.password = secret.trim().toCharArray();
        } else {
            this.username = this.projectKey + "/" + this.deviceKey;
            this.password = builder.accessToken.trim().toCharArray();
        }

        this.clientId = builder.clientId != null && !builder.clientId.isBlank()
                ? builder.clientId.trim()
                : ("tl-dev-" + this.projectKey + "-" + this.deviceKey);
        this.transport = builder.transportAdapter != null
                ? builder.transportAdapter
                : new PahoMqttTransportAdapter(builder.brokerUri, builder.allowInsecurePlainMqtt);
        this.deduplicationStore = Objects.requireNonNull(builder.deduplicationStore, "deduplicationStore 不能为空");
        this.commandHandlers = Map.copyOf(builder.commandHandlers);
        this.defaultCommandHandler = builder.defaultCommandHandler;
        this.propertySetHandler = builder.propertySetHandler;
        this.clock = Objects.requireNonNull(builder.clock, "clock 不能为空");
        this.keepAliveSeconds = builder.keepAliveSeconds;
        if (builder.maxInflightUplinks < 1) {
            throw new IllegalArgumentException("maxInflightUplinks 必须大于等于 1");
        }
        if (builder.inflightTtl == null || builder.inflightTtl.isZero() || builder.inflightTtl.isNegative()) {
            throw new IllegalArgumentException("inflightTtl 必须为正时长");
        }
        if (builder.maxReplayAttempts < 0) {
            throw new IllegalArgumentException("maxReplayAttempts 不能为负数");
        }
        this.maxInflightUplinks = builder.maxInflightUplinks;
        this.inflightTtl = builder.inflightTtl;
        this.maxReplayAttempts = builder.maxReplayAttempts;
    }

    /**
     * 创建设备 MQTT 客户端流式构建器。
     *
     * @return 构建器实例
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 建立 MQTT TLS/WSS 连接，订阅 {@code down/#}（QoS 1）并在 {@code SUBACK} 确认后标记设备业务就绪。
     *
     * @param timeout 建连与订阅超时
     */
    public void connectAndAwaitReady(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout 不能为空");
        transport.connect(username, password, clientId, timeout, keepAliveSeconds, new MqttTransportAdapter.Listener() {
            @Override
            public void onConnected(boolean reconnect) {
                // 首次连接由 connectAndAwaitReady 返回后统一执行一次订阅，避免重复订阅
                if (!reconnect) {
                    return;
                }
                try {
                    transport.subscribeQos1(topics.downWildcard());
                    ready.set(true);
                    replayUnconfirmedUplinks();
                } catch (RuntimeException ex) {
                    log.warn("设备 MQTT 重连后恢复订阅或重传失败 [deviceKey={}]: {}", deviceKey, ex.getMessage());
                }
            }

            @Override
            public void onDisconnected(Throwable cause) {
                ready.set(false);
                log.warn("设备 MQTT 连接断开 [deviceKey={}]: {}", deviceKey, cause != null ? cause.getMessage() : "unknown");
            }

            @Override
            public void onMessage(String topic, byte[] payload) {
                handleDownlink(topic, payload);
            }
        });
        transport.subscribeQos1(topics.downWildcard());
        ready.set(true);
    }

    /**
     * 判断设备是否已完成连接并确认订阅下行主题。
     *
     * @return 就绪返回 true
     */
    public boolean isReady() {
        return ready.get() && transport.isConnected();
    }

    /**
     * 获取当前设备绑定的标准 Topic 构造器。
     *
     * @return Topic 构造器
     */
    public DeviceMqttTopics topics() {
        return topics;
    }

    /**
     * 使用当前 UTC 时刻上报设备属性快照（自动生成 UUIDv7 并返回两阶段确认句柄）。
     *
     * @param properties 属性键值对（非空，键名匹配 {@code ^[A-Za-z0-9_-]{1,64}$}）
     * @return 上行确认句柄
     */
    public UplinkFuture reportProperties(Map<String, Object> properties) {
        return reportProperties(clock.instant(), properties);
    }

    /**
     * 使用指定采集时刻上报设备属性快照（校验时间超前不超过 5 分钟）。
     *
     * @param occurredAt 设备采集 UTC 时刻
     * @param properties 属性键值对
     * @return 上行确认句柄
     */
    public UplinkFuture reportProperties(Instant occurredAt, Map<String, Object> properties) {
        return reportPropertiesWithId(UuidV7Generator.generate(), occurredAt, properties);
    }

    /**
     * 使用外部持久化的固定 UUIDv7 上报属性（供协议桥接层从本地磁盘队列原样恢复）。
     *
     * @param messageId  固定 UUIDv7 消息 ID
     * @param occurredAt 设备采集时刻
     * @param properties 属性键值对
     * @return 上行确认句柄
     */
    public UplinkFuture reportPropertiesWithId(UUID messageId, Instant occurredAt, Map<String, Object> properties) {
        if (!UuidV7Generator.isValidUuidV7(messageId)) {
            throw new IllegalArgumentException("messageId 必须是合法 UUIDv7");
        }
        validateOccurredAt(occurredAt);
        if (properties == null || properties.isEmpty()) {
            throw new IllegalArgumentException("属性上报 payload 不能为空对象");
        }
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            String key = UuidV7Generator.requireMemberKey(entry.getKey(), "propertyKey");
            if (entry.getValue() != null) {
                sanitized.put(key, entry.getValue());
            }
        }
        if (sanitized.isEmpty()) {
            throw new IllegalArgumentException("属性上报不能仅包含 null 值字段");
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("messageId", messageId.toString());
        if (this.modelVersion != null) {
            envelope.put("modelVersion", this.modelVersion);
        }
        envelope.put("occurredAt", occurredAt.toString());
        envelope.put("payload", sanitized);

        byte[] rawBytes = ThingsLinkJson.toJsonBytes(envelope);
        String topic = topics.upPropertyReport();
        return publishTrackedUplink(messageId, modelVersion, "PROPERTY", topic, rawBytes);
    }

    /**
     * 使用当前 UTC 时刻上报设备独立逐次事件（{@code up/event/{eventKey}}）。
     *
     * @param eventKey 事件键
     * @param params   事件参数对象（无参事件传空 Map，严禁包含显式 null 值）
     * @return 上行确认句柄
     */
    public UplinkFuture reportEvent(String eventKey, Map<String, Object> params) {
        return reportEventWithId(UuidV7Generator.generate(), eventKey, clock.instant(), params);
    }

    /**
     * 使用指定固定 UUIDv7 与发生时刻上报独立逐次事件（严格封闭 4 字段信封）。
     *
     * @param messageId  固定 UUIDv7 消息 ID
     * @param eventKey   事件键
     * @param occurredAt 事件发生时刻
     * @param params     事件参数对象
     * @return 上行确认句柄
     */
    public UplinkFuture reportEventWithId(UUID messageId, String eventKey, Instant occurredAt, Map<String, Object> params) {
        if (!UuidV7Generator.isValidUuidV7(messageId)) {
            throw new IllegalArgumentException("事件 messageId 必须是合法 UUIDv7");
        }
        if (modelVersion == null) {
            throw new IllegalStateException("上报独立事件必须先在构建器中配置绑定的 modelVersion（如 1.0.0）");
        }
        String validEventKey = UuidV7Generator.requireProtocolKey(eventKey, "eventKey");
        validateOccurredAt(occurredAt);
        Map<String, Object> checkedParams = validateEventParams(params);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("messageId", messageId.toString());
        envelope.put("modelVersion", modelVersion);
        envelope.put("occurredAt", occurredAt.toString());
        envelope.put("params", checkedParams);

        byte[] rawBytes = ThingsLinkJson.toJsonBytes(envelope);
        if (rawBytes.length > MAX_EVENT_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("事件原始载荷大小 " + rawBytes.length + " 字节超过平台 64 KiB 上限");
        }
        return publishTrackedUplink(messageId, modelVersion, "EVENT", topics.upEvent(validEventKey), rawBytes);
    }

    /**
     * 主动发送 {@code up/uplink/receipt/query} 补查指定消息是否已在平台落盘。
     *
     * @param messageId    原上行消息 UUIDv7
     * @param modelVersion 物模型语义版本号
     * @param kind         消息种类（{@code PROPERTY} 或 {@code EVENT}）
     */
    public void queryUplinkReceipt(UUID messageId, String modelVersion, String kind) {
        if (!UuidV7Generator.isValidUuidV7(messageId)) {
            throw new IllegalArgumentException("messageId 必须是合法 UUIDv7");
        }
        UuidV7Generator.requireSemVer(modelVersion);
        if (!"PROPERTY".equals(kind) && !"EVENT".equals(kind)) {
            throw new IllegalArgumentException("kind 只能为 PROPERTY 或 EVENT");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", messageId.toString());
        body.put("modelVersion", modelVersion);
        body.put("kind", kind);
        transport.publishQos1(topics.upUplinkReceiptQuery(), ThingsLinkJson.toJsonBytes(body));
    }

    /**
     * 上报设备运行诊断日志批次（{@code up/log}，1..8 条且总载荷不超过 12288 字节）。
     *
     * @param bootId  本次启动会话 UUIDv4
     * @param entries 1..8 条运行日志
     */
    public void reportRuntimeLogs(UUID bootId, List<DeviceProvisioningDtos.DeviceRuntimeLogEntry> entries) {
        Objects.requireNonNull(bootId, "bootId 不能为空");
        if (entries == null || entries.isEmpty() || entries.size() > 8) {
            throw new IllegalArgumentException("运行日志批次条目数必须在 1..8 之间");
        }
        var request = new DeviceProvisioningDtos.DeviceRuntimeLogRequest(UuidV7Generator.generate(), bootId, entries);
        byte[] rawBytes = ThingsLinkJson.toJsonBytes(request);
        if (rawBytes.length > MAX_RUNTIME_LOG_BATCH_BYTES) {
            throw new IllegalArgumentException("运行日志批次载荷大小 " + rawBytes.length
                    + " 字节超过平台 " + MAX_RUNTIME_LOG_BATCH_BYTES + " 字节上限");
        }
        transport.publishQos1(topics.upRuntimeLog(), rawBytes);
    }

    /**
     * 向平台发起认证授时请求（{@code up/time/request} ↔ {@code down/time/reply}）。
     *
     * @param timeout 等待响应超时时长
     * @return 平台认证采样时间响应
     */
    public DeviceProvisioningDtos.DeviceTimeResponse syncPlatformTime(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout 不能为空");
        byte[] nonceBytes = new byte[16];
        SECURE_RANDOM.nextBytes(nonceBytes);
        String requestId = HexFormat.of().formatHex(nonceBytes);
        CompletableFuture<DeviceProvisioningDtos.DeviceTimeResponse> future = new CompletableFuture<>();
        pendingTimeRequests.put(requestId, future);
        try {
            transport.publishQos1(topics.upTimeRequest(),
                    ThingsLinkJson.toJsonBytes(new DeviceProvisioningDtos.DeviceTimeRequest(requestId)));
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            throw new IllegalStateException("等待平台认证授时响应超时", te);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待平台认证授时被中断", ie);
        } catch (ExecutionException ee) {
            throw new IllegalStateException("平台认证授时失败: " + ee.getCause().getMessage(), ee.getCause());
        } finally {
            pendingTimeRequests.remove(requestId);
        }
    }

    /**
     * 网关操作：绑定既有子设备（{@code up/topo/add}）。
     *
     * @param subDeviceKey 子设备协议键
     * @return 本次请求 UUIDv7
     */
    public UUID addSubDevice(String subDeviceKey) {
        return publishSubDeviceSimple("up/topo/add", subDeviceKey);
    }

    /**
     * 网关操作：解除子设备绑定（{@code up/topo/delete}）。
     *
     * @param subDeviceKey 子设备协议键
     * @return 本次请求 UUIDv7
     */
    public UUID deleteSubDevice(String subDeviceKey) {
        return publishSubDeviceSimple("up/topo/delete", subDeviceKey);
    }

    /**
     * 网关操作：上报子设备上线（{@code up/sub/login}）。
     *
     * @param subDeviceKey 子设备协议键
     * @return 本次请求 UUIDv7
     */
    public UUID subDeviceLogin(String subDeviceKey) {
        return publishSubDeviceSimple("up/sub/login", subDeviceKey);
    }

    /**
     * 网关操作：上报子设备下线（{@code up/sub/logout}）。
     *
     * @param subDeviceKey 子设备协议键
     * @return 本次请求 UUIDv7
     */
    public UUID subDeviceLogout(String subDeviceKey) {
        return publishSubDeviceSimple("up/sub/logout", subDeviceKey);
    }

    /**
     * 网关操作：动态注册并绑定子设备（{@code up/sub/register}）。
     *
     * @param subDeviceKey  子设备协议键
     * @param name          子设备名称
     * @param deviceTypeKey 子设备类型键
     * @return 本次请求 UUIDv7
     */
    public UUID registerSubDevice(String subDeviceKey, String name, String deviceTypeKey) {
        UUID msgId = UuidV7Generator.generate();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", msgId.toString());
        body.put("subDeviceKey", UuidV7Generator.requireProtocolKey(subDeviceKey, "subDeviceKey"));
        body.put("name", Objects.requireNonNull(name, "name 不能为空"));
        body.put("deviceTypeKey", UuidV7Generator.requireProtocolKey(deviceTypeKey, "deviceTypeKey"));
        transport.publishQos1(topics.upGateway("up/sub/register"), ThingsLinkJson.toJsonBytes(body));
        return msgId;
    }

    /**
     * 网关操作：批量代报子设备属性（{@code up/batch/report}）。
     *
     * @param items 非空子设备上报条目列表
     */
    public void reportSubDeviceBatch(List<SubDeviceBatchItem> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("网关批量上报列表不能为空");
        }
        List<Map<String, Object>> devices = items.stream().map(item -> {
            Objects.requireNonNull(item, "批量上报条目不能为空");
            validateOccurredAt(item.occurredAt());
            UUID id = item.messageId() != null ? item.messageId() : UuidV7Generator.generate();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("messageId", id.toString());
            row.put("deviceKey", UuidV7Generator.requireProtocolKey(item.deviceKey(), "subDeviceKey"));
            if (item.modelVersion() != null && !item.modelVersion().isBlank()) {
                row.put("modelVersion", UuidV7Generator.requireSemVer(item.modelVersion()));
            }
            row.put("occurredAt", item.occurredAt().toString());
            row.put("payload", item.payload());
            return row;
        }).toList();
        transport.publishQos1(topics.upBatchReport(), ThingsLinkJson.toJsonBytes(Map.of("devices", devices)));
    }

    /**
     * 按原字节、原 UUIDv7 受控重传尚未收到 {@code PERSISTED} 确认的在途上行消息。
     *
     * <p>重传前先清理超过 {@code inflightTtl} 的过期条目；对重传次数超过 {@code maxReplayAttempts}
     * 的死消息移出在途队列并使其句柄异常完成，防止永久拒绝消息持续重放消耗配额。
     */
    public void replayUnconfirmedUplinks() {
        pruneExpiredInflight(clock.instant());
        List<UplinkFuture> candidates = new ArrayList<>(inflightUplinks.values());
        candidates.sort(Comparator.comparingLong(UplinkFuture::sequenceOrder));
        for (UplinkFuture future : candidates) {
            if (future.isPersisted() || !inflightUplinks.containsKey(future.messageId())) {
                continue;
            }
            int attempt = future.incrementReplayAttempts();
            if (attempt > maxReplayAttempts) {
                inflightUplinks.remove(future.messageId(), future);
                future.failTracking(new IllegalStateException(
                        "上行消息超过最大重传次数(" + maxReplayAttempts + ")，已停止重放 [messageId=" + future.messageId() + "]"));
                log.warn("上行消息超过最大重传次数，已移出在途队列并停止重放 [deviceKey={}, messageId={}, maxReplayAttempts={}]",
                        deviceKey, future.messageId(), maxReplayAttempts);
                continue;
            }
            try {
                transport.publishQos1(future.topic(), future.exactPayloadBytes());
                future.markBrokerAcked();
            } catch (RuntimeException ex) {
                log.warn("原样重传未确认上行消息失败 [messageId={}]: {}", future.messageId(), ex.getMessage());
            }
        }
    }

    /**
     * 获取当前尚未确认 {@code PERSISTED} 的在途上行消息数量。
     *
     * @return 在途消息数量
     */
    public int inflightCount() {
        return inflightUplinks.size();
    }

    private UplinkFuture publishTrackedUplink(
            UUID messageId,
            String version,
            String kind,
            String topic,
            byte[] rawBytes) {
        UplinkFuture future;
        synchronized (inflightLock) {
            Instant now = clock.instant();
            pruneExpiredInflight(now);
            evictOldestIfFull();
            future = new UplinkFuture(
                    messageId,
                    version,
                    kind,
                    topic,
                    rawBytes,
                    now,
                    inflightSequence.incrementAndGet(),
                    () -> {
                        if (version != null) {
                            queryUplinkReceipt(messageId, version, kind);
                        }
                    },
                    () -> inflightUplinks.remove(messageId));
            inflightUplinks.put(messageId, future);
        }
        transport.publishQos1(topic, rawBytes);
        future.markBrokerAcked();
        return future;
    }

    private void pruneExpiredInflight(Instant now) {
        for (Map.Entry<UUID, UplinkFuture> entry : inflightUplinks.entrySet()) {
            UplinkFuture candidate = entry.getValue();
            if (!candidate.isPersisted() && now.isAfter(candidate.createdAt().plus(inflightTtl))) {
                if (inflightUplinks.remove(entry.getKey(), candidate)) {
                    candidate.failTracking(new IllegalStateException(
                            "上行消息超过在途存活窗口，已自动淘汰 [messageId=" + candidate.messageId() + "]"));
                    log.warn("在途上行消息已超过存活窗口并自动淘汰 [deviceKey={}, messageId={}]",
                            deviceKey, candidate.messageId());
                }
            }
        }
    }

    private void evictOldestIfFull() {
        while (inflightUplinks.size() >= maxInflightUplinks) {
            UplinkFuture oldest = null;
            for (UplinkFuture candidate : inflightUplinks.values()) {
                if (oldest == null
                        || candidate.createdAt().isBefore(oldest.createdAt())
                        || (candidate.createdAt().equals(oldest.createdAt())
                        && candidate.sequenceOrder() < oldest.sequenceOrder())) {
                    oldest = candidate;
                }
            }
            if (oldest == null) {
                break;
            }
            if (inflightUplinks.remove(oldest.messageId(), oldest)) {
                oldest.failTracking(new IllegalStateException(
                        "在途上行追踪队列达到容量上限，已淘汰最早记录 [messageId=" + oldest.messageId() + "]"));
                log.warn("在途上行追踪队列达到容量上限，已淘汰最早消息 [deviceKey={}, messageId={}, maxInflightUplinks={}]",
                        deviceKey, oldest.messageId(), maxInflightUplinks);
            }
        }
    }

    private UUID publishSubDeviceSimple(String suffix, String subDeviceKey) {
        UUID msgId = UuidV7Generator.generate();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", msgId.toString());
        body.put("subDeviceKey", UuidV7Generator.requireProtocolKey(subDeviceKey, "subDeviceKey"));
        transport.publishQos1(topics.upGateway(suffix), ThingsLinkJson.toJsonBytes(body));
        return msgId;
    }

    private void handleDownlink(String topic, byte[] payload) {
        if (topic == null || payload == null) {
            return;
        }
        try {
            if (topic.equals(topics.downUplinkReceipt())) {
                handleUplinkReceipt(payload);
            } else if (topic.equals(topics.downTimeReply())) {
                handleTimeReply(payload);
            } else if (topic.startsWith(topics.downCommandPrefix())) {
                handleDownCommand(topic.substring(topics.downCommandPrefix().length()), payload);
            } else if (topic.equals(topics.downPropertySet())) {
                handleDownPropertySet(payload);
            }
        } catch (RuntimeException ex) {
            log.warn("处理设备下行消息异常 [topic={}]: {}", topic, ex.getMessage());
        }
    }

    private void handleUplinkReceipt(byte[] payload) {
        JsonNode node = ThingsLinkJson.readTree(payload);
        if (!node.isObject() || !node.path("messageId").isString() || !"PERSISTED".equals(node.path("status").asString())) {
            return;
        }
        UUID msgId = UUID.fromString(node.path("messageId").asString());
        String version = node.path("modelVersion").asString(null);
        String kind = node.path("kind").asString(null);
        UplinkFuture tracked = inflightUplinks.get(msgId);
        if (tracked == null) {
            return;
        }
        if (tracked.kind().equals(kind) && (tracked.modelVersion() == null || tracked.modelVersion().equals(version))) {
            inflightUplinks.remove(msgId, tracked);
            tracked.completePersisted(new UplinkReceipt(msgId, version, kind, "PERSISTED", clock.instant()));
        }
    }

    private void handleTimeReply(byte[] payload) {
        DeviceProvisioningDtos.DeviceTimeResponse response = ThingsLinkJson.fromJsonBytes(
                payload, DeviceProvisioningDtos.DeviceTimeResponse.class);
        if (response != null && response.requestId() != null) {
            CompletableFuture<DeviceProvisioningDtos.DeviceTimeResponse> pending =
                    pendingTimeRequests.remove(response.requestId());
            if (pending != null) {
                pending.complete(response);
            }
        }
    }

    private void handleDownCommand(String rawCommandId, byte[] payload) {
        if (!UuidV7Generator.isValidUuidV7(rawCommandId)) {
            return;
        }
        UUID commandId = UUID.fromString(rawCommandId);
        JsonNode root = ThingsLinkJson.readTree(payload);
        String target = root.path("targetDeviceKey").asString("");
        if (!deviceKey.equals(target) && defaultCommandHandler == null) {
            return;
        }

        // 先查持久去重存储：若已执行过则直接原样重发首次回复，绝不重复触发物理动作
        Optional<CommandDeduplicationStore.SavedReply> saved = deduplicationStore.findSavedReply(commandId);
        if (saved.isPresent()) {
            publishCommandReply(commandId, saved.get().status(), saved.get().output(),
                    saved.get().errorCode(), saved.get().message());
            return;
        }
        if (!deduplicationStore.tryBeginProcessing(commandId)) {
            return;
        }

        String commandKey = root.path("commandKey").asString("");
        JsonNode input = root.path("input");
        int attempt = root.path("attempt").asInt(1);

        CommandContext ctx = new CommandContext(commandId, target, commandKey, input, attempt,
                (status, output, errorCode, message, persist) -> {
                    if (persist) {
                        deduplicationStore.saveReply(commandId,
                                new CommandDeduplicationStore.SavedReply(status, output, errorCode, message));
                    }
                    publishCommandReply(commandId, status, output, errorCode, message);
                });

        Consumer<CommandContext> handler = commandHandlers.getOrDefault(commandKey, defaultCommandHandler);
        if (handler == null) {
            ctx.replyFailed("UNKNOWN_COMMAND", "设备未注册命令处理器: " + commandKey);
            return;
        }
        try {
            handler.accept(ctx);
        } catch (RuntimeException ex) {
            ctx.replyFailed("HANDLER_EXCEPTION", truncate(ex.getMessage(), 500));
        }
    }

    private void handleDownPropertySet(byte[] payload) {
        JsonNode root = ThingsLinkJson.readTree(payload);
        String rawRequestId = root.path("requestId").asString("");
        if (!UuidV7Generator.isValidUuidV7(rawRequestId)) {
            return;
        }
        UUID requestId = UUID.fromString(rawRequestId);
        String target = root.path("targetDeviceKey").asString("");
        if (!deviceKey.equals(target)) {
            return;
        }
        Optional<CommandDeduplicationStore.SavedReply> saved = deduplicationStore.findSavedReply(requestId);
        if (saved.isPresent()) {
            publishPropertySetReply(requestId, saved.get().status(), saved.get().output(),
                    saved.get().errorCode(), saved.get().message());
            return;
        }
        if (!deduplicationStore.tryBeginProcessing(requestId)) {
            return;
        }

        PropertySetContext ctx = new PropertySetContext(requestId, target, root.path("properties"),
                root.path("attempt").asInt(1),
                (status, output, errorCode, message, persist) -> {
                    if (persist) {
                        deduplicationStore.saveReply(requestId,
                                new CommandDeduplicationStore.SavedReply(status, output, errorCode, message));
                    }
                    publishPropertySetReply(requestId, status, output, errorCode, message);
                });

        if (propertySetHandler == null) {
            ctx.replyFailed("UNSUPPORTED_PROPERTY_SET", "设备未注册期望属性设置处理器");
            return;
        }
        try {
            propertySetHandler.accept(ctx);
        } catch (RuntimeException ex) {
            ctx.replyFailed("HANDLER_EXCEPTION", truncate(ex.getMessage(), 500));
        }
    }

    private void publishCommandReply(
            UUID commandId,
            String status,
            Map<String, Object> output,
            String errorCode,
            String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", UuidV7Generator.generate().toString());
        body.put("occurredAt", clock.instant().toString());
        body.put("status", status);
        if (output != null) {
            body.put("output", output);
        }
        if (errorCode != null) {
            body.put("errorCode", errorCode);
        }
        if (message != null) {
            body.put("message", message);
        }
        transport.publishQos1(topics.upCommandReply(commandId), ThingsLinkJson.toJsonBytes(body));
    }

    private void publishPropertySetReply(
            UUID requestId,
            String status,
            Map<String, Object> output,
            String errorCode,
            String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messageId", UuidV7Generator.generate().toString());
        body.put("requestId", requestId.toString());
        body.put("occurredAt", clock.instant().toString());
        body.put("status", status);
        if (output != null) {
            body.put("output", output);
        }
        if (errorCode != null) {
            body.put("errorCode", errorCode);
        }
        if (message != null) {
            body.put("message", message);
        }
        transport.publishQos1(topics.upPropertySetReply(), ThingsLinkJson.toJsonBytes(body));
    }

    private void validateOccurredAt(Instant occurredAt) {
        Objects.requireNonNull(occurredAt, "occurredAt 不能为空");
        Instant ceiling = clock.instant().plus(MAX_FUTURE_CLOCK_SKEW);
        if (occurredAt.isAfter(ceiling)) {
            throw new IllegalArgumentException("设备采集时刻 occurredAt 超前当前 UTC 超过 5 分钟，将被平台永久拒绝");
        }
    }

    private static Map<String, Object> validateEventParams(Map<String, Object> params) {
        if (params == null || params.isEmpty()) {
            return Map.of();
        }
        if (params.size() > MAX_EVENT_PARAMS) {
            throw new IllegalArgumentException("独立事件参数数量超过平台 100 项上限");
        }
        Map<String, Object> checked = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            String key = UuidV7Generator.requireMemberKey(entry.getKey(), "eventParamKey");
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("独立事件参数禁止包含显式 null 值: " + key);
            }
            checked.put(key, entry.getValue());
        }
        return checked;
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    /**
     * 断开 MQTT 连接并覆写擦除内存中的所有密码字符。
     */
    @Override
    public void close() {
        ready.set(false);
        transport.close();
        Arrays.fill(password, '\0');
    }

    /**
     * 网关批量子设备上报单条记录。
     *
     * @param messageId    可选固定 UUIDv7（为空时自动生成）
     * @param deviceKey    子设备协议键
     * @param occurredAt   采集时刻
     * @param payload      非空属性键值对
     * @param modelVersion 可选子设备物模型语义化版本号（例如 {@code 1.0.0}，为空时省略）
     */
    public record SubDeviceBatchItem(
            UUID messageId,
            String deviceKey,
            Instant occurredAt,
            Map<String, Object> payload,
            String modelVersion) {

        /**
         * 向后兼容构造器（省略可选 {@code modelVersion}）。
         *
         * @param messageId  可选固定 UUIDv7（为空时自动生成）
         * @param deviceKey  子设备协议键
         * @param occurredAt 采集时刻
         * @param payload    非空属性键值对
         */
        public SubDeviceBatchItem(
                UUID messageId,
                String deviceKey,
                Instant occurredAt,
                Map<String, Object> payload) {
            this(messageId, deviceKey, occurredAt, payload, null);
        }
    }

    /**
     * {@link ThingsLinkMqttDevice} 流式构建器。
     */
    public static final class Builder {
        private String brokerUri = "ssl://api.thingslink.io:8883";
        private boolean allowInsecurePlainMqtt = false;
        private String projectKey;
        private String projectSecret;
        private String deviceKey;
        private String accessToken;
        private MqttAuthMode authMode = MqttAuthMode.V2_TOKEN;
        private String modelVersion;
        private String clientId;
        private MqttTransportAdapter transportAdapter;
        private CommandDeduplicationStore deduplicationStore = CommandDeduplicationStores.inMemory();
        private final Map<String, Consumer<CommandContext>> commandHandlers = new LinkedHashMap<>();
        private Consumer<CommandContext> defaultCommandHandler;
        private Consumer<PropertySetContext> propertySetHandler;
        private Clock clock = Clock.systemUTC();
        private int keepAliveSeconds = 60;
        private int maxInflightUplinks = DEFAULT_MAX_INFLIGHT_UPLINKS;
        private Duration inflightTtl = DEFAULT_INFLIGHT_TTL;
        private int maxReplayAttempts = DEFAULT_MAX_REPLAY_ATTEMPTS;

        private Builder() {
        }

        /**
         * 设置设备 MQTT Broker 地址（默认 {@code ssl://api.thingslink.io:8883}，亦支持 {@code wss://.../mqtt}）。
         *
         * @param brokerUri Broker 地址
         * @return 当前构建器
         */
        public Builder brokerUri(String brokerUri) {
            this.brokerUri = brokerUri;
            return this;
        }

        /**
         * 允许本地测试使用明文 {@code tcp://} / {@code ws://}。
         *
         * @param allow 是否允许
         * @return 当前构建器
         */
        public Builder allowInsecurePlainMqtt(boolean allow) {
            this.allowInsecurePlainMqtt = allow;
            return this;
        }

        /**
         * 设置项目公开协议键（用于 Topic 路由段 {@code tc/v1/{projectKey}/{deviceKey}/...}）。
         *
         * @param projectKey 项目协议键
         * @return 当前构建器
         */
        public Builder projectKey(String projectKey) {
            this.projectKey = projectKey;
            return this;
        }

        /**
         * 设置项目连接秘密（v2 认证模式下作为 MQTT Password）。
         *
         * @param projectSecret 项目连接秘密
         * @return 当前构建器
         */
        public Builder projectSecret(String projectSecret) {
            this.projectSecret = projectSecret;
            return this;
        }

        /**
         * 设置设备唯一协议键。
         *
         * @param deviceKey 设备协议键
         * @return 当前构建器
         */
        public Builder deviceKey(String deviceKey) {
            this.deviceKey = deviceKey;
            return this;
        }

        /**
         * 设置设备访问令牌（64 位小写 hex）。
         *
         * @param accessToken 设备令牌
         * @return 当前构建器
         */
        public Builder accessToken(String accessToken) {
            this.accessToken = accessToken;
            return this;
        }

        /**
         * 设置 MQTT 认证模式（默认 {@link MqttAuthMode#V2_TOKEN}）。
         *
         * @param authMode 认证模式
         * @return 当前构建器
         */
        public Builder authMode(MqttAuthMode authMode) {
            this.authMode = Objects.requireNonNull(authMode, "authMode 不能为空");
            return this;
        }

        /**
         * 设置设备当前绑定的物模型语义化版本号（如 {@code 1.0.0}，上报独立事件与补查回执必填）。
         *
         * @param modelVersion 语义化版本号
         * @return 当前构建器
         */
        public Builder modelVersion(String modelVersion) {
            this.modelVersion = modelVersion;
            return this;
        }

        /**
         * 自定义稳定可诊断的 MQTT Client ID。
         *
         * @param clientId 客户端标识
         * @return 当前构建器
         */
        public Builder clientId(String clientId) {
            this.clientId = clientId;
            return this;
        }

        /**
         * 注入自定义 MQTT 传输适配器（主要用于单元测试或自定义传输栈）。
         *
         * @param adapter 传输适配器
         * @return 当前构建器
         */
        public Builder transportAdapter(MqttTransportAdapter adapter) {
            this.transportAdapter = adapter;
            return this;
        }

        /**
         * 注入自定义命令去重存储（生产建议接 {@link CommandDeduplicationStores#fileBacked}）。
         *
         * @param store 去重存储
         * @return 当前构建器
         */
        public Builder deduplicationStore(CommandDeduplicationStore store) {
            this.deduplicationStore = store;
            return this;
        }

        /**
         * 注册指定命令键的下行命令处理器。
         *
         * @param commandKey 命令键
         * @param handler    处理回调
         * @return 当前构建器
         */
        public Builder onCommand(String commandKey, Consumer<CommandContext> handler) {
            UuidV7Generator.requireMemberKey(commandKey, "commandKey");
            this.commandHandlers.put(commandKey, Objects.requireNonNull(handler, "handler 不能为空"));
            return this;
        }

        /**
         * 注册兜底命令处理器（网关场景或处理未单独注册的命令键）。
         *
         * @param handler 兜底处理回调
         * @return 当前构建器
         */
        public Builder onAnyCommand(Consumer<CommandContext> handler) {
            this.defaultCommandHandler = Objects.requireNonNull(handler, "handler 不能为空");
            return this;
        }

        /**
         * 注册平台期望属性设置处理器（{@code down/property/set}）。
         *
         * @param handler 属性设置回调
         * @return 当前构建器
         */
        public Builder onPropertySet(Consumer<PropertySetContext> handler) {
            this.propertySetHandler = Objects.requireNonNull(handler, "handler 不能为空");
            return this;
        }

        /**
         * 注入时钟源（便于单元测试验证 5 分钟时钟窗拦截）。
         *
         * @param clock 时钟源
         * @return 当前构建器
         */
        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /**
         * 设置心跳保活间隔秒数。
         *
         * @param keepAliveSeconds 保活秒数
         * @return 当前构建器
         */
        public Builder keepAliveSeconds(int keepAliveSeconds) {
            this.keepAliveSeconds = keepAliveSeconds;
            return this;
        }

        /**
         * 设置在途未确认上行消息最大追踪容量（默认 1024，必须大于等于 1）。
         *
         * @param maxInflightUplinks 最大追踪条数
         * @return 当前构建器
         */
        public Builder maxInflightUplinks(int maxInflightUplinks) {
            if (maxInflightUplinks < 1) {
                throw new IllegalArgumentException("maxInflightUplinks 必须大于等于 1");
            }
            this.maxInflightUplinks = maxInflightUplinks;
            return this;
        }

        /**
         * 设置在途未确认上行消息最长存活窗口（默认 10 分钟，必须为正时长）。
         *
         * @param inflightTtl 最长存活时长
         * @return 当前构建器
         */
        public Builder inflightTtl(Duration inflightTtl) {
            if (inflightTtl == null || inflightTtl.isZero() || inflightTtl.isNegative()) {
                throw new IllegalArgumentException("inflightTtl 必须为正时长");
            }
            this.inflightTtl = inflightTtl;
            return this;
        }

        /**
         * 设置单条在途消息断线重连最大原样重传次数（默认 3，必须大于等于 0）。
         *
         * @param maxReplayAttempts 最大重传次数
         * @return 当前构建器
         */
        public Builder maxReplayAttempts(int maxReplayAttempts) {
            if (maxReplayAttempts < 0) {
                throw new IllegalArgumentException("maxReplayAttempts 不能为负数");
            }
            this.maxReplayAttempts = maxReplayAttempts;
            return this;
        }

        /**
         * 构建设备 MQTT 客户端实例。
         *
         * @return 设备客户端
         */
        public ThingsLinkMqttDevice build() {
            return new ThingsLinkMqttDevice(this);
        }
    }
}
