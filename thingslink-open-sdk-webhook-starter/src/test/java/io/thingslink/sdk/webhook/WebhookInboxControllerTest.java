package io.thingslink.sdk.webhook;

import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebhookInboxControllerTest {

    private static final byte[] SECRET = "webhook-starter-secret-key-32len".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PREV_SECRET = "webhook-prev-secret-key-32bytes!".getBytes(StandardCharsets.UTF_8);
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T10:00:00Z");

    @Test
    void verifiesDeduplicatesAndDetectsTamperedConflict() throws Exception {
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        ThingsLinkWebhookProperties props = new ThingsLinkWebhookProperties();
        props.setSubscriptionScope("prod-main");
        props.setAsyncDispatch(false);

        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        AtomicInteger dispatchedCount = new AtomicInteger();
        dispatcher.onPropertyReport(msg -> dispatchedCount.incrementAndGet());

        try (WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys("k1", SECRET, null, null, 300, clock)) {
            WebhookInboxController controller = new WebhookInboxController(
                    props, verifier, new InMemoryWebhookInboxStore(1000, clock), dispatcher, Runnable::run, clock);

            UUID delivery1 = UUID.randomUUID();
            UUID eventId = UUID.randomUUID();
            UUID deviceId = UUID.randomUUID();
            byte[] body1 = propertyReportBody(delivery1, eventId, deviceId, "220.0");

            // 1. 首次合法投递 -> 200 且触发业务监听 1 次
            var firstResp = controller.receive(signedRequest(SECRET, FIXED_NOW.getEpochSecond(), "n1", delivery1, "k1", body1));
            assertThat(firstResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(firstResp.getBody()).containsEntry("duplicate", false);
            assertThat(dispatchedCount.get()).isEqualTo(1);

            // 2. 同 eventId 同内容携带新 nonce 的平台合法重投 -> 200 幂等且不重复触发监听
            var dupResp = controller.receive(signedRequest(SECRET, FIXED_NOW.getEpochSecond(), "n2", delivery1, "k1", body1));
            assertThat(dupResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(dupResp.getBody()).containsEntry("duplicate", true);
            assertThat(dispatchedCount.get()).isEqualTo(1);

            // 3. 同 eventId 不同内容摘要 -> 409 Conflict
            UUID delivery2 = UUID.randomUUID();
            byte[] bodyTampered = propertyReportBody(delivery2, eventId, deviceId, "999.9");
            var conflictResp = controller.receive(signedRequest(SECRET, FIXED_NOW.getEpochSecond(), "n3", delivery2, "k1", bodyTampered));
            assertThat(conflictResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(dispatchedCount.get()).isEqualTo(1);

            // 4. 错误签名 -> 401 Unauthorized
            MockHttpServletRequest badSigReq = signedRequest(SECRET, FIXED_NOW.getEpochSecond(), "n4", delivery1, "k1", body1);
            badSigReq.removeHeader(WebhookSignatureVerifier.HEADER_SIGNATURE);
            badSigReq.addHeader(WebhookSignatureVerifier.HEADER_SIGNATURE, "v1=0000");
            assertThat(controller.receive(badSigReq).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    void blocksNonceReplayWithinWindowWhilePreservingLegitimateIdempotentRetriesAndKeyScopeIsolation() throws Exception {
        MutableClock clock = new MutableClock(FIXED_NOW);
        ThingsLinkWebhookProperties props = new ThingsLinkWebhookProperties();
        props.setSubscriptionScope("prod-main");
        props.setToleranceSeconds(300L);
        props.setAsyncDispatch(false);

        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        AtomicInteger dispatchedCount = new AtomicInteger();
        dispatcher.onPropertyReport(msg -> dispatchedCount.incrementAndGet());

        InMemoryWebhookInboxStore inboxStore = new InMemoryWebhookInboxStore(1000, clock);
        try (WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys("k2", SECRET, "k1", PREV_SECRET, 300, clock)) {
            WebhookInboxController controller = new WebhookInboxController(
                    props, verifier, inboxStore, dispatcher, Runnable::run, clock);

            UUID delivery1 = UUID.randomUUID();
            UUID eventId = UUID.randomUUID();
            UUID deviceId = UUID.randomUUID();
            byte[] body1 = propertyReportBody(delivery1, eventId, deviceId, "221.5");

            // 1. 首次投递成功
            var first = controller.receive(signedRequest(SECRET, clock.instant().getEpochSecond(), "nonce-replay-1", delivery1, "k2", body1));
            assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(first.getBody()).containsEntry("duplicate", false);
            assertThat(dispatchedCount.get()).isEqualTo(1);

            // 2. 窗口内原样重放同一 (subscriptionScope, keyId, nonce) -> 401 NONCE_REPLAYED
            var replayed = controller.receive(signedRequest(SECRET, clock.instant().getEpochSecond(), "nonce-replay-1", delivery1, "k2", body1));
            assertThat(replayed.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(replayed.getBody()).containsEntry("accepted", false).containsEntry("reason", "NONCE_REPLAYED");
            assertThat(dispatchedCount.get()).isEqualTo(1);

            // 3. 同一 eventId 携带新 nonce 的平台合法重投 -> 仍正常返回 200 DUPLICATE_IDEMPOTENT 不误杀
            var retryWithNewNonce = controller.receive(signedRequest(SECRET, clock.instant().getEpochSecond(), "nonce-fresh-2", delivery1, "k2", body1));
            assertThat(retryWithNewNonce.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(retryWithNewNonce.getBody()).containsEntry("duplicate", true);
            assertThat(dispatchedCount.get()).isEqualTo(1);

            // 4. 作用域隔离：不同 keyId（轮换旧密钥 k1）使用相同 nonce 串不受 k2 阻塞
            var diffKeyId = controller.receive(signedRequest(PREV_SECRET, clock.instant().getEpochSecond(), "nonce-replay-1", delivery1, "k1", body1));
            assertThat(diffKeyId.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(diffKeyId.getBody()).containsEntry("duplicate", true);

            // 5. 作用域隔离：不同 subscriptionScope 使用相同 keyId + nonce 允许记录
            assertThat(inboxStore.recordNonceIfAbsent("other-scope", "k2", "nonce-replay-1", clock.instant().plusSeconds(300)))
                    .isTrue();

            // 6. 超过防重放窗口后，过期 nonce 允许重新登记
            clock.advanceSeconds(301L);
            assertThat(inboxStore.recordNonceIfAbsent("prod-main", "k2", "nonce-replay-1", clock.instant().plusSeconds(300)))
                    .isTrue();
            assertThat(inboxStore.recordNonceIfAbsent("prod-main", "k2", "nonce-replay-1", clock.instant().plusSeconds(300)))
                    .isFalse();
        }
    }

    @Test
    void returns413ForOversizedPayloadAnd400ForHeaderAndBodyViolations() throws Exception {
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        ThingsLinkWebhookProperties props = new ThingsLinkWebhookProperties();
        props.setSubscriptionScope("prod-main");
        props.setAsyncDispatch(false);

        try (WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys("k1", SECRET, null, null, 300, clock)) {
            WebhookInboxController controller = new WebhookInboxController(
                    props, verifier, new InMemoryWebhookInboxStore(1000, clock),
                    new ThingsLinkEventDispatcher(), Runnable::run, clock);

            // 1. 413 Payload Too Large（> 256 KiB）
            byte[] oversized = new byte[WebhookSignatureVerifier.MAX_BODY_BYTES + 1];
            MockHttpServletRequest oversizeReq = new MockHttpServletRequest("POST", "/api/webhooks/thingslink");
            oversizeReq.setContent(oversized);
            var oversizeResp = controller.receive(oversizeReq);
            assertThat(oversizeResp.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
            assertThat(oversizeResp.getBody()).containsEntry("reason", "BODY_TOO_LARGE");

            UUID deliveryId = UUID.randomUUID();
            UUID eventId = UUID.randomUUID();
            UUID deviceId = UUID.randomUUID();
            byte[] validBody = propertyReportBody(deliveryId, eventId, deviceId, "220.0");
            long ts = FIXED_NOW.getEpochSecond();

            // 2. 400 Bad Request：缺少必需请求头
            MockHttpServletRequest missingHeaderReq = signedRequest(SECRET, ts, "n-miss", deliveryId, "k1", validBody);
            missingHeaderReq.removeHeader(WebhookSignatureVerifier.HEADER_NONCE);
            var missingResp = controller.receive(missingHeaderReq);
            assertThat(missingResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(missingResp.getBody()).containsEntry("reason", "MISSING_HEADER");

            // 3. 400 Bad Request：重复必需请求头
            MockHttpServletRequest dupHeaderReq = signedRequest(SECRET, ts, "n-dup", deliveryId, "k1", validBody);
            dupHeaderReq.addHeader(WebhookSignatureVerifier.HEADER_KEY_ID, "k1");
            var dupHeaderResp = controller.receive(dupHeaderReq);
            assertThat(dupHeaderResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(dupHeaderResp.getBody()).containsEntry("reason", "DUPLICATE_HEADER");

            // 4. 400 Bad Request：合法签名但正文非 JSON
            byte[] nonJsonBody = "not-valid-json-content".getBytes(StandardCharsets.UTF_8);
            var nonJsonResp = controller.receive(signedRequest(SECRET, ts, "n-nonjson", deliveryId, "k1", nonJsonBody));
            assertThat(nonJsonResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(nonJsonResp.getBody()).containsEntry("reason", "MALFORMED_BODY");

            // 5. 400 Bad Request：请求头 deliveryId 与正文顶层 deliveryId 不一致
            UUID headerDeliveryId = UUID.randomUUID();
            UUID bodyDeliveryId = UUID.randomUUID();
            byte[] mismatchedBody = propertyReportBody(bodyDeliveryId, eventId, deviceId, "220.0");
            var mismatchResp = controller.receive(signedRequest(SECRET, ts, "n-mismatch", headerDeliveryId, "k1", mismatchedBody));
            assertThat(mismatchResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(mismatchResp.getBody()).containsEntry("reason", "DELIVERY_ID_MISMATCH");
        }
    }

    @Test
    void supportsAsyncDispatchAndInvokesMarkDispatchedCallbackAfterListenerExecution() throws Exception {
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        ThingsLinkWebhookProperties props = new ThingsLinkWebhookProperties();
        props.setSubscriptionScope("prod-async");
        props.setAsyncDispatch(true);

        List<Runnable> queuedTasks = new ArrayList<>();
        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        List<String> executionOrder = new ArrayList<>();
        dispatcher.onPropertyReport(msg -> executionOrder.add("DISPATCHED:" + msg.deviceId()));

        AtomicReference<String> markedScope = new AtomicReference<>();
        AtomicReference<UUID> markedEventId = new AtomicReference<>();
        InMemoryWebhookInboxStore delegate = new InMemoryWebhookInboxStore(1000, clock);
        WebhookInboxStore trackingStore = new WebhookInboxStore() {
            @Override
            public boolean recordNonceIfAbsent(String scope, String keyId, String nonce, Instant expiresAt) {
                return delegate.recordNonceIfAbsent(scope, keyId, nonce, expiresAt);
            }

            @Override
            public RecordOutcome recordIfAbsent(String scope, WebhookSignatureVerifier.VerifiedWebhookDelivery delivery, String rawPayload) {
                return delegate.recordIfAbsent(scope, delivery, rawPayload);
            }

            @Override
            public void markDispatched(String scope, WebhookSignatureVerifier.VerifiedWebhookDelivery delivery) {
                markedScope.set(scope);
                markedEventId.set(delivery.eventId());
                executionOrder.add("MARKED:" + delivery.eventId());
            }
        };

        try (WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys("k1", SECRET, null, null, 300, clock)) {
            WebhookInboxController controller = new WebhookInboxController(
                    props, verifier, trackingStore, dispatcher, queuedTasks::add, clock);

            UUID deliveryId = UUID.randomUUID();
            UUID eventId = UUID.randomUUID();
            UUID deviceId = UUID.randomUUID();
            byte[] body = propertyReportBody(deliveryId, eventId, deviceId, "225.0");

            var resp = controller.receive(signedRequest(SECRET, FIXED_NOW.getEpochSecond(), "n-async", deliveryId, "k1", body));
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(resp.getBody()).containsEntry("accepted", true).containsEntry("duplicate", false);

            // 异步模式下 HTTP 200 立即返回，任务仅入队尚未同步执行
            assertThat(queuedTasks).hasSize(1);
            assertThat(executionOrder).isEmpty();
            assertThat(markedEventId.get()).isNull();

            // 触发异步执行器运行任务后，应先分发事件再回调 markDispatched
            queuedTasks.getFirst().run();
            assertThat(markedScope.get()).isEqualTo("prod-async");
            assertThat(markedEventId.get()).isEqualTo(eventId);
            assertThat(executionOrder).containsExactly("DISPATCHED:" + deviceId, "MARKED:" + eventId);
        }
    }

    @Test
    void jdbcWebhookInboxStoreCoversSchemaInitTwoPhaseIsolatedTransactionsAndPostgresAbortSafety() {
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);

        // 模拟 PostgreSQL 事务语义：同一事务内一旦抛出 DataIntegrityViolationException，事务立即进入 aborted 状态
        AtomicInteger txSequence = new AtomicInteger();
        AtomicBoolean currentTxAborted = new AtomicBoolean(false);
        AtomicInteger lastInsertTxId = new AtomicInteger(-1);
        AtomicInteger lastFallbackTxId = new AtomicInteger(-1);

        when(txTemplate.execute(any())).thenAnswer(invocation -> {
            int txId = txSequence.incrementAndGet();
            currentTxAborted.set(false);
            @SuppressWarnings("unchecked")
            TransactionCallback<Object> callback = invocation.getArgument(0);
            try {
                return callback.doInTransaction(null);
            } catch (DataIntegrityViolationException ex) {
                currentTxAborted.set(true);
                throw ex;
            }
        });

        JdbcWebhookInboxStore store = new JdbcWebhookInboxStore(jdbcTemplate, txTemplate, true, clock);
        verify(jdbcTemplate, times(1)).execute(contains("CREATE TABLE IF NOT EXISTS tl_event_inbox"));
        verify(jdbcTemplate, times(1)).execute(contains("CREATE TABLE IF NOT EXISTS tl_webhook_nonce"));

        UUID deliveryId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        WebhookSignatureVerifier.VerifiedWebhookDelivery delivery = new WebhookSignatureVerifier.VerifiedWebhookDelivery(
                deliveryId, eventId, "device.property.report", 1, deviceId,
                "k1", "nonce-jdbc-1", FIXED_NOW.getEpochSecond(), FIXED_NOW, FIXED_NOW, "tr-1", "sha256-aaa", null);

        // 1. 首次写入成功 -> 仅开启 1 次短事务 -> ACCEPTED_NEW
        when(jdbcTemplate.update(contains("INSERT INTO tl_event_inbox"),
                eq("scope-a"), eq(eventId.toString()), eq(deliveryId.toString()),
                eq("device.property.report"), eq("sha256-aaa"), eq("{\"raw\":1}"), any(Timestamp.class)))
                .thenAnswer(inv -> {
                    lastInsertTxId.set(txSequence.get());
                    return 1;
                });
        assertThat(store.recordIfAbsent("scope-a", delivery, "{\"raw\":1}"))
                .isEqualTo(WebhookInboxStore.RecordOutcome.ACCEPTED_NEW);
        assertThat(txSequence.get()).isEqualTo(1);

        // 2. 重复键且回查摘要一致 -> INSERT 与 SELECT 分别位于两次独立短事务 -> DUPLICATE_IDEMPOTENT
        when(jdbcTemplate.update(contains("INSERT INTO tl_event_inbox"),
                eq("scope-a"), eq(eventId.toString()), eq(deliveryId.toString()),
                eq("device.property.report"), eq("sha256-aaa"), eq("{\"raw\":1}"), any(Timestamp.class)))
                .thenAnswer(inv -> {
                    lastInsertTxId.set(txSequence.get());
                    currentTxAborted.set(true);
                    throw new DataIntegrityViolationException("duplicate key");
                });
        when(jdbcTemplate.queryForObject(
                contains("SELECT payload_sha256 FROM tl_event_inbox"),
                eq(String.class), eq("scope-a"), eq(eventId.toString())))
                .thenAnswer(inv -> {
                    if (currentTxAborted.get()) {
                        throw new IllegalStateException("ERROR: current transaction is aborted");
                    }
                    lastFallbackTxId.set(txSequence.get());
                    return "sha256-aaa";
                });
        assertThat(store.recordIfAbsent("scope-a", delivery, "{\"raw\":1}"))
                .isEqualTo(WebhookInboxStore.RecordOutcome.DUPLICATE_IDEMPOTENT);
        assertThat(lastInsertTxId.get()).isEqualTo(2);
        assertThat(lastFallbackTxId.get()).isEqualTo(3);

        // 3. 重复键且回查摘要不一致 -> 同样跨越两次独立短事务 -> CONFLICT_PAYLOAD_MISMATCH
        when(jdbcTemplate.queryForObject(
                contains("SELECT payload_sha256 FROM tl_event_inbox"),
                eq(String.class), eq("scope-a"), eq(eventId.toString())))
                .thenAnswer(inv -> {
                    if (currentTxAborted.get()) {
                        throw new IllegalStateException("ERROR: current transaction is aborted");
                    }
                    lastFallbackTxId.set(txSequence.get());
                    return "sha256-different";
                });
        assertThat(store.recordIfAbsent("scope-a", delivery, "{\"raw\":1}"))
                .isEqualTo(WebhookInboxStore.RecordOutcome.CONFLICT_PAYLOAD_MISMATCH);
        assertThat(lastInsertTxId.get()).isEqualTo(4);
        assertThat(lastFallbackTxId.get()).isEqualTo(5);

        // 4. markDispatched 状态回写
        store.markDispatched("scope-a", delivery);
        verify(jdbcTemplate).update(
                contains("UPDATE tl_event_inbox SET status = 'DISPATCHED'"),
                eq(Timestamp.from(FIXED_NOW)), eq("scope-a"), eq(eventId.toString()));

        // 5. Nonce 防重放两段独立短事务：首次插入（1 次事务）-> true；窗口内冲突（2 次事务，UPDATE 0 行）-> false；过期后冲突（2 次事务，UPDATE 1 行）-> true
        Instant expiresAt = FIXED_NOW.plusSeconds(300);
        AtomicInteger nonceInsertCalls = new AtomicInteger();
        when(jdbcTemplate.update(contains("INSERT INTO tl_webhook_nonce"),
                eq("scope-a"), eq("k1"), eq("nonce-1"), eq(Timestamp.from(expiresAt)), eq(Timestamp.from(FIXED_NOW))))
                .thenAnswer(inv -> {
                    lastInsertTxId.set(txSequence.get());
                    if (nonceInsertCalls.incrementAndGet() == 1) {
                        return 1;
                    }
                    currentTxAborted.set(true);
                    throw new DataIntegrityViolationException("duplicate nonce");
                });
        AtomicInteger nonceUpdateCalls = new AtomicInteger();
        when(jdbcTemplate.update(contains("UPDATE tl_webhook_nonce"),
                eq(Timestamp.from(expiresAt)), eq(Timestamp.from(FIXED_NOW)),
                eq("scope-a"), eq("k1"), eq("nonce-1"), eq(Timestamp.from(FIXED_NOW))))
                .thenAnswer(inv -> {
                    if (currentTxAborted.get()) {
                        throw new IllegalStateException("ERROR: current transaction is aborted");
                    }
                    lastFallbackTxId.set(txSequence.get());
                    return nonceUpdateCalls.incrementAndGet() == 1 ? 0 : 1;
                });

        assertThat(store.recordNonceIfAbsent("scope-a", "k1", "nonce-1", expiresAt)).isTrue();
        assertThat(txSequence.get()).isEqualTo(6);

        assertThat(store.recordNonceIfAbsent("scope-a", "k1", "nonce-1", expiresAt)).isFalse();
        assertThat(lastInsertTxId.get()).isEqualTo(7);
        assertThat(lastFallbackTxId.get()).isEqualTo(8);

        assertThat(store.recordNonceIfAbsent("scope-a", "k1", "nonce-1", expiresAt)).isTrue();
        assertThat(lastInsertTxId.get()).isEqualTo(9);
        assertThat(lastFallbackTxId.get()).isEqualTo(10);

        verify(txTemplate, times(10)).execute(any());

        // 6. 校验自动装配与外部传入默认 PROPAGATION_REQUIRED 模板时均派生 PROPAGATION_REQUIRES_NEW 独立事务副本
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        TransactionTemplate requiredTxTemplate = new TransactionTemplate(txManager);
        assertThat(requiredTxTemplate.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
        JdbcWebhookInboxStore isolatedStore = new JdbcWebhookInboxStore(jdbcTemplate, requiredTxTemplate, false, clock);
        assertThat(isolatedStore.transactionTemplate().getPropagationBehavior())
                .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // 原始传入模板未被原地篡改
        assertThat(requiredTxTemplate.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);

        // 校验自动装配工厂直接创建 PROPAGATION_REQUIRES_NEW 隔离事务模板
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcTemplate> jdbcProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<PlatformTransactionManager> txManagerProvider = mock(ObjectProvider.class);
        when(jdbcProvider.getIfAvailable()).thenReturn(jdbcTemplate);
        when(txManagerProvider.getIfAvailable()).thenReturn(txManager);
        ThingsLinkWebhookProperties autoProps = new ThingsLinkWebhookProperties();
        autoProps.setAutoCreateSchema(false);
        WebhookInboxStore autoWired = new ThingsLinkWebhookAutoConfiguration.JdbcInboxConfiguration()
                .jdbcOrMemoryWebhookInboxStore(jdbcProvider, txManagerProvider, autoProps);
        assertThat(autoWired).isInstanceOf(JdbcWebhookInboxStore.class);
        assertThat(((JdbcWebhookInboxStore) autoWired).transactionTemplate().getPropagationBehavior())
                .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Test
    void customWebhookInboxStoreRemainsBackwardsCompatibleWithDefaultNonceMethod() {
        WebhookInboxStore legacyCustomStore = (scope, delivery, rawPayload) -> WebhookInboxStore.RecordOutcome.ACCEPTED_NEW;
        assertThat(legacyCustomStore.recordNonceIfAbsent("scope", "k1", "n1", FIXED_NOW.plusSeconds(300))).isTrue();
    }

    private static byte[] propertyReportBody(UUID deliveryId, UUID eventId, UUID deviceId, String voltageValue) {
        return ("{\"deliveryId\":\"" + deliveryId + "\",\"event\":{\"eventId\":\"" + eventId
                + "\",\"eventType\":\"device.property.report\",\"deviceId\":\"" + deviceId
                + "\",\"recordedAt\":\"2026-12-24T10:00:00Z\",\"payload\":{\"properties\":{\"voltage\":{\"valueJson\":\""
                + voltageValue + "\"}}}}}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static MockHttpServletRequest signedRequest(
            byte[] secret, long ts, String nonce, UUID deliveryId, String keyId, byte[] body) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/webhooks/thingslink");
        req.setContent(body);
        req.addHeader(WebhookSignatureVerifier.HEADER_DELIVERY_ID, deliveryId.toString());
        req.addHeader(WebhookSignatureVerifier.HEADER_TIMESTAMP, Long.toString(ts));
        req.addHeader(WebhookSignatureVerifier.HEADER_NONCE, nonce);
        req.addHeader(WebhookSignatureVerifier.HEADER_KEY_ID, keyId);
        req.addHeader(WebhookSignatureVerifier.HEADER_SIGNATURE,
                WebhookSignatureVerifier.sign(secret, ts, nonce, deliveryId, body));
        return req;
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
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
            return current;
        }
    }
}
