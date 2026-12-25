package io.thingslink.sdk.starter.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式设备逐次独立事件监听器注解（承接 App MQTT {@code event/report} 消息族）。
 *
 * <p>被注解的方法须声明恰好一个 {@code ThingsLinkInboundEvent.DeviceEventMessage} 类型参数。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ThingsLinkEventListener {

    /**
     * 仅关注指定事件键（留空时接收全部独立事件）。
     *
     * @return 事件键
     */
    String eventKey() default "";
}
