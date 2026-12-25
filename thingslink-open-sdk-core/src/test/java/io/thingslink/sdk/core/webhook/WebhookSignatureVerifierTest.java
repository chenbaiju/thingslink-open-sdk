package io.thingslink.sdk.core.webhook;

import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSignatureVerifierTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T09:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Test
    void verifiesGoldenSignatureAndSupportsDualKeyRotation() {
        byte[] currentKey = "current-secret-key-bytes-32bytes".getBytes(StandardCharsets.UTF_8);
        byte[] previousKey = "previous-secret-key-bytes-32byte".getBytes(StandardCharsets.UTF_8);

        UUID deliveryId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        long ts = FIXED_NOW.getEpochSecond();
        String nonce = UUID.randomUUID().toString();
        byte[] body = ("{\"deliveryId\":\"" + deliveryId + "\",\"event\":{\"eventId\":\"" + eventId
                + "\",\"eventType\":\"device.property.report\",\"schemaVersion\":1,\"deviceId\":\"" + deviceId
                + "\",\"occurredAt\":\"2026-12-24T08:59:59Z\",\"recordedAt\":\"2026-12-24T09:00:00Z\","
                + "\"payload\":{\"properties\":{\"voltage\":{\"valueJson\":\"220.50\"}}}}}")
                .getBytes(StandardCharsets.UTF_8);

        try (WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys(
                "k2", currentKey, "k1", previousKey, 300, FIXED_CLOCK)) {
            String sigCurrent = WebhookSignatureVerifier.sign(currentKey, ts, nonce, deliveryId, body);
            var resCurrent = verifier.verify(headers(deliveryId, ts, nonce, sigCurrent, "k2"), body);
            assertThat(resCurrent.valid()).isTrue();
            assertThat(resCurrent.delivery().eventId()).isEqualTo(eventId);

            var inbound = WebhookSignatureVerifier.toInboundEvent(resCurrent.delivery());
            assertThat(inbound).isPresent();
            var propMsg = (ThingsLinkInboundEvent.PropertyReportMessage) inbound.get();
            assertThat(propMsg.decimalValue("voltage")).isEqualTo(new BigDecimal("220.50"));

            // 上一代轮换密钥 k1 依然通过验证
            String sigPrev = WebhookSignatureVerifier.sign(previousKey, ts, nonce, deliveryId, body);
            var resPrev = verifier.verify(headers(deliveryId, ts, nonce, sigPrev, "k1"), body);
            assertThat(resPrev.valid()).isTrue();
        }
    }

    @Test
    void rejectsDuplicateHeadersOutOfWindowTimestampTamperedBodyAndOversizePayload() {
        byte[] secret = "secret-key-material-for-tests-01".getBytes(StandardCharsets.UTF_8);
        UUID deliveryId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        long ts = FIXED_NOW.getEpochSecond();
        String nonce = "nonce-1";
        byte[] body = ("{\"deliveryId\":\"" + deliveryId + "\",\"event\":{\"eventId\":\"" + eventId
                + "\",\"eventType\":\"device.online\",\"payload\":{}}}").getBytes(StandardCharsets.UTF_8);
        String sig = WebhookSignatureVerifier.sign(secret, ts, nonce, deliveryId, body);

        WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys("k1", secret, null, null, 300, FIXED_CLOCK);

        // 重复请求头拒绝
        Map<String, List<String>> dupHeaders = Map.of(
                WebhookSignatureVerifier.HEADER_DELIVERY_ID, List.of(deliveryId.toString(), deliveryId.toString()),
                WebhookSignatureVerifier.HEADER_TIMESTAMP, List.of(Long.toString(ts)),
                WebhookSignatureVerifier.HEADER_NONCE, List.of(nonce),
                WebhookSignatureVerifier.HEADER_SIGNATURE, List.of(sig),
                WebhookSignatureVerifier.HEADER_KEY_ID, List.of("k1"));
        assertThat(verifier.verify(dupHeaders, body).rejectReason())
                .isEqualTo(WebhookSignatureVerifier.RejectReason.DUPLICATE_HEADER);

        // 超过 ±300s 拒绝
        long staleTs = ts - 301;
        String staleSig = WebhookSignatureVerifier.sign(secret, staleTs, nonce, deliveryId, body);
        assertThat(verifier.verify(headers(deliveryId, staleTs, nonce, staleSig, "k1"), body).rejectReason())
                .isEqualTo(WebhookSignatureVerifier.RejectReason.TIMESTAMP_OUT_OF_WINDOW);

        // 篡改单字节拒绝
        byte[] tampered = new String(body, StandardCharsets.UTF_8).replace("online", "offlin").getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.verify(headers(deliveryId, ts, nonce, sig, "k1"), tampered).rejectReason())
                .isEqualTo(WebhookSignatureVerifier.RejectReason.SIGNATURE_MISMATCH);

        // 超过 256 KiB 拒绝
        byte[] oversize = new byte[WebhookSignatureVerifier.MAX_BODY_BYTES + 1];
        assertThat(verifier.verify(headers(deliveryId, ts, nonce, sig, "k1"), oversize).rejectReason())
                .isEqualTo(WebhookSignatureVerifier.RejectReason.BODY_TOO_LARGE);

        // close 后拒绝继续使用（内存密钥已擦除）
        verifier.close();
        assertThatThrownBy(() -> verifier.verify(headers(deliveryId, ts, nonce, sig, "k1"), body))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void verifiesAndDecodesCommandCompletedResponseJsonWithPrecisionAndLegacyFallback() {
        byte[] secret = "command-webhook-secret-32-bytes!".getBytes(StandardCharsets.UTF_8);
        UUID deliveryId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();
        long ts = FIXED_NOW.getEpochSecond();
        String nonce = UUID.randomUUID().toString();

        // 1. 真实服务端 CommandWebhookSource 线格式：payload.responseJson 为 JSON 文本字符串
        byte[] responseJsonBody = ("{\"deliveryId\":\"" + deliveryId + "\",\"event\":{\"eventId\":\"" + eventId
                + "\",\"eventType\":\"command.completed\",\"schemaVersion\":1,\"deviceId\":\"" + deviceId
                + "\",\"occurredAt\":\"2026-12-24T08:59:58Z\",\"recordedAt\":\"2026-12-24T09:00:00Z\","
                + "\"payload\":{\"commandId\":\"" + commandId + "\",\"commandKey\":\"switchRelay\","
                + "\"status\":\"SUCCEEDED\",\"responseJson\":\"{\\\"ok\\\":true,\\\"power\\\":123.450}\"}}}")
                .getBytes(StandardCharsets.UTF_8);

        try (WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys(
                "k1", secret, null, null, 300, FIXED_CLOCK)) {
            String sig = WebhookSignatureVerifier.sign(secret, ts, nonce, deliveryId, responseJsonBody);
            var verified = verifier.verify(headers(deliveryId, ts, nonce, sig, "k1"), responseJsonBody);
            assertThat(verified.valid()).isTrue();

            var inbound = WebhookSignatureVerifier.toInboundEvent(verified.delivery());
            assertThat(inbound).isPresent();
            var reply = (ThingsLinkInboundEvent.CommandReplyMessage) inbound.get();
            assertThat(reply.channel()).isEqualTo(ThingsLinkInboundEvent.EventChannel.WEBHOOK);
            assertThat(reply.deviceId()).isEqualTo(deviceId);
            assertThat(reply.commandKey()).isEqualTo("switchRelay");
            assertThat(reply.replyId()).isEqualTo(commandId.toString());
            assertThat(reply.status()).isEqualTo("SUCCEEDED");
            assertThat(reply.params().isObject()).isTrue();
            assertThat(reply.params().path("ok").asBoolean()).isTrue();
            assertThat(reply.params().path("power").decimalValue()).isEqualTo(new BigDecimal("123.450"));

            // 2. 非法 JSON 文本的 responseJson 不抛异常，安全回退为原文本节点
            UUID delivery2 = UUID.randomUUID();
            byte[] invalidTextBody = ("{\"deliveryId\":\"" + delivery2 + "\",\"event\":{\"eventId\":\""
                    + UUID.randomUUID() + "\",\"eventType\":\"command.completed\",\"deviceId\":\"" + deviceId
                    + "\",\"payload\":{\"commandId\":\"" + commandId + "\",\"commandKey\":\"diag\","
                    + "\"status\":\"FAILED\",\"responseJson\":\"plain-non-json\"}}}")
                    .getBytes(StandardCharsets.UTF_8);
            var v2 = verifier.verify(
                    headers(delivery2, ts, "n2", WebhookSignatureVerifier.sign(secret, ts, "n2", delivery2, invalidTextBody), "k1"),
                    invalidTextBody);
            assertThat(v2.valid()).isTrue();
            var r2 = (ThingsLinkInboundEvent.CommandReplyMessage) WebhookSignatureVerifier.toInboundEvent(v2.delivery()).orElseThrow();
            assertThat(r2.params().isString()).isTrue();
            assertThat(r2.params().asString()).isEqualTo("plain-non-json");

            // 3. responseJson 为 null 时兼容回退旧 output 节点
            UUID delivery3 = UUID.randomUUID();
            byte[] legacyOutputBody = ("{\"deliveryId\":\"" + delivery3 + "\",\"event\":{\"eventId\":\""
                    + UUID.randomUUID() + "\",\"eventType\":\"command.completed\",\"deviceId\":\"" + deviceId
                    + "\",\"payload\":{\"commandId\":\"" + commandId + "\",\"commandKey\":\"legacyCmd\","
                    + "\"status\":\"SUCCEEDED\",\"responseJson\":null,\"output\":{\"legacy\":true,\"voltage\":220.50}}}}")
                    .getBytes(StandardCharsets.UTF_8);
            var v3 = verifier.verify(
                    headers(delivery3, ts, "n3", WebhookSignatureVerifier.sign(secret, ts, "n3", delivery3, legacyOutputBody), "k1"),
                    legacyOutputBody);
            assertThat(v3.valid()).isTrue();
            var r3 = (ThingsLinkInboundEvent.CommandReplyMessage) WebhookSignatureVerifier.toInboundEvent(v3.delivery()).orElseThrow();
            assertThat(r3.params().path("legacy").asBoolean()).isTrue();
            assertThat(r3.params().path("voltage").decimalValue()).isEqualTo(new BigDecimal("220.50"));
        }
    }

    private static Map<String, List<String>> headers(UUID deliveryId, long ts, String nonce, String sig, String keyId) {
        return Map.of(
                WebhookSignatureVerifier.HEADER_DELIVERY_ID, List.of(deliveryId.toString()),
                WebhookSignatureVerifier.HEADER_TIMESTAMP, List.of(Long.toString(ts)),
                WebhookSignatureVerifier.HEADER_NONCE, List.of(nonce),
                WebhookSignatureVerifier.HEADER_SIGNATURE, List.of(sig),
                WebhookSignatureVerifier.HEADER_KEY_ID, List.of(keyId));
    }
}
