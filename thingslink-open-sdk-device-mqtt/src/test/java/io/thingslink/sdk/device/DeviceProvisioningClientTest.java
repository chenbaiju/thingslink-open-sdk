package io.thingslink.sdk.device;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link DeviceProvisioningClient} 一型一密动态注册、429 指数退避、400 立即停试与
 * {@code Project-Key} 动态取证本地回环 HTTP 测试。
 */
class DeviceProvisioningClientTest {

    private static final String PRODUCT_SECRET_32 = "0123456789abcdef0123456789abcdef";

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void enforcesHttpsOutsideExplicitLoopbackOptIn() {
        assertThatThrownBy(() -> new DeviceProvisioningClient(
                "http://api.thingslink.io", false, Duration.ofSeconds(3), Duration.ofSeconds(5), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeviceProvisioningClient(
                "http://127.0.0.1:8080", false, Duration.ofSeconds(3), Duration.ofSeconds(5), 2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void registersByProductKeyWith201Retries429WithExponentialBackoffAndStopsImmediatelyOn400() {
        UUID dev1 = UuidV7Generator.generate();
        UUID devRetry = UuidV7Generator.generate();
        String token64 = "a".repeat(64);
        AtomicInteger retryAttempts = new AtomicInteger();
        AtomicInteger badReqAttempts = new AtomicInteger();

        server.createContext("/api/v1/emqx/register", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            String deviceKey = req.path("deviceKey").asString();
            assertThat(req.path("projectKey").asString()).isEqualTo("proj01");
            assertThat(req.path("productKey").asString()).isEqualTo("meter_v1");
            assertThat(req.path("productSecret").asString()).isEqualTo(PRODUCT_SECRET_32);

            if ("meter_201".equals(deviceKey)) {
                sendJson(exchange, 201,
                        "{\"deviceId\":\"" + dev1 + "\",\"deviceKey\":\"meter_201\",\"accessToken\":\"" + token64 + "\"}");
            } else if ("meter_429".equals(deviceKey)) {
                int attempt = retryAttempts.incrementAndGet();
                if (attempt <= 2) {
                    sendJson(exchange, 429, "{\"code\":10029,\"message\":\"rate limited\"}");
                } else {
                    sendJson(exchange, 201,
                            "{\"deviceId\":\"" + devRetry + "\",\"deviceKey\":\"meter_429\",\"accessToken\":\"" + token64 + "\"}");
                }
            } else {
                badReqAttempts.incrementAndGet();
                sendJson(exchange, 400,
                        "{\"code\":10001,\"message\":\"invalid deviceKey\",\"traceId\":\"tr-1\",\"details\":[]}");
            }
        });

        try (DeviceProvisioningClient client = newLoopbackClient(2)) {
            // 1. 201 正常注册成功
            DeviceProvisioningDtos.DeviceRegistrationResponse created = client.registerByProductKey(
                    "proj01", "meter_v1", PRODUCT_SECRET_32, "meter_201");
            assertThat(created.deviceId()).isEqualTo(dev1);
            assertThat(created.deviceKey()).isEqualTo("meter_201");
            assertThat(created.accessToken()).isEqualTo(token64);
            assertThat(created.toString()).doesNotContain(token64);

            // 2. 429 执行指数退避重试（500ms+ 与 1000ms+），第 3 次成功
            long startNs = System.nanoTime();
            DeviceProvisioningDtos.DeviceRegistrationResponse recovered = client.registerByProductKey(
                    "proj01", "meter_v1", PRODUCT_SECRET_32, "meter_429");
            long elapsedMs = Duration.ofNanos(System.nanoTime() - startNs).toMillis();
            assertThat(recovered.deviceId()).isEqualTo(devRetry);
            assertThat(retryAttempts.get()).isEqualTo(3);
            assertThat(elapsedMs).isGreaterThanOrEqualTo(1_000L);

            // 3. 400 参数/业务拒绝立即停试（仅发送 1 次请求）并抛出结构化 DeviceProvisioningException
            assertThatThrownBy(() -> client.registerByProductKey(
                    "proj01", "meter_v1", PRODUCT_SECRET_32, "meter_400"))
                    .isInstanceOf(DeviceProvisioningException.class)
                    .satisfies(ex -> {
                        DeviceProvisioningException pe = (DeviceProvisioningException) ex;
                        assertThat(pe.httpStatus()).isEqualTo(400);
                        assertThat(pe.errorCode()).isEqualTo(10001);
                        assertThat(pe.serverMessage()).isEqualTo("invalid deviceKey");
                        assertThat(pe.traceId()).isEqualTo("tr-1");
                        assertThat(pe.retryable()).isFalse();
                        assertThat(pe.getMessage()).doesNotContain(PRODUCT_SECRET_32);
                    });
            assertThat(badReqAttempts.get()).isEqualTo(1);
        }
    }

    @Test
    void parsesStructuredExceptionAndShortCircuits429QuotaLimit30035WithoutRetry() {
        AtomicInteger cert409Attempts = new AtomicInteger();
        AtomicInteger certQuota429Attempts = new AtomicInteger();
        AtomicInteger certRateLimit429Attempts = new AtomicInteger();
        AtomicInteger regQuota429Attempts = new AtomicInteger();

        server.createContext("/device/v1/certificate", exchange -> {
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            String deviceKey = req.path("device_key").asString();
            if ("dev_conflict_409".equals(deviceKey)) {
                cert409Attempts.incrementAndGet();
                sendJson(exchange, 409,
                        "{\"result\":0,\"message\":\"device limit reached\",\"errcode\":30035}");
            } else if ("dev_quota_429".equals(deviceKey)) {
                certQuota429Attempts.incrementAndGet();
                sendJson(exchange, 429,
                        "{\"result\":0,\"message\":\"device limit reached\",\"errcode\":30035}");
            } else {
                certRateLimit429Attempts.incrementAndGet();
                sendJson(exchange, 429,
                        "{\"result\":0,\"message\":\"too many requests\",\"errcode\":10029}");
            }
        });

        server.createContext("/api/v1/emqx/register", exchange -> {
            regQuota429Attempts.incrementAndGet();
            sendJson(exchange, 429,
                    "{\"code\":30035,\"message\":\"device quota exceeded\",\"traceId\":\"tr-quota\",\"details\":[]}");
        });

        String secretProjectKey = "super_secret_project_key_do_not_leak";
        // 即使允许最多 2 次重试，遇 HTTP 429 + 30035 硬配额上限也必须短路停试（仅发送 1 次请求）
        try (DeviceProvisioningClient retryingClient = newLoopbackClient(2)) {
            assertThatThrownBy(() -> retryingClient.fetchCertificate(
                    secretProjectKey, "dev_conflict_409", "smart_meter", null))
                    .isInstanceOf(DeviceProvisioningException.class)
                    .satisfies(ex -> {
                        DeviceProvisioningException pe = (DeviceProvisioningException) ex;
                        assertThat(pe.httpStatus()).isEqualTo(409);
                        assertThat(pe.errorCode()).isEqualTo(30035);
                        assertThat(pe.serverMessage()).isEqualTo("device limit reached");
                        assertThat(pe.traceId()).isNull();
                        assertThat(pe.retryable()).isFalse();
                        assertThat(pe.getMessage()).doesNotContain(secretProjectKey);
                    });
            assertThat(cert409Attempts.get()).isEqualTo(1);

            assertThatThrownBy(() -> retryingClient.fetchCertificate(
                    secretProjectKey, "dev_quota_429", "smart_meter", null))
                    .isInstanceOf(DeviceProvisioningException.class)
                    .satisfies(ex -> {
                        DeviceProvisioningException pe = (DeviceProvisioningException) ex;
                        assertThat(pe.httpStatus()).isEqualTo(429);
                        assertThat(pe.errorCode()).isEqualTo(30035);
                        assertThat(pe.serverMessage()).isEqualTo("device limit reached");
                        assertThat(pe.retryable()).isFalse();
                        assertThat(pe.getMessage()).doesNotContain(secretProjectKey);
                    });
            assertThat(certQuota429Attempts.get()).isEqualTo(1);

            assertThatThrownBy(() -> retryingClient.registerByProductKey(
                    "proj01", "meter_v1", PRODUCT_SECRET_32, "dev_reg_quota_429"))
                    .isInstanceOf(DeviceProvisioningException.class)
                    .satisfies(ex -> {
                        DeviceProvisioningException pe = (DeviceProvisioningException) ex;
                        assertThat(pe.httpStatus()).isEqualTo(429);
                        assertThat(pe.errorCode()).isEqualTo(30035);
                        assertThat(pe.serverMessage()).isEqualTo("device quota exceeded");
                        assertThat(pe.traceId()).isEqualTo("tr-quota");
                        assertThat(pe.retryable()).isFalse();
                        assertThat(pe.getMessage()).doesNotContain(PRODUCT_SECRET_32);
                    });
            assertThat(regQuota429Attempts.get()).isEqualTo(1);
        }

        // 对照校验：HTTP 429 携带限流码 10029（非 30035）在耗尽重试后仍保持 retryable=true
        try (DeviceProvisioningClient noRetryClient = newLoopbackClient(0)) {
            assertThatThrownBy(() -> noRetryClient.fetchCertificate(
                    secretProjectKey, "dev_rate_429", "smart_meter", null))
                    .isInstanceOf(DeviceProvisioningException.class)
                    .satisfies(ex -> {
                        DeviceProvisioningException pe = (DeviceProvisioningException) ex;
                        assertThat(pe.httpStatus()).isEqualTo(429);
                        assertThat(pe.errorCode()).isEqualTo(10029);
                        assertThat(pe.retryable()).isTrue();
                    });
            assertThat(certRateLimit429Attempts.get()).isEqualTo(1);
        }
    }

    @Test
    void registersByProductIdentifierAndFetchesCertificateWithProjectKeyHeaderAndMutualExclusionGuard() {
        UUID regDevId = UuidV7Generator.generate();
        UUID certDevId1 = UuidV7Generator.generate();
        UUID certDevId2 = UuidV7Generator.generate();
        String token64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        AtomicInteger certHits = new AtomicInteger();

        server.createContext("/api/v1/emqx/register-by-product-identifier", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(req.path("projectKey").asString()).isEqualTo("proj01");
            assertThat(req.path("productIdentifier").asString()).isEqualTo("vendor.meter-a");
            assertThat(req.path("productSecret").asString()).isEqualTo(PRODUCT_SECRET_32);
            assertThat(req.path("deviceKey").asString()).isEqualTo("meter_pid_01");
            sendJson(exchange, 201,
                    "{\"deviceId\":\"" + regDevId + "\",\"deviceKey\":\"meter_pid_01\",\"accessToken\":\"" + token64 + "\"}");
        });

        server.createContext("/device/v1/certificate", exchange -> {
            certHits.incrementAndGet();
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestHeaders().getFirst("Project-Key")).isEqualTo("proj_secret_header_value");
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(req.has("device_key")).isTrue();
            assertThat(req.has("deviceKey")).isFalse();

            if (req.has("type_key")) {
                assertThat(req.path("type_key").asString()).isEqualTo("smart_meter");
                assertThat(req.has("product_identifier")).isFalse();
                sendJson(exchange, 200, """
                        {"result":1,"message":"ok","device":{
                          "id":"%s","name":"Meter-Type","access_token":"%s","protocol_device_key":"cert_dev_1"}}
                        """.formatted(certDevId1, token64));
            } else {
                assertThat(req.path("product_identifier").asString()).isEqualTo("vendor.meter-a");
                assertThat(req.has("type_key")).isFalse();
                sendJson(exchange, 200, """
                        {"result":1,"message":"ok","device":{
                          "id":"%s","name":"Meter-PID","access_token":"%s","protocol_device_key":"cert_dev_2"}}
                        """.formatted(certDevId2, token64));
            }
        });

        try (DeviceProvisioningClient client = newLoopbackClient(1)) {
            // 1. 按 productIdentifier 动态注册
            var byPid = client.registerByProductIdentifier(
                    "proj01", "vendor.meter-a", PRODUCT_SECRET_32, "meter_pid_01");
            assertThat(byPid.deviceId()).isEqualTo(regDevId);
            assertThat(byPid.accessToken()).isEqualTo(token64);

            // 2. typeKey 与 productIdentifier 同时填写时本地互斥拦截（零网络请求）
            assertThatThrownBy(() -> client.fetchCertificate(
                    "proj_secret_header_value", "cert_dev_conflict", "smart_meter", "vendor.meter-a"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("互斥");
            assertThat(certHits.get()).isZero();

            // 3. 空 Project-Key 与短 productSecret 本地校验拒绝
            assertThatThrownBy(() -> client.fetchCertificate(" ", "cert_dev_1", "smart_meter", null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.registerByProductKey("proj01", "meter_v1", "too-short", "meter_01"))
                    .isInstanceOf(IllegalArgumentException.class);

            // 4. 仅传 typeKey 动态取证（带 Project-Key 头与蛇形 JSON）
            var certByType = client.fetchCertificate(
                    "proj_secret_header_value", "cert_dev_1", "smart_meter", null);
            assertThat(certByType.isSuccess()).isTrue();
            assertThat(certByType.device().id()).isEqualTo(certDevId1);
            assertThat(certByType.device().accessToken()).isEqualTo(token64);
            assertThat(certByType.device().protocolDeviceKey()).isEqualTo("cert_dev_1");

            // 5. 仅传 productIdentifier 动态取证
            var certByPid = client.fetchCertificate(
                    "proj_secret_header_value", "cert_dev_2", null, "vendor.meter-a");
            assertThat(certByPid.isSuccess()).isTrue();
            assertThat(certByPid.device().id()).isEqualTo(certDevId2);
            assertThat(certByPid.device().protocolDeviceKey()).isEqualTo("cert_dev_2");
            assertThat(certHits.get()).isEqualTo(2);
        }
    }

    private DeviceProvisioningClient newLoopbackClient(int maxRetries) {
        return new DeviceProvisioningClient(
                baseUrl, true, Duration.ofSeconds(3), Duration.ofSeconds(5), maxRetries);
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }
}
