package io.thingslink.sdk.webhook;

import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * ThingsLink 公开 Webhook 接收与幂等 Inbox 自动装配配置。
 */
@AutoConfiguration
@EnableConfigurationProperties(ThingsLinkWebhookProperties.class)
@ConditionalOnProperty(prefix = "thingslink.receiver.webhook", name = "enabled", havingValue = "true")
public class ThingsLinkWebhookAutoConfiguration {

    /**
     * 装配默认统一入站事件分发器（若主 Starter 已装配则直接复用）。
     *
     * @return 事件分发器
     */
    @Bean
    @ConditionalOnMissingBean
    public ThingsLinkEventDispatcher thingsLinkEventDispatcher() {
        return new ThingsLinkEventDispatcher();
    }

    /**
     * 装配 5 头 HMAC-SHA256 双密钥轮换验签器（销毁时自动擦除内存密钥）。
     *
     * @param properties Webhook 配置属性
     * @return 验签器 Bean
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public WebhookSignatureVerifier thingsLinkWebhookSignatureVerifier(ThingsLinkWebhookProperties properties) {
        if (properties.getCurrentKeyId() == null || properties.getCurrentKeyId().isBlank()
                || properties.getCurrentSecretBase64() == null || properties.getCurrentSecretBase64().isBlank()) {
            throw new IllegalStateException("启用 thingslink.receiver.webhook.enabled=true 时必须配置 current-key-id 与 current-secret-base64");
        }
        byte[] current = Base64.getDecoder().decode(properties.getCurrentSecretBase64().trim());
        byte[] previous = properties.getPreviousSecretBase64() != null && !properties.getPreviousSecretBase64().isBlank()
                ? Base64.getDecoder().decode(properties.getPreviousSecretBase64().trim())
                : null;
        try {
            return WebhookSignatureVerifier.ofKeys(
                    properties.getCurrentKeyId(),
                    current,
                    properties.getPreviousKeyId(),
                    previous,
                    properties.getToleranceSeconds(),
                    Clock.systemUTC());
        } finally {
            Arrays.fill(current, (byte) 0);
            if (previous != null) {
                Arrays.fill(previous, (byte) 0);
            }
        }
    }

    /**
     * 当类路径存在 Spring JDBC 时优先装配 JDBC 事务幂等 Inbox 存储。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({JdbcTemplate.class, PlatformTransactionManager.class})
    static class JdbcInboxConfiguration {

        /**
         * 若容器同时存在 {@link JdbcTemplate} 与 {@link PlatformTransactionManager} 则启用 JDBC Inbox，
         * 否则回退至内存幂等存储。
         *
         * @param jdbcTemplateProvider       可选 JDBC 模板
         * @param transactionManagerProvider 可选事务管理器
         * @param properties                 Webhook 配置
         * @return 幂等 Inbox 存储
         */
        @Bean
        @ConditionalOnMissingBean(WebhookInboxStore.class)
        public WebhookInboxStore jdbcOrMemoryWebhookInboxStore(
                ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
                ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
                ThingsLinkWebhookProperties properties) {
            JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
            PlatformTransactionManager txManager = transactionManagerProvider.getIfAvailable();
            if (jdbcTemplate != null && txManager != null) {
                // 使用 PROPAGATION_REQUIRES_NEW 确保 Inbox 与 Nonce 的两段短事务与业务外层事务彻底隔离
                TransactionTemplate isolatedTxTemplate = new TransactionTemplate(txManager);
                isolatedTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                return new JdbcWebhookInboxStore(jdbcTemplate, isolatedTxTemplate, properties.isAutoCreateSchema());
            }
            return new InMemoryWebhookInboxStore();
        }
    }

    /**
     * 当类路径未引入 Spring JDBC 时的兜底内存幂等 Inbox 存储。
     *
     * @return 内存幂等存储
     */
    @Bean
    @ConditionalOnMissingBean(WebhookInboxStore.class)
    public WebhookInboxStore fallbackMemoryWebhookInboxStore() {
        return new InMemoryWebhookInboxStore();
    }

    /**
     * 装配 Webhook 异步事件分发虚拟线程执行器。
     *
     * @return 执行器
     */
    @Bean(name = "thingsLinkWebhookDispatchExecutor")
    @ConditionalOnMissingBean(name = "thingsLinkWebhookDispatchExecutor")
    public Executor thingsLinkWebhookDispatchExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /**
     * 装配公开 Webhook 接收控制器。
     *
     * @param properties       Webhook 配置
     * @param verifier         验签器
     * @param inboxStore       幂等去重存储
     * @param dispatcher       事件分发器
     * @param dispatchExecutor 分发执行器
     * @return 接收控制器 Bean
     */
    @Bean
    @ConditionalOnMissingBean
    public WebhookInboxController thingsLinkWebhookInboxController(
            ThingsLinkWebhookProperties properties,
            WebhookSignatureVerifier verifier,
            WebhookInboxStore inboxStore,
            ThingsLinkEventDispatcher dispatcher,
            @Qualifier("thingsLinkWebhookDispatchExecutor") Executor dispatchExecutor) {
        return new WebhookInboxController(properties, verifier, inboxStore, dispatcher, dispatchExecutor);
    }
}
