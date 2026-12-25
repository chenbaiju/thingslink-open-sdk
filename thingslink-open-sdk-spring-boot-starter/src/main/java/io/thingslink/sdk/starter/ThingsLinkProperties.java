package io.thingslink.sdk.starter;

import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.UUID;

/**
 * ThingsLink Open SDK Spring Boot 一站式统一配置属性（前缀 {@code thingslink}）。
 */
@ConfigurationProperties(prefix = "thingslink")
public class ThingsLinkProperties {

    /** 平台 API 基础地址，默认公网 {@code https://api.thingslink.io}。 */
    private String baseUrl = ThingsLinkClientConfig.DEFAULT_BASE_URL;
    /** 项目 {@code X-Api-Key}（在 {@code thingslink.io} 签发）。 */
    private String apiKey;
    /** 是否允许测试时连接本机回环明文 HTTP（生产严禁开启）。 */
    private boolean allowInsecureLoopback = false;
    /** TCP/TLS 建连超时。 */
    private Duration connectTimeout = Duration.ofSeconds(10);
    /** 单次 HTTP 请求超时。 */
    private Duration requestTimeout = Duration.ofSeconds(30);
    /** 只读接口最大退避重试次数。 */
    private int maxReadRetries = 2;
    /** 业务端上报接收通道配置。 */
    private final Receiver receiver = new Receiver();

    /**
     * 获取平台 API 基础地址。
     *
     * @return 基础地址
     */
    public String getBaseUrl() {
        return baseUrl;
    }

    /**
     * 设置平台 API 基础地址。
     *
     * @param baseUrl 基础地址
     */
    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /**
     * 获取项目 API Key。
     *
     * @return API Key
     */
    public String getApiKey() {
        return apiKey;
    }

    /**
     * 设置项目 API Key。
     *
     * @param apiKey API Key
     */
    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    /**
     * 判断是否允许本机回环明文 HTTP。
     *
     * @return 允许返回 true
     */
    public boolean isAllowInsecureLoopback() {
        return allowInsecureLoopback;
    }

    /**
     * 设置是否允许本机回环明文 HTTP。
     *
     * @param allowInsecureLoopback 开关状态
     */
    public void setAllowInsecureLoopback(boolean allowInsecureLoopback) {
        this.allowInsecureLoopback = allowInsecureLoopback;
    }

    /**
     * 获取建连超时时长。
     *
     * @return 建连超时
     */
    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    /**
     * 设置建连超时时长。
     *
     * @param connectTimeout 建连超时
     */
    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    /**
     * 获取请求超时时长。
     *
     * @return 请求超时
     */
    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    /**
     * 设置请求超时时长。
     *
     * @param requestTimeout 请求超时
     */
    public void setRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
    }

    /**
     * 获取只读请求最大退避重试次数。
     *
     * @return 重试次数
     */
    public int getMaxReadRetries() {
        return maxReadRetries;
    }

    /**
     * 设置只读请求最大退避重试次数。
     *
     * @param maxReadRetries 重试次数
     */
    public void setMaxReadRetries(int maxReadRetries) {
        this.maxReadRetries = maxReadRetries;
    }

    /**
     * 获取接收通道嵌套配置。
     *
     * @return 接收通道配置
     */
    public Receiver getReceiver() {
        return receiver;
    }

    /**
     * 业务端上报接收通道嵌套配置。
     */
    public static class Receiver {
        private final AppMqtt appMqtt = new AppMqtt();

        /**
         * 获取 App MQTT 实时接收通道配置。
         *
         * @return App MQTT 配置
         */
        public AppMqtt getAppMqtt() {
            return appMqtt;
        }
    }

    /**
     * App MQTT（{@code ProjectMqttView}）实时接收通道配置。
     */
    public static class AppMqtt {
        /** 是否自动启动 App MQTT 实时接收客户端（默认 false，配置后显式开启）。 */
        private boolean enabled = false;
        /** 使用 API Key 自动引导且项目尚未初始化 App MQTT View 时，是否自动执行初始化。 */
        private boolean autoInitializeIdentity = true;
        /** 可选显式指定 App EMQX Broker 地址（例如 {@code ssl://mqtt-app.thingslink.io:8883}）。 */
        private String brokerUri;
        /** 可选显式指定项目视图 UUID（直连凭据模式，不经 API Key 拉取时使用）。 */
        private UUID viewKey;
        /** 可选显式指定应用 MQTT 用户名（直连凭据模式）。 */
        private String username;
        /** 可选显式指定应用 MQTT 密码（直连凭据模式）。 */
        private String password;
        /** 是否允许本机测试明文 {@code tcp://}。 */
        private boolean allowInsecurePlainMqtt = false;

        /**
         * 判断是否启用 App MQTT 实时接收。
         *
         * @return 启用返回 true
         */
        public boolean isEnabled() {
            return enabled;
        }

        /**
         * 设置是否启用 App MQTT 实时接收。
         *
         * @param enabled 开关状态
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * 判断未初始化时是否自动初始化项目订阅身份。
         *
         * @return 自动初始化返回 true
         */
        public boolean isAutoInitializeIdentity() {
            return autoInitializeIdentity;
        }

        /**
         * 设置是否自动初始化项目订阅身份。
         *
         * @param autoInitializeIdentity 开关状态
         */
        public void setAutoInitializeIdentity(boolean autoInitializeIdentity) {
            this.autoInitializeIdentity = autoInitializeIdentity;
        }

        /**
         * 获取显式配置的 App EMQX Broker 地址。
         *
         * @return Broker 地址
         */
        public String getBrokerUri() {
            return brokerUri;
        }

        /**
         * 设置显式配置的 App EMQX Broker 地址。
         *
         * @param brokerUri Broker 地址
         */
        public void setBrokerUri(String brokerUri) {
            this.brokerUri = brokerUri;
        }

        /**
         * 获取直连模式下的项目视图 UUID。
         *
         * @return 视图 UUID
         */
        public UUID getViewKey() {
            return viewKey;
        }

        /**
         * 设置直连模式下的项目视图 UUID。
         *
         * @param viewKey 视图 UUID
         */
        public void setViewKey(UUID viewKey) {
            this.viewKey = viewKey;
        }

        /**
         * 获取直连模式下的应用 MQTT 用户名。
         *
         * @return 用户名
         */
        public String getUsername() {
            return username;
        }

        /**
         * 设置直连模式下的应用 MQTT 用户名。
         *
         * @param username 用户名
         */
        public void setUsername(String username) {
            this.username = username;
        }

        /**
         * 获取直连模式下的应用 MQTT 密码。
         *
         * @return 密码
         */
        public String getPassword() {
            return password;
        }

        /**
         * 设置直连模式下的应用 MQTT 密码。
         *
         * @param password 密码
         */
        public void setPassword(String password) {
            this.password = password;
        }

        /**
         * 判断是否允许本机测试明文 MQTT。
         *
         * @return 允许返回 true
         */
        public boolean isAllowInsecurePlainMqtt() {
            return allowInsecurePlainMqtt;
        }

        /**
         * 设置是否允许本机测试明文 MQTT。
         *
         * @param allowInsecurePlainMqtt 开关状态
         */
        public void setAllowInsecurePlainMqtt(boolean allowInsecurePlainMqtt) {
            this.allowInsecurePlainMqtt = allowInsecurePlainMqtt;
        }
    }
}
