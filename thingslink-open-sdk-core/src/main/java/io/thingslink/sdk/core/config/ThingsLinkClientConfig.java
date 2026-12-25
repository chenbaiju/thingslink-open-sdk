package io.thingslink.sdk.core.config;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/**
 * ThingsLink 北向开放 API 客户端不可变配置。
 *
 * <p>默认强制指向公网 {@code https://api.thingslink.io} 且强制 HTTPS；
 * 仅当显式开启 {@code allowInsecureLoopback} 时才允许对本机回环地址使用明文 HTTP 进行本地测试。
 */
public final class ThingsLinkClientConfig {

    /** 默认公网 ThingsLink SaaS 入口地址。 */
    public static final String DEFAULT_BASE_URL = "https://api.thingslink.io";
    /** 平台单次请求体最大字节数（256 KiB）。 */
    public static final int DEFAULT_MAX_REQUEST_BODY_BYTES = 262_144;
    /** 平台单次响应体最大字节数（4 MiB）。 */
    public static final int DEFAULT_MAX_RESPONSE_BODY_BYTES = 4_194_304;

    private final URI baseUri;
    private final String apiKey;
    private final boolean allowInsecureLoopback;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxReadRetries;
    private final Duration maxRetryDelay;
    private final int maxRequestBodyBytes;
    private final int maxResponseBodyBytes;

    private ThingsLinkClientConfig(Builder builder) {
        this.allowInsecureLoopback = builder.allowInsecureLoopback;
        this.baseUri = validateBaseUri(builder.baseUrl, builder.allowInsecureLoopback);
        if (builder.apiKey == null || builder.apiKey.isBlank()) {
            throw new IllegalArgumentException("X-Api-Key 不能为空，请先在 thingslink.io 项目设置中签发 API Key");
        }
        this.apiKey = builder.apiKey.trim();
        this.connectTimeout = requirePositiveDuration(builder.connectTimeout, "connectTimeout");
        this.requestTimeout = requirePositiveDuration(builder.requestTimeout, "requestTimeout");
        if (builder.maxReadRetries < 0 || builder.maxReadRetries > 5) {
            throw new IllegalArgumentException("只读重试次数必须在 0..5 之间");
        }
        this.maxReadRetries = builder.maxReadRetries;
        this.maxRetryDelay = requirePositiveDuration(builder.maxRetryDelay, "maxRetryDelay");
        if (builder.maxRequestBodyBytes <= 0 || builder.maxRequestBodyBytes > DEFAULT_MAX_REQUEST_BODY_BYTES) {
            throw new IllegalArgumentException("请求体上限必须在 1..262144 字节之间");
        }
        if (builder.maxResponseBodyBytes <= 0 || builder.maxResponseBodyBytes > DEFAULT_MAX_RESPONSE_BODY_BYTES) {
            throw new IllegalArgumentException("响应体上限必须在 1..4194304 字节之间");
        }
        this.maxRequestBodyBytes = builder.maxRequestBodyBytes;
        this.maxResponseBodyBytes = builder.maxResponseBodyBytes;
    }

    /**
     * 创建新的配置构建器。
     *
     * @return 构建器实例
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 获取已校验的平台基础地址（不含尾部斜杠）。
     *
     * @return 规范基础 URI
     */
    public URI baseUri() {
        return baseUri;
    }

    /**
     * 获取项目 API Key。
     *
     * @return API Key 原文（严禁写入日志）
     */
    public String apiKey() {
        return apiKey;
    }

    /**
     * 是否允许测试时连接本机回环明文 HTTP。
     *
     * @return 允许返回 true
     */
    public boolean allowInsecureLoopback() {
        return allowInsecureLoopback;
    }

    /**
     * 获取 TCP/TLS 建连超时时间。
     *
     * @return 建连超时
     */
    public Duration connectTimeout() {
        return connectTimeout;
    }

    /**
     * 获取单次 HTTP 请求超时时间。
     *
     * @return 请求超时
     */
    public Duration requestTimeout() {
        return requestTimeout;
    }

    /**
     * 获取只读接口遇限流/临时故障的最大重试次数。
     *
     * @return 重试次数
     */
    public int maxReadRetries() {
        return maxReadRetries;
    }

    /**
     * 获取单次退避等待的最大时长上限。
     *
     * @return 最大退避时长
     */
    public Duration maxRetryDelay() {
        return maxRetryDelay;
    }

    /**
     * 获取请求体最大字节上限。
     *
     * @return 请求体字节上限
     */
    public int maxRequestBodyBytes() {
        return maxRequestBodyBytes;
    }

