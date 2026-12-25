package io.thingslink.sdk.examples;

import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.model.ThingModelDtos;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link LiveE2EEnvironment} 与 {@link LiveE2ESecretRedactionScanner} 自检单元测试（默认构建必跑）。
 */
class LiveE2EEnvironmentTest {

    @Test
    void parsesRequiredAndOptionalEnvVarsAndDetectsMissingPrimaryConfig() {
        LiveE2EEnvironment empty = LiveE2EEnvironment.fromMap(Map.of());
        assertThat(empty.isPrimaryConfigured()).isFalse();
        assertThat(empty.hasBaseUrl()).isFalse();
        assertThat(empty.hasAnyCommercialOrSubsetKey()).isFalse();
        assertThat(empty.missingPrimaryReason())
                .contains(LiveE2EEnvironment.ENV_BASE_URL)
                .contains(LiveE2EEnvironment.ENV_API_KEY)
                .contains(LiveE2EEnvironment.ENV_PROJECT_KEY);
        assertThat(empty.freeApiKey()).isEmpty();
        assertThat(empty.pausedApiKey()).isEmpty();
        assertThat(empty.subsetApiKey()).isEmpty();
        assertThat(empty.subsetAllowedDeviceId()).isEmpty();
        assertThat(empty.subsetOutsideDeviceId()).isEmpty();
        assertThat(empty.quotaFullApiKey()).isEmpty();
        assertThat(empty.otherProjectApiKey()).isEmpty();
        assertThat(empty.productIdentifier()).isEmpty();
        assertThat(empty.projectKeySecret()).isEmpty();

        UUID allowedId = UuidV7Generator.generate();
        UUID outsideId = UuidV7Generator.generate();
        Map<String, String> fullEnv = new HashMap<>();
        fullEnv.put(LiveE2EEnvironment.ENV_BASE_URL, "https://api.thingslink.io");
        fullEnv.put(LiveE2EEnvironment.ENV_API_KEY, "tl_live_primary_secret_001");
        fullEnv.put(LiveE2EEnvironment.ENV_PROJECT_KEY, "proj_live_01");
        fullEnv.put(LiveE2EEnvironment.ENV_MQTT_BROKER_OVERRIDE, "ssl://mqtt.thingslink.io:8883");
        fullEnv.put(LiveE2EEnvironment.ENV_APP_MQTT_BROKER_OVERRIDE, "wss://mqtt-app.thingslink.io/mqtt");
        fullEnv.put(LiveE2EEnvironment.ENV_FREE_API_KEY, "tl_live_free_secret_002");
        fullEnv.put(LiveE2EEnvironment.ENV_PAUSED_API_KEY, "tl_live_paused_secret_003");
        fullEnv.put(LiveE2EEnvironment.ENV_SUBSET_API_KEY, "tl_live_subset_secret_004");
        fullEnv.put(LiveE2EEnvironment.ENV_SUBSET_ALLOWED_DEVICE_ID, allowedId.toString());
        fullEnv.put(LiveE2EEnvironment.ENV_SUBSET_OUTSIDE_DEVICE_ID, outsideId.toString());
        fullEnv.put(LiveE2EEnvironment.ENV_QUOTA_FULL_API_KEY, "tl_live_quota_secret_005");
        fullEnv.put(LiveE2EEnvironment.ENV_OTHER_PROJECT_API_KEY, "tl_live_other_proj_secret_006");
        fullEnv.put(LiveE2EEnvironment.ENV_PRODUCT_IDENTIFIER, "vendor.smart-meter-v1");
        fullEnv.put(LiveE2EEnvironment.ENV_PROJECT_KEY_SECRET, "proj_cert_secret_007");

        LiveE2EEnvironment env = LiveE2EEnvironment.fromMap(fullEnv);
        assertThat(env.isPrimaryConfigured()).isTrue();
        assertThat(env.hasAnyCommercialOrSubsetKey()).isTrue();
        assertThat(env.allowInsecureLoopback()).isFalse();
        assertThat(env.allowPlainMqtt()).isFalse();
        assertThat(env.freeApiKey()).contains("tl_live_free_secret_002");
        assertThat(env.pausedApiKey()).contains("tl_live_paused_secret_003");
        assertThat(env.subsetApiKey()).contains("tl_live_subset_secret_004");
        assertThat(env.subsetAllowedDeviceId()).contains(allowedId);
        assertThat(env.subsetOutsideDeviceId()).contains(outsideId);
        assertThat(env.quotaFullApiKey()).contains("tl_live_quota_secret_005");
        assertThat(env.otherProjectApiKey()).contains("tl_live_other_proj_secret_006");
        assertThat(env.productIdentifier()).contains("vendor.smart-meter-v1");
        assertThat(env.projectKeySecret()).contains("proj_cert_secret_007");
        assertThat(env.primaryClientConfig().baseUri().toString()).isEqualTo("https://api.thingslink.io");
        assertThat(env.toString())
                .doesNotContain("tl_live_primary_secret_001")
                .doesNotContain("tl_live_other_proj_secret_006")
                .doesNotContain("proj_cert_secret_007")
                .contains("[REDACTED]");

        // 仅配置跨项目 Key 时也应激活红队门控测试
        LiveE2EEnvironment onlyOtherProject = LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_BASE_URL, "https://api.thingslink.io",
                LiveE2EEnvironment.ENV_OTHER_PROJECT_API_KEY, "tl_live_other_only_key"));
        assertThat(onlyOtherProject.hasAnyCommercialOrSubsetKey()).isTrue();

        // 新增敏感环境变量均注册到脱敏扫描器
        LiveE2ESecretRedactionScanner scanner = new LiveE2ESecretRedactionScanner();
        env.registerAllSecrets(scanner);
        assertThat(scanner.findLeakedSecretLabels("leak=" + "tl_live_other_proj_secret_006"))
                .containsExactly(LiveE2EEnvironment.ENV_OTHER_PROJECT_API_KEY);
        assertThat(scanner.findLeakedSecretLabels("leak=" + "proj_cert_secret_007"))
                .containsExactly(LiveE2EEnvironment.ENV_PROJECT_KEY_SECRET);
    }

    @Test
    void enforcesHttpsAndSecureMqttUnlessExplicitLoopbackOrPlainSwitchesEnabled() {
        // 非 HTTPS 公网地址默认拒绝
        assertThatThrownBy(() -> LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_BASE_URL, "http://api.thingslink.io")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTPS");

        // 本机回环 HTTP 未开启开关时拒绝，开启后放行
        assertThatThrownBy(() -> LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_BASE_URL, "http://127.0.0.1:8080")))
                .isInstanceOf(IllegalArgumentException.class);

        LiveE2EEnvironment localHttp = LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_BASE_URL, "http://127.0.0.1:8080",
                LiveE2EEnvironment.ENV_ALLOW_INSECURE_LOOPBACK, "true",
                LiveE2EEnvironment.ENV_API_KEY, "tl_local_key",
                LiveE2EEnvironment.ENV_PROJECT_KEY, "proj_local"));
        assertThat(localHttp.isPrimaryConfigured()).isTrue();
        assertThat(localHttp.primaryClientConfig().baseUri().toString()).isEqualTo("http://127.0.0.1:8080");

        // 明文 tcp:// MQTT 未开启允许开关时拒绝，开启后放行
        assertThatThrownBy(() -> LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_MQTT_BROKER_OVERRIDE, "tcp://127.0.0.1:1883")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ssl://");

        LiveE2EEnvironment localMqtt = LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_MQTT_BROKER_OVERRIDE, "tcp://127.0.0.1:1883",
                LiveE2EEnvironment.ENV_ALLOW_PLAIN_MQTT, "true"));
        assertThat(localMqtt.resolveDeviceBrokerUri(null)).isEqualTo("tcp://127.0.0.1:1883");

        // 非法 UUID 立即报错（白名单内/外设备 ID 均校验）
        assertThatThrownBy(() -> LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_SUBSET_OUTSIDE_DEVICE_ID, "not-a-uuid")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_SUBSET_ALLOWED_DEVICE_ID, "not-a-uuid")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizesMqttsAndPlainMqttBrokerUris() {
        // 1. 环境变量覆盖与服务端返回地址中的 mqtts:// 均自动归一化为 ssl://
        LiveE2EEnvironment envWithOverrides = LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_MQTT_BROKER_OVERRIDE, "mqtts://api.thingslink.io:8883",
                LiveE2EEnvironment.ENV_APP_MQTT_BROKER_OVERRIDE, "MQTTS://app.thingslink.io:8883"));
        assertThat(envWithOverrides.mqttBrokerOverride()).isEqualTo("ssl://api.thingslink.io:8883");
        assertThat(envWithOverrides.appMqttBrokerOverride()).isEqualTo("ssl://app.thingslink.io:8883");
        assertThat(envWithOverrides.resolveDeviceBrokerUri(null)).isEqualTo("ssl://api.thingslink.io:8883");

        LiveE2EEnvironment envNoOverride = LiveE2EEnvironment.fromMap(Map.of());
        OpenDeviceDtos.DeviceConnectionAccess tlsAccess = new OpenDeviceDtos.DeviceConnectionAccess(
                UUID.randomUUID(), "tok", "proj_secret",
                "mqtt://127.0.0.1:1883", "mqtts://api.thingslink.io:8883", "wss://api.thingslink.io/mqtt",
                null, null, null);
        assertThat(envNoOverride.resolveDeviceBrokerUri(tlsAccess)).isEqualTo("ssl://api.thingslink.io:8883");

        // 2. 明文 mqtt:// 默认拒绝，开启 ALLOW_PLAIN_MQTT 后归一化为 tcp://
        assertThatThrownBy(() -> LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_MQTT_BROKER_OVERRIDE, "mqtt://127.0.0.1:1883")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ssl://");

        LiveE2EEnvironment envPlain = LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_MQTT_BROKER_OVERRIDE, "mqtt://127.0.0.1:1883",
                LiveE2EEnvironment.ENV_ALLOW_PLAIN_MQTT, "true"));
        assertThat(envPlain.mqttBrokerOverride()).isEqualTo("tcp://127.0.0.1:1883");
        assertThat(envPlain.resolveDeviceBrokerUri(null)).isEqualTo("tcp://127.0.0.1:1883");

        LiveE2EEnvironment envPlainNoOverride = LiveE2EEnvironment.fromMap(Map.of(
                LiveE2EEnvironment.ENV_ALLOW_PLAIN_MQTT, "true"));
        OpenDeviceDtos.DeviceConnectionAccess plainOnlyAccess = new OpenDeviceDtos.DeviceConnectionAccess(
                UUID.randomUUID(), "tok", "proj_secret",
                "mqtt://127.0.0.1:1883", null, null, null, null, null);
        assertThat(envPlainNoOverride.resolveDeviceBrokerUri(plainOnlyAccess)).isEqualTo("tcp://127.0.0.1:1883");
    }

    @Test
    void generatesUniqueProtocolSafeRunPrefixes() {
        String p1 = LiveE2EEnvironment.generateUniqueRunPrefix();
        String p2 = LiveE2EEnvironment.generateUniqueRunPrefix();

        assertThat(p1).matches("^e2e_[0-9a-f]{8}$");
        assertThat(p2).matches("^e2e_[0-9a-f]{8}$");
        assertThat(p1).isNotEqualTo(p2);
        assertThat(UuidV7Generator.requireDeviceTypeKey(p1 + "_meter", "typeKey")).isEqualTo(p1 + "_meter");
        assertThat(UuidV7Generator.requireProtocolKey(p1 + "_dev1", "deviceKey")).isEqualTo(p1 + "_dev1");
    }

    @Test
    void secretRedactionScannerCatchesPlaintextLeaksAndPassesRedactedDtos() {
        LiveE2ESecretRedactionScanner scanner = new LiveE2ESecretRedactionScanner();
        String apiKey = "tl_live_api_key_secret_abc";
        String accessToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String projectSecret = "proj_conn_secret_xyz_999";
        String productSecret = "prod_secret_32_characters_long_0001";
        String viewSecret = "view_secret_password_9876";

        scanner.registerSecret("apiKey", apiKey);
        scanner.registerSecret("accessToken", accessToken);
        scanner.registerSecret("projectSecret", projectSecret);
        scanner.registerSecret("productSecret", productSecret);
        scanner.registerSecret("projectViewSecret", viewSecret);

        // 所有已脱敏 DTO toString 均应通过扫描
        scanner.assertDtoRedacted("connectionAccess", new OpenDeviceDtos.DeviceConnectionAccess(
                UUID.randomUUID(), accessToken, projectSecret,
                null, "ssl://api.thingslink.io:8883", null, null, null, null));
        scanner.assertDtoRedacted("productCred", new ThingModelDtos.ProductCredentialResponse(
                UUID.randomUUID(), "pk_demo", productSecret, false));
        scanner.assertDtoRedacted("regResp", new DeviceProvisioningDtos.DeviceRegistrationResponse(
                UUID.randomUUID(), "dev_01", accessToken));
        scanner.assertDtoRedacted("appCreds", new OpenRealtimeDtos.ApplicationMqttCredentials(
                null, "tl-view-v1:" + UUID.randomUUID(), viewSecret));
        scanner.assertDtoRedacted("ticket", new OpenRealtimeDtos.RealtimeTicketIssued(
                UUID.randomUUID(), viewSecret, Instant.now(),
                OpenRealtimeDtos.RealtimeTicketProtocol.WS, null, null, null, null, "tc-realtime-v1"));
        scanner.recordAndVerifyLog("safeLog", "设备建档成功 [deviceKey=e2e_demo_m1]");

        // 命中明文泄露时必须抛出 AssertionError，且异常文本绝不回显明文凭据本身
        assertThat(scanner.findLeakedSecretLabels("bad log token=" + accessToken))
                .containsExactly("accessToken");
        assertThatThrownBy(() -> scanner.assertNoSecretLeaked("leakedLog", "header=" + apiKey))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("apiKey")
                .hasMessageNotContaining(apiKey);

        RuntimeException nestedLeak = new RuntimeException("outer", new IllegalStateException("secret=" + productSecret));
        assertThatThrownBy(() -> scanner.assertThrowableRedacted("exceptionChain", nestedLeak))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("productSecret")
                .hasMessageNotContaining(productSecret);
    }
}
