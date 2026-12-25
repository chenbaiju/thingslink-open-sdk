package io.thingslink.sdk.starter;

import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.receiver.mqtt.AppMqttReceiverClient;
import io.thingslink.sdk.receiver.mqtt.ResyncCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ThingsLink Open SDK Spring Boot 一站式自动装配配置。
 *
 * <p>按配置自动装配北向 {@link ThingsLinkClient}、统一入站 {@link ThingsLinkEventDispatcher}、
 * 声明式 {@code @ThingsLink*Listener} 注解扫描器以及可选的 {@link AppMqttReceiverClient} 生命周期管理器。
 */
@AutoConfiguration
@EnableConfigurationProperties(ThingsLinkProperties.class)
public class ThingsLinkAutoConfiguration {

    /**
     * 装配全应用共享的统一入站事件分发器。
     *
     * @return 事件分发器 Bean
     */
    @Bean
    @ConditionalOnMissingBean
    public ThingsLinkEventDispatcher thingsLinkEventDispatcher() {
        return new ThingsLinkEventDispatcher();
    }

    /**
     * 装配声明式设备上报注解处理器。
     *
     * @param dispatcher 共享入站事件分发器
     * @return Bean 后置处理器
     */
    @Bean
    @ConditionalOnMissingBean
    public static ThingsLinkListenerBeanPostProcessor thingsLinkListenerBeanPostProcessor(
            ThingsLinkEventDispatcher dispatcher) {
        return new ThingsLinkListenerBeanPostProcessor(dispatcher);
    }

    /**
     * 当配置了 {@code thingslink.api-key} 时自动装配北向开放 API 客户端。
     *
     * @param properties SDK 统一配置属性
     * @return 北向客户端 Bean
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "thingslink", name = "api-key")
    public ThingsLinkClient thingsLinkClient(ThingsLinkProperties properties) {
        ThingsLinkClientConfig config = ThingsLinkClientConfig.builder()
                .baseUrl(properties.getBaseUrl())
                .apiKey(properties.getApiKey())
                .allowInsecureLoopback(properties.isAllowInsecureLoopback())
                .connectTimeout(properties.getConnectTimeout())
                .requestTimeout(properties.getRequestTimeout())
                .maxReadRetries(properties.getMaxReadRetries())
                .build();
        return ThingsLinkClient.create(config);
    }

    /**
     * 当启用 {@code thingslink.receiver.app-mqtt.enabled=true} 时自动装配 App MQTT 实时接收客户端。
     *
     * @param properties             SDK 统一配置属性
     * @param clientProvider         可选北向 API Key 客户端（用于自动引导凭据）
     * @param dispatcher             共享事件分发器
     * @param resyncCallbackProvider 可选断线补拉回调
     * @return App MQTT 接收客户端 Bean
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "thingslink.receiver.app-mqtt", name = "enabled", havingValue = "true")
    public AppMqttReceiverClient thingsLinkAppMqttReceiverClient(
            ThingsLinkProperties properties,
            ObjectProvider<ThingsLinkClient> clientProvider,
            ThingsLinkEventDispatcher dispatcher,
            ObjectProvider<ResyncCallback> resyncCallbackProvider) {
        ThingsLinkProperties.AppMqtt cfg = properties.getReceiver().getAppMqtt();
        ResyncCallback resyncCallback = resyncCallbackProvider.getIfAvailable();

        if (cfg.getViewKey() != null && cfg.getPassword() != null && !cfg.getPassword().isBlank()) {
            return AppMqttReceiverClient.builder()
                    .brokerUri(cfg.getBrokerUri())
                    .allowInsecurePlainMqtt(cfg.isAllowInsecurePlainMqtt())
                    .viewKey(cfg.getViewKey())
                    .username(cfg.getUsername())
                    .password(cfg.getPassword())
                    .dispatcher(dispatcher)
                    .resyncCallback(resyncCallback)
                    .build();
        }

        ThingsLinkClient apiClient = clientProvider.getIfAvailable();
        if (apiClient == null) {
            throw new IllegalStateException("启用 App MQTT 接收时，必须配置 thingslink.api-key 自动引导，或直接提供 view-key / password / broker-uri");
        }
        // 使用延迟引导避免远端短暂抖动在 Spring 容器创建 Bean 阶段拖垮宿主应用启动
        return AppMqttReceiverClient.lazyFromApiKeyClient(
                apiClient,
                dispatcher,
                cfg.isAutoInitializeIdentity(),
                cfg.getBrokerUri(),
                cfg.isAllowInsecurePlainMqtt(),
                resyncCallback);
    }

    /**
     * 通过 Spring {@link SmartLifecycle} 在应用上下文就绪后启动并优雅停机 App MQTT 接收客户端。
     *
     * @param receiverClient 已装配的 App MQTT 客户端
     * @return 生命周期控制器
     */
    @Bean
    @ConditionalOnMissingBean(name = "thingsLinkAppMqttLifecycle")
    @ConditionalOnProperty(prefix = "thingslink.receiver.app-mqtt", name = "enabled", havingValue = "true")
    public SmartLifecycle thingsLinkAppMqttLifecycle(AppMqttReceiverClient receiverClient) {
        return new SmartLifecycle() {
            private final AtomicBoolean running = new AtomicBoolean(false);

            @Override
            public void start() {
                if (running.compareAndSet(false, true)) {
                    try {
                        receiverClient.start();
                    } catch (RuntimeException ex) {
                        running.set(false);
                        throw ex;
                    }
                }
            }

            @Override
            public void stop() {
                if (running.compareAndSet(true, false)) {
                    receiverClient.close();
                }
            }

            @Override
            public boolean isRunning() {
                return running.get();
            }
        };
    }
}
