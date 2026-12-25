package io.thingslink.sdk.examples;

import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 真后端黑盒端到端联调环境变量加载与安全校验器（测试作用域辅助类）。
 */
final class LiveE2EEnvironment {

    static final String ENV_BASE_URL = "THINGSLINK_E2E_BASE_URL";
    static final String ENV_API_KEY = "THINGSLINK_E2E_API_KEY";
    static final String ENV_PROJECT_KEY = "THINGSLINK_E2E_PROJECT_KEY";
    static final String ENV_ALLOW_INSECURE_LOOPBACK = "THINGSLINK_E2E_ALLOW_INSECURE_LOOPBACK";
    static final String ENV_MQTT_BROKER_OVERRIDE = "THINGSLINK_E2E_MQTT_BROKER_OVERRIDE";
    static final String ENV_APP_MQTT_BROKER_OVERRIDE = "THINGSLINK_E2E_APP_MQTT_BROKER_OVERRIDE";
    static final String ENV_ALLOW_PLAIN_MQTT = "THINGSLINK_E2E_ALLOW_PLAIN_MQTT";
    static final String ENV_FREE_API_KEY = "THINGSLINK_E2E_FREE_API_KEY";
    static final String ENV_PAUSED_API_KEY = "THINGSLINK_E2E_PAUSED_API_KEY";
    static final String ENV_SUBSET_API_KEY = "THINGSLINK_E2E_SUBSET_API_KEY";
    static final String ENV_SUBSET_ALLOWED_DEVICE_ID = "THINGSLINK_E2E_SUBSET_ALLOWED_DEVICE_ID";
    static final String ENV_SUBSET_OUTSIDE_DEVICE_ID = "THINGSLINK_E2E_SUBSET_OUTSIDE_DEVICE_ID";
    static final String ENV_QUOTA_FULL_API_KEY = "THINGSLINK_E2E_QUOTA_FULL_API_KEY";
    static final String ENV_OTHER_PROJECT_API_KEY = "THINGSLINK_E2E_OTHER_PROJECT_API_KEY";
    static final String ENV_PRODUCT_IDENTIFIER = "THINGSLINK_E2E_PRODUCT_IDENTIFIER";
    static final String ENV_PROJECT_KEY_SECRET = "THINGSLINK_E2E_PROJECT_KEY_SECRET";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final String baseUrl;
    private final String apiKey;
    private final String projectKey;
    private final boolean allowInsecureLoopback;
    private final String mqttBrokerOverride;
    private final String appMqttBrokerOverride;
    private final boolean allowPlainMqtt;
    private final String freeApiKey;
    private final String pausedApiKey;
    private final String subsetApiKey;
    private final UUID subsetAllowedDeviceId;
    private final UUID subsetOutsideDeviceId;
    private final String quotaFullApiKey;
    private final String otherProjectApiKey;
    private final String productIdentifier;
    private final String projectKeySecret;
    private final String runPrefix;

