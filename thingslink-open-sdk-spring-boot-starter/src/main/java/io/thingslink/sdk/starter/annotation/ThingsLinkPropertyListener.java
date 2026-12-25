package io.thingslink.sdk.starter.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式设备属性上报监听器注解（统一承接 App MQTT {@code attributes} 族与 Webhook {@code device.property.report}）。
 *
 * <p>被注解的方法须声明恰好一个 {@code ThingsLinkInboundEvent.PropertyReportMessage} 类型参数。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ThingsLinkPropertyListener {

    /**
     * 仅关注指定属性键（为空数组时接收所有属性上报消息；非空时命中任意一个键即触发）。
     *
     * @return 关注的属性键数组
     */
    String[] propertyKeys() default {};
}
