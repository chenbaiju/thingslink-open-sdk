package io.thingslink.sdk.bridge.core;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 双维度本地速率整形与故障单机熔断器（消息条数 + 属性点数）。
 *
 * <p>借鉴 ThingsBoard Gateway 限流实践并面向 {@code thingslink.io} SaaS 强化：
 * 防止一台陷入死循环重发的存量硬件把客户的 4 档订阅额度或预充值按量（PAYG）钱包瞬间打光。
 */
public final class DualDimensionRateLimiter {

    private final int maxMessagesPerWindow;
    private final int maxDatapointsPerWindow;
    private final long windowMillis;
    private final int circuitBreakerThreshold;
    private final long circuitOpenMillis;
    private final Clock clock;

    private final Map<String, DeviceBucket> buckets = new ConcurrentHashMap<>();

    /**
     * 构造双维度速率整形器。
     *
     * @param maxMessagesPerWindow    单设备每窗口最大消息条数
     * @param maxDatapointsPerWindow  单设备每窗口最大数据点数
     * @param window                  统计窗口时长
     * @param circuitBreakerThreshold 连续超限触发单机熔断的阈值次数
     * @param circuitOpenDuration     单机熔断冷却时长
     * @param clock                   时钟源
     */
    public DualDimensionRateLimiter(
            int maxMessagesPerWindow,
            int maxDatapointsPerWindow,
            Duration window,
            int circuitBreakerThreshold,
            Duration circuitOpenDuration,
            Clock clock) {
        if (maxMessagesPerWindow <= 0 || maxDatapointsPerWindow <= 0) {
            throw new IllegalArgumentException("消息与数据点限额必须大于零");
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("统计窗口必须大于零");
        }
        this.maxMessagesPerWindow = maxMessagesPerWindow;
        this.maxDatapointsPerWindow = maxDatapointsPerWindow;
        this.windowMillis = window.toMillis();
        this.circuitBreakerThreshold = Math.max(1, circuitBreakerThreshold);
        this.circuitOpenMillis = circuitOpenDuration == null ? 60_000L : Math.max(1_000L, circuitOpenDuration.toMillis());
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 尝试为指定设备扣减本次上行消息与数据点配额。
     *
     * @param deviceKey      设备协议键
     * @param datapointCount 本次消息包含的数据点数
     * @return 准入裁决结果
     */
    public Decision tryAcquire(String deviceKey, int datapointCount) {
        Objects.requireNonNull(deviceKey, "deviceKey 不能为空");
        int points = Math.max(1, datapointCount);
        long now = clock.millis();
        DeviceBucket bucket = buckets.computeIfAbsent(deviceKey, ignored -> new DeviceBucket(now));
        synchronized (bucket) {
            if (bucket.circuitOpenUntil > now) {
                return Decision.CIRCUIT_OPEN;
            }
            if (now - bucket.windowStartMillis >= windowMillis) {
                bucket.windowStartMillis = now;
                bucket.messages = 0;
                bucket.datapoints = 0;
            }
            if (bucket.messages + 1 > maxMessagesPerWindow) {
                return onExceeded(bucket, now, Decision.MESSAGE_RATE_LIMITED);
            }
            if (bucket.datapoints + points > maxDatapointsPerWindow) {
                return onExceeded(bucket, now, Decision.DATAPOINT_RATE_LIMITED);
            }
            bucket.messages += 1;
            bucket.datapoints += points;
            bucket.consecutiveRejections = 0;
            return Decision.ALLOWED;
        }
    }

    private Decision onExceeded(DeviceBucket bucket, long now, Decision reason) {
        bucket.consecutiveRejections += 1;
        if (bucket.consecutiveRejections >= circuitBreakerThreshold) {
            bucket.circuitOpenUntil = now + circuitOpenMillis;
            bucket.consecutiveRejections = 0;
            return Decision.CIRCUIT_OPEN;
        }
        return reason;
    }

    /**
     * 速率整形准入裁决结果。
     */
    public enum Decision {
        /** 允许放行上行。 */
        ALLOWED,
        /** 触发单设备消息条数上限。 */
        MESSAGE_RATE_LIMITED,
        /** 触发单设备属性数据点数上限。 */
        DATAPOINT_RATE_LIMITED,
        /** 连续超限已触发故障单机熔断保护。 */
        CIRCUIT_OPEN
    }

    private static final class DeviceBucket {
        long windowStartMillis;
        int messages;
        int datapoints;
        int consecutiveRejections;
        long circuitOpenUntil;

        DeviceBucket(long start) {
            this.windowStartMillis = start;
        }
    }
}
