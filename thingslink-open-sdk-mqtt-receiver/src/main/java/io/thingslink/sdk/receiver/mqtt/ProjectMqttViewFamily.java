package io.thingslink.sdk.receiver.mqtt;

import java.util.Optional;

/**
 * 项目 App MQTT View（{@code ProjectMqttView}）支持的 6 大消息族枚举。
 *
 * <p>主题后缀与平台 {@code ProjectMqttViewEvent.Family} 严格一致。
 */
public enum ProjectMqttViewFamily {

    /** 设备上报属性与平台下发/更新属性。 */
    ATTRIBUTES("attributes"),
    /** 设备逐次独立事件上报。 */
    EVENT("event/report"),
    /** 设备下行命令执行回复。 */
    COMMAND_REPLY("command/reply"),
    /** 设备自定义原始数据流。 */
    DATA("data"),
    /** 设备告警触发与恢复。 */
    ALARM("alarm"),
    /** 设备 MQTT 上线与离线状态变迁。 */
    ONLINE("online");

    private final String topicSuffix;

    ProjectMqttViewFamily(String topicSuffix) {
        this.topicSuffix = topicSuffix;
    }

    /**
     * 获取该消息族对应的标准主题后缀。
     *
     * @return 主题后缀
     */
    public String topicSuffix() {
        return topicSuffix;
    }

    /**
     * 根据主题后缀解析消息族。
     *
     * @param suffix 主题后缀（例如 {@code event/report}）
     * @return 匹配的消息族，未知后缀返回空
     */
    public static Optional<ProjectMqttViewFamily> fromTopicSuffix(String suffix) {
        if (suffix == null) {
            return Optional.empty();
        }
        for (ProjectMqttViewFamily family : values()) {
            if (family.topicSuffix.equals(suffix)) {
                return Optional.of(family);
            }
        }
        return Optional.empty();
    }
}
