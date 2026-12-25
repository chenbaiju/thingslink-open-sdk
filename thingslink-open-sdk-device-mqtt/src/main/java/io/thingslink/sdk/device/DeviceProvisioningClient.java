package io.thingslink.sdk.device;

import io.thingslink.sdk.openapi.error.ApiErrorResponse;
import io.thingslink.sdk.openapi.error.ThingsLinkErrorCodes;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 设备侧 HTTPS 动态注册（一型一密）与 {@code Project-Key} 动态取证客户端。
 *
 * <p>严格遵守平台接入指南：默认强制 HTTPS 连接 {@code https://api.thingslink.io}，
 * 遇 HTTP 429 来源限流执行带随机抖动的指数退避，4xx 业务/配额拒绝立即停止自动重试。
 */
public final class DeviceProvisioningClient implements AutoCloseable {

    /** 默认公网 ThingsLink SaaS 入口地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.thingslink.io";

    private final URI baseUri;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final int maxRateLimitRetries;

    /**
     * 构造默认指向 {@code https://api.thingslink.io} 的设备注册客户端。
     */
    public DeviceProvisioningClient() {
        this(DEFAULT_BASE_URL, false, Duration.ofSeconds(10), Duration.ofSeconds(20), 3);
    }

    /**
     * 构造自定义参数的设备注册客户端。
     *
     * @param baseUrl               平台基础地址
     * @param allowInsecureLoopback 测试用：是否允许本机回环明文 HTTP
     * @param connectTimeout        建连超时
     * @param requestTimeout        请求超时
     * @param maxRateLimitRetries   429 限流最大退避重试次数
     */
    public DeviceProvisioningClient(
            String baseUrl,
            boolean allowInsecureLoopback,
            Duration connectTimeout,
            Duration requestTimeout,
            int maxRateLimitRetries) {
        String normalized = Objects.requireNonNull(baseUrl, "baseUrl 不能为空").trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        URI uri = URI.create(normalized);
        boolean isHttps = "https".equalsIgnoreCase(uri.getScheme());
        boolean isLoopback = allowInsecureLoopback
                && "http".equalsIgnoreCase(uri.getScheme())
                && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
        if (!isHttps && !isLoopback) {
            throw new IllegalArgumentException("设备动态注册强制使用 HTTPS");
        }
        this.baseUri = uri;
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout 不能为空");
        this.maxRateLimitRetries = Math.max(0, maxRateLimitRetries);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Objects.requireNonNull(connectTimeout, "connectTimeout 不能为空"))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 一型一密动态注册（{@code POST /api/v1/emqx/register}）。
     *
     * <p>{@code accessToken} 仅本次响应可见，调用方取得后必须立即持久化至安全存储。
     *
     * @param projectKey    项目公开协议键
     * @param productKey    公开产品识别键
     * @param productSecret 一型一密产品密钥（仅用于注册，绝不可作为 MQTT 密码）
     * @param deviceKey     设备协议键
     * @return 包含一次性 {@code accessToken} 的注册结果
     */
    public DeviceProvisioningDtos.DeviceRegistrationResponse registerByProductKey(
            String projectKey,
            String productKey,
            String productSecret,
            String deviceKey) {
        UuidV7Generator.requireProtocolKey(projectKey, "projectKey");
        UuidV7Generator.requireProtocolKey(productKey, "productKey");
        UuidV7Generator.requireProtocolKey(deviceKey, "deviceKey");
        requireSecret(productSecret, "productSecret");
        var req = new DeviceProvisioningDtos.DeviceRegistrationRequest(projectKey, productKey, productSecret, deviceKey);
        return postJson("/api/v1/emqx/register", null, req, DeviceProvisioningDtos.DeviceRegistrationResponse.class);
    }

    /**
     * 按授权产品识别码执行一型一密动态注册（{@code POST /api/v1/emqx/register-by-product-identifier}）。
     *
     * @param projectKey        项目公开协议键
     * @param productIdentifier 授权产品识别码
     * @param productSecret     一型一密产品密钥
     * @param deviceKey         设备协议键
     * @return 包含一次性 {@code accessToken} 的注册结果
     */
    public DeviceProvisioningDtos.DeviceRegistrationResponse registerByProductIdentifier(
            String projectKey,
            String productIdentifier,
            String productSecret,
            String deviceKey) {
        UuidV7Generator.requireProtocolKey(projectKey, "projectKey");
        UuidV7Generator.requireProtocolKey(deviceKey, "deviceKey");
        if (productIdentifier == null || productIdentifier.isBlank()) {
            throw new IllegalArgumentException("productIdentifier 不能为空");
        }
        requireSecret(productSecret, "productSecret");
        var req = new DeviceProvisioningDtos.ProductIdentifierRegistrationRequest(
                projectKey, productIdentifier, productSecret, deviceKey);
        return postJson("/api/v1/emqx/register-by-product-identifier", null, req,
                DeviceProvisioningDtos.DeviceRegistrationResponse.class);
    }

    /**
     * 使用 {@code Project-Key} 执行设备动态取证（{@code POST /device/v1/certificate}）。
     *
     * @param projectKeySecret  项目连接密钥（放入 {@code Project-Key} 请求头）
     * @param deviceKey         设备协议键
     * @param typeKey           设备类型键（与 {@code productIdentifier} 互斥，可空）
     * @param productIdentifier 已授权产品识别码（与 {@code typeKey} 互斥，可空）
     * @return 平台动态取证结果
     */
    public DeviceProvisioningDtos.DeviceCertificateResponse fetchCertificate(
            String projectKeySecret,
            String deviceKey,
            String typeKey,
            String productIdentifier) {
        if (projectKeySecret == null || projectKeySecret.isBlank()) {
            throw new IllegalArgumentException("Project-Key 请求头不能为空");
        }
        UuidV7Generator.requireProtocolKey(deviceKey, "deviceKey");
        if (typeKey != null && !typeKey.isBlank() && productIdentifier != null && !productIdentifier.isBlank()) {
            throw new IllegalArgumentException("typeKey 与 productIdentifier 必须互斥");
        }
        var req = new DeviceProvisioningDtos.DeviceCertificateRequest(deviceKey, typeKey, productIdentifier);
        return postJson("/device/v1/certificate", projectKeySecret, req,
                DeviceProvisioningDtos.DeviceCertificateResponse.class);
    }

    private <T> T postJson(String path, String projectKeyHeader, Object bodyObj, Class<T> responseType) {
        byte[] payload = ThingsLinkJson.toJsonBytes(bodyObj);
        URI uri = URI.create(baseUri + path);
        int maxAttempts = 1 + maxRateLimitRetries;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
            if (projectKeyHeader != null) {
                reqBuilder.header("Project-Key", projectKeyHeader);
            }
            try {
                HttpResponse<byte[]> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
                int status = resp.statusCode();
                if (status >= 200 && status < 300) {
                    return ThingsLinkJson.fromJsonBytes(resp.body(), responseType);
                }
                DeviceProvisioningException provisioningException = buildProvisioningException(status, resp.body());
                if (provisioningException.retryable() && attempt < maxAttempts) {
                    long baseMs = 500L * (1L << Math.min(attempt - 1, 4));
                    long jitterMs = ThreadLocalRandom.current().nextLong(50, 250);
                    Thread.sleep(baseMs + jitterMs);
                    continue;
                }
                throw provisioningException;
            } catch (IOException ex) {
                if (attempt < maxAttempts) {
                    try {
                        Thread.sleep(500L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("设备动态注册/取证重试等待被线程中断", ie);
                    }
                    continue;
                }
                throw new IllegalStateException("设备动态注册/取证网络异常: " + ex.getMessage(), ex);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("设备动态注册/取证请求被线程中断", ie);
            }
        }
        throw new IllegalStateException("设备动态注册/取证超过最大尝试次数");
    }

    private static DeviceProvisioningException buildProvisioningException(int status, byte[] body) {
        Integer errorCode = null;
        String serverMessage = null;
        String traceId = null;

        if (body != null && body.length > 0) {
            try {
                JsonNode root = ThingsLinkJson.readTree(body);
                if (root != null && root.isObject()) {
                    // 优先解析 /device/v1/certificate 的 DeviceCertificateResponse（errcode + message）
                    if (root.has("errcode") && root.path("errcode").isIntegralNumber()) {
                        DeviceProvisioningDtos.DeviceCertificateResponse certResp =
                                ThingsLinkJson.fromJsonBytes(body, DeviceProvisioningDtos.DeviceCertificateResponse.class);
                        errorCode = certResp.errcode();
                        serverMessage = certResp.message();
                    } else if (root.has("code") && root.path("code").isIntegralNumber()) {
                        // 其次解析平台统一错误格式 ApiErrorResponse（code + message + traceId）
                        ApiErrorResponse apiError = ThingsLinkJson.fromJsonBytes(body, ApiErrorResponse.class);
                        errorCode = apiError.code();
                        serverMessage = apiError.message();
                        traceId = apiError.traceId();
                    } else if (root.path("message").isString()) {
                        serverMessage = root.path("message").asString();
                    }
                }
            } catch (RuntimeException ignored) {
                // 非 JSON 错误正文降级为通用 HTTP 状态说明，严禁拼接任何请求凭据
            }
        }

        if (serverMessage == null || serverMessage.isBlank()) {
            serverMessage = "HTTP " + status + " 错误响应";
        }
        // 仅对限流型 429（显式排除 30035 设备数量硬配额上限）与 5xx 允许退避重试
        boolean retryable = (status == 429 && !Objects.equals(errorCode, ThingsLinkErrorCodes.DEVICE_QUOTA_EXCEEDED))
                || status >= 500;
        return new DeviceProvisioningException(status, errorCode, serverMessage, traceId, retryable);
    }

    private static void requireSecret(String secret, String name) {
        if (secret == null || secret.length() < 32 || secret.length() > 512) {
            throw new IllegalArgumentException(name + " 长度必须在 32..512 字符之间");
        }
    }

    /**
     * 关闭底层 HTTP 客户端。
     */
    @Override
    public void close() {
        httpClient.close();
    }
}
