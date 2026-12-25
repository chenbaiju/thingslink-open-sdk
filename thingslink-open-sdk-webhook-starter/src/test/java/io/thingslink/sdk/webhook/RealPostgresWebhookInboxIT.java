package io.thingslink.sdk.webhook;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 基于真实 PostgreSQL 容器的 {@link JdbcWebhookInboxStore} 并发碰撞与独立短事务隔离集成测试。
 */
@Testcontainers
class RealPostgresWebhookInboxIT {

    private static final String DEFAULT_POSTGRES_IMAGE = "timescale/timescaledb-ha:pg17.4-ts2.18.2";
    private static final DockerImageName POSTGRES_IMAGE = DockerImageName.parse(
            System.getenv().getOrDefault("THINGSLINK_IT_POSTGRES_IMAGE", DEFAULT_POSTGRES_IMAGE))
            .asCompatibleSubstituteFor("postgres");

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer(POSTGRES_IMAGE)
            .withDatabaseName("thingslink_webhook_it")
            .withUsername("tl_it")
            .withPassword("tl_it_secret");

    private HikariDataSource dataSource;
    private JdbcTemplate jdbcTemplate;
    private DataSourceTransactionManager txManager;
    private MutableClock clock;
    private JdbcWebhookInboxStore store;

    @BeforeEach
    void setUp() {
        HikariConfig config = new HikariConfig();
        String host = "localhost".equalsIgnoreCase(postgres.getHost()) ? "127.0.0.1" : postgres.getHost();
        String jdbcUrl = "jdbc:postgresql://" + host + ":" + postgres.getMappedPort(5432) + "/" + postgres.getDatabaseName();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(24);
        config.setConnectionTimeout(10_000L);
        this.dataSource = new HikariDataSource(config);
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.txManager = new DataSourceTransactionManager(dataSource);
        this.clock = new MutableClock(Instant.parse("2026-12-24T12:00:00Z"));
        this.store = new JdbcWebhookInboxStore(jdbcTemplate, new TransactionTemplate(txManager), true, clock);
        jdbcTemplate.execute("TRUNCATE TABLE tl_event_inbox, tl_webhook_nonce");
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void handlesSixteenThreadConcurrentEventAndNonceCollisionsWithoutPostgresTransactionAbort() throws Exception {
        // 核验真实 PostgreSQL 下自动建表成功
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM tl_event_inbox", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM tl_webhook_nonce", Integer.class)).isZero();

        String scope = "sub-pg-concurrent";
        UUID eventId = UuidV7Generator.generate();
        String rawPayload = "{\"eventId\":\"" + eventId + "\",\"voltage\":220.50}";
        String digest = "a".repeat(64);
        WebhookSignatureVerifier.VerifiedWebhookDelivery delivery = newDelivery(eventId, digest, "nonce-init");

        int threads = 16;
        // 场景 A：16 线程同步并发写入同 eventId + 同摘要 -> 严格 1 ACCEPTED_NEW、15 DUPLICATE_IDEMPOTENT，零异常
        List<WebhookInboxStore.RecordOutcome> eventOutcomes = new CopyOnWriteArrayList<>();
        List<Throwable> eventErrors = new CopyOnWriteArrayList<>();
        runConcurrently(threads, () -> {
            try {
                eventOutcomes.add(store.recordIfAbsent(scope, delivery, rawPayload));
            } catch (Throwable t) {
                eventErrors.add(t);
            }
        });

        assertThat(eventErrors).isEmpty();
        assertThat(eventOutcomes).hasSize(threads);
        assertThat(eventOutcomes.stream().filter(o -> o == WebhookInboxStore.RecordOutcome.ACCEPTED_NEW).count())
                .isEqualTo(1L);
        assertThat(eventOutcomes.stream().filter(o -> o == WebhookInboxStore.RecordOutcome.DUPLICATE_IDEMPOTENT).count())
                .isEqualTo(threads - 1L);

        // 验证 markDispatched 正常更新状态
        store.markDispatched(scope, delivery);
        String status = jdbcTemplate.queryForObject(
                "SELECT status FROM tl_event_inbox WHERE subscription_scope = ? AND event_id = ?",
                String.class, scope, eventId.toString());
        assertThat(status).isEqualTo("DISPATCHED");

        // 场景 B：同 eventId + 篡改正文摘要 -> 返回 CONFLICT_PAYLOAD_MISMATCH
        WebhookSignatureVerifier.VerifiedWebhookDelivery tampered = newDelivery(eventId, "b".repeat(64), "nonce-tamper");
        assertThat(store.recordIfAbsent(scope, tampered, "{\"tampered\":true}"))
                .isEqualTo(WebhookInboxStore.RecordOutcome.CONFLICT_PAYLOAD_MISMATCH);

