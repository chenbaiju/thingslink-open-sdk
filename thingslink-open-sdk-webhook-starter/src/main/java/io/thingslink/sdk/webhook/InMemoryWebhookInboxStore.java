package io.thingslink.sdk.webhook;

import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 内存有界 Webhook 幂等去重与 Nonce 防重放存储（适用于单实例开发测试或未接入 JDBC 数据源的场景）。
 */
public final class InMemoryWebhookInboxStore implements WebhookInboxStore {

    private final int maxEntries;
    private final Clock clock;
    private final Map<String, String> digestByKey = new ConcurrentHashMap<>();
    private final Map<String, Instant> nonceExpiryByKey = new ConcurrentHashMap<>();

    /**
     * 使用默认上限（50,000 条）与 UTC 系统时钟构造内存 Inbox 存储。
     */
    public InMemoryWebhookInboxStore() {
        this(50_000, Clock.systemUTC());
    }

    /**
     * 使用指定最大容量与 UTC 系统时钟构造内存 Inbox 存储。
     *
     * @param maxEntries 最大缓存事件数与 Nonce 数上限
     */
    public InMemoryWebhookInboxStore(int maxEntries) {
        this(maxEntries, Clock.systemUTC());
    }

    /**
     * 使用指定最大容量与时钟源构造内存 Inbox 存储（便于单元测试验证 Nonce 窗口过期）。
     *
     * @param maxEntries 最大缓存事件数与 Nonce 数上限
     * @param clock      时钟源
     */
    public InMemoryWebhookInboxStore(int maxEntries, Clock clock) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries 必须大于零");
        }
        this.maxEntries = maxEntries;
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 在内存有界表中原子检查并登记 {@code (subscriptionScope, keyId, nonce)}。
     *
     * <p>若该组合已存在且尚未到期，判定为窗口内重放并返回 {@code false}；
     * 若不存在或原记录已过期，则写入新过期时刻并返回 {@code true}。
     */
    @Override
    public boolean recordNonceIfAbsent(
            String subscriptionScope,
            String keyId,
            String nonce,
            Instant expiresAt) {
        String validScope = requireNonBlank(subscriptionScope, "subscriptionScope");
        String validKeyId = requireNonBlank(keyId, "keyId");
        String validNonce = requireNonBlank(nonce, "nonce");
        Objects.requireNonNull(expiresAt, "expiresAt 不能为空");

        Instant now = clock.instant();
        if (nonceExpiryByKey.size() >= maxEntries) {
            nonceExpiryByKey.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
            if (nonceExpiryByKey.size() >= maxEntries) {
                nonceExpiryByKey.clear();
            }
        }

        String compositeKey = validScope + "\0" + validKeyId + "\0" + validNonce;
        AtomicBoolean accepted = new AtomicBoolean(false);
        nonceExpiryByKey.compute(compositeKey, (ignored, existingExpiry) -> {
            if (existingExpiry != null && existingExpiry.isAfter(now)) {
                return existingExpiry;
            }
            accepted.set(true);
            return expiresAt;
        });
        return accepted.get();
    }

    @Override
    public RecordOutcome recordIfAbsent(
            String subscriptionScope,
            WebhookSignatureVerifier.VerifiedWebhookDelivery delivery,
            String rawPayload) {
        Objects.requireNonNull(subscriptionScope, "subscriptionScope 不能为空");
        Objects.requireNonNull(delivery, "delivery 不能为空");
        if (digestByKey.size() >= maxEntries) {
            digestByKey.clear();
        }
        String compositeKey = subscriptionScope + ":" + delivery.eventId();
        String existingDigest = digestByKey.putIfAbsent(compositeKey, delivery.payloadSha256());
        if (existingDigest == null) {
            return RecordOutcome.ACCEPTED_NEW;
        }
        if (existingDigest.equals(delivery.payloadSha256())) {
            return RecordOutcome.DUPLICATE_IDEMPOTENT;
        }
        return RecordOutcome.CONFLICT_PAYLOAD_MISMATCH;
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " 不能为空");
        }
        return value;
    }
}
