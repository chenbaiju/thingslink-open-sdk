package io.thingslink.sdk.device;

import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 设备侧下行期望属性设置（{@code down/property/set}）处理上下文。
 */
public final class PropertySetContext {

    private final UUID requestId;
    private final String targetDeviceKey;
    private final JsonNode properties;
    private final int attempt;
    private final CommandContext.ReplyPublisher publisher;

    PropertySetContext(
            UUID requestId,
            String targetDeviceKey,
            JsonNode properties,
            int attempt,
            CommandContext.ReplyPublisher publisher) {
        this.requestId = Objects.requireNonNull(requestId, "requestId 不能为空");
        this.targetDeviceKey = targetDeviceKey;
        this.properties = properties;
        this.attempt = attempt;
        this.publisher = Objects.requireNonNull(publisher, "publisher 不能为空");
    }

    /**
     * 获取期望属性设置请求唯一 UUIDv7。
     *
     * @return 请求 ID
     */
    public UUID requestId() {
        return requestId;
    }

    /**
     * 获取目标设备协议键。
     *
     * @return 目标设备键
     */
    public String targetDeviceKey() {
        return targetDeviceKey;
    }

    /**
     * 获取下发的期望属性 JSON 对象节点。
     *
     * @return 期望属性对象
     */
    public JsonNode properties() {
        return properties;
    }

    /**
     * 获取投递尝试诊断序号。
     *
     * @return 尝试序号
     */
    public int attempt() {
        return attempt;
    }

    /**
     * 回复 {@code ACK} 表示已受理期望属性设置。
     */
    public void replyAck() {
        publisher.publish("ACK", null, null, null, false);
    }

    /**
     * 回复 {@code SUCCESS} 并持久化本次属性设置结果。
     *
     * @param output 可选回显输出对象
     */
    public void replySuccess(Map<String, Object> output) {
        publisher.publish("SUCCESS", output == null ? Map.of() : output, null, null, true);
    }

    /**
     * 回复 {@code FAILED} 并持久化失败原因。
     *
     * @param errorCode 稳定错误码（不超过 64 字符）
     * @param message   失败说明（不超过 500 字符）
     */
    public void replyFailed(String errorCode, String message) {
        if (errorCode != null && errorCode.length() > 64) {
            throw new IllegalArgumentException("errorCode 长度不能超过 64 字符");
        }
        if (message != null && message.length() > 500) {
            throw new IllegalArgumentException("message 长度不能超过 500 字符");
        }
        publisher.publish("FAILED", null, errorCode, message, true);
    }
}
