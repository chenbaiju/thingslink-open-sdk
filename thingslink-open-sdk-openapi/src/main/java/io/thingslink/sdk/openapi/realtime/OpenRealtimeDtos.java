package io.thingslink.sdk.openapi.realtime;

import io.thingslink.sdk.openapi.device.OpenDeviceDtos;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 公开实时订阅（短期实时票据与项目 App MQTT View）DTO 集合。
 */
public final class OpenRealtimeDtos {

    private OpenRealtimeDtos() {
    }

    /**
     * 公开实时票据支持的传输协议。
     */
    public enum RealtimeTicketProtocol {
        /** 独立应用 EMQX Broker 上的 MQTT 订阅。 */
        MQTT,
        /** 平台公开实时 WebSocket（{@code /api/open/v1/realtime/ws}）。 */
        WS
    }

    /**
     * 申请短期实时票据请求体（对齐 {@code PublicRealtimeTicketRequest}）。
     *
     * @param protocol   目标传输协议（MQTT 或 WS）
     * @param eventTypes 订阅事件类型列表（现行支持 {@code ["device.property.report"]}）
     * @param devices    目标设备与期望属性集合（1..20 台设备，总计不超过 200 属性）
     */
    public record RealtimeTicketRequest(
            RealtimeTicketProtocol protocol,
            List<String> eventTypes,
            List<OpenDeviceDtos.CurrentDeviceQuery> devices) {

        /**
         * 紧凑构造器：保护性复制集合参数。
         */
        public RealtimeTicketRequest {
            eventTypes = eventTypes == null ? List.of() : List.copyOf(eventTypes);
            devices = devices == null ? List.of() : List.copyOf(devices);
        }
    }

    /**
     * 签发成功的短期实时票据响应（对齐 {@code PublicRealtimeTicketIssued}）。
     *
     * <p>{@code credential} 仅首次签发返回，{@link #toString()} 已脱敏。
     *
     * @param ticketId    票据 ID
     * @param credential  短期接入凭据（敏感，严禁落盘或打印日志）
     * @param expiresAt   票据绝对到期时刻（最长 5 分钟）
     * @param protocol    票据绑定传输协议
     * @param username    MQTT 用户名（仅 MQTT 协议）
     * @param clientId    MQTT 客户端标识（仅 MQTT 协议）
     * @param topic       MQTT 精确订阅主题（仅 MQTT 协议）
     * @param endpoint    连接入口 URL（MQTTS/WSS/WS）
     * @param subprotocol WebSocket 子协议名（固定 {@code tc-realtime-v1}）
     */
    public record RealtimeTicketIssued(
            UUID ticketId,
            String credential,
            Instant expiresAt,
            RealtimeTicketProtocol protocol,
            String username,
            String clientId,
            String topic,
            String endpoint,
            String subprotocol) {

        /**
         * 脱敏文本表示，严禁泄露短期票据凭据。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "RealtimeTicketIssued[ticketId=" + ticketId + ", protocol=" + protocol
                    + ", expiresAt=" + expiresAt + ", credential=[REDACTED]]";
        }
    }

    /**
     * 项目 App MQTT View 身份元数据（不含秘密，对齐 {@code ProjectApplicationMqttIdentity}）。
     *
     * @param projectId 项目 ID
     * @param viewKey   公开项目订阅标识 UUID
     * @param versionId 当前材料版本 ID
     * @param revision  递增修订号（十进制字符串）
     * @param status    当前状态（ACTIVE / REVOKED）
     * @param brokerTls 应用 EMQX Broker TLS 地址（例如 {@code ssl://mqtt-app.thingslink.io:8883}，可空）
     * @param brokerWss 应用 EMQX Broker WSS 地址（例如 {@code wss://mqtt-app.thingslink.io/mqtt}，可空）
     * @param createdAt 创建时刻
     * @param updatedAt 最近更新时刻
     */
    public record ApplicationMqttIdentity(
            UUID projectId,
            UUID viewKey,
            UUID versionId,
            String revision,
            String status,
            String brokerTls,
            String brokerWss,
            Instant createdAt,
            Instant updatedAt) {
    }

    /**
     * 项目 App MQTT View 连接凭据响应（含高敏密码，已脱敏 {@code toString}）。
     *
     * @param identity          当前项目订阅身份元数据
     * @param projectViewKey    应用 MQTT 专用用户名（格式 {@code tl-view-v1:<viewKey>}）
     * @param projectViewSecret 应用 MQTT 专用连接密码（高敏，严禁打印日志）
     */
    public record ApplicationMqttCredentials(
            ApplicationMqttIdentity identity,
            String projectViewKey,
            String projectViewSecret) {

        /**
         * 脱敏文本表示，严禁泄露项目订阅密码。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "ApplicationMqttCredentials[projectViewKey=" + projectViewKey
                    + ", projectViewSecret=[REDACTED]]";
        }
    }

    /**
     * 显式初始化项目 App MQTT View 身份请求。
     *
     * @param operationId 幂等操作 UUID
     */
    public record ApplicationMqttInitializeRequest(UUID operationId) {
    }

    /**
     * 项目 App MQTT View 不可变管理操作回执（对齐 {@code OpenApplicationMqttOperationResponse}，精确 9 字段，不含任何密码）。
     *
     * @param operationId       原操作 ID
     * @param kind              操作类型（INITIALIZE / ROTATE / REVOKE）
     * @param expectedVersionId 变更前期望版本 ID（初始化为 null）
     * @param expectedRevision  变更前期望修订号（初始化为 null）
     * @param viewKey           项目 View 稳定标识
     * @param versionId         本次操作生效版本 ID
     * @param revision          本次操作后修订号（十进制字符串）
     * @param status            本次操作后状态（ACTIVE / REVOKED）
     * @param acceptedAt        操作受理时刻（UTC）
     */
    public record ApplicationMqttOperationReceipt(
            UUID operationId,
            String kind,
            UUID expectedVersionId,
            String expectedRevision,
            UUID viewKey,
            UUID versionId,
            String revision,
            String status,
            Instant acceptedAt) {
    }

    /**
     * 单个设备的公开 App MQTT 定位符（对齐 {@code DeviceApplicationMqttLocatorResponse}）。
     *
     * @param deviceId        设备 ID
     * @param deviceViewToken 规范公开定位符（{@code tlv1_<22字符Base64URL>}）
     */
    public record DeviceApplicationMqttLocator(
            UUID deviceId,
            String deviceViewToken) {
    }
}
