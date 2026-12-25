package io.thingslink.sdk.core;

import io.thingslink.sdk.core.client.AlarmClient;
import io.thingslink.sdk.core.client.CommandClient;
import io.thingslink.sdk.core.client.DeviceClient;
import io.thingslink.sdk.core.client.ModelClient;
import io.thingslink.sdk.core.client.RealtimeClient;
import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.http.ThingsLinkHttpTransport;

import java.util.Objects;

/**
 * ThingsLink 公网 SaaS（{@code thingslink.io}）纯 Java 21 北向开放客户端主入口。
 *
 * <p>本客户端仅使用项目 {@code X-Api-Key} 访问公开协议端点，零平台后端源码依赖、零数据库依赖；
 * 使用完毕后建议通过 try-with-resources 或调用 {@link #close()} 释放底层 HTTP 连接池。
 */
public final class ThingsLinkClient implements AutoCloseable {

    private final ThingsLinkClientConfig config;
    private final ThingsLinkHttpTransport transport;
    private final ModelClient models;
    private final DeviceClient devices;
    private final CommandClient commands;
    private final AlarmClient alarms;
    private final RealtimeClient realtime;

    private ThingsLinkClient(ThingsLinkClientConfig config) {
        this.config = Objects.requireNonNull(config, "客户端配置不能为空");
        this.transport = new ThingsLinkHttpTransport(config);
        this.models = new ModelClient(transport);
        this.devices = new DeviceClient(transport);
        this.commands = new CommandClient(transport);
        this.alarms = new AlarmClient(transport);
        this.realtime = new RealtimeClient(transport);
    }

    /**
     * 使用给定配置创建 ThingsLink 客户端实例。
     *
     * @param config 不可变客户端配置
     * @return 客户端实例
     */
    public static ThingsLinkClient create(ThingsLinkClientConfig config) {
        return new ThingsLinkClient(config);
    }

    /**
     * 使用默认公网地址（{@code https://api.thingslink.io}）与项目 API Key 快速创建客户端。
     *
     * @param apiKey 在 {@code thingslink.io} 签发的项目 API Key
     * @return 客户端实例
     */
    public static ThingsLinkClient forPublicCloud(String apiKey) {
        return create(ThingsLinkClientConfig.builder().apiKey(apiKey).build());
    }

    /**
     * 获取当前客户端不可变配置。
     *
     * @return 客户端配置
     */
    public ThingsLinkClientConfig config() {
        return config;
    }

    /**
     * 获取设备类型与声明式物模型客户端。
     *
     * @return 物模型客户端
     */
    public ModelClient models() {
        return models;
    }

    /**
     * 获取设备管理、当前值、历史、事件与凭据读取客户端。
     *
     * @return 设备客户端
     */
    public DeviceClient devices() {
        return devices;
    }

    /**
     * 获取下行命令与期望属性设置客户端。
     *
     * @return 命令客户端
     */
    public CommandClient commands() {
        return commands;
    }

    /**
     * 获取只读告警查询客户端。
     *
     * @return 告警客户端
     */
    public AlarmClient alarms() {
        return alarms;
    }

    /**
     * 获取实时票据与项目 App MQTT 接入客户端。
     *
     * @return 实时客户端
     */
    public RealtimeClient realtime() {
        return realtime;
    }

    /**
     * 关闭底层传输资源。
     */
    @Override
    public void close() {
        transport.close();
    }
}
