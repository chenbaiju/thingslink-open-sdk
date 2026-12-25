package io.thingslink.sdk.core.exception;

import java.util.List;

/**
 * 幂等键语义冲突异常（错误码 {@code 10009}）。
 *
 * <p>当调用方复用相同 {@code Idempotency-Key} 但修改了目标设备、命令键或输入参数时抛出，
 * 此时绝不应自动重试，应修正业务幂等键后显式处理。
 */
public class ThingsLinkIdempotencyConflictException extends ThingsLinkApiException {

    /**
     * 构造幂等冲突异常。
     *
     * @param httpStatus HTTP 状态码
     * @param errorCode  错误码（通常为 10009）
     * @param message    服务端说明
     * @param traceId    追踪 ID
     * @param details    明细列表
     */
    public ThingsLinkIdempotencyConflictException(
            int httpStatus,
            int errorCode,
            String message,
            String traceId,
            List<String> details) {
        super(httpStatus, errorCode, message, traceId, details, false);
    }
}
