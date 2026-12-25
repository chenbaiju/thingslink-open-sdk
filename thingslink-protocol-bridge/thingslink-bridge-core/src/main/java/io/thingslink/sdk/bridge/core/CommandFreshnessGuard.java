package io.thingslink.sdk.bridge.core;

import io.thingslink.sdk.openapi.util.UuidV7Generator;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 瞬时敏感下行指令时效守卫。
 *
 * <p>在平台下行载荷未显式携带权威 {@code expiresAt} 前，结合命令 UUIDv7 内嵌时间戳执行保守时效检查，
 * 防止存量门锁或继电器在长时间断网重连后误执行早已过期的开锁/合闸指令。
 */
public final class CommandFreshnessGuard {

    private final Duration maxAge;
    private final Clock clock;

    /**
     * 构造命令时效守卫。
     *
     * @param maxAge 允许执行的最大指令存活时长（例如 60 秒）
     * @param clock  时钟源
     */
    public CommandFreshnessGuard(Duration maxAge, Clock clock) {
        if (maxAge == null || maxAge.isZero() || maxAge.isNegative()) {
            throw new IllegalArgumentException("maxAge 必须大于零");
        }
        this.maxAge = maxAge;
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 判断指定 UUIDv7 命令是否仍在安全受理时效窗口内。
     *
     * @param commandId 平台下发的命令 UUIDv7
     * @return 未过期返回 true；已过期或非合法 UUIDv7 返回 false
     */
    public boolean isFresh(UUID commandId) {
        if (!UuidV7Generator.isValidUuidV7(commandId)) {
            return false;
        }
        Instant issuedAt = UuidV7Generator.extractTimestamp(commandId);
        Duration age = Duration.between(issuedAt, clock.instant());
        return !age.isNegative() && age.compareTo(maxAge) <= 0;
    }
}
