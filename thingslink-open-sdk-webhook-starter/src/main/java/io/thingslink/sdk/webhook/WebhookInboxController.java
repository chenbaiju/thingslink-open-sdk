package io.thingslink.sdk.webhook;

import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * ThingsLink 公开 Webhook 生产级 HTTP 接收控制器。
 *
 * <p>严格遵循「有限字节读取（不超过 256 KiB）→ 5 头 HMAC-SHA256 验签与时间窗校验 →
 * {@code (subscriptionScope, keyId, nonce)} 窗口内防重放登记 → Inbox 事务幂等落库 →
 * 立即返回 HTTP 200 → 异步/同步分发至统一事件监听器」链路，杜绝重放攻击与慢业务拖垮上游投递超时。
 */
@RestController
public class WebhookInboxController {

    private static final Logger log = LoggerFactory.getLogger(WebhookInboxController.class);

    private final ThingsLinkWebhookProperties properties;
    private final WebhookSignatureVerifier verifier;
    private final WebhookInboxStore inboxStore;
    private final ThingsLinkEventDispatcher dispatcher;
    private final Executor dispatchExecutor;
    private final Clock clock;

    /**
     * 构造公开 Webhook 接收控制器（默认使用 UTC 系统时钟）。
     *
     * @param properties       Webhook 接收配置
     * @param verifier         5 头 HMAC-SHA256 验签器
     * @param inboxStore       幂等去重与 Nonce 防重放 Inbox 存储
     * @param dispatcher       统一入站事件分发器
     * @param dispatchExecutor 异步分发执行器
     */
    public WebhookInboxController(
            ThingsLinkWebhookProperties properties,
            WebhookSignatureVerifier verifier,
            WebhookInboxStore inboxStore,
            ThingsLinkEventDispatcher dispatcher,
            Executor dispatchExecutor) {
        this(properties, verifier, inboxStore, dispatcher, dispatchExecutor, Clock.systemUTC());
    }

