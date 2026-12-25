package io.thingslink.sdk.receiver.mqtt;

import io.thingslink.sdk.openapi.util.DeviceMqttViewLocatorCodec;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 项目 App MQTT View 订阅主题构造与解析器（严格对齐平台 {@code ProjectMqttViewTopics}）。
 *
 * <p>所有主题均以 {@code tl-view-v1:<viewKey>/} 为固定前缀，禁止生成跨项目或全局通配订阅。
 */
public final class ProjectMqttViewTopicBuilder {

    /** 应用 MQTT 项目订阅视图用户名与主题固定前缀。 */
    public static final String VIEW_PREFIX = "tl-view-v1:";

    private ProjectMqttViewTopicBuilder() {
    }

    /**
     * 构造当前项目全设备、全 6 大消息族订阅过滤器：{@code tl-view-v1:<viewKey>/#}。
     *
     * @param viewKey 项目订阅视图 UUID
     * @return 合规 MQTT 主题过滤器
     */
    public static String projectAllEventsFilter(UUID viewKey) {
        Objects.requireNonNull(viewKey, "viewKey 不能为空");
        return VIEW_PREFIX + viewKey + "/#";
    }

    /**
     * 构造当前项目所有设备中指定消息族的订阅过滤器：{@code tl-view-v1:<viewKey>/+/<suffix>}。
     *
     * @param viewKey 项目订阅视图 UUID
     * @param family  目标消息族
     * @return 合规 MQTT 主题过滤器
     */
    public static String projectFamilyFilter(UUID viewKey, ProjectMqttViewFamily family) {
        Objects.requireNonNull(viewKey, "viewKey 不能为空");
        Objects.requireNonNull(family, "family 不能为空");
        return VIEW_PREFIX + viewKey + "/+/" + family.topicSuffix();
    }

    /**
     * 构造单台设备的全消息族订阅过滤器：{@code tl-view-v1:<viewKey>/<tlv1_locator>/#}。
     *
     * @param viewKey  项目订阅视图 UUID
     * @param deviceId 目标设备 UUID
     * @return 合规 MQTT 主题过滤器
     */
    public static String deviceAllEventsFilter(UUID viewKey, UUID deviceId) {
        Objects.requireNonNull(viewKey, "viewKey 不能为空");
        return VIEW_PREFIX + viewKey + "/" + DeviceMqttViewLocatorCodec.encode(deviceId) + "/#";
    }

    /**
     * 构造单台设备指定消息族的精确主题：{@code tl-view-v1:<viewKey>/<tlv1_locator>/<suffix>}。
     *
     * @param viewKey  项目订阅视图 UUID
     * @param deviceId 目标设备 UUID
     * @param family   目标消息族
     * @return 精确主题字符串
     */
    public static String exactEventTopic(UUID viewKey, UUID deviceId, ProjectMqttViewFamily family) {
        Objects.requireNonNull(viewKey, "viewKey 不能为空");
        Objects.requireNonNull(family, "family 不能为空");
        return VIEW_PREFIX + viewKey + "/" + DeviceMqttViewLocatorCodec.encode(deviceId) + "/" + family.topicSuffix();
    }

    /**
     * 从入站 App MQTT 主题中解析设备定位符与消息族。
     *
     * @param topic 实际收到的 MQTT 主题
     * @return 解析结果，非合法项目视图主题时返回空
     */
    public static Optional<ParsedViewTopic> parseIncomingTopic(String topic) {
        if (topic == null || !topic.startsWith(VIEW_PREFIX)) {
            return Optional.empty();
        }
        int firstSlash = topic.indexOf('/');
        if (firstSlash < 0) {
            return Optional.empty();
        }
        String rawViewId = topic.substring(VIEW_PREFIX.length(), firstSlash);
        UUID viewKey;
        try {
            viewKey = UUID.fromString(rawViewId);
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
        int secondSlash = topic.indexOf('/', firstSlash + 1);
        if (secondSlash < 0 || secondSlash + 1 >= topic.length()) {
            return Optional.empty();
        }
        String locatorToken = topic.substring(firstSlash + 1, secondSlash);
        Optional<UUID> deviceId = DeviceMqttViewLocatorCodec.decode(locatorToken);
        if (deviceId.isEmpty()) {
            return Optional.empty();
        }
        String suffix = topic.substring(secondSlash + 1);
        Optional<ProjectMqttViewFamily> family = ProjectMqttViewFamily.fromTopicSuffix(suffix);
        return family.map(f -> new ParsedViewTopic(viewKey, deviceId.orElseThrow(), f));
    }

    /**
     * 解析后的 App MQTT 入站主题元数据。
     *
     * @param viewKey  项目订阅视图 UUID
     * @param deviceId 设备 UUID
     * @param family   消息族
     */
    public record ParsedViewTopic(UUID viewKey, UUID deviceId, ProjectMqttViewFamily family) {
    }
}
