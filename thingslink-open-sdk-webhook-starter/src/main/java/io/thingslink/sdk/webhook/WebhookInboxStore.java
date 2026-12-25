package io.thingslink.sdk.webhook;

import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;

import java.time.Instant;

/**
 * 业务侧 Webhook 幂等去重与 Nonce 防重放 Inbox 存储扩展点。
 *
 * <p>默认内置内存实现与基于 Spring JDBC 的事务持久化实现；外部业务系统也可提供自定义实现（如 Redis / MyBatis）。
 */
public interface WebhookInboxStore {

    /**
     * Inbox 写入仲裁结果。
     */
    enum RecordOutcome {
        /** 首次接收并原子记录成功，应继续分发给业务监听器。 */
        ACCEPTED_NEW,
        /** 同 {@code (subscriptionScope, eventId)} 且同摘要的重复投递，应幂等返回 200 且不再重复触发业务监听。 */
        DUPLICATE_IDEMPOTENT,
        /** 同 {@code (subscriptionScope, eventId)} 但原始正文 SHA-256 摘要不一致，存在篡改或语义冲突，应返回 409 Conflict。 */
        CONFLICT_PAYLOAD_MISMATCH
    }

    /**
     * 在防重放窗口内原子登记本次请求的 {@code (subscriptionScope, keyId, nonce)} 组合。
     *
     * <p>语义边界说明：
     * <ul>
     *     <li><b>防重放与幂等重投协作边界</b>：ThingsLink 平台在失败重试同一事件时，每次投递均会生成全新的
     *     {@code X-ThingsLink-Nonce}，同时保持 {@code eventId} 与业务正文一致。因此：
     *     <ol>
     *         <li>同 {@code (subscriptionScope, keyId, nonce)} 在 {@code expiresAt} 到期前重复出现，
     *         属于网络层或攻击者的原样重放（或异常复用 Nonce），本方法返回 {@code false}，接收端直接拒绝
     *         （HTTP 401 {@code NONCE_REPLAYED}）；</li>
     *         <li>平台合法重试携带新 {@code nonce} 到达时，本方法返回 {@code true} 放行，随后交由
     *         {@link #recordIfAbsent} 按 {@code (subscriptionScope, eventId)} 与正文 SHA-256 摘要仲裁为
     *         {@link RecordOutcome#DUPLICATE_IDEMPOTENT}，返回 HTTP 200 且不重复触发业务监听，确保合法重投不被误杀；</li>
     *         <li>不同 {@code subscriptionScope} 或密钥轮换后的不同 {@code keyId} 彼此隔离，互不干扰；
     *         当 {@code expiresAt} 超出防重放窗口后，过期记录允许清理或覆盖（历史旧报文同时受时间戳窗口约束）。</li>
     *     </ol>
     *     </li>
     *     <li><b>向后兼容策略</b>：本方法提供默认实现并返回 {@code true}，确保已有外部自定义
     *     {@link WebhookInboxStore} 实现无需修改即可平滑升级；SDK 内置的 {@link InMemoryWebhookInboxStore} 与
     *     {@link JdbcWebhookInboxStore} 均已覆写实现严格窗口内原子防重放。</li>
     * </ul>
     *
     * @param subscriptionScope 业务侧订阅作用域标识
     * @param keyId             验签通过的签名密钥 ID
     * @param nonce             本次请求的 {@code X-ThingsLink-Nonce} 随机串
     * @param expiresAt         本次 Nonce 防重放记录的过期时刻（UTC）
     * @return 首次登记成功（未发生窗口内重放）返回 {@code true}；窗口内已存在同组合返回 {@code false}
     */
    default boolean recordNonceIfAbsent(
            String subscriptionScope,
            String keyId,
            String nonce,
            Instant expiresAt) {
        return true;
    }

    /**
     * 原子记录一条已通过 HMAC-SHA256 验签的 Webhook 投递。
     *
     * @param subscriptionScope 业务侧订阅作用域标识
     * @param delivery          已验签的 Webhook 投递对象
     * @param rawPayload        原始 UTF-8 正文文本
     * @return 去重仲裁结果
     */
    RecordOutcome recordIfAbsent(
            String subscriptionScope,
            WebhookSignatureVerifier.VerifiedWebhookDelivery delivery,
            String rawPayload);

    /**
     * 标记指定事件已被业务监听器成功消费（供持久 Inbox 维护状态）。
     *
     * @param subscriptionScope 订阅作用域标识
     * @param delivery          已验签的 Webhook 投递对象
     */
    default void markDispatched(String subscriptionScope, WebhookSignatureVerifier.VerifiedWebhookDelivery delivery) {
    }
}
