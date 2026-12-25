package io.thingslink.sdk.device;

import io.thingslink.sdk.openapi.util.UuidV7Generator;

import java.util.UUID;

/**
 * ThingsLink 设备与网关标准 MQTT Topic 构造器。
 *
 * <p>严格遵守平台规范：{@code tc/v1/{projectKey}/{deviceKey}/{up|down}/{type}[/{parameter}]}，
 * 绝不将任何认证密钥拼入 Topic 路由段。
 */
public final class DeviceMqttTopics {

    private final String prefix;

    /**
     * 构造绑定指定项目与设备路由键的 Topic 构造器。
     *
     * @param projectKey 项目公开协议键
     * @param deviceKey  设备公开协议键
     */
    public DeviceMqttTopics(String projectKey, String deviceKey) {
        String validProject = UuidV7Generator.requireProtocolKey(projectKey, "projectKey");
        String validDevice = UuidV7Generator.requireProtocolKey(deviceKey, "deviceKey");
        this.prefix = "tc/v1/" + validProject + "/" + validDevice + "/";
    }

    /**
     * 获取当前设备的固定公开前缀 {@code tc/v1/{projectKey}/{deviceKey}/}。
     *
     * @return Topic 前缀
     */
    public String prefix() {
        return prefix;
    }

    /**
     * 获取设备下行通配订阅主题：{@code down/#}。
     *
     * @return 下行订阅主题
     */
    public String downWildcard() {
        return prefix + "down/#";
    }

    /**
     * 获取属性上报主题：{@code up/property/report}。
     *
     * @return 属性上报主题
     */
    public String upPropertyReport() {
        return prefix + "up/property/report";
    }

    /**
     * 获取独立逐次事件上报主题：{@code up/event/{eventKey}}。
     *
     * @param eventKey 事件键
     * @return 独立事件主题
     */
    public String upEvent(String eventKey) {
        return prefix + "up/event/" + UuidV7Generator.requireProtocolKey(eventKey, "eventKey");
    }

    /**
     * 获取下行命令执行回复主题：{@code up/command/{commandId}/reply}。
     *
     * @param commandId 平台下发的命令 UUIDv7
     * @return 命令回复主题
     */
    public String upCommandReply(UUID commandId) {
        if (!UuidV7Generator.isValidUuidV7(commandId)) {
            throw new IllegalArgumentException("commandId 必须是合法 UUIDv7");
        }
        return prefix + "up/command/" + commandId + "/reply";
    }

    /**
     * 获取平台期望属性设置回复主题：{@code up/property/set/reply}。
     *
     * @return 属性设置回复主题
     */
    public String upPropertySetReply() {
        return prefix + "up/property/set/reply";
    }

    /**
     * 获取业务持久化回执补查主题：{@code up/uplink/receipt/query}。
     *
     * @return 回执补查主题
     */
    public String upUplinkReceiptQuery() {
        return prefix + "up/uplink/receipt/query";
    }

    /**
     * 获取设备运行日志上报主题：{@code up/log}。
     *
     * @return 运行日志主题
     */
    public String upRuntimeLog() {
        return prefix + "up/log";
    }

    /**
     * 获取设备认证授时请求主题：{@code up/time/request}。
     *
     * @return 授时请求主题
     */
    public String upTimeRequest() {
        return prefix + "up/time/request";
    }

    /**
     * 获取网关拓扑操作主题（例如 {@code up/topo/add}、{@code up/sub/login}）。
     *
     * @param suffix 尾段路径
     * @return 完整网关上行主题
     */
    public String upGateway(String suffix) {
        return prefix + suffix;
    }

    /**
     * 获取网关批量子设备属性上报主题：{@code up/batch/report}。
     *
     * @return 批量上报主题
     */
    public String upBatchReport() {
        return prefix + "up/batch/report";
    }

    /**
     * 获取下行命令主题前缀：{@code down/command/}。
     *
     * @return 下行命令前缀
     */
    public String downCommandPrefix() {
        return prefix + "down/command/";
    }

    /**
     * 获取下行属性设置主题：{@code down/property/set}。
     *
     * @return 下行属性设置主题
     */
    public String downPropertySet() {
        return prefix + "down/property/set";
    }

    /**
     * 获取业务持久化回执主题：{@code down/uplink/receipt}。
     *
     * @return 业务回执主题
     */
    public String downUplinkReceipt() {
        return prefix + "down/uplink/receipt";
    }

    /**
     * 获取认证授时响应主题：{@code down/time/reply}。
     *
     * @return 授时响应主题
     */
    public String downTimeReply() {
        return prefix + "down/time/reply";
    }

    /**
     * 获取网关拓扑回执主题：{@code down/topo/reply}。
     *
     * @return 拓扑回执主题
     */
    public String downTopoReply() {
        return prefix + "down/topo/reply";
    }
}
