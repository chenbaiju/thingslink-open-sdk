package io.thingslink.sdk.core.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 线程安全的统一入站事件分发器。
 *
 * <p>App MQTT、实时票据与 Webhook Inbox 统一向本分发器投递 {@link ThingsLinkInboundEvent}，
 * 单个监听器的异常不会阻断同批次其他业务监听器的执行。
 */
public final class ThingsLinkEventDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ThingsLinkEventDispatcher.class);

    private final List<Consumer<ThingsLinkInboundEvent>> allListeners = new CopyOnWriteArrayList<>();

    /**
     * 注册通用入站事件监听器。
     *
     * @param listener 事件消费回调
     * @return 用于反注册的句柄
     */
    public AutoCloseable onAnyEvent(Consumer<ThingsLinkInboundEvent> listener) {
        Objects.requireNonNull(listener, "监听器不能为空");
        allListeners.add(listener);
        return () -> allListeners.remove(listener);
    }

    /**
     * 注册强类型属性上报监听器。
     *
     * @param listener 属性消息回调
     * @return 用于反注册的句柄
     */
    public AutoCloseable onPropertyReport(Consumer<ThingsLinkInboundEvent.PropertyReportMessage> listener) {
        Objects.requireNonNull(listener, "监听器不能为空");
        return onAnyEvent(event -> {
            if (event instanceof ThingsLinkInboundEvent.PropertyReportMessage msg) {
                listener.accept(msg);
            }
        });
    }

    /**
     * 注册强类型独立事件监听器。
     *
     * @param listener 设备事件回调
     * @return 用于反注册的句柄
     */
    public AutoCloseable onDeviceEvent(Consumer<ThingsLinkInboundEvent.DeviceEventMessage> listener) {
        Objects.requireNonNull(listener, "监听器不能为空");
        return onAnyEvent(event -> {
            if (event instanceof ThingsLinkInboundEvent.DeviceEventMessage msg) {
                listener.accept(msg);
            }
        });
    }

    /**
     * 注册强类型上下线状态监听器。
     *
     * @param listener 上下线消息回调
     * @return 用于反注册的句柄
     */
    public AutoCloseable onPresence(Consumer<ThingsLinkInboundEvent.DevicePresenceMessage> listener) {
        Objects.requireNonNull(listener, "监听器不能为空");
        return onAnyEvent(event -> {
            if (event instanceof ThingsLinkInboundEvent.DevicePresenceMessage msg) {
                listener.accept(msg);
            }
        });
    }

    /**
     * 注册强类型命令回复监听器。
     *
     * @param listener 命令回复回调
     * @return 用于反注册的句柄
     */
    public AutoCloseable onCommandReply(Consumer<ThingsLinkInboundEvent.CommandReplyMessage> listener) {
        Objects.requireNonNull(listener, "监听器不能为空");
        return onAnyEvent(event -> {
            if (event instanceof ThingsLinkInboundEvent.CommandReplyMessage msg) {
                listener.accept(msg);
            }
        });
    }

    /**
     * 注册强类型告警消息监听器。
     *
     * @param listener 告警消息回调
     * @return 用于反注册的句柄
     */
    public AutoCloseable onAlarm(Consumer<ThingsLinkInboundEvent.AlarmEventMessage> listener) {
        Objects.requireNonNull(listener, "监听器不能为空");
        return onAnyEvent(event -> {
            if (event instanceof ThingsLinkInboundEvent.AlarmEventMessage msg) {
                listener.accept(msg);
            }
        });
    }

    /**
     * 注册强类型自定义数据流监听器。
     *
     * @param listener 原始数据流回调
     * @return 用于反注册的句柄
     */
    public AutoCloseable onData(Consumer<ThingsLinkInboundEvent.DeviceDataMessage> listener) {
        Objects.requireNonNull(listener, "监听器不能为空");
        return onAnyEvent(event -> {
            if (event instanceof ThingsLinkInboundEvent.DeviceDataMessage msg) {
                listener.accept(msg);
            }
        });
    }

    /**
     * 向所有已注册监听器分发一条入站事件。
     *
     * @param event 统一入站事件
     */
    public void dispatch(ThingsLinkInboundEvent event) {
        if (event == null) {
            return;
        }
        for (Consumer<ThingsLinkInboundEvent> listener : allListeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException failure) {
                log.error("入站事件监听器执行失败 [channel={}, deviceId={}]: {}",
                        event.channel(), event.deviceId(), failure.getMessage(), failure);
            }
        }
    }

    /**
     * 获取当前已注册监听器数量。
     *
     * @return 监听器数量
     */
    public int listenerCount() {
        return allListeners.size();
    }
}
