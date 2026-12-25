package io.thingslink.sdk.core.exception;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * ThingsLink 公网 SaaS 订阅套餐额度或预充值按量付费（PAYG）拦截异常。
 *
 * <p>严格透传服务端 4 档订阅套餐与按量钱包裁决，便于业务系统向最终用户提示升级套餐、
 * 充值按量钱包或按 {@code Retry-After} 退避重试。
 */
public class ThingsLinkQuotaExceededException extends ThingsLinkApiException {

    /**
     * SaaS 商业配额或限流拒绝分类。
     */
    public enum QuotaReason {
        /** 短窗速率或 UTC 日调用额度超限（429 / 10029）。 */
        RATE_OR_DAILY_LIMIT,
        /** 项目设备数量达到当前订阅套餐或按量上限（429 / 30035）。 */
        DEVICE_LIMIT_REACHED,
        /** 当前订阅档位未含开放 API 商业能力（403 / 50062）。 */
        PLAN_CAPABILITY_OR_PAYG_DENIED,
        /** 按量钱包欠费停服或项目用量已暂停（409 / 50067）。 */
        PAYG_WALLET_PAUSED,
        /** 实时票据或并发订阅连接达到配额上限（80005）。 */
        REALTIME_CAPACITY_EXCEEDED,
        /** 上行/事件吞吐额度受限（30071）。 */
        UPLINK_QUOTA_REJECTED
    }

    private final QuotaReason reason;
    private final Duration retryAfter;

    /**
     * 构造 SaaS 配额或限流异常。
     *
     * @param httpStatus HTTP 状态码
     * @param errorCode  业务错误码
     * @param message    服务端错误说明
     * @param traceId    追踪 ID
     * @param details    错误明细
     * @param reason     配额拦截原因分类
     * @param retryAfter 服务端建议退避时长（可空）
     */
    public ThingsLinkQuotaExceededException(
            int httpStatus,
            int errorCode,
            String message,
            String traceId,
            List<String> details,
            QuotaReason reason,
            Duration retryAfter) {
        super(httpStatus, errorCode, message, traceId, details, reason == QuotaReason.RATE_OR_DAILY_LIMIT);
        this.reason = reason;
        this.retryAfter = retryAfter;
    }

    /**
     * 获取配额拦截分类。
     *
     * @return 配额原因枚举
     */
    public QuotaReason reason() {
        return reason;
    }

    /**
     * 获取服务端 {@code Retry-After} 响应头解析出的建议等待时长。
     *
     * @return 建议退避时长
     */
    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