    /**
     * 构造支持自定义时钟的公开 Webhook 接收控制器（便于单元测试确定性校验 Nonce 窗口）。
     *
     * @param properties       Webhook 接收配置
     * @param verifier         5 头 HMAC-SHA256 验签器
     * @param inboxStore       幂等去重与 Nonce 防重放 Inbox 存储
     * @param dispatcher       统一入站事件分发器
     * @param dispatchExecutor 异步分发执行器
     * @param clock            时钟源
     */
    public WebhookInboxController(
            ThingsLinkWebhookProperties properties,
            WebhookSignatureVerifier verifier,
            WebhookInboxStore inboxStore,
            ThingsLinkEventDispatcher dispatcher,
            Executor dispatchExecutor,
            Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties 不能为空");
        this.verifier = Objects.requireNonNull(verifier, "verifier 不能为空");
        this.inboxStore = Objects.requireNonNull(inboxStore, "inboxStore 不能为空");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher 不能为空");
        this.dispatchExecutor = Objects.requireNonNull(dispatchExecutor, "dispatchExecutor 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    /**
     * 接收 ThingsLink 平台公开 Webhook 推送请求。
     *
     * <p>边界与返回码约束：
     * <ul>
     *     <li>请求体超过 256 KiB 返回 {@code 413 Payload Too Large}；</li>
     *     <li>缺少/重复必需 5 请求头、非合法 JSON 或 {@code deliveryId} 头体不一致返回 {@code 400 Bad Request}；</li>
     *     <li>HMAC-SHA256 签名错误、密钥未知、时间戳超出防重放窗口或同 {@code (subscriptionScope, keyId, nonce)}
     *     窗口内重放返回 {@code 401 Unauthorized}；</li>
     *     <li>同 {@code eventId} 但正文摘要冲突返回 {@code 409 Conflict}；</li>
     *     <li>首次受理或携带新 {@code nonce} 的合法幂等重复投递返回 {@code 200 OK}。</li>
     * </ul>
     *
     * @param request 原始 HTTP 请求（用于无损读取原始正文字节与完整多值请求头）
     * @return 结构化受理结果响应
     * @throws IOException 读取请求体流失败时抛出
     */
    @PostMapping(
            path = "${thingslink.receiver.webhook.path:/api/webhooks/thingslink}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> receive(HttpServletRequest request) throws IOException {
        byte[] rawBody = readBoundedBody(request.getInputStream());
        if (rawBody == null) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(Map.of("accepted", false, "reason", "BODY_TOO_LARGE"));
        }

        Map<String, List<String>> headers = extractHeaders(request);
        WebhookSignatureVerifier.VerificationResult verification = verifier.verify(headers, rawBody);
        if (!verification.valid()) {
            HttpStatus status = switch (verification.rejectReason()) {
                case BODY_TOO_LARGE -> HttpStatus.PAYLOAD_TOO_LARGE;
                case SIGNATURE_MISMATCH, UNKNOWN_KEY_ID, TIMESTAMP_OUT_OF_WINDOW -> HttpStatus.UNAUTHORIZED;
                default -> HttpStatus.BAD_REQUEST;
            };
            log.warn("公开 Webhook 验签拒绝 [reason={}]: {}", verification.rejectReason(), verification.errorMessage());
            return ResponseEntity.status(status)
                    .body(Map.of("accepted", false, "reason", verification.rejectReason().name()));
        }

        WebhookSignatureVerifier.VerifiedWebhookDelivery delivery = verification.delivery();
        Instant nonceExpiresAt = computeNonceExpiresAt(delivery.timestamp());
        if (!inboxStore.recordNonceIfAbsent(
                properties.getSubscriptionScope(), delivery.keyId(), delivery.nonce(), nonceExpiresAt)) {
            log.warn("检测到防重放窗口内重复 Nonce 的 Webhook 重放 [scope={}, keyId={}, deliveryId={}]",
                    properties.getSubscriptionScope(), delivery.keyId(), delivery.deliveryId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("accepted", false, "reason", "NONCE_REPLAYED"));
        }

        String rawText = new String(rawBody, StandardCharsets.UTF_8);
        WebhookInboxStore.RecordOutcome outcome = inboxStore.recordIfAbsent(
                properties.getSubscriptionScope(), delivery, rawText);

        if (outcome == WebhookInboxStore.RecordOutcome.CONFLICT_PAYLOAD_MISMATCH) {
            log.error("检测到同 eventId 但正文摘要冲突的 Webhook 投递 [eventId={}, deliveryId={}]",
                    delivery.eventId(), delivery.deliveryId());
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("accepted", false, "reason", "PAYLOAD_DIGEST_CONFLICT"));
        }

        if (outcome == WebhookInboxStore.RecordOutcome.DUPLICATE_IDEMPOTENT) {
            return ResponseEntity.ok(Map.of(
                    "accepted", true,
                    "duplicate", true,
                    "eventId", delivery.eventId().toString()));
        }

        Runnable dispatchTask = () -> {
            WebhookSignatureVerifier.toInboundEvent(delivery).ifPresent(dispatcher::dispatch);
            inboxStore.markDispatched(properties.getSubscriptionScope(), delivery);
        };
        if (properties.isAsyncDispatch()) {
            dispatchExecutor.execute(dispatchTask);
        } else {
            dispatchTask.run();
        }

        return ResponseEntity.ok(Map.of(
                "accepted", true,
                "duplicate", false,
                "eventId", delivery.eventId().toString()));
    }

    private Instant computeNonceExpiresAt(long deliveryTimestampSeconds) {
        long windowSeconds = Math.max(1L, properties.getToleranceSeconds());
        Instant now = clock.instant();
        Instant minExpiry = now.plusSeconds(windowSeconds);
        Instant deliveryExpiry = Instant.ofEpochSecond(deliveryTimestampSeconds).plusSeconds(windowSeconds);
        return deliveryExpiry.isAfter(minExpiry) ? deliveryExpiry : minExpiry;
    }

    private static byte[] readBoundedBody(InputStream input) throws IOException {
        try (InputStream stream = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = stream.read(buffer)) != -1) {
                total += read;
                if (total > WebhookSignatureVerifier.MAX_BODY_BYTES) {
                    return null;
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static Map<String, List<String>> extractHeaders(HttpServletRequest request) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String name = names.nextElement();
            headers.put(name, Collections.list(request.getHeaders(name)));
        }
        return headers;
    }
}