    /**
     * 获取响应体最大字节上限。
     *
     * @return 响应体字节上限
     */
    public int maxResponseBodyBytes() {
        return maxResponseBodyBytes;
    }

    /**
     * 脱敏文本表示，严禁泄露 API Key。
     *
     * @return 脱敏配置摘要
     */
    @Override
    public String toString() {
        return "ThingsLinkClientConfig[baseUri=" + baseUri + ", apiKey=[REDACTED], allowInsecureLoopback="
                + allowInsecureLoopback + "]";
    }

    private static URI validateBaseUri(String rawUrl, boolean allowInsecureLoopback) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("平台基础地址不能为空");
        }
        String normalized = rawUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        URI uri = URI.create(normalized);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null) {
            throw new IllegalArgumentException("平台基础地址缺少协议或主机名: " + rawUrl);
        }
        if ("https".equalsIgnoreCase(scheme)) {
            return uri;
        }
        if ("http".equalsIgnoreCase(scheme) && allowInsecureLoopback && isLoopbackHost(host)) {
            return uri;
        }
        throw new IllegalArgumentException("生产环境强制使用 HTTPS 连接 thingslink.io，明文 HTTP 仅在显式开启 allowInsecureLoopback 时允许访问本机回环地址");
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "[::1]".equals(host);
    }

    private static Duration requirePositiveDuration(Duration duration, String fieldName) {
        Objects.requireNonNull(duration, fieldName + " 不能为空");
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(fieldName + " 必须大于零");
        }
        return duration;
    }

    /**
     * {@link ThingsLinkClientConfig} 流式构建器。
     */
    public static final class Builder {
        private String baseUrl = DEFAULT_BASE_URL;
        private String apiKey;
        private boolean allowInsecureLoopback = false;
        private Duration connectTimeout = Duration.ofSeconds(10);
        private Duration requestTimeout = Duration.ofSeconds(30);
        private int maxReadRetries = 2;
        private Duration maxRetryDelay = Duration.ofSeconds(5);
        private int maxRequestBodyBytes = DEFAULT_MAX_REQUEST_BODY_BYTES;
        private int maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;

        private Builder() {
        }

        /**
         * 设置平台 API 基础地址，默认 {@code https://api.thingslink.io}。
         *
         * @param baseUrl 基础地址
         * @return 当前构建器
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * 设置在 {@code thingslink.io} 签发的项目 {@code X-Api-Key}。
         *
         * @param apiKey 项目 API Key
         * @return 当前构建器
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /**
         * 允许在本地自动化测试中对 {@code localhost/127.0.0.1} 使用明文 HTTP。
         *
         * @param allow 是否允许
         * @return 当前构建器
         */
        public Builder allowInsecureLoopback(boolean allow) {
            this.allowInsecureLoopback = allow;
            return this;
        }

        /**
         * 设置建连超时时长。
         *
         * @param connectTimeout 建连超时
         * @return 当前构建器
         */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        /**
         * 设置单次请求超时时长。
         *
         * @param requestTimeout 请求超时
         * @return 当前构建器
         */
        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        /**
         * 设置只读请求最大退避重试次数（0..5）。
         *
         * @param maxReadRetries 重试次数
         * @return 当前构建器
         */
        public Builder maxReadRetries(int maxReadRetries) {
            this.maxReadRetries = maxReadRetries;
            return this;
        }

        /**
         * 设置单次退避等待上限。
         *
         * @param maxRetryDelay 最大退避时长
         * @return 当前构建器
         */
        public Builder maxRetryDelay(Duration maxRetryDelay) {
            this.maxRetryDelay = maxRetryDelay;
            return this;
        }

        /**
         * 设置请求体字节上限（最大 262144）。
         *
         * @param maxRequestBodyBytes 请求体上限
         * @return 当前构建器
         */
        public Builder maxRequestBodyBytes(int maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
            return this;
        }

        /**
         * 设置响应体字节上限（最大 4194304）。
         *
         * @param maxResponseBodyBytes 响应体上限
         * @return 当前构建器
         */
        public Builder maxResponseBodyBytes(int maxResponseBodyBytes) {
            this.maxResponseBodyBytes = maxResponseBodyBytes;
            return this;
        }

        /**
         * 构建不可变配置对象。
         *
         * @return 客户端配置
         */
        public ThingsLinkClientConfig build() {
            return new ThingsLinkClientConfig(this);
        }
    }
}
