package io.thingslink.sdk.device;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 设备上行消息确认句柄，显式分离 Broker 层 {@code PUBACK} 与平台数据库提交 {@code PERSISTED} 两阶段确认。
 *
 * <p>内部冻结原 {@code messageId} 与原规范 UTF-8 字节载荷；在未获得 {@code PERSISTED} 前断线重连时，
 * SDK 严格按原字节、原 UUIDv7 重传，绝不重新生成 ID 触发平台 {@code 30059} 语义冲突。
 */
public final class UplinkFuture {

    private final UUID messageId;
    private final String modelVersion;
    private final String kind;
    private final String topic;
    private final byte[] exactPayloadBytes;
    private final Instant createdAt;
    private final long sequenceOrder;
    private final AtomicBoolean brokerAcked = new AtomicBoolean(false);
    private final AtomicInteger replayAttempts = new AtomicInteger(0);
    private final CompletableFuture<UplinkReceipt> persistedFuture = new CompletableFuture<>();
    private final Runnable queryTrigger;
    private final Runnable cancelTrackingCallback;

    /**
     * 构造上行消息确认句柄。
     *
     * @param messageId              固定 UUIDv7 消息 ID
     * @param modelVersion           物模型语义版本号（无模型上报时可为 null）
     * @param kind                   上行种类（PROPERTY / EVENT）
     * @param topic                  原始发布主题
     * @param exactPayloadBytes      冻结的原始 UTF-8 载荷字节
     * @param createdAt              入队追踪时刻
     * @param sequenceOrder          单调入队序号（用于确定性淘汰最早记录）
     * @param queryTrigger           回执超时时触发 {@code up/uplink/receipt/query} 补查的回调
     * @param cancelTrackingCallback 取消追踪时将其移出在途映射表的回调
     */
    UplinkFuture(
            UUID messageId,
            String modelVersion,
            String kind,
            String topic,
            byte[] exactPayloadBytes,
            Instant createdAt,
            long sequenceOrder,
            Runnable queryTrigger,
            Runnable cancelTrackingCallback) {
        this.messageId = Objects.requireNonNull(messageId, "messageId 不能为空");
        this.modelVersion = modelVersion;
        this.kind = Objects.requireNonNull(kind, "kind 不能为空");
        this.topic = Objects.requireNonNull(topic, "topic 不能为空");
        this.exactPayloadBytes = Arrays.copyOf(exactPayloadBytes, exactPayloadBytes.length);
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt 不能为空");
        this.sequenceOrder = sequenceOrder;
        this.queryTrigger = queryTrigger;
        this.cancelTrackingCallback = cancelTrackingCallback;
    }

    /**
     * 获取固定的原上行消息 UUIDv7。
     *
     * @return 消息 UUIDv7
     */
    public UUID messageId() {
        return messageId;
    }

    /**
     * 获取物模型语义版本号。
     *
     * @return 语义版本号
     */
    public String modelVersion() {
        return modelVersion;
    }

    /**
     * 获取上行种类（{@code PROPERTY} 或 {@code EVENT}）。
     *
     * @return 上行种类
     */
    public String kind() {
        return kind;
    }

    /**
     * 获取原始发布主题。
     *
     * @return MQTT 主题
     */
    public String topic() {
        return topic;
    }

    /**
     * 获取冻结的原始 UTF-8 载荷副本（用于严格原样重传）。
     *
     * @return 原字节副本
     */
    public byte[] exactPayloadBytes() {
        return Arrays.copyOf(exactPayloadBytes, exactPayloadBytes.length);
    }

    /**
     * 判断 Broker 是否已确认 QoS 1 {@code PUBACK}（注意：{@code PUBACK != PERSISTED}）。
     *
     * @return Broker 已确认返回 true
     */
    public boolean isBrokerAcked() {
        return brokerAcked.get();
    }

    /**
     * 判断是否已收到平台数据库落盘 {@code PERSISTED} 业务回执。
     *
     * @return 已落盘返回 true
     */
    public boolean isPersisted() {
        return persistedFuture.isDone() && !persistedFuture.isCompletedExceptionally();
    }

    /**
     * 显式放弃追踪该上行消息并立即将其从在途队列中移除，避免调用方不等待回执时长期占用追踪配额。
     */
    public void cancelTracking() {
        if (cancelTrackingCallback != null) {
            cancelTrackingCallback.run();
        }
        persistedFuture.cancel(false);
    }

    /**
     * 阻塞等待平台返回 {@code PERSISTED} 业务回执；若过半时间仍未到达，自动发送一次
     * {@code up/uplink/receipt/query} 补查请求。
     *
     * @param timeout 最长等待时间
     * @return 平台持久化确认回执
     */
    public UplinkReceipt awaitPersisted(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout 不能为空");
        long totalMs = Math.max(10L, timeout.toMillis());
        long halfMs = Math.max(5L, totalMs / 2);
        try {
            return persistedFuture.get(halfMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException firstHalfTimeout) {
            if (queryTrigger != null && modelVersion != null) {
                queryTrigger.run();
            }
            try {
                return persistedFuture.get(totalMs - halfMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException secondTimeout) {
                throw new IllegalStateException("等待平台 PERSISTED 业务回执超时 [messageId=" + messageId + "]", secondTimeout);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待平台回执被中断", ie);
            } catch (ExecutionException ee) {
                throw new IllegalStateException("平台回执确认失败: " + ee.getCause().getMessage(), ee.getCause());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待平台回执被中断", ie);
        } catch (ExecutionException ee) {
            throw new IllegalStateException("平台回执确认失败: " + ee.getCause().getMessage(), ee.getCause());
        }
    }

    Instant createdAt() {
        return createdAt;
    }

    long sequenceOrder() {
        return sequenceOrder;
    }

    int incrementReplayAttempts() {
        return replayAttempts.incrementAndGet();
    }

    void markBrokerAcked() {
        brokerAcked.set(true);
    }

    void completePersisted(UplinkReceipt receipt) {
        persistedFuture.complete(receipt);
    }

    void failTracking(Throwable cause) {
        persistedFuture.completeExceptionally(cause);
    }
}
