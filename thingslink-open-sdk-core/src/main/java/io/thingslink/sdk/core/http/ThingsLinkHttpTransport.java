package io.thingslink.sdk.core.http;

import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.exception.ThingsLinkApiException;
import io.thingslink.sdk.core.exception.ThingsLinkException;
import io.thingslink.sdk.core.exception.ThingsLinkIdempotencyConflictException;
import io.thingslink.sdk.core.exception.ThingsLinkQuotaExceededException;
import io.thingslink.sdk.openapi.error.ApiErrorResponse;
import io.thingslink.sdk.openapi.error.ThingsLinkErrorCodes;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;

/**
 * 基于 JDK 21 {@link HttpClient} 的 ThingsLink 开放 API 受控传输层。
 *
 * <p>核心安全与可靠性不变量：
 * <ul>
 *     <li>仅携带 {@code X-Api-Key} 请求头，严禁携带 {@code Authorization} 或会话 Cookie；</li>
 *     <li>严格限制请求体 {@code <= 256 KiB}、响应体流式读取 {@code <= 4 MiB}，防止内存溢出；</li>
 *     <li>仅对显式标记为只读的请求在 {@code 429}（遵循 {@code Retry-After}）或瞬态网络/503 故障时执行有界重试，
 *     绝不隐式重试非幂等写操作；</li>
 *     <li>自动识别 4 档订阅套餐与预充值按量付费错误码，映射为 {@link ThingsLinkQuotaExceededException}。</li>
 * </ul>
 */
