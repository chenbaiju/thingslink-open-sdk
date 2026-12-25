package io.thingslink.sdk.receiver.mqtt;

import java.time.Instant;

/**
 * 实时通道断线重连后的 REST 补拉回调接口。
 *
 * <p>App MQTT 与公开实时票据属于零离线会话的实时推送通道，不是唯一事实源；
 * 每次断线重连成功后，SDK 会回调本接口告知断链起始时刻，业务方可按需调用
 * {@code ThingsLinkClient.devices().queryCurrentValues(...)} 或 {@code listEvents(...)} 补齐漏数。
 */
@FunctionalInterface
public interface ResyncCallback {

    /**
     * 断线重连完成，需要业务侧执行一次状态对账或历史补拉。
     *
     * @param disconnectedSince 上一次断开连接或订阅失效的大致 UTC 时刻
     */
    void onResyncRequired(Instant disconnectedSince);
}
