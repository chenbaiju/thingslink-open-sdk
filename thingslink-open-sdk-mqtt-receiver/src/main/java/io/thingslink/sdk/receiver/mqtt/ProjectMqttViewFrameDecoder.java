package io.thingslink.sdk.receiver.mqtt;

import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 项目 App MQTT View（{@code ProjectMqttViewSourceCodec}）全 6 大消息族高精度解码器。
 *
 * <p>保留服务端原始毫秒受理时间 {@code ts} 与 {@code BigDecimal} 精确数值，不经 {@code double} 截断。
 */
public final class ProjectMqttViewFrameDecoder {

    private ProjectMqttViewFrameDecoder() {
    }

    /**
     * 根据入站主题与 UTF-8 载荷字节解码为统一强类型 {@link ThingsLinkInboundEvent}。
     *
     * @param topic   收到的 App MQTT 主题
     * @param payload 原始 UTF-8 JSON 帧字节
     * @return 解码后的统一事件；未知主题或字段不完整时返回空
     */
    public static Optional<ThingsLinkInboundEvent> decode(String topic, byte[] payload) {
        Optional<ProjectMqttViewTopicBuilder.ParsedViewTopic> parsedTopic = ProjectMqttViewTopicBuilder.parseIncomingTopic(topic);
        if (parsedTopic.isEmpty() || payload == null || payload.length == 0) {
            return Optional.empty();
        }
        return decode(parsedTopic.get().family(), parsedTopic.get().deviceId(), payload, ThingsLinkInboundEvent.EventChannel.APP_MQTT);
    }

    /**
     * 按已知消息族与设备标识解码公开帧（支持 App MQTT 与实时票据通道复用）。
     *
     * @param family           消息族
     * @param fallbackDeviceId 主题解析出的设备 ID（载荷内 {@code device.id} 优先校验）
     * @param payload          UTF-8 JSON 字节
     * @param channel          事件来源通道
     * @return 解码后的统一事件
     */
    public static Optional<ThingsLinkInboundEvent> decode(
            ProjectMqttViewFamily family,
            UUID fallbackDeviceId,
            byte[] payload,
            ThingsLinkInboundEvent.EventChannel channel) {
        JsonNode root = ThingsLinkJson.readTree(payload);
        if (root == null || !root.isObject()) {
            return Optional.empty();
        }
        JsonNode deviceNode = root.path("device");
        UUID deviceId = deviceNode.path("id").isString()
                ? UUID.fromString(deviceNode.path("id").asString())
                : fallbackDeviceId;
        String deviceName = deviceNode.path("name").isString() ? deviceNode.path("name").asString() : null;
        Instant ts = root.path("ts").isNumber()
                ? Instant.ofEpochMilli(root.path("ts").asLong())
                : Instant.now();

        return switch (family) {
            case ATTRIBUTES -> decodeAttributes(channel, deviceId, deviceName, ts, root.path("attributes"));
            case EVENT -> decodeEvent(channel, deviceId, deviceName, ts, root.path("event"));
            case COMMAND_REPLY -> decodeCommandReply(channel, deviceId, deviceName, ts, root.path("command_reply"));
            case DATA -> decodeData(channel, deviceId, deviceName, ts, root.path("data"));
            case ALARM -> decodeAlarm(channel, deviceId, deviceName, ts, root.path("rule"), root.path("alarm"));
            case ONLINE -> decodeOnline(channel, deviceId, deviceName, ts, root.path("online"));
        };
    }

    private static Optional<ThingsLinkInboundEvent> decodeAttributes(
            ThingsLinkInboundEvent.EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant ts,
            JsonNode attributesNode) {
        if (!attributesNode.isObject()) {
            return Optional.empty();
        }
        Map<String, JsonNode> props = new LinkedHashMap<>();
        attributesNode.properties().forEach(entry -> props.put(entry.getKey(), entry.getValue()));
        return Optional.of(new ThingsLinkInboundEvent.PropertyReportMessage(channel, deviceId, deviceName, ts, props));
    }

