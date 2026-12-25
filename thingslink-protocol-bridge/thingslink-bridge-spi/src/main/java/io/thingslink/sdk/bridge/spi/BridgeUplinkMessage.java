package io.thingslink.sdk.bridge.spi;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * 存量设备桥接上行标准化消息模型（由 {@link ProtocolConverter} 输出并交由桥接内核可靠发送）。
 */
public sealed interface BridgeUplinkMessage permits
        BridgeUplinkMessage.PropertyTelemetry,
        BridgeUplinkMessage.EventReport {

    /**
     * 获取固定上行消息 UUIDv7（用于本地持久队列断网原样重放）。
     *
     * @return 消息 ID
     */
    UUID messageId();

    /**
     * 获取映射后的目标设备协议键。
     *
     * @return 设备协议键
     */
    String deviceKey();

    /**
     * 获取设备采集 UTC 时刻。
     *
     * @return 采集时刻
     */
    Instant occurredAt();

    /**
     * 获取本条消息包含的数据点数（用于双维度速率整形，保护客户 SaaS 套餐与按量钱包）。
     *
     * @return 数据点数量
     */
    int datapointCount();

    /**
     * 标准化属性遥测上报消息。
     *
     * @param messageId  固定 UUIDv7
     * @param deviceKey  设备协议键
     * @param occurredAt 采集时刻
     * @param properties 属性键值对
     */
    record PropertyTelemetry(
            UUID messageId,
            String deviceKey,
            Instant occurredAt,
            Map<String, Object> properties) implements BridgeUplinkMessage {

        /**
         * 紧凑构造器：保护性复制属性集合。
         */
        public PropertyTelemetry {
            properties = properties == null ? Map.of() : Map.copyOf(properties);
        }

        @Override
        public int datapointCount() {
            return Math.max(1, properties.size());
        }
    }

    /**
     * 标准化设备逐次独立事件消息（如开锁、烟感报警）。
     *
     * @param messageId  固定 UUIDv7
     * @param deviceKey  设备协议键
     * @param eventKey   事件键
     * @param occurredAt 事件发生时刻
     * @param params     事件参数键值对
     */
    record EventReport(
            UUID messageId,
            String deviceKey,
            String eventKey,
            Instant occurredAt,
            Map<String, Object> params) implements BridgeUplinkMessage {

        /**
         * 紧凑构造器：保护性复制参数集合。
         */
        public EventReport {
            params = params == null ? Map.of() : Map.copyOf(params);
        }

        @Override
        public int datapointCount() {
            return Math.max(1, params.size());
        }
    }
}
