package io.thingslink.sdk.starter.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式设备命令回复/完成监听器注解（统一承接 App MQTT {@code command/reply} 族与 Webhook {@code command.completed}）。
 *
 * <p>被注解的方法须声明恰好一个 {@code ThingsLinkInboundEvent.CommandReplyMessage} 类型参数。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface ThingsLinkCommandReplyListener {

    /**
     * 仅关注指定命令键（留空时接收全部命令回复）。
     *
     * @return 命令键
     */
    String commandKey() default "";
}
