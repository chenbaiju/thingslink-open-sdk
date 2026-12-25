package io.thingslink.sdk.starter;

import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.core.exception.ThingsLinkException;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.receiver.mqtt.AppMqttReceiverClient;
import io.thingslink.sdk.starter.annotation.ThingsLinkEventListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkPropertyListener;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ThingsLinkAnnotationStarterTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ThingsLinkAutoConfiguration.class))
            .withUserConfiguration(SampleListenerConfig.class);

    @Test
    void autoConfiguresClientAndRoutesAnnotatedListenersByFilter() {
        contextRunner
                .withPropertyValues(
                        "thingslink.base-url=https://api.thingslink.io",
                        "thingslink.api-key=tl_live_test_key")
                .run(context -> {
                    assertThat(context).hasSingleBean(ThingsLinkClient.class);
                    ThingsLinkEventDispatcher dispatcher = context.getBean(ThingsLinkEventDispatcher.class);
                    SampleListeners listeners = context.getBean(SampleListeners.class);

                    UUID deviceId = UUID.randomUUID();
                    // 匹配 voltage -> 应触发
                    dispatcher.dispatch(new ThingsLinkInboundEvent.PropertyReportMessage(
                            ThingsLinkInboundEvent.EventChannel.APP_MQTT, deviceId, "M1", Instant.now(),
                            Map.of("voltage", ThingsLinkJson.readTree("225.5"))));
                    // 仅含 temperature -> 不匹配 voltage 过滤器，不应触发
                    dispatcher.dispatch(new ThingsLinkInboundEvent.PropertyReportMessage(
                            ThingsLinkInboundEvent.EventChannel.APP_MQTT, deviceId, "M1", Instant.now(),
                            Map.of("temperature", ThingsLinkJson.readTree("25.0"))));
                    // 匹配 overload 独立事件 -> 应触发
                    dispatcher.dispatch(new ThingsLinkInboundEvent.DeviceEventMessage(
                            ThingsLinkInboundEvent.EventChannel.APP_MQTT, deviceId, "M1", Instant.now(),
                            "overload", "m-1", ThingsLinkJson.readTree("{\"current\":61.2}")));
                    // 不匹配的事件键 -> 忽略
                    dispatcher.dispatch(new ThingsLinkInboundEvent.DeviceEventMessage(
                            ThingsLinkInboundEvent.EventChannel.APP_MQTT, deviceId, "M1", Instant.now(),
                            "otherEvent", "m-2", ThingsLinkJson.readTree("{}")));

                    assertThat(listeners.voltages).containsExactly(new BigDecimal("225.5"));
                    assertThat(listeners.overloadIds).containsExactly("m-1");
                });
    }

    @Test
    void invokesAnnotatedListenersThroughJdkDynamicProxies() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ThingsLinkAutoConfiguration.class))
                .withUserConfiguration(JdkProxyListenerConfig.class)
                .run(context -> {
                    ThingsLinkEventDispatcher dispatcher = context.getBean(ThingsLinkEventDispatcher.class);
                    ProxiedTelemetryService pureProxy = context.getBean("pureJdkProxyListener", ProxiedTelemetryService.class);
                    TransactionalTelemetryService springProxy = context.getBean("springJdkProxyListener", TransactionalTelemetryService.class);
                    ProxyRecordedEvents recorder = context.getBean(ProxyRecordedEvents.class);

                    assertThat(Proxy.isProxyClass(pureProxy.getClass())).isTrue();
                    assertThat(AopUtils.isJdkDynamicProxy(springProxy)).isTrue();

                    UUID deviceId = UUID.randomUUID();
                    dispatcher.dispatch(new ThingsLinkInboundEvent.PropertyReportMessage(
                            ThingsLinkInboundEvent.EventChannel.APP_MQTT, deviceId, "M2", Instant.now(),
                            Map.of("voltage", ThingsLinkJson.readTree("231.4"))));
                    dispatcher.dispatch(new ThingsLinkInboundEvent.DeviceEventMessage(
                            ThingsLinkInboundEvent.EventChannel.WEBHOOK, deviceId, "M2", Instant.now(),
                            "overload", "evt-proxy-1", ThingsLinkJson.readTree("{\"current\":72.0}")));

                    assertThat(recorder.pureProxyVoltages).containsExactly(new BigDecimal("231.4"));
                    assertThat(recorder.pureProxyOverloads).containsExactly("evt-proxy-1");
                    assertThat(recorder.springProxyVoltages).containsExactly(new BigDecimal("231.4"));
                    assertThat(recorder.springProxyOverloads).containsExactly("evt-proxy-1");
                });
    }

    @Test
    void appMqttBeanCreationDefersNetworkRequestsUntilStartEvenWithUnreachableEndpoint() throws Exception {
        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            unusedPort = socket.getLocalPort();
        }
        String unreachableUrl = "http://127.0.0.1:" + unusedPort;

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ThingsLinkAutoConfiguration.class))
                .withUserConfiguration(DeferredLifecycleConfig.class)
                .withPropertyValues(
                        "thingslink.base-url=" + unreachableUrl,
                        "thingslink.api-key=tl_live_test_key",
                        "thingslink.allow-insecure-loopback=true",
                        "thingslink.connect-timeout=1s",
                        "thingslink.request-timeout=1s",
                        "thingslink.max-read-retries=0",
                        "thingslink.receiver.app-mqtt.enabled=true")
                .run(context -> {
                    // 构造 AppMqttReceiverClient Bean 阶段不发起任何网络请求，容器成功启动
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AppMqttReceiverClient.class);
                    AppMqttReceiverClient receiver = context.getBean(AppMqttReceiverClient.class);
                    assertThat(receiver.isConnected()).isFalse();
                    assertThat(receiver.topicFilters()).isEmpty();

                    // 延迟到显式调用 start() 时才发起网络引导请求并因不可达地址报错
                    assertThatThrownBy(receiver::start)
                            .isInstanceOf(ThingsLinkException.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class SampleListenerConfig {
        @Bean
        SampleListeners sampleListeners() {
            return new SampleListeners();
        }
    }

    static class SampleListeners {
        final List<BigDecimal> voltages = new ArrayList<>();
        final List<String> overloadIds = new ArrayList<>();

        @ThingsLinkPropertyListener(propertyKeys = {"voltage"})
        public void onVoltage(ThingsLinkInboundEvent.PropertyReportMessage msg) {
            voltages.add(msg.decimalValue("voltage"));
        }

        @ThingsLinkEventListener(eventKey = "overload")
        public void onOverload(ThingsLinkInboundEvent.DeviceEventMessage evt) {
            overloadIds.add(evt.messageId());
        }
    }

    interface ProxiedTelemetryService {
        @ThingsLinkPropertyListener(propertyKeys = {"voltage"})
        void onVoltage(ThingsLinkInboundEvent.PropertyReportMessage msg);

        @ThingsLinkEventListener(eventKey = "overload")
        void onOverload(ThingsLinkInboundEvent.DeviceEventMessage evt);
    }

    interface TransactionalTelemetryService {
        void onVoltage(ThingsLinkInboundEvent.PropertyReportMessage msg);

        void onOverload(ThingsLinkInboundEvent.DeviceEventMessage evt);
    }

    static class TransactionalTelemetryServiceImpl implements TransactionalTelemetryService {
        private final ProxyRecordedEvents recorder;

        TransactionalTelemetryServiceImpl(ProxyRecordedEvents recorder) {
            this.recorder = recorder;
        }

        @Override
        @ThingsLinkPropertyListener(propertyKeys = {"voltage"})
        public void onVoltage(ThingsLinkInboundEvent.PropertyReportMessage msg) {
            recorder.springProxyVoltages.add(msg.decimalValue("voltage"));
        }

        @Override
        @ThingsLinkEventListener(eventKey = "overload")
        public void onOverload(ThingsLinkInboundEvent.DeviceEventMessage evt) {
            recorder.springProxyOverloads.add(evt.messageId());
        }
    }

    static class ProxyRecordedEvents {
        final List<BigDecimal> pureProxyVoltages = new ArrayList<>();
        final List<String> pureProxyOverloads = new ArrayList<>();
        final List<BigDecimal> springProxyVoltages = new ArrayList<>();
        final List<String> springProxyOverloads = new ArrayList<>();
    }

    @Configuration(proxyBeanMethods = false)
    static class JdkProxyListenerConfig {
        @Bean
        ProxyRecordedEvents proxyRecordedEvents() {
            return new ProxyRecordedEvents();
        }

        @Bean
        ProxiedTelemetryService pureJdkProxyListener(ProxyRecordedEvents recorder) {
            return (ProxiedTelemetryService) Proxy.newProxyInstance(
                    ProxiedTelemetryService.class.getClassLoader(),
                    new Class<?>[]{ProxiedTelemetryService.class},
                    (proxy, method, args) -> {
                        if ("onVoltage".equals(method.getName())) {
                            recorder.pureProxyVoltages.add(
                                    ((ThingsLinkInboundEvent.PropertyReportMessage) args[0]).decimalValue("voltage"));
                        } else if ("onOverload".equals(method.getName())) {
                            recorder.pureProxyOverloads.add(
                                    ((ThingsLinkInboundEvent.DeviceEventMessage) args[0]).messageId());
                        }
                        return null;
                    });
        }

        @Bean
        TransactionalTelemetryService springJdkProxyListener(ProxyRecordedEvents recorder) {
            ProxyFactory factory = new ProxyFactory(new TransactionalTelemetryServiceImpl(recorder));
            factory.setInterfaces(TransactionalTelemetryService.class);
            factory.setProxyTargetClass(false);
            return (TransactionalTelemetryService) factory.getProxy();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class DeferredLifecycleConfig {
        @Bean(name = "thingsLinkAppMqttLifecycle")
        SmartLifecycle nonAutoStartingLifecycle() {
            return new SmartLifecycle() {
                @Override
                public boolean isAutoStartup() {
                    return false;
                }

                @Override
                public void start() {
                }

                @Override
                public void stop() {
                }

                @Override
                public boolean isRunning() {
                    return false;
                }
            };
        }
    }
}
