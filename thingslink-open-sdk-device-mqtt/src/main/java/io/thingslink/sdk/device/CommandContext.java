package io.thingslink.sdk.device;

import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 设备侧下行命令执行上下文，提供诚实的分阶段回复原语（{@code ACK} / {@code SUCCESS} / {@code FAILED}）。
 *
 * <p>严禁将底层串口/协议 ACK 冒充物理执行 {@code SUCCESS}；仅在真实业务副作用完成并核验后调用 {@link #replySuccess(Map)}。
 */
public final class CommandContext {

    private final UUID commandId;
    private final String targetDeviceKey;
    private final String commandKey;
    private final JsonNode input;
    private final int attempt;
    private final ReplyPublisher publisher;

    /**
     * 命令回复内部发布回调。
     */
    @FunctionalInterface
    interface ReplyPublisher {
        void publish(String status, Map<String, Object> output, String errorCode, String message, boolean persist);
    }

    CommandContext(
            UUID commandId,
            String targetDeviceKey,
            String commandKey,
            JsonNode input,
            int attempt,
            ReplyPublisher publisher) {
        this.commandId = Objects.requireNonNull(commandId, "commandId 不能为空");
        this.targetDeviceKey = targetDeviceKey;
        this.commandKey = commandKey;
        this.input = input;
        this.attempt = attempt;
        this.publisher = Objects.requireNonNull(publisher, "publisher 不能为空");
    }

    /**
     * 获取平台下发的命令唯一 UUIDv7。
     *
     * @return 命令 ID
     */
    public UUID commandId() {
        return commandId;
    }

    /**
     * 获取目标设备协议键（网关场景可用于路由到指定子设备）。
     *
     * @return 目标设备键
     */
    public String targetDeviceKey() {
        return targetDeviceKey;
    }

    /**
     * 获取命令键。
     *
     * @return 命令键
     */
    public String commandKey() {
        return commandKey;
    }

    /**
     * 获取命令输入参数 JSON 对象节点。
     *
     * @return 入参节点
     */
    public JsonNode input() {
        return input;
    }

    /**
     * 获取平台诊断重试序号（仅用于诊断日志，不可作幂等键）。
     *
     * @return 投递尝试序号
     */
    public int attempt() {
        return attempt;
    }

    /**
     * 回复 {@code ACK} 表示设备已收到并开始执行命令（非终态）。
     */
    public void replyAck() {
        publisher.publish("ACK", null, null, null, false);
    }

    /**
     * 回复 {@code SUCCESS} 并持久化保存本次执行结果，后续同 {@code commandId} 重投将自动重发本结果。
     *
     * @param output 可选业务输出对象（可为 null 或空 Map）
     */
    public void replySuccess(Map<String, Object> output) {
        publisher.publish("SUCCESS", output == null ? Map.of() : output, null, null, true);
    }

    /**
     * 回复 {@code FAILED} 并持久化保存失败原因。
     *
     * @param errorCode 稳定错误码（最长 64 字符）
     * @param message   可读失败说明（最长 500 字符）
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
