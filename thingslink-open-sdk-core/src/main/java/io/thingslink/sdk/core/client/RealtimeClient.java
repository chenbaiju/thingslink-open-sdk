package io.thingslink.sdk.core.client;

import io.thingslink.sdk.core.http.ThingsLinkHttpTransport;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;

import java.util.Objects;
import java.util.UUID;

/**
 * 公开 API 实时票据与项目 App MQTT View 接入客户端。
 */
public final class RealtimeClient {

    private final ThingsLinkHttpTransport transport;

    /**
     * 构造实时接入客户端。
     *
     * @param transport 受控 HTTP 传输器
     */
    public RealtimeClient(ThingsLinkHttpTransport transport) {
        this.transport = Objects.requireNonNull(transport, "传输器不能为空");
    }

    /**
     * 申请短期公开实时票据（{@code POST /api/open/v1/realtime/tickets}，最长 5 分钟）。
     *
     * @param idempotencyKey 必填幂等键
     * @param request        票据请求（1..20 台设备，总计不超过 200 属性）
     * @return 签发成功的短期票据（仅首次返回 {@code credential}）
     */
    public OpenRealtimeDtos.RealtimeTicketIssued issueTicket(
            String idempotencyKey,
            OpenRealtimeDtos.RealtimeTicketRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("签发实时票据必须提供非空 Idempotency-Key");
        }
        Objects.requireNonNull(request, "实时票据请求不能为空");
        return transport.postWrite(
                "/api/open/v1/realtime/tickets",
                idempotencyKey,
                request,
                OpenRealtimeDtos.RealtimeTicketIssued.class);
    }

    /**
     * 读取项目 App MQTT View 元数据与 Broker 地址（不含秘密，需 {@code realtime:subscribe}）。
     *
     * @return 项目订阅身份元数据
     */
    public OpenRealtimeDtos.ApplicationMqttIdentity getApplicationMqttIdentity() {
        return transport.get("/api/open/v1/realtime/application-mqtt", null, OpenRealtimeDtos.ApplicationMqttIdentity.class);
    }

    /**
     * 首次显式初始化项目 App MQTT View 订阅身份（需 {@code realtime:subscribe} 且无设备白名单）。
     *
     * @param idempotencyKey 必填幂等键
     * @param operationId    操作 UUID
     * @return 初始化操作回执（不含秘密）
     */
    public OpenRealtimeDtos.ApplicationMqttOperationReceipt initializeApplicationMqtt(
            String idempotencyKey,
            UUID operationId) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("初始化 App MQTT 身份必须提供非空 Idempotency-Key");
        }
        Objects.requireNonNull(operationId, "operationId 不能为空");
        return transport.postWrite(
                "/api/open/v1/realtime/application-mqtt/initialize",
                idempotencyKey,
                new OpenRealtimeDtos.ApplicationMqttInitializeRequest(operationId),
                OpenRealtimeDtos.ApplicationMqttOperationReceipt.class);
    }

    /**
     * 受权读取项目 App MQTT View 连接凭据（高敏，需 {@code realtime:subscribe} + {@code credential:read}）。
     *
     * @return 应用 EMQX Broker 专用用户名与密码（已脱敏 {@code toString}）
     */
    public OpenRealtimeDtos.ApplicationMqttCredentials getApplicationMqttCredentials() {
        return transport.get(
                "/api/open/v1/realtime/application-mqtt/credentials",
                null,
                OpenRealtimeDtos.ApplicationMqttCredentials.class);
    }

    /**
     * 读取指定设备的公开 App MQTT 主题定位符（需 {@code realtime:subscribe}）。
     *
     * @param deviceId 设备 ID
     * @return 公开定位符
     */
    public OpenRealtimeDtos.DeviceApplicationMqttLocator getDeviceApplicationMqttLocator(UUID deviceId) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        return transport.get(
                "/api/open/v1/devices/" + deviceId + "/application-mqtt-locator",
                null,
                OpenRealtimeDtos.DeviceApplicationMqttLocator.class);
    }
}