        // 场景 C：16 线程同步并发写入同 (scope, keyId, nonce) -> 严格 1 true、15 false，零异常
        String keyId = "key-pg-1";
        String nonce = "nonce-pg-collision-001";
        Instant expiresAt = clock.instant().plusSeconds(300);

        List<Boolean> nonceOutcomes = new CopyOnWriteArrayList<>();
        List<Throwable> nonceErrors = new CopyOnWriteArrayList<>();
        runConcurrently(threads, () -> {
            try {
                nonceOutcomes.add(store.recordNonceIfAbsent(scope, keyId, nonce, expiresAt));
            } catch (Throwable t) {
                nonceErrors.add(t);
            }
        });

        assertThat(nonceErrors).isEmpty();
        assertThat(nonceOutcomes).hasSize(threads);
        assertThat(nonceOutcomes.stream().filter(Boolean::booleanValue).count()).isEqualTo(1L);
        assertThat(nonceOutcomes.stream().filter(v -> !v).count()).isEqualTo(threads - 1L);

        // 推进时钟超过 expiresAt 后，允许刷新过期 Nonce 并返回 true，紧接着再次重放返回 false
        clock.advance(Duration.ofSeconds(301));
        Instant nextExpiresAt = clock.instant().plusSeconds(300);
        assertThat(store.recordNonceIfAbsent(scope, keyId, nonce, nextExpiresAt)).isTrue();
        assertThat(store.recordNonceIfAbsent(scope, keyId, nonce, nextExpiresAt)).isFalse();
    }

    @Test
    void isolatesUniqueViolationInsideRequiresNewWithoutAbortingOuterPostgresTransaction() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS tl_it_outer_biz (
                    id VARCHAR(64) PRIMARY KEY,
                    note VARCHAR(64) NOT NULL
                )
                """);
        jdbcTemplate.execute("TRUNCATE TABLE tl_it_outer_biz");

        String scope = "sub-pg-outer-tx";
        UUID eventId = UuidV7Generator.generate();
        String digest = "c".repeat(64);
        WebhookSignatureVerifier.VerifiedWebhookDelivery first = newDelivery(eventId, digest, "nonce-outer-1");
        assertThat(store.recordIfAbsent(scope, first, "{\"ok\":1}"))
                .isEqualTo(WebhookInboxStore.RecordOutcome.ACCEPTED_NEW);
        assertThat(store.recordNonceIfAbsent(scope, "key-outer", "nonce-outer-1", clock.instant().plusSeconds(300)))
                .isTrue();

        // 场景 D：在调用方外层事务中触发内部主键冲突，验证 PROPAGATION_REQUIRES_NEW 绝不污染外层 PostgreSQL 事务
        TransactionTemplate outerTx = new TransactionTemplate(txManager);
        outerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        Integer outerResult = outerTx.execute(txStatus -> {
            Integer before = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            assertThat(before).isEqualTo(1);

            // 触发内部 recordIfAbsent 重复键冲突与回查
            assertThat(store.recordIfAbsent(scope, first, "{\"ok\":1}"))
                    .isEqualTo(WebhookInboxStore.RecordOutcome.DUPLICATE_IDEMPOTENT);
            assertThat(store.recordIfAbsent(scope, newDelivery(eventId, "d".repeat(64), "nonce-outer-2"), "{\"ok\":2}"))
                    .isEqualTo(WebhookInboxStore.RecordOutcome.CONFLICT_PAYLOAD_MISMATCH);
            // 触发内部 recordNonceIfAbsent 重复键冲突与条件刷新
            assertThat(store.recordNonceIfAbsent(scope, "key-outer", "nonce-outer-1", clock.instant().plusSeconds(300)))
                    .isFalse();

            // 外层 PostgreSQL 事务仍保持健康未进入 aborted 状态，可继续查询与写入并正常提交
            assertThat(txStatus.isRollbackOnly()).isFalse();
            jdbcTemplate.update("INSERT INTO tl_it_outer_biz (id, note) VALUES (?, ?)", "row-1", "outer-committed");
            return jdbcTemplate.queryForObject("SELECT 1", Integer.class);
        });

        assertThat(outerResult).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT note FROM tl_it_outer_biz WHERE id = 'row-1'", String.class))
                .isEqualTo("outer-committed");
    }

    private static WebhookSignatureVerifier.VerifiedWebhookDelivery newDelivery(
            UUID eventId,
            String payloadSha256,
            String nonce) {
        return new WebhookSignatureVerifier.VerifiedWebhookDelivery(
                UuidV7Generator.generate(),
                eventId,
                "device.property.report",
                1,
                UuidV7Generator.generate(),
                "key-pg-1",
                nonce,
                1766560000L,
                Instant.parse("2026-12-24T12:00:00Z"),
                Instant.parse("2026-12-24T12:00:01Z"),
                "trace-pg-it",
                payloadSha256,
                ThingsLinkJson.readTree("{}"));
    }

    private static void runConcurrently(int threads, Runnable task) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        task.run();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
