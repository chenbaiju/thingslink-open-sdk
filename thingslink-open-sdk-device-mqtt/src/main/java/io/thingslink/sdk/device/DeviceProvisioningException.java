package io.thingslink.sdk.device;

/**
 * 设备动态注册（{@code /api/v1/emqx/register*}）与 {@code Project-Key} 动态取证（{@code /device/v1/certificate}）
 * 服务端业务或协议拒绝的结构化异常。
 *
 * <p>统一承载 HTTP 状态码、平台错误码（兼容 {@code DeviceCertificateResponse.errcode} 与
 * {@code ApiErrorResponse.code}）、服务端可读说明、链路追踪 ID 与可重试判定；
 * 异常消息严禁拼入 {@code productSecret}、{@code Project-Key} 或 {@code accessToken} 等任何高敏凭据。
 */
public class DeviceProvisioningException extends RuntimeException {

    private final int httpStatus;
    private final Integer errorCode;
    private final String serverMessage;
    private final String traceId;
    private final boolean retryable;

    /**
     * 构造设备动态注册/取证结构化业务异常。
     *
     * @param httpStatus    HTTP 响应状态码
     * @param errorCode     平台稳定业务错误码（可空）
     * @param serverMessage 服务端可读错误说明
     * @param traceId       平台链路追踪 ID（可空）
     * @param retryable     是否属于临时可重试错误（限流型 429 或 5xx 为 true，30035 硬配额上限与其他 4xx 为 false）
     */
    public DeviceProvisioningException(
            int httpStatus,
            Integer errorCode,
            String serverMessage,
            String traceId,
            boolean retryable) {
        this(httpStatus, errorCode, serverMessage, traceId, retryable, null);
    }

    /**
     * 构造带底层原因的设备动态注册/取证结构化异常。
     *
     * @param httpStatus    HTTP 响应状态码
     * @param errorCode     平台稳定业务错误码（可空）
     * @param serverMessage 服务端可读错误说明
     * @param traceId       平台链路追踪 ID（可空）
     * @param retryable     是否属于临时可重试错误
     * @param cause         底层异常原因（可空）
     */
    public DeviceProvisioningException(
            int httpStatus,
            Integer errorCode,
            String serverMessage,
            String traceId,
            boolean retryable,
            Throwable cause) {
        super(formatMessage(httpStatus, errorCode, serverMessage, traceId), cause);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.serverMessage = serverMessage;
        this.traceId = traceId;
        this.retryable = retryable;
    }

    /**
     * 获取 HTTP 响应状态码。
     *
     * @return HTTP 状态码
     */
    public int httpStatus() {
        return httpStatus;
    }

    /**
     * 获取平台稳定业务错误码（解析自 {@code errcode} 或 {@code ApiErrorResponse.code}）。
     *
     * @return 业务错误码（无法解析时为 null）
     */
    public Integer errorCode() {
        return errorCode;
    }

    /**
     * 获取服务端返回的可读错误说明。
     *
     * @return 服务端错误说明
     */
    public String serverMessage() {
        return serverMessage;
    }

    /**
     * 获取平台服务端链路追踪 ID。
     *
     * @return 链路追踪 ID（无追踪 ID 时为 null）
     */
    public String traceId() {
        return traceId;
    }

    /**
     * 判断本次失败是否属于可退避重试的瞬态错误（限流型 {@code 429} 或 {@code 5xx} 为 {@code true}，
     * {@code 30035} 硬配额上限与其他 {@code 4xx} 为 {@code false}）。
     *
     * @return 可重试返回 true
     */
    public boolean retryable() {
        return retryable;
    }

    private static String formatMessage(int httpStatus, Integer errorCode, String serverMessage, String traceId) {
        StringBuilder sb = new StringBuilder();
        sb.append("设备动态注册/取证失败 [HTTP ").append(httpStatus);
        if (errorCode != null) {
            sb.append(", errorCode=").append(errorCode);
        }
        if (traceId != null && !traceId.isBlank()) {
            sb.append(", traceId=").append(traceId);
        }
        sb.append("]: ").append(serverMessage == null || serverMessage.isBlank() ? "未知错误" : serverMessage);
        return sb.toString();
    }
}
