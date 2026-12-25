package io.thingslink.sdk.device;

import java.time.Instant;
import java.util.UUID;

/**
 * 平台业务持久化回执（对齐 {@code down/uplink/receipt} 线协议）。
 *
 * <p>严格区分 MQTT Broker 层 {@code PUBACK} 与平台数据库提交确认 {@code PERSISTED}。
 *
 * @param messageId    原上行消息 UUIDv7
 * @param modelVersion 匹配的物模型语义化版本号
 * @param kind         消息种类（{@code PROPERTY} 或 {@code EVENT}）
 * @param status       确认状态（固定 {@code PERSISTED}）
 * @param receivedAt   本地收到回执时刻
 */
public record UplinkReceipt(
        UUID messageId,
        String modelVersion,
        String kind,
        String status,
        Instant receivedAt) {

    /**
     * 判断回执是否代表平台已持久落盘。
     *
     * @return 状态为 {@code PERSISTED} 时返回 true
     */
    public boolean isPersisted() {
        return "PERSISTED".equals(status);
    }
}
