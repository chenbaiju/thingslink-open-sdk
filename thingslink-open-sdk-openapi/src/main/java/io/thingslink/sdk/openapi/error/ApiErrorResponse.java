package io.thingslink.sdk.openapi.error;

import java.util.List;

/**
 * ThingsLink 平台统一错误响应载荷。
 *
 * @param code    稳定业务错误码
 * @param message 面向调用方的可读错误说明
 * @param traceId 平台服务端链路追踪 ID，用于工单或日志排障
 * @param details 校验失败时的逐项明细列表，永不为 null
 */
public record ApiErrorResponse(
        int code,
        String message,
        String traceId,
        List<String> details) {

    /**
     * 紧凑构造器：规整明细列表为不可变空列表。
     */
    public ApiErrorResponse {
        details = details == null ? List.of() : List.copyOf(details);
    }
}
