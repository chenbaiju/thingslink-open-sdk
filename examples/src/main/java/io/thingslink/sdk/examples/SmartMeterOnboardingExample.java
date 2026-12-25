package io.thingslink.sdk.examples;

import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.client.ModelClient;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.device.ThingsLinkMqttDevice;
import io.thingslink.sdk.device.UplinkReceipt;
import io.thingslink.sdk.openapi.command.OpenCommandDtos;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.model.NetworkType;
import io.thingslink.sdk.starter.annotation.ThingsLinkEventListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkPresenceListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkPropertyListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * 智能电表端到端快速接入示例（面向 {@code thingslink.io} 公网 SaaS）。
 *
 * <p>完整演示四大高频场景：
 * <ol>
 *     <li>免点网页：纯 API Key 代码化声明物模型、发布 {@code 1.0.0} 并创建设备获取 MQTT 凭据；</li>
 *     <li>设备接入：使用 {@link ThingsLinkMqttDevice} 连接 MQTTS 上报属性与过载事件并等待 {@code PERSISTED} 确认；</li>
 *     <li>秒收上报：通过 {@code @ThingsLinkPropertyListener} / {@code @ThingsLinkEventListener} 统一接收 App MQTT 与 Webhook 推送；</li>
 *     <li>幂等控设备：调用 {@code commands().submitAndRecover(...)} 安全下发拉合闸指令。</li>
 * </ol>
 */
@Service
public class SmartMeterOnboardingExample {

    private static final Logger log = LoggerFactory.getLogger(SmartMeterOnboardingExample.class);

    private final ThingsLinkClient client;

    /**
     * 注入自动装配的 ThingsLink 北向开放客户端。
     *
     * @param client 北向 API Key 客户端
     */
    public SmartMeterOnboardingExample(ThingsLinkClient client) {
        this.client = client;
    }

    /**
     * 第一步：代码化声明物模型、幂等发布并创建设备，返回 MQTT 连接参数（全程免点网页）。
     *
     * @param serialNo 电表出厂序列号
     * @return 设备 MQTT 连接参数
     */
    public OpenDeviceDtos.DeviceConnectionAccess bootstrapSmartMeter(String serialNo) {
        ThingModelSpec meterSpec = ThingModelSpec.builder("smart_meter_v1", "智能电表")
                .description("支持电压监测、过载报警与远程拉合闸")
                .directDevice()
                .networkType(NetworkType.CELLULAR_4G)
                .reportNumberProperty("voltage", "相电压", "V", 1, 0, 500)
                .reportSwitchProperty("relayClosed", "合闸状态")
                .event("overload", "过载报警", EventLevel.WARNING, params -> params
                        .requiredNumber("current", "实时电流(A)")
                        .optionalText("phase", "相别"))
                .command("switchRelay", "远程拉合闸",
                        "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"}},\"required\":[\"on\"],\"additionalProperties\":false}",
                        10)
                .build();

        ModelClient.SyncedDeviceType synced = client.models().syncAndPublish(meterSpec);
        OpenDeviceDtos.DeviceRecord device = client.devices().create(
                "create-meter:" + serialNo,
                synced.deviceTypeId(),
                serialNo,
                "电表-" + serialNo);
        return client.devices().getConnectionAccess(device.id());
    }

    /**
     * 第二步（设备/模拟器侧示例）：使用取得的凭据经 MQTTS 上报属性与过载事件并等待平台落盘确认。
     *
     * @param projectKey 项目公开协议键
     * @param deviceKey  设备协议键
     * @param access     从平台获取的连接参数
     */
    public void simulateDeviceReport(
            String projectKey,
            String deviceKey,
            OpenDeviceDtos.DeviceConnectionAccess access) {
        String broker = access.mqttTls() != null ? access.mqttTls() : "ssl://api.thingslink.io:8883";
        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .brokerUri(broker)
                .projectKey(projectKey)
                .projectSecret(access.projectKey())
                .deviceKey(deviceKey)
                .accessToken(access.accessToken())
                .modelVersion("1.0.0")
                .onCommand("switchRelay", ctx -> {
                    ctx.replyAck();
                    boolean turnOn = ctx.input().path("on").asBoolean(false);
                    log.info("设备收到远程拉合闸指令 [commandId={}, on={}]", ctx.commandId(), turnOn);
                    ctx.replySuccess(Map.of("relayClosed", turnOn));
                })
                .build()) {
            device.connectAndAwaitReady(Duration.ofSeconds(10));

            UplinkReceipt propReceipt = device.reportProperties(Map.of(
                    "voltage", new BigDecimal("221.4"),
                    "relayClosed", true
            )).awaitPersisted(Duration.ofSeconds(10));
            log.info("属性上报已获平台落盘确认 [messageId={}]", propReceipt.messageId());

            device.reportEvent("overload", Map.of(
                    "current", new BigDecimal("64.8"),
                    "phase", "A"
            )).awaitPersisted(Duration.ofSeconds(10));
        }
    }

    /**
     * 第三步：声明式监听设备电压属性上报（自动兼容 App MQTT 与 Webhook 双通道）。
     *
     * @param message 统一属性上报消息
     */
    @ThingsLinkPropertyListener(propertyKeys = {"voltage"})
    public void onVoltageReported(ThingsLinkInboundEvent.PropertyReportMessage message) {
        BigDecimal voltage = message.decimalValue("voltage");
        log.info("收到设备电压上报 [channel={}, deviceId={}, voltage={}V]",
                message.channel(), message.deviceId(), voltage);
    }

    /**
     * 第三步：声明式监听设备过载独立事件（App MQTT {@code EVENT} 消息族）。
     *
     * @param event 统一独立事件消息
     */
    @ThingsLinkEventListener(eventKey = "overload")
    public void onOverloadEvent(ThingsLinkInboundEvent.DeviceEventMessage event) {
        log.warn("收到设备过载报警事件 [deviceId={}, messageId={}, current={}A]",
                event.deviceId(), event.messageId(), event.decimalParam("current").orElse(null));
    }

    /**
     * 第三步：监听设备上下线变迁。
     *
     * @param presence 统一上下线消息
     */
    @ThingsLinkPresenceListener
    public void onPresenceChanged(ThingsLinkInboundEvent.DevicePresenceMessage presence) {
        log.info("设备连接状态变更 [deviceId={}, online={}]", presence.deviceId(), presence.online());
    }

    /**
     * 第四步：幂等下发拉合闸控制指令，遇超时或 10010/10014 自动经 {@code /commands/by-key} 恢复受理事实。
     *
     * @param deviceId   目标设备 ID
     * @param bizOrderId 业务工单号（用作幂等键）
     * @param turnOn     是否合闸
     * @return 平台受理结果
     */
    public OpenCommandDtos.CommandResult switchRelay(UUID deviceId, String bizOrderId, boolean turnOn) {
        return client.commands().submitAndRecover(
                deviceId,
                "relay-order:" + bizOrderId,
                "switchRelay",
                Map.of("on", turnOn));
    }
}
