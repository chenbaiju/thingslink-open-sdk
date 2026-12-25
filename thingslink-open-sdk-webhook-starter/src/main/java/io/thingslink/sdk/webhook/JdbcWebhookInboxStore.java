package io.thingslink.sdk.webhook;

import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * 生产级 JDBC 事务幂等 Inbox 与 Nonce 防重放存储（面向业务应用自有关系型数据库）。
 *
 * <p>表结构 {@code tl_event_inbox} 与 {@code tl_webhook_nonce} 均归属业务系统自有库
 * （与 ThingsLink 云端平台完全无关），通过 Java 内置 DDL 常量维护而不包含任何外置脚本文件：
 * <ul>
 *     <li>{@code tl_event_inbox} 通过唯一主键 {@code (subscription_scope, event_id)} 保证高并发下的严格事件幂等与篡改检测；</li>
 *     <li>{@code tl_webhook_nonce} 通过唯一主键 {@code (subscription_scope, key_id, nonce)} 在防重放窗口内拦截同 Nonce 重放，
 *     同时放行携带新 Nonce 的合法重投进入 {@link #recordIfAbsent} 完成幂等返回；</li>
 *     <li>所有冲突回查与条件刷新均采用两段独立短事务（{@code PROPAGATION_REQUIRES_NEW}）：首段仅执行 {@code INSERT}，
 *     在首段事务外捕获 {@link DataIntegrityViolationException} 后开启第二段全新短事务执行 {@code SELECT} / {@code UPDATE}，
 *     兼容 PostgreSQL / MySQL / H2，彻底杜绝 PostgreSQL 约束违例后触发 {@code current transaction is aborted}。</li>
 * </ul>
 */
public final class JdbcWebhookInboxStore implements WebhookInboxStore {

    private static final String CREATE_INBOX_TABLE_DDL = """
            CREATE TABLE IF NOT EXISTS tl_event_inbox (
                subscription_scope VARCHAR(128) NOT NULL,
                event_id           VARCHAR(64)  NOT NULL,
                delivery_id        VARCHAR(64)  NOT NULL,
                event_type         VARCHAR(128) NOT NULL,
                payload_sha256     VARCHAR(64)  NOT NULL,
                raw_payload        TEXT         NOT NULL,
                status             VARCHAR(32)  NOT NULL,
                received_at        TIMESTAMP    NOT NULL,
                dispatched_at      TIMESTAMP,
                PRIMARY KEY (subscription_scope, event_id)
            )
            """;

    private static final String CREATE_NONCE_TABLE_DDL = """
            CREATE TABLE IF NOT EXISTS tl_webhook_nonce (
                subscription_scope VARCHAR(128) NOT NULL,
                key_id             VARCHAR(128) NOT NULL,
                nonce              VARCHAR(128) NOT NULL,
                expires_at         TIMESTAMP    NOT NULL,
                recorded_at        TIMESTAMP    NOT NULL,
                PRIMARY KEY (subscription_scope, key_id, nonce)
            )
            """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * 构造 JDBC 事务幂等 Inbox 存储（默认使用 UTC 系统时钟）。
     *
     * @param jdbcTemplate        Spring JDBC 模板
     * @param transactionTemplate 编程式事务模板（若绑定了事务管理器且非 {@code PROPAGATION_REQUIRES_NEW}，内部自动派生独立短事务副本）
     * @param autoCreateSchema    是否在初始化时执行业务库 {@code CREATE TABLE IF NOT EXISTS}
     */
    public JdbcWebhookInboxStore(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            boolean autoCreateSchema) {
        this(jdbcTemplate, transactionTemplate, autoCreateSchema, Clock.systemUTC());
    }

    /**
     * 构造支持自定义时钟的 JDBC 事务幂等 Inbox 存储（便于单元测试确定性验证过期窗口）。
     *
     * @param jdbcTemplate        Spring JDBC 模板
     * @param transactionTemplate 编程式事务模板（若绑定了事务管理器且非 {@code PROPAGATION_REQUIRES_NEW}，内部自动派生独立短事务副本）
     * @param autoCreateSchema    是否在初始化时执行业务库 {@code CREATE TABLE IF NOT EXISTS}
     * @param clock               时钟源
     */
    public JdbcWebhookInboxStore(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            boolean autoCreateSchema,
            Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate 不能为空");
        this.transactionTemplate = ensureIsolatedTransactionTemplate(
                Objects.requireNonNull(transactionTemplate, "transactionTemplate 不能为空"));
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        if (autoCreateSchema) {
            this.jdbcTemplate.execute(CREATE_INBOX_TABLE_DDL);
            this.jdbcTemplate.execute(CREATE_NONCE_TABLE_DDL);
        }
    }

    /**
     * 在业务库 {@code tl_webhook_nonce} 中通过两段独立短事务原子登记 {@code (subscriptionScope, keyId, nonce)}。
     *
     * <p>第一段独立短事务仅执行 {@code INSERT}；若发生主键冲突则在首段事务回滚结束后开启第二段独立短事务，
     * 按 {@code expires_at <= now} 条件原子刷新（仍在防重放窗口内返回 {@code false} 拦截重放，
     * 已过期的旧 Nonce 允许刷新覆盖并返回 {@code true}），确保在 PostgreSQL 下不会因事务中止而报错。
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
        try {
            // 第一段独立短事务：仅执行 INSERT，唯一键违例后立即结束当前事务
            transactionTemplate.execute(status -> {
                jdbcTemplate.update(
                        """
                        INSERT INTO tl_webhook_nonce
                            (subscription_scope, key_id, nonce, expires_at, recorded_at)
                        VALUES (?, ?, ?, ?, ?)
                        """,
                        validScope,
                        validKeyId,
                        validNonce,
                        Timestamp.from(expiresAt),
                        Timestamp.from(now));
                return Boolean.TRUE;
            });
            return true;
        } catch (DataIntegrityViolationException duplicateNonce) {
            // 第二段独立短事务：在全新事务上下文中执行条件刷新，兼容 PostgreSQL 事务中止语义
            Integer refreshed = transactionTemplate.execute(status -> jdbcTemplate.update(
                    """
                    UPDATE tl_webhook_nonce
                       SET expires_at = ?, recorded_at = ?
                     WHERE subscription_scope = ? AND key_id = ? AND nonce = ? AND expires_at <= ?
                    """,
                    Timestamp.from(expiresAt),
                    Timestamp.from(now),
                    validScope,
                    validKeyId,
                    validNonce,
                    Timestamp.from(now)));
            return refreshed != null && refreshed > 0;
        }
    }

    /**
     * 通过两段独立短事务原子写入 {@code tl_event_inbox} 并在重复键时回查原文摘要。
     *
     * <p>第一段独立短事务仅执行 {@code INSERT}；若在首段事务外捕获 {@link DataIntegrityViolationException}，
     * 再开启第二段独立短事务回查 {@code payload_sha256}，避免在 PostgreSQL 已中止事务内继续查询。
     */
    @Override
    public RecordOutcome recordIfAbsent(
            String subscriptionScope,
            WebhookSignatureVerifier.VerifiedWebhookDelivery delivery,
            String rawPayload) {
        Objects.requireNonNull(subscriptionScope, "subscriptionScope 不能为空");
        Objects.requireNonNull(delivery, "delivery 不能为空");
        Instant now = clock.instant();
        try {
            // 第一段独立短事务：仅执行 INSERT，避免唯一键违例污染后续回查事务
            transactionTemplate.execute(status -> {
                jdbcTemplate.update(
                        """
                        INSERT INTO tl_event_inbox
                            (subscription_scope, event_id, delivery_id, event_type, payload_sha256, raw_payload, status, received_at)
                        VALUES (?, ?, ?, ?, ?, ?, 'RECEIVED', ?)
                        """,
                        subscriptionScope,
                        delivery.eventId().toString(),
                        delivery.deliveryId().toString(),
                        delivery.eventType(),
                        delivery.payloadSha256(),
                        rawPayload,
                        Timestamp.from(now));
                return Boolean.TRUE;
            });
            return RecordOutcome.ACCEPTED_NEW;
        } catch (DataIntegrityViolationException duplicateKey) {
            // 第二段独立短事务：开启全新事务回查已有摘要并仲裁幂等或冲突
            String existingDigest = transactionTemplate.execute(status -> jdbcTemplate.queryForObject(
                    "SELECT payload_sha256 FROM tl_event_inbox WHERE subscription_scope = ? AND event_id = ?",
                    String.class,
                    subscriptionScope,
                    delivery.eventId().toString()));
            if (delivery.payloadSha256().equals(existingDigest)) {
                return RecordOutcome.DUPLICATE_IDEMPOTENT;
            }
            return RecordOutcome.CONFLICT_PAYLOAD_MISMATCH;
        }
    }

    @Override
    public void markDispatched(String subscriptionScope, WebhookSignatureVerifier.VerifiedWebhookDelivery delivery) {
        jdbcTemplate.update(
                "UPDATE tl_event_inbox SET status = 'DISPATCHED', dispatched_at = ? WHERE subscription_scope = ? AND event_id = ?",
                Timestamp.from(clock.instant()),
                subscriptionScope,
                delivery.eventId().toString());
    }

    /**
     * 获取当前生效的编程式事务模板（包级可见，供单元测试校验独立事务传播级别）。
     *
     * @return 生效事务模板
     */
    TransactionTemplate transactionTemplate() {
        return transactionTemplate;
    }

    private static TransactionTemplate ensureIsolatedTransactionTemplate(TransactionTemplate candidate) {
        if (candidate.getTransactionManager() == null
                || candidate.getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW) {
            return candidate;
        }
        TransactionTemplate isolated = new TransactionTemplate(candidate.getTransactionManager());
        isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        isolated.setIsolationLevel(candidate.getIsolationLevel());
        isolated.setTimeout(candidate.getTimeout());
        isolated.setReadOnly(candidate.isReadOnly());
        isolated.setName(candidate.getName());
        return isolated;
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " 不能为空");
        }
        return value;
    }
}