public final class ThingsLinkHttpTransport implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ThingsLinkHttpTransport.class);
    private static final String HEADER_API_KEY = "X-Api-Key";
    private static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String HEADER_RETRY_AFTER = "Retry-After";

    private final ThingsLinkClientConfig config;
    private final HttpClient httpClient;

    /**
     * 使用给定配置构造受控 HTTP 传输器。
     *
     * @param config 客户端配置
     */
    public ThingsLinkHttpTransport(ThingsLinkClientConfig config) {
        this.config = Objects.requireNonNull(config, "客户端配置不能为空");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 发送只读 GET 请求并反序列化响应对象。
     *
     * @param path         以 {@code /} 开头的接口路径
     * @param queryParams  查询参数（可空）
     * @param responseType 响应类型
     * @param <T>          响应泛型
     * @return 反序列化后的响应结果
     */
    public <T> T get(String path, Map<String, String> queryParams, Class<T> responseType) {
        byte[] body = execute("GET", path, queryParams, null, null, true);
        return parseResponse(body, responseType);
    }

    /**
     * 发送只读 POST 查询请求（如当前值/告警查询，允许遵循 {@code Retry-After} 有界退避重试）。
     *
     * @param path         接口路径
     * @param requestBody  请求体对象
     * @param responseType 响应类型
     * @param <T>          响应泛型
     * @return 反序列化后的响应结果
     */
    public <T> T postReadOnly(String path, Object requestBody, Class<T> responseType) {
        byte[] body = execute("POST", path, null, null, requestBody, true);
        return parseResponse(body, responseType);
    }

    /**
     * 发送写操作 POST 请求（严禁隐式盲目重试）。
     *
     * @param path           接口路径
     * @param idempotencyKey 可选幂等键
     * @param requestBody    请求体对象（可空）
     * @param responseType   响应类型（无正文时传 {@code Void.class}）
     * @param <T>            响应泛型
     * @return 反序列化后的响应结果
     */
    public <T> T postWrite(String path, String idempotencyKey, Object requestBody, Class<T> responseType) {
        byte[] body = execute("POST", path, null, idempotencyKey, requestBody, false);
        return parseResponse(body, responseType);
    }

    /**
     * 发送写操作 PUT 请求（严禁隐式盲目重试）。
     *
     * @param path           接口路径
     * @param idempotencyKey 可选幂等键
     * @param requestBody    请求体对象
     * @param responseType   响应类型
     * @param <T>            响应泛型
     * @return 反序列化后的响应结果
     */
    public <T> T putWrite(String path, String idempotencyKey, Object requestBody, Class<T> responseType) {
        byte[] body = execute("PUT", path, null, idempotencyKey, requestBody, false);
        return parseResponse(body, responseType);
    }

    /**
     * 发送写操作 DELETE 请求（严禁隐式盲目重试）。
     *
     * @param path        接口路径
     * @param queryParams 查询参数（可空）
     */
    public void deleteWrite(String path, Map<String, String> queryParams) {
        execute("DELETE", path, queryParams, null, null, false);
    }

    private byte[] execute(
            String method,
            String path,
            Map<String, String> queryParams,
            String idempotencyKey,
            Object requestBody,
            boolean retryableRead) {
        URI targetUri = buildUri(path, queryParams);
        byte[] payloadBytes = null;
        if (requestBody != null) {
            payloadBytes = ThingsLinkJson.toJsonBytes(requestBody);
            if (payloadBytes.length > config.maxRequestBodyBytes()) {
                throw new ThingsLinkException("请求体大小 " + payloadBytes.length
                        + " 字节超过平台限制 " + config.maxRequestBodyBytes() + " 字节");
            }
        }

        int maxAttempts = retryableRead ? (1 + config.maxReadRetries()) : 1;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(targetUri)
                    .timeout(config.requestTimeout())
                    .header(HEADER_API_KEY, config.apiKey())
                    .header("Accept", "application/json");
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                reqBuilder.header(HEADER_IDEMPOTENCY_KEY, idempotencyKey.trim());
            }
            if (payloadBytes != null) {
                reqBuilder.header("Content-Type", "application/json; charset=utf-8");
                reqBuilder.method(method, HttpRequest.BodyPublishers.ofByteArray(payloadBytes));
            } else {
                reqBuilder.method(method, HttpRequest.BodyPublishers.noBody());
            }

            try {
                HttpResponse<InputStream> response = httpClient.send(
                        reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                byte[] responseBytes = readBounded(response.body(), config.maxResponseBodyBytes());

                if (status >= 200 && status < 300) {
                    return responseBytes;
                }

                Duration retryAfter = parseRetryAfter(response.headers().firstValue(HEADER_RETRY_AFTER).orElse(null));
                ThingsLinkApiException apiException = mapApiException(status, responseBytes, retryAfter);

                if (retryableRead && attempt < maxAttempts && shouldRetryStatus(status, apiException)) {
                    Duration backoff = computeBackoff(attempt, retryAfter);
                    log.debug("开放 API 只读请求收到 HTTP {}，按退避策略等待 {}ms 后进行第 {}/{} 次尝试",
                            status, backoff.toMillis(), attempt + 1, maxAttempts);
                    sleepQuietly(backoff);
                    continue;
                }
                throw apiException;
            } catch (IOException ioFailure) {
                if (retryableRead && attempt < maxAttempts) {
                    Duration backoff = computeBackoff(attempt, null);
                    log.debug("开放 API 只读请求发生网络异常，等待 {}ms 后进行第 {}/{} 次尝试: {}",
                            backoff.toMillis(), attempt + 1, maxAttempts, ioFailure.getMessage());
                    sleepQuietly(backoff);
                    continue;
                }
                throw new ThingsLinkException("调用 ThingsLink API 网络失败 (" + method + " " + path + "): "
                        + ioFailure.getMessage(), ioFailure);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ThingsLinkException("调用 ThingsLink API 被线程中断", interrupted);
            }
        }
        throw new ThingsLinkException("调用 ThingsLink API 超过最大尝试次数");
    }

    private URI buildUri(String path, Map<String, String> queryParams) {
        if (path == null || !path.startsWith("/")) {
            throw new IllegalArgumentException("接口路径必须以 / 开头");
        }
        StringBuilder url = new StringBuilder(config.baseUri().toString()).append(path);
        if (queryParams != null && !queryParams.isEmpty()) {
            StringJoiner joiner = new StringJoiner("&");
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                if (entry.getValue() != null) {
                    joiner.add(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)
                            + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
                }
            }
            if (joiner.length() > 0) {
                url.append('?').append(joiner);
            }
        }
        return URI.create(url.toString());
    }

    private byte[] readBounded(InputStream input, int maxBytes) throws IOException {
        if (input == null) {
            return new byte[0];
        }
        try (InputStream stream = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = stream.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new ThingsLinkException("响应体超过客户端安全上限 " + maxBytes + " 字节，已中止读取");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private ThingsLinkApiException mapApiException(int status, byte[] responseBytes, Duration retryAfter) {
        ApiErrorResponse error = tryParseApiError(responseBytes).orElse(null);
        int code = error != null ? error.code() : 0;
        String message = error != null && error.message() != null
                ? error.message()
                : ("HTTP " + status + " 错误响应");
        String traceId = error != null ? error.traceId() : null;
        var details = error != null ? error.details() : java.util.List.<String>of();

        if (code == ThingsLinkErrorCodes.IDEMPOTENCY_CONFLICT) {
            return new ThingsLinkIdempotencyConflictException(status, code, message, traceId, details);
        }
        if (code == ThingsLinkErrorCodes.DEVICE_QUOTA_EXCEEDED) {
            return new ThingsLinkQuotaExceededException(status, code, message, traceId, details,
                    ThingsLinkQuotaExceededException.QuotaReason.DEVICE_LIMIT_REACHED, retryAfter);
        }
        if (code == ThingsLinkErrorCodes.COMMERCIAL_CAPABILITY_REQUIRED) {
            return new ThingsLinkQuotaExceededException(status, code, message, traceId, details,
                    ThingsLinkQuotaExceededException.QuotaReason.PLAN_CAPABILITY_OR_PAYG_DENIED, retryAfter);
        }
        if (code == ThingsLinkErrorCodes.USAGE_PAUSED) {
            return new ThingsLinkQuotaExceededException(status, code, message, traceId, details,
                    ThingsLinkQuotaExceededException.QuotaReason.PAYG_WALLET_PAUSED, retryAfter);
        }
        if (code == ThingsLinkErrorCodes.REALTIME_CAPACITY_EXCEEDED) {
            return new ThingsLinkQuotaExceededException(status, code, message, traceId, details,
                    ThingsLinkQuotaExceededException.QuotaReason.REALTIME_CAPACITY_EXCEEDED, retryAfter);
        }
        if (code == ThingsLinkErrorCodes.UPLINK_QUOTA_REJECTED) {
            return new ThingsLinkQuotaExceededException(status, code, message, traceId, details,
                    ThingsLinkQuotaExceededException.QuotaReason.UPLINK_QUOTA_REJECTED, retryAfter);
        }
        if (status == 429 || code == ThingsLinkErrorCodes.RATE_OR_DAILY_QUOTA_EXCEEDED) {
            return new ThingsLinkQuotaExceededException(status, code, message, traceId, details,
                    ThingsLinkQuotaExceededException.QuotaReason.RATE_OR_DAILY_LIMIT, retryAfter);
        }
        boolean retryable = status == 502 || status == 503 || status == 504;
        return new ThingsLinkApiException(status, code, message, traceId, details, retryable);
    }

    private Optional<ApiErrorResponse> tryParseApiError(byte[] responseBytes) {
        if (responseBytes == null || responseBytes.length == 0) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(ThingsLinkJson.fromJsonBytes(responseBytes, ApiErrorResponse.class));
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private boolean shouldRetryStatus(int status, ThingsLinkApiException exception) {
        if (exception instanceof ThingsLinkQuotaExceededException quota) {
            return quota.reason() == ThingsLinkQuotaExceededException.QuotaReason.RATE_OR_DAILY_LIMIT;
        }
        return status == 502 || status == 503 || status == 504;
    }

    private Duration computeBackoff(int attempt, Duration retryAfter) {
        Duration candidate = retryAfter != null && !retryAfter.isNegative()
                ? retryAfter
                : Duration.ofMillis(200L * (1L << Math.min(attempt - 1, 5)));
        return candidate.compareTo(config.maxRetryDelay()) > 0 ? config.maxRetryDelay() : candidate;
    }

    private static Duration parseRetryAfter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            long seconds = Long.parseLong(trimmed);
            return seconds <= 0 ? Duration.ZERO : Duration.ofSeconds(seconds);
        } catch (NumberFormatException ignored) {
            try {
                ZonedDateTime target = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME);
                Duration diff = Duration.between(java.time.Instant.now(), target.toInstant());
                return diff.isNegative() ? Duration.ZERO : diff;
            } catch (RuntimeException ignoredDate) {
                return null;
            }
        }
    }

    private static void sleepQuietly(Duration duration) {
        if (duration != null && !duration.isZero() && !duration.isNegative()) {
            try {
                Thread.sleep(duration.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ThingsLinkException("调用 ThingsLink API 重试等待被线程中断", interrupted);
            }
        }
    }

    private static <T> T parseResponse(byte[] body, Class<T> responseType) {
        if (responseType == Void.class || body == null || body.length == 0) {
            return null;
        }
        return ThingsLinkJson.fromJsonBytes(body, responseType);
    }

    /**
     * 关闭底层 JDK HTTP 客户端资源。
     */
    @Override
    public void close() {
        httpClient.close();
    }
}
