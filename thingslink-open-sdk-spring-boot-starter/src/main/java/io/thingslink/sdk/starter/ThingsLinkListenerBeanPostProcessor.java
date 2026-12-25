package io.thingslink.sdk.starter;

import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.starter.annotation.ThingsLinkAlarmListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkCommandReplyListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkDataListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkEventListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkPresenceListener;
import io.thingslink.sdk.starter.annotation.ThingsLinkPropertyListener;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 声明式设备上报注解扫描与绑定处理器。
 *
 * <p>在 Spring 容器初始化阶段自动扫描所有业务 Bean 上标注的 {@code @ThingsLink*Listener} 方法，
 * 强校验参数类型后注册到共享 {@link ThingsLinkEventDispatcher}，无缝承接 App MQTT 与 Webhook 任一通道事件。
 */
public class ThingsLinkListenerBeanPostProcessor implements BeanPostProcessor {

    private final ThingsLinkEventDispatcher dispatcher;

    /**
     * 构造注解监听器注册器。
     *
     * @param dispatcher 共享入站事件分发器
     */
    public ThingsLinkListenerBeanPostProcessor(ThingsLinkEventDispatcher dispatcher) {
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher 不能为空");
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        Class<?> targetClass = AopUtils.getTargetClass(bean);
        ReflectionUtils.doWithMethods(targetClass, method -> registerIfAnnotated(bean, method));
        return bean;
    }

    private void registerIfAnnotated(Object bean, Method method) {
        if (method.isBridge() || method.isSynthetic()) {
            return;
        }
        ThingsLinkPropertyListener propAnn = AnnotationUtils.findAnnotation(method, ThingsLinkPropertyListener.class);
        if (propAnn != null) {
            requireSingleParam(method, ThingsLinkInboundEvent.PropertyReportMessage.class, "@ThingsLinkPropertyListener");
            Set<String> filterKeys = Arrays.stream(propAnn.propertyKeys())
                    .filter(k -> k != null && !k.isBlank())
                    .collect(Collectors.toUnmodifiableSet());
            Method invocable = resolveInvocableMethod(bean, method);
            dispatcher.onPropertyReport(msg -> {
                if (filterKeys.isEmpty() || filterKeys.stream().anyMatch(msg::hasProperty)) {
                    ReflectionUtils.invokeMethod(invocable, bean, msg);
                }
            });
        }

        ThingsLinkEventListener evtAnn = AnnotationUtils.findAnnotation(method, ThingsLinkEventListener.class);
        if (evtAnn != null) {
            requireSingleParam(method, ThingsLinkInboundEvent.DeviceEventMessage.class, "@ThingsLinkEventListener");
            String expectedKey = evtAnn.eventKey() == null ? "" : evtAnn.eventKey().trim();
            Method invocable = resolveInvocableMethod(bean, method);
            dispatcher.onDeviceEvent(msg -> {
                if (expectedKey.isEmpty() || expectedKey.equals(msg.eventKey())) {
                    ReflectionUtils.invokeMethod(invocable, bean, msg);
                }
            });
        }

        ThingsLinkPresenceListener presAnn = AnnotationUtils.findAnnotation(method, ThingsLinkPresenceListener.class);
        if (presAnn != null) {
            requireSingleParam(method, ThingsLinkInboundEvent.DevicePresenceMessage.class, "@ThingsLinkPresenceListener");
            Method invocable = resolveInvocableMethod(bean, method);
            dispatcher.onPresence(msg -> ReflectionUtils.invokeMethod(invocable, bean, msg));
        }

        ThingsLinkCommandReplyListener cmdAnn = AnnotationUtils.findAnnotation(method, ThingsLinkCommandReplyListener.class);
        if (cmdAnn != null) {
            requireSingleParam(method, ThingsLinkInboundEvent.CommandReplyMessage.class, "@ThingsLinkCommandReplyListener");
            String expectedCmd = cmdAnn.commandKey() == null ? "" : cmdAnn.commandKey().trim();
            Method invocable = resolveInvocableMethod(bean, method);
            dispatcher.onCommandReply(msg -> {
                if (expectedCmd.isEmpty() || expectedCmd.equals(msg.commandKey())) {
                    ReflectionUtils.invokeMethod(invocable, bean, msg);
                }
            });
        }

        ThingsLinkAlarmListener alarmAnn = AnnotationUtils.findAnnotation(method, ThingsLinkAlarmListener.class);
        if (alarmAnn != null) {
            requireSingleParam(method, ThingsLinkInboundEvent.AlarmEventMessage.class, "@ThingsLinkAlarmListener");
            Method invocable = resolveInvocableMethod(bean, method);
            dispatcher.onAlarm(msg -> ReflectionUtils.invokeMethod(invocable, bean, msg));
        }

        ThingsLinkDataListener dataAnn = AnnotationUtils.findAnnotation(method, ThingsLinkDataListener.class);
        if (dataAnn != null) {
            requireSingleParam(method, ThingsLinkInboundEvent.DeviceDataMessage.class, "@ThingsLinkDataListener");
            String expectedStream = dataAnn.stream() == null ? "" : dataAnn.stream().trim();
            Method invocable = resolveInvocableMethod(bean, method);
            dispatcher.onData(msg -> {
                if (expectedStream.isEmpty() || expectedStream.equals(msg.stream())) {
                    ReflectionUtils.invokeMethod(invocable, bean, msg);
                }
            });
        }
    }

    private static Method resolveInvocableMethod(Object bean, Method method) {
        Method invocable = AopUtils.selectInvocableMethod(method, bean.getClass());
        ReflectionUtils.makeAccessible(invocable);
        return invocable;
    }

    private static void requireSingleParam(Method method, Class<?> expectedType, String annotationName) {
        Class<?>[] params = method.getParameterTypes();
        if (params.length != 1 || !expectedType.isAssignableFrom(params[0])) {
            throw new IllegalStateException(annotationName + " 标注的方法 " + method.getDeclaringClass().getName()
                    + "#" + method.getName() + " 必须声明且仅声明一个 " + expectedType.getSimpleName() + " 参数");
        }
    }
}
