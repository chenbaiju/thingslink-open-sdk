package io.thingslink.sdk.starter.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式设备自定义原始数据流监听器注解（承接 App MQTT {@code data} 消息族）。
 *
 * <p>被注解的方法须声明恰好一个 {@code ThingsLinkInboundEvent.DeviceDataMessage} 类型参数。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ThingsLinkDataListener {

    /**
     * 仅关注指定数据流标识（留空时接收全部数据流消息）。
     *
     * @return 数据流标识
     */
    String stream() default "";
}