    private LiveE2EEnvironment(
            String baseUrl,
            String apiKey,
            String projectKey,
            boolean allowInsecureLoopback,
            String mqttBrokerOverride,
            String appMqttBrokerOverride,
            boolean allowPlainMqtt,
            String freeApiKey,
            String pausedApiKey,
            String subsetApiKey,
            UUID subsetAllowedDeviceId,
            UUID subsetOutsideDeviceId,
            String quotaFullApiKey,
            String otherProjectApiKey,
            String productIdentifier,
            String projectKeySecret,
            String runPrefix) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.projectKey = projectKey;
        this.allowInsecureLoopback = allowInsecureLoopback;
        this.mqttBrokerOverride = mqttBrokerOverride;
        this.appMqttBrokerOverride = appMqttBrokerOverride;
        this.allowPlainMqtt = allowPlainMqtt;
        this.freeApiKey = freeApiKey;
        this.pausedApiKey = pausedApiKey;
        this.subsetApiKey = subsetApiKey;
        this.subsetAllowedDeviceId = subsetAllowedDeviceId;
        this.subsetOutsideDeviceId = subsetOutsideDeviceId;
        this.quotaFullApiKey = quotaFullApiKey;
        this.otherProjectApiKey = otherProjectApiKey;
        this.productIdentifier = productIdentifier;
        this.projectKeySecret = projectKeySecret;
        this.runPrefix = runPrefix;
    }

    static LiveE2EEnvironment fromSystemEnv() {
        return fromMap(System.getenv());
    }

    static LiveE2EEnvironment fromMap(Map<String, String> rawEnv) {
        Objects.requireNonNull(rawEnv, "环境变量映射不能为空");
        String baseUrl = trimToNull(rawEnv.get(ENV_BASE_URL));
        String apiKey = trimToNull(rawEnv.get(ENV_API_KEY));
        String projectKey = trimToNull(rawEnv.get(ENV_PROJECT_KEY));
        boolean allowInsecureLoopback = parseBoolean(rawEnv.get(ENV_ALLOW_INSECURE_LOOPBACK));
        String mqttBrokerOverride = trimToNull(rawEnv.get(ENV_MQTT_BROKER_OVERRIDE));
        String appMqttBrokerOverride = trimToNull(rawEnv.get(ENV_APP_MQTT_BROKER_OVERRIDE));
        boolean allowPlainMqtt = parseBoolean(rawEnv.get(ENV_ALLOW_PLAIN_MQTT));
        String freeApiKey = trimToNull(rawEnv.get(ENV_FREE_API_KEY));
        String pausedApiKey = trimToNull(rawEnv.get(ENV_PAUSED_API_KEY));
        String subsetApiKey = trimToNull(rawEnv.get(ENV_SUBSET_API_KEY));
        UUID subsetAllowedDeviceId = parseOptionalUuid(
                trimToNull(rawEnv.get(ENV_SUBSET_ALLOWED_DEVICE_ID)), ENV_SUBSET_ALLOWED_DEVICE_ID);
        UUID subsetOutsideDeviceId = parseOptionalUuid(
                trimToNull(rawEnv.get(ENV_SUBSET_OUTSIDE_DEVICE_ID)), ENV_SUBSET_OUTSIDE_DEVICE_ID);
        String quotaFullApiKey = trimToNull(rawEnv.get(ENV_QUOTA_FULL_API_KEY));
        String otherProjectApiKey = trimToNull(rawEnv.get(ENV_OTHER_PROJECT_API_KEY));
        String productIdentifier = trimToNull(rawEnv.get(ENV_PRODUCT_IDENTIFIER));
        String projectKeySecret = trimToNull(rawEnv.get(ENV_PROJECT_KEY_SECRET));

        if (baseUrl != null) {
            validateHttpBaseUrl(baseUrl, allowInsecureLoopback);
        }
        if (projectKey != null) {
            UuidV7Generator.requireProtocolKey(projectKey, ENV_PROJECT_KEY);
        }
        if (mqttBrokerOverride != null) {
            mqttBrokerOverride = validateMqttUri(mqttBrokerOverride, allowPlainMqtt, ENV_MQTT_BROKER_OVERRIDE);
        }
        if (appMqttBrokerOverride != null) {
            appMqttBrokerOverride = validateMqttUri(appMqttBrokerOverride, allowPlainMqtt, ENV_APP_MQTT_BROKER_OVERRIDE);
        }

        return new LiveE2EEnvironment(
                baseUrl,
                apiKey,
                projectKey,
                allowInsecureLoopback,
                mqttBrokerOverride,
                appMqttBrokerOverride,
                allowPlainMqtt,
                freeApiKey,
                pausedApiKey,
                subsetApiKey,
                subsetAllowedDeviceId,
                subsetOutsideDeviceId,
                quotaFullApiKey,
                otherProjectApiKey,
                productIdentifier,
                projectKeySecret,
                generateUniqueRunPrefix());
    }

    static String generateUniqueRunPrefix() {
        byte[] bytes = new byte[4];
        SECURE_RANDOM.nextBytes(bytes);
        return "e2e_" + HexFormat.of().formatHex(bytes);
    }

    boolean hasBaseUrl() {
        return baseUrl != null;
    }

    boolean isPrimaryConfigured() {
        return baseUrl != null && apiKey != null && projectKey != null;
    }

    String missingPrimaryReason() {
        List<String> missing = new ArrayList<>();
        if (baseUrl == null) {
            missing.add(ENV_BASE_URL);
        }
        if (apiKey == null) {
            missing.add(ENV_API_KEY);
        }
        if (projectKey == null) {
            missing.add(ENV_PROJECT_KEY);
        }
        return "未配置真后端联调必填环境变量，自动跳过: " + String.join(", ", missing);
    }

    boolean hasAnyCommercialOrSubsetKey() {
        return freeApiKey != null
                || pausedApiKey != null
                || subsetApiKey != null
                || quotaFullApiKey != null
                || otherProjectApiKey != null;
    }

    String baseUrl() {
        return baseUrl;
    }

    String apiKey() {
        return apiKey;
    }

    String projectKey() {
        return projectKey;
    }

    boolean allowInsecureLoopback() {
        return allowInsecureLoopback;
    }

    String mqttBrokerOverride() {
        return mqttBrokerOverride;
    }

    String appMqttBrokerOverride() {
        return appMqttBrokerOverride;
    }

    boolean allowPlainMqtt() {
        return allowPlainMqtt;
    }

    Optional<String> freeApiKey() {
        return Optional.ofNullable(freeApiKey);
    }

    Optional<String> pausedApiKey() {
        return Optional.ofNullable(pausedApiKey);
    }

    Optional<String> subsetApiKey() {
        return Optional.ofNullable(subsetApiKey);
    }

    Optional<UUID> subsetAllowedDeviceId() {
        return Optional.ofNullable(subsetAllowedDeviceId);
    }

    Optional<UUID> subsetOutsideDeviceId() {
        return Optional.ofNullable(subsetOutsideDeviceId);
    }

    Optional<String> quotaFullApiKey() {
        return Optional.ofNullable(quotaFullApiKey);
    }

    Optional<String> otherProjectApiKey() {
        return Optional.ofNullable(otherProjectApiKey);
    }

    Optional<String> productIdentifier() {
        return Optional.ofNullable(productIdentifier);
    }

    Optional<String> projectKeySecret() {
        return Optional.ofNullable(projectKeySecret);
    }

    String runPrefix() {
        return runPrefix;
    }

    ThingsLinkClientConfig primaryClientConfig() {
        return clientConfigForKey(apiKey);
    }

    ThingsLinkClientConfig clientConfigForKey(String targetApiKey) {
        Objects.requireNonNull(baseUrl, ENV_BASE_URL + " 不能为空");
        Objects.requireNonNull(targetApiKey, "API Key 不能为空");
        return ThingsLinkClientConfig.builder()
                .baseUrl(baseUrl)
                .apiKey(targetApiKey)
                .allowInsecureLoopback(allowInsecureLoopback)
                .connectTimeout(Duration.ofSeconds(10))
                .requestTimeout(Duration.ofSeconds(30))
                .maxReadRetries(2)
                .build();
    }

    String resolveDeviceBrokerUri(OpenDeviceDtos.DeviceConnectionAccess access) {
        if (mqttBrokerOverride != null) {
            return mqttBrokerOverride;
        }
        if (access != null) {
            if (access.mqttTls() != null && !access.mqttTls().isBlank()) {
                return validateMqttUri(access.mqttTls().trim(), allowPlainMqtt, "mqttTls");
            }
            if (access.mqttWss() != null && !access.mqttWss().isBlank()) {
                return validateMqttUri(access.mqttWss().trim(), allowPlainMqtt, "mqttWss");
            }
            if (allowPlainMqtt && access.mqtt() != null && !access.mqtt().isBlank()) {
                return validateMqttUri(access.mqtt().trim(), true, "mqtt");
            }
        }
        throw new IllegalStateException("服务端未返回可用的设备 MQTT 接入地址，且未配置 " + ENV_MQTT_BROKER_OVERRIDE);
    }

    void registerAllSecrets(LiveE2ESecretRedactionScanner scanner) {
        scanner.registerSecret(ENV_API_KEY, apiKey);
        scanner.registerSecret(ENV_FREE_API_KEY, freeApiKey);
        scanner.registerSecret(ENV_PAUSED_API_KEY, pausedApiKey);
        scanner.registerSecret(ENV_SUBSET_API_KEY, subsetApiKey);
        scanner.registerSecret(ENV_QUOTA_FULL_API_KEY, quotaFullApiKey);
        scanner.registerSecret(ENV_OTHER_PROJECT_API_KEY, otherProjectApiKey);
        scanner.registerSecret(ENV_PROJECT_KEY_SECRET, projectKeySecret);
    }

    private static void validateHttpBaseUrl(String rawUrl, boolean allowInsecureLoopback) {
        URI uri = URI.create(rawUrl);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if ("https".equalsIgnoreCase(scheme)) {
            if (host == null || host.isBlank()) {
                throw new IllegalArgumentException(ENV_BASE_URL + " 缺少合法主机名");
            }
            return;
        }
        boolean loopback = "http".equalsIgnoreCase(scheme)
                && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equalsIgnoreCase(host));
        if (allowInsecureLoopback && loopback) {
            return;
        }
        throw new IllegalArgumentException(
                ENV_BASE_URL + " 默认强制使用 HTTPS；仅当显式设置 " + ENV_ALLOW_INSECURE_LOOPBACK + "=true 时才允许本机回环 HTTP");
    }

    private static String validateMqttUri(String rawUri, boolean allowPlainMqtt, String name) {
        int schemeEnd = rawUri.indexOf("://");
        if (schemeEnd <= 0 || schemeEnd + 3 >= rawUri.length()) {
            throw new IllegalArgumentException(name + " 缺少合法协议与主机地址");
        }
        String scheme = rawUri.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String remainder = rawUri.substring(schemeEnd + 3);
        if (remainder.isBlank()) {
            throw new IllegalArgumentException(name + " 缺少合法主机地址");
        }
        return switch (scheme) {
            case "ssl", "mqtts" -> "ssl://" + remainder;
            case "wss" -> "wss://" + remainder;
            case "tcp", "mqtt" -> {
                if (!allowPlainMqtt) {
                    throw new IllegalArgumentException(
                            name + " 默认强制使用 ssl://、mqtts:// 或 wss://；仅当显式设置 "
                                    + ENV_ALLOW_PLAIN_MQTT + "=true 时才允许明文 MQTT");
                }
                yield "tcp://" + remainder;
            }
            case "ws" -> {
                if (!allowPlainMqtt) {
                    throw new IllegalArgumentException(
                            name + " 默认强制使用 ssl://、mqtts:// 或 wss://；仅当显式设置 "
                                    + ENV_ALLOW_PLAIN_MQTT + "=true 时才允许明文 MQTT");
                }
                yield "ws://" + remainder;
            }
            default -> throw new IllegalArgumentException(
                    name + " 默认强制使用 ssl://、mqtts:// 或 wss://；不支持协议: " + scheme + "://");
        };
    }

    private static UUID parseOptionalUuid(String raw, String envName) {
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(envName + " 必须是合法 UUID", invalid);
        }
    }

    private static boolean parseBoolean(String value) {
        return value != null && "true".equalsIgnoreCase(value.trim());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @Override
    public String toString() {
        return "LiveE2EEnvironment[baseUrl=" + baseUrl
                + ", projectKey=" + projectKey
                + ", allowInsecureLoopback=" + allowInsecureLoopback
                + ", allowPlainMqtt=" + allowPlainMqtt
                + ", runPrefix=" + runPrefix
                + ", apiKey=[REDACTED]]";
    }
}
