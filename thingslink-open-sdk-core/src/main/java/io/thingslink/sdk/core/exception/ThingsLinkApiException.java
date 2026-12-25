package io.thingslink.sdk.core.exception;

import java.util.List;

/**
 * ThingsLink 服务端开放 API 返回非 2xx 业务或协议错误时的结构化异常。
 */
public class ThingsLinkApiException extends ThingsLinkException {

    private final int httpStatus;
    private final int errorCode;
    private final String traceId;
    private final List<String> details;
    private final boolean retryable;

    /**
     * 构造结构化开放 API 异常。
     *
     * @param httpStatus HTTP 状态码
     * @param errorCode  平台业务错误码（未知时为 0）
     * @param message    服务端可读错误消息
     * @param traceId    平台服务端链路追踪 ID（可空）
     * @param details    错误明细列表
     * @param retryable  是否属于临时可重试错误
     */
    public ThingsLinkApiException(
            int httpStatus,
            int errorCode,
            String message,
            String traceId,
            List<String> details,
            boolean retryable) {
        super(formatMessage(httpStatus, errorCode, message, traceId));
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
        this.traceId = traceId;
        this.details = details == null ? List.of() : List.copyOf(details);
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
     * 获取平台稳定业务错误码。
     *
     * @return 业务错误码
     */
    public int errorCode() {
        return errorCode;
    }

    /**
     * 获取平台链路追踪 ID。
     *
     * @return traceId（可能为 null）
     */
    public String traceId() {
        return traceId;
    }

    /**
     * 获取错误明细列表。
     *
     * @return 不可变明细列表
     */
    public List<String> details() {
        return details;
    }

    /**
     * 判断本次错误是否属于瞬态可重试错误。
     *
     * @return 可重试返回 true
     */
    public boolean retryable() {
        return retryable;
    }

    private static String formatMessage(int httpStatus, int errorCode, String message, String traceId) {
        StringBuilder sb = new StringBuilder();
        sb.append("ThingsLink API 调用失败 [HTTP ").append(httpStatus);
        if (errorCode > 0) {
            sb.append(", code=").append(errorCode);
        }
        if (traceId != null && !traceId.isBlank()) {
            sb.append(", traceId=").append(traceId);
        }
        sb.append("]: ").append(message == null ? "未知错误" : message);
        return sb.toString();
    }
}
