package io.thingslink.sdk.starter.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式设备上下线状态变迁监听器注解（统一承接 App MQTT {@code online} 族与 Webhook {@code device.online/offline}）。
 *
 * <p>被注解的方法须声明恰好一个 {@code ThingsLinkInboundEvent.DevicePresenceMessage} 类型参数。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ThingsLinkPresenceListener {
}
