package io.thingslink.sdk.device;

import java.time.Duration;

/**
 * 设备侧 MQTT 传输适配层抽象。
 *
 * <p>生产默认实现基于 Eclipse Paho MQTT 3.1.1（TLS 1.2+ / WSS），单元测试可注入内存模拟传输验证全协议状态机。
 */
public interface MqttTransportAdapter extends AutoCloseable {

    /**
     * 下行消息与连接状态回调接口。
     */
    interface Listener {
        /**
         * 底层 MQTT 连接或自动重连建立成功。
         *
         * @param reconnect 是否为断线后的重连
         */
        void onConnected(boolean reconnect);

        /**
         * 底层连接断开通知。
         *
         * @param cause 断链原因
         */
        void onDisconnected(Throwable cause);

        /**
         * 收到下行 MQTT 消息。
         *
         * @param topic   主题
         * @param payload UTF-8 原始字节载荷
         */
        void onMessage(String topic, byte[] payload);
    }

    /**
     * 建立 MQTT 会话连接（等待 CONNACK）。
     *
     * @param username       认证用户名
     * @param password       认证密码字符数组（适配器内部不得写入日志）
     * @param clientId       稳定可诊断客户端标识
     * @param connectTimeout 建连超时
     * @param keepAliveSec   保活心跳秒数
     * @param listener       事件回调监听器
     */
    void connect(
            String username,
            char[] password,
            String clientId,
            Duration connectTimeout,
            int keepAliveSec,
            Listener listener);

    /**
     * 订阅下行主题过滤器（QoS 1，同步等待 SUBACK 才返回）。
     *
     * @param topicFilter 主题过滤器
     */
    void subscribeQos1(String topicFilter);

    /**
     * 以 QoS 1 且 {@code retained=false} 发布一条消息（同步等待 Broker PUBACK）。
     *
     * @param topic   发布主题
     * @param payload UTF-8 原始载荷字节
     */
    void publishQos1(String topic, byte[] payload);

    /**
     * 查询当前底层是否处于已连接状态。
     *
     * @return 已连接返回 true
     */
    boolean isConnected();

    /**
     * 关闭并释放底层网络资源。
     */
    @Override
    void close();
}