    private static Optional<ThingsLinkInboundEvent> decodeEvent(
            ThingsLinkInboundEvent.EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant ts,
            JsonNode eventNode) {
        if (!eventNode.isObject() || !eventNode.path("method").isString()) {
            return Optional.empty();
        }
        String eventKey = eventNode.path("method").asString();
        String messageId = eventNode.path("id").isString() ? eventNode.path("id").asString() : null;
        JsonNode params = eventNode.path("params");
        return Optional.of(new ThingsLinkInboundEvent.DeviceEventMessage(
                channel, deviceId, deviceName, ts, eventKey, messageId, params));
    }

    private static Optional<ThingsLinkInboundEvent> decodeCommandReply(
            ThingsLinkInboundEvent.EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant ts,
            JsonNode replyNode) {
        if (!replyNode.isObject() || !replyNode.path("method").isString()) {
            return Optional.empty();
        }
        String commandKey = replyNode.path("method").asString();
        JsonNode idNode = replyNode.path("id");
        String replyId = idNode.isString() ? idNode.asString()
                : (idNode.isNumber() ? idNode.decimalValue().toPlainString() : null);
        JsonNode params = replyNode.path("params");
        return Optional.of(new ThingsLinkInboundEvent.CommandReplyMessage(
                channel, deviceId, deviceName, ts, commandKey, replyId, null, params));
    }

    private static Optional<ThingsLinkInboundEvent> decodeData(
            ThingsLinkInboundEvent.EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant ts,
            JsonNode dataNode) {
        if (!dataNode.isObject() || !dataNode.path("id").isString() || !dataNode.path("stream").isString()) {
            return Optional.empty();
        }
        return Optional.of(new ThingsLinkInboundEvent.DeviceDataMessage(
                channel,
                deviceId,
                deviceName,
                ts,
                dataNode.path("id").asString(),
                dataNode.path("protocol").asString(null),
                dataNode.path("stream").asString(),
                dataNode.path("format").asString(null),
                dataNode.path("payloadBytes").asInt(0),
                dataNode.path("payloadBase64").asString(null),
                dataNode.hasNonNull("text") ? dataNode.path("text").asString() : null,
                dataNode.has("json") && !dataNode.path("json").isMissingNode() ? dataNode.path("json") : null));
    }

    private static Optional<ThingsLinkInboundEvent> decodeAlarm(
            ThingsLinkInboundEvent.EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant ts,
            JsonNode ruleNode,
            JsonNode alarmNode) {
        if (!alarmNode.isObject() || !alarmNode.path("status").isNumber()) {
            return Optional.empty();
        }
        boolean active = alarmNode.path("status").asInt() == 1;
        Integer level = alarmNode.path("level").isNumber() ? alarmNode.path("level").asInt() : null;
        Instant alarmTs = alarmNode.path("ts").isNumber() ? Instant.ofEpochMilli(alarmNode.path("ts").asLong()) : ts;
        String ruleId = ruleNode.path("id").isString() ? ruleNode.path("id").asString() : null;
        String ruleName = ruleNode.hasNonNull("name") && ruleNode.path("name").isString()
                ? ruleNode.path("name").asString() : null;
        return Optional.of(new ThingsLinkInboundEvent.AlarmEventMessage(
                channel, deviceId, deviceName, ts, ruleId, ruleName, active, level, alarmTs));
    }

    private static Optional<ThingsLinkInboundEvent> decodeOnline(
            ThingsLinkInboundEvent.EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant ts,
            JsonNode onlineNode) {
        if (!onlineNode.isObject() || !onlineNode.path("status").isString()) {
            return Optional.empty();
        }
        String status = onlineNode.path("status").asString();
        boolean online = "online".equalsIgnoreCase(status);
        return Optional.of(new ThingsLinkInboundEvent.DevicePresenceMessage(
                channel, deviceId, deviceName, ts, online, status));
    }
}
