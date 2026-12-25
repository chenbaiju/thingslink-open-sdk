package io.thingslink.sdk.openapi;

import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.model.ThingModelDtos;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.DeviceMqttViewLocatorCodec;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolPrimitivesTest {

    @Test
    void uuidV7GeneratorProducesValidVersionAndExtractsTimestamp() {
        long fixedMillis = 1766560000123L;
        UUID id = UuidV7Generator.generate(fixedMillis);

        assertThat(UuidV7Generator.isValidUuidV7(id)).isTrue();
        assertThat(UuidV7Generator.isValidUuidV7(id.toString())).isTrue();
        assertThat(UuidV7Generator.extractTimestamp(id)).isEqualTo(Instant.ofEpochMilli(fixedMillis));
        assertThat(UuidV7Generator.isValidUuidV7(UUID.randomUUID())).isFalse();
    }

    @Test
    void locatorCodecRoundTripsCanonicalTokenAndRejectsInvalidForms() {
        UUID deviceId = UuidV7Generator.generate();
        String token = DeviceMqttViewLocatorCodec.encode(deviceId);

        assertThat(token).matches("^tlv1_[A-Za-z0-9_-]{22}$");
        assertThat(DeviceMqttViewLocatorCodec.decode(token)).contains(deviceId);
        assertThat(DeviceMqttViewLocatorCodec.decode("tlv1_bad")).isEmpty();
        assertThat(DeviceMqttViewLocatorCodec.decode(null)).isEmpty();
    }

    @Test
    void precisionJsonPreservesBigDecimalWithoutStrippingZeros() {
        JsonNode node = ThingsLinkJson.readTree("{\"voltage\":220.50,\"count\":9007199254740993}");

        assertThat(node.path("voltage").decimalValue()).isEqualTo(new BigDecimal("220.50"));
        assertThat(node.path("count").bigIntegerValue().toString()).isEqualTo("9007199254740993");
    }

    @Test
    void credentialBearingDtosNeverLeakSecretsInToString() {
        var access = new OpenDeviceDtos.DeviceConnectionAccess(
                UUID.randomUUID(), "secret_token_abc", "secret_project_xyz",
                null, "ssl://api.thingslink.io:8883", null, null, null, null);
        var prodCred = new ThingModelDtos.ProductCredentialResponse(
                UUID.randomUUID(), "meter_v1", "top_secret_product_key_1234567890", false);
        var regResp = new DeviceProvisioningDtos.DeviceRegistrationResponse(
                UUID.randomUUID(), "meter_01", "secret_access_token_value");
        var appCreds = new OpenRealtimeDtos.ApplicationMqttCredentials(
                null, "tl-view-v1:" + UUID.randomUUID(), "secret_view_password_value");
        var ticket = new OpenRealtimeDtos.RealtimeTicketIssued(
                UUID.randomUUID(), "secret_ticket_cred", Instant.now(),
                OpenRealtimeDtos.RealtimeTicketProtocol.WS, null, null, null, null, "tc-realtime-v1");

        assertThat(access.toString()).doesNotContain("secret_token_abc").doesNotContain("secret_project_xyz");
        assertThat(prodCred.toString()).doesNotContain("top_secret_product_key_1234567890").contains("replayed=false");
        assertThat(regResp.toString()).doesNotContain("secret_access_token_value");
        assertThat(appCreds.toString()).doesNotContain("secret_view_password_value");
        assertThat(ticket.toString()).doesNotContain("secret_ticket_cred");
    }

    @Test
    void productCredentialResponseDeserializesFirstIssueAndIdempotentReplayWithRedactedToString() {
        UUID deviceTypeId = UuidV7Generator.generate();
        String secret = "secret_product_key_32_characters_long";

        // 1. 首次签发：replayed=false 且包含明文 productSecret（精确 4 字段）
        String firstJson = """
                {
                  "deviceTypeId": "%s",
                  "productKey": "pk_smart_meter",
                  "productSecret": "%s",
                  "replayed": false
                }
                """.formatted(deviceTypeId, secret);
        var first = ThingsLinkJson.fromJson(firstJson, ThingModelDtos.ProductCredentialResponse.class);
        assertThat(first.deviceTypeId()).isEqualTo(deviceTypeId);
        assertThat(first.productKey()).isEqualTo("pk_smart_meter");
        assertThat(first.productSecret()).isEqualTo(secret);
        assertThat(first.replayed()).isFalse();
        assertThat(first.toString()).doesNotContain(secret).contains("productSecret=[REDACTED]").contains("replayed=false");

        // 2. 同 Idempotency-Key 重放回执：防静默轮换合同，productSecret=null 且 replayed=true
        String replayJson = """
                {
                  "deviceTypeId": "%s",
                  "productKey": "pk_smart_meter",
                  "productSecret": null,
                  "replayed": true
                }
                """.formatted(deviceTypeId);
        var replayed = ThingsLinkJson.fromJson(replayJson, ThingModelDtos.ProductCredentialResponse.class);
        assertThat(replayed.deviceTypeId()).isEqualTo(deviceTypeId);
        assertThat(replayed.productKey()).isEqualTo("pk_smart_meter");
        assertThat(replayed.productSecret()).isNull();
        assertThat(replayed.replayed()).isTrue();
        assertThat(replayed.toString()).contains("productSecret=[REDACTED]").contains("replayed=true");
    }

    @Test
    void protocolKeyAndSemVerValidatorsRejectIllegalInputs() {
        assertThat(UuidV7Generator.requireProtocolKey("meter_01-A", "deviceKey")).isEqualTo("meter_01-A");
        assertThat(UuidV7Generator.requireSemVer("1.0.0")).isEqualTo("1.0.0");

        assertThatThrownBy(() -> UuidV7Generator.requireProtocolKey("-invalid", "deviceKey"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UuidV7Generator.requireSemVer("01.0.0"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void runtimeLogEntryGoldenWireFormatEnforcesDecimalStringsComponentAndBounds() {
        Instant ts = Instant.parse("2026-12-24T12:00:00Z");
        UUID msgId = UuidV7Generator.generate();
        UUID bootId = UUID.randomUUID();
        var entry = DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(
                42L, 987654321L, ts, "WARN", "mqtt.client_1", "reconnect succeeded");
        var req = new DeviceProvisioningDtos.DeviceRuntimeLogRequest(msgId, bootId, java.util.List.of(entry));

        JsonNode root = ThingsLinkJson.readTree(ThingsLinkJson.toJsonBytes(req));
        assertThat(root.path("messageId").asString()).isEqualTo(msgId.toString());
        assertThat(root.path("bootId").asString()).isEqualTo(bootId.toString());
        JsonNode row = root.path("entries").get(0);
        assertThat(row.path("sequence").isString()).isTrue();
        assertThat(row.path("sequence").asString()).isEqualTo("42");
        assertThat(row.path("uptimeMs").isString()).isTrue();
        assertThat(row.path("uptimeMs").asString()).isEqualTo("987654321");
        assertThat(row.path("occurredAt").asString()).isEqualTo("2026-12-24T12:00:00Z");
        assertThat(row.path("level").asString()).isEqualTo("WARN");
        assertThat(row.path("component").asString()).isEqualTo("mqtt.client_1");
        assertThat(row.path("message").asString()).isEqualTo("reconnect succeeded");
        assertThat(row.has("tag")).isFalse();

        // occurredAt 为空时仍保留 6 键精确闭集并显式输出 JSON null（对齐服务端严格原字节解析器）
        var noTsEntry = DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(0L, 0L, null, "DEBUG", "boot", "ok");
        JsonNode noTsNode = ThingsLinkJson.readTree(ThingsLinkJson.toJsonBytes(noTsEntry));
        assertThat(noTsNode.size()).isEqualTo(6);
        assertThat(noTsNode.has("occurredAt")).isTrue();
        assertThat(noTsNode.path("occurredAt").isNull()).isTrue();
        assertThat(noTsNode.path("sequence").asString()).isEqualTo("0");
        assertThat(noTsNode.path("uptimeMs").asString()).isEqualTo("0");

        // 非法参数拦截：负数、前导零、非法级别、非法组件名、空白正文、UTF-8 超 1024 字节正文
        assertThatThrownBy(() -> DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(-1L, 0L, ts, "INFO", "mqtt", "ok"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(0L, -5L, ts, "INFO", "mqtt", "ok"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceProvisioningDtos.DeviceRuntimeLogEntry("01", "10", ts, "INFO", "mqtt", "ok"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(1L, 10L, ts, "TRACE", "mqtt", "ok"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(1L, 10L, ts, "INFO", "-bad", "ok"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(1L, 10L, ts, "INFO", "mqtt", "   "))
                .isInstanceOf(IllegalArgumentException.class);
        String over1024Utf8Bytes = "中".repeat(342); // 342 * 3 = 1026 UTF-8 bytes
        assertThatThrownBy(() -> DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(1L, 10L, ts, "INFO", "mqtt", over1024Utf8Bytes))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
