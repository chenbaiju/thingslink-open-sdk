package io.thingslink.sdk.webhook;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ThingsLink 公开 Webhook 生产级接收与幂等 Inbox 配置属性。
 */
@ConfigurationProperties(prefix = "thingslink.receiver.webhook")
public class ThingsLinkWebhookProperties {

    /** 是否启用公开 Webhook 接收端点（默认 false）。 */
    private boolean enabled = false;
    /** Webhook 接收 HTTP 路径（默认 {@code /api/webhooks/thingslink}）。 */
    private String path = "/api/webhooks/thingslink";
    /** 业务库去重作用域标识（用于唯一键 {@code (subscription_scope, event_id)}）。 */
    private String subscriptionScope = "default";
    /** 当前生效签名密钥 ID。 */
    private String currentKeyId;
    /** 当前生效签名密钥（Base64 编码）。 */
    private String currentSecretBase64;
    /** 可选上一代轮换密钥 ID。 */
    private String previousKeyId;
    /** 可选上一代轮换密钥（Base64 编码）。 */
    private String previousSecretBase64;
    /** 防重放时间戳容差窗口（秒，默认 300）。 */
    private long toleranceSeconds = 300L;
    /** 是否采用先落库返 200 再异步分发模式（默认 true；设为 false 时同步直调）。 */
    private boolean asyncDispatch = true;
    /** 使用 JDBC Inbox 时是否自动初始化表结构（默认 false，生产建议由业务库迁移管理）。 */
    private boolean autoCreateSchema = false;

    /**
     * 判断是否启用 Webhook 接收端点。
     *
     * @return 启用返回 true
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置是否启用 Webhook 接收端点。
     *
     * @param enabled 开关状态
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 获取接收路径。
     *
     * @return HTTP 路径
     */
    public String getPath() {
        return path;
    }

    /**
     * 设置接收路径。
     *
     * @param path HTTP 路径
     */
    public void setPath(String path) {
        this.path = path;
    }

    /**
     * 获取去重订阅作用域名称。
     *
     * @return 作用域名称
     */
    public String getSubscriptionScope() {
        return subscriptionScope;
    }

    /**
     * 设置去重订阅作用域名称。
     *
     * @param subscriptionScope 作用域名称
     */
    public void setSubscriptionScope(String subscriptionScope) {
        this.subscriptionScope = subscriptionScope;
    }

    /**
     * 获取当前签名密钥 ID。
     *
     * @return 密钥 ID
     */
    public String getCurrentKeyId() {
        return currentKeyId;
    }

    /**
     * 设置当前签名密钥 ID。
     *
     * @param currentKeyId 密钥 ID
     */
    public void setCurrentKeyId(String currentKeyId) {
        this.currentKeyId = currentKeyId;
    }

    /**
     * 获取当前 Base64 编码密钥。
     *
     * @return Base64 密钥
     */
    public String getCurrentSecretBase64() {
        return currentSecretBase64;
    }

    /**
     * 设置当前 Base64 编码密钥。
     *
     * @param currentSecretBase64 Base64 密钥
     */
    public void setCurrentSecretBase64(String currentSecretBase64) {
        this.currentSecretBase64 = currentSecretBase64;
    }

    /**
     * 获取上一代轮换密钥 ID。
     *
     * @return 上一代密钥 ID
     */
    public String getPreviousKeyId() {
        return previousKeyId;
    }

    /**
     * 设置上一代轮换密钥 ID。
     *
     * @param previousKeyId 上一代密钥 ID
     */
    public void setPreviousKeyId(String previousKeyId) {
        this.previousKeyId = previousKeyId;
    }

    /**
     * 获取上一代 Base64 编码轮换密钥。
     *
     * @return Base64 密钥
     */
    public String getPreviousSecretBase64() {
        return previousSecretBase64;
    }

    /**
     * 设置上一代 Base64 编码轮换密钥。
     *
     * @param previousSecretBase64 Base64 密钥
     */
    public void setPreviousSecretBase64(String previousSecretBase64) {
        this.previousSecretBase64 = previousSecretBase64;
    }

    /**
     * 获取防重放时间窗口（秒）。
     *
     * @return 容差秒数
     */
    public long getToleranceSeconds() {
        return toleranceSeconds;
    }

    /**
     * 设置防重放时间窗口（秒）。
     *
     * @param toleranceSeconds 容差秒数
     */
    public void setToleranceSeconds(long toleranceSeconds) {
        this.toleranceSeconds = toleranceSeconds;
    }

    /**
     * 判断是否异步分发业务监听器。
     *
     * @return 异步返回 true
     */
    public boolean isAsyncDispatch() {
        return asyncDispatch;
    }

    /**
     * 设置是否异步分发业务监听器。
     *
     * @param asyncDispatch 异步开关
     */
    public void setAsyncDispatch(boolean asyncDispatch) {
        this.asyncDispatch = asyncDispatch;
    }

    /**
     * 判断是否在 JDBC 模式下自动建表。
     *
     * @return 自动建表返回 true
     */
    public boolean isAutoCreateSchema() {
        return autoCreateSchema;
    }

    /**
     * 设置是否在 JDBC 模式下自动建表。
     *
     * @param autoCreateSchema 自动建表开关
     */
    public void setAutoCreateSchema(boolean autoCreateSchema) {
        this.autoCreateSchema = autoCreateSchema;
    }
}
