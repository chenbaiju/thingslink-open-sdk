package io.thingslink.sdk.core.event;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * ThingsLink 业务端统一入站设备事件抽象（屏蔽 App MQTT、实时票据与 Webhook 传输通道差异）。
 */
public sealed interface ThingsLinkInboundEvent permits
        ThingsLinkInboundEvent.PropertyReportMessage,
        ThingsLinkInboundEvent.DeviceEventMessage,
        ThingsLinkInboundEvent.DevicePresenceMessage,
        ThingsLinkInboundEvent.CommandReplyMessage,
        ThingsLinkInboundEvent.AlarmEventMessage,
        ThingsLinkInboundEvent.DeviceDataMessage {

    /**
     * 入站事件来源传输通道。
     */
    enum EventChannel {
        /** 项目级 App MQTT View 订阅（支持全 6 大消息族）。 */
        APP_MQTT,
        /** 短期实时票据 MQTT 通道。 */
        REALTIME_TICKET_MQTT,
        /** 短期实时票据 WebSocket 通道。 */
        REALTIME_TICKET_WS,
        /** 公开 Webhook 5 头 HMAC-SHA256 推送通道。 */
        WEBHOOK
    }

    /**
     * 获取来源传输通道。
     *
     * @return 通道枚举
     */
    EventChannel channel();

    /**
     * 获取关联设备 ID。
     *
     * @return 设备 ID
     */
    UUID deviceId();

    /**
     * 获取设备显示名称（部分通道如 Webhook 可能为 null）。
     *
     * @return 设备名称
     */
    String deviceName();

    /**
     * 获取事件记录或受理时间戳。
     *
     * @return UTC 时刻
     */
    Instant timestamp();

    /**
     * 设备属性上报或平台属性更新消息（App MQTT {@code attributes} 族与 Webhook {@code device.property.report}）。
     *
     * @param channel    来源通道
     * @param deviceId   设备 ID
     * @param deviceName 设备名称（可空）
     * @param timestamp  事件时刻
     * @param properties 属性键到高精度 JSON 值节点的映射
     */
    record PropertyReportMessage(
            EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant timestamp,
            Map<String, JsonNode> properties) implements ThingsLinkInboundEvent {

        /**
         * 紧凑构造器：保护性复制属性映射。
         */
        public PropertyReportMessage {
            properties = properties == null ? Map.of() : Map.copyOf(properties);
        }

        /**
         * 读取指定属性的高精度 {@link BigDecimal} 数值。
         *
         * @param propertyKey 属性键
         * @return 数值，缺失或非数值时返回 null
         */
        public BigDecimal decimalValue(String propertyKey) {
            JsonNode node = properties.get(propertyKey);
            return node != null && node.isNumber() ? node.decimalValue() : null;
        }

        /**
         * 读取指定属性的布尔开关值。
         *
         * @param propertyKey 属性键
         * @return 布尔值，缺失或非布尔时返回 null
         */
        public Boolean booleanValue(String propertyKey) {
            JsonNode node = properties.get(propertyKey);
            return node != null && node.isBoolean() ? node.booleanValue() : null;
        }

        /**
         * 读取指定属性的文本值。
         *
         * @param propertyKey 属性键
         * @return 文本值，缺失或非文本时返回 null
         */
        public String stringValue(String propertyKey) {
            JsonNode node = properties.get(propertyKey);
            return node != null && node.isString() ? node.asString() : null;
        }

        /**
         * 判断消息是否包含指定属性键。
         *
         * @param propertyKey 属性键
         * @return 包含返回 true
         */
        public boolean hasProperty(String propertyKey) {
            return properties.containsKey(propertyKey);
        }
    }

    /**
     * 设备逐次独立事件消息（App MQTT {@code event/report} 族）。
     *
     * @param channel    来源通道
     * @param deviceId   设备 ID
     * @param deviceName 设备名称（可空）
     * @param timestamp  事件时刻
     * @param eventKey   事件键（如 {@code overload}）
     * @param messageId  事件唯一消息 ID
     * @param params     事件参数 JSON 对象节点
     */
    record DeviceEventMessage(
            EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant timestamp,
            String eventKey,
            String messageId,
            JsonNode params) implements ThingsLinkInboundEvent {

        /**
         * 读取事件参数中的数值字段。
         *
         * @param paramKey 参数键
         * @return 高精度数值，缺失时返回空
         */
        public Optional<BigDecimal> decimalParam(String paramKey) {
            if (params == null) {
                return Optional.empty();
            }
            JsonNode node = params.path(paramKey);
            return node.isNumber() ? Optional.of(node.decimalValue()) : Optional.empty();
        }
    }

    /**
     * 设备在线/离线状态变迁消息（App MQTT {@code online} 族与 Webhook {@code device.online/offline}）。
     *
     * @param channel    来源通道
     * @param deviceId   设备 ID
     * @param deviceName 设备名称（可空）
     * @param timestamp  事件时刻
     * @param online     是否在线（true=online，false=offline）
     * @param status     原始状态文本（{@code online} / {@code offline}）
     */
    record DevicePresenceMessage(
            EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant timestamp,
            boolean online,
            String status) implements ThingsLinkInboundEvent {
    }

    /**
     * 设备命令回复或完成消息（App MQTT {@code command/reply} 族与 Webhook {@code command.completed}）。
     *
     * @param channel    来源通道
     * @param deviceId   设备 ID
     * @param deviceName 设备名称（可空）
     * @param timestamp  事件时刻
     * @param commandKey 命令键
     * @param replyId    命令 ID 或应用请求序号文本
     * @param status     终态或回复状态（可空）
     * @param params     回复参数或输出对象节点
     */
    record CommandReplyMessage(
            EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant timestamp,
            String commandKey,
            String replyId,
            String status,
            JsonNode params) implements ThingsLinkInboundEvent {
    }

    /**
     * 告警触发或恢复消息（App MQTT {@code alarm} 族与 Webhook {@code alarm.triggered/recovered}）。
     *
     * @param channel        来源通道
     * @param deviceId       设备 ID
     * @param deviceName     设备名称（可空）
     * @param timestamp      事件受理时刻
     * @param ruleId         告警规则 ID
     * @param ruleName       规则名称（已删除规则可能为 null）
     * @param active         true 表示告警触发，false 表示告警恢复
     * @param level          告警等级（1=一般，2=重要，3=严重，恢复时可为 null）
     * @param alarmTimestamp 告警实际发生时刻
     */
    record AlarmEventMessage(
            EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant timestamp,
            String ruleId,
            String ruleName,
            boolean active,
            Integer level,
            Instant alarmTimestamp) implements ThingsLinkInboundEvent {
    }

    /**
     * 设备自定义原始数据流消息（App MQTT {@code data} 族）。
     *
     * @param channel       来源通道
     * @param deviceId      设备 ID
     * @param deviceName    设备名称（可空）
     * @param timestamp     事件时刻
     * @param messageId     数据消息 ID
     * @param protocol      来源协议（MQTT / TCP）
     * @param stream        数据流标识
     * @param format        格式（HEX / TEXT / JSON / MODBUS_RTU / MODBUS_TCP / DLT645_2007 / HJ212_2017）
     * @param payloadBytes  原始载荷字节数
     * @param payloadBase64 原始载荷 Base64 编码
     * @param text          当格式为 TEXT 时的 UTF-8 文本（可空）
     * @param json          当格式为 JSON 时的已解析节点（可空）
     */
    record DeviceDataMessage(
            EventChannel channel,
            UUID deviceId,
            String deviceName,
            Instant timestamp,
            String messageId,
            String protocol,
            String stream,
            String format,
            int payloadBytes,
            String payloadBase64,
            String text,
            JsonNode json) implements ThingsLinkInboundEvent {

        /**
         * 将 Base64 载荷解码为原始字节数组副本。
         *
         * @return 原始载荷字节数组
         */
        public byte[] decodedPayload() {
            return payloadBase64 == null ? new byte[0] : Base64.getDecoder().decode(payloadBase64);
        }
    }
}
