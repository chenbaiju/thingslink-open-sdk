package io.thingslink.sdk.openapi.command;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * 公开 API 命令下发、恢复与期望属性设置 DTO 集合。
 */
public final class OpenCommandDtos {

    private OpenCommandDtos() {
    }

    /**
     * 提交设备命令请求体（对齐 {@code OpenCommandSubmit}）。
     *
     * @param commandKey 命令键（{@code ^[A-Za-z0-9_-]{1,64}$}）
     * @param input      命令输入参数对象，不能为空
     */
    public record CommandSubmitRequest(
            String commandKey,
            Map<String, Object> input) {

        /**
         * 紧凑构造器：确保入参为不可变映射。
         */
        public CommandSubmitRequest {
            input = input == null ? Map.of() : Map.copyOf(input);
        }
    }

    /**
     * 设备命令受理与执行状态结果（对齐 {@code OpenCommandResult}）。
     *
     * @param commandId      平台生成的命令 ID
     * @param deviceId       目标设备 ID
     * @param commandKey     命令键
     * @param status         命令状态（如 PENDING / DISPATCHED / ACKNOWLEDGED / SUCCEEDED / FAILED / EXPIRED）
     * @param attemptCount   当前已尝试下发次数
     * @param maxAttempts    最大尝试次数
     * @param acceptedAt     平台受理时刻
     * @param dispatchedAt   下发时刻（可空）
     * @param acknowledgedAt 设备确认时刻（可空）
     * @param completedAt    终态完成时刻（可空）
     * @param output         设备返回输出载荷（可空）
     * @param failureCode    失败错误码（可空）
     * @param failureMessage 失败说明（可空）
     */
    public record CommandResult(
            UUID commandId,
            UUID deviceId,
            String commandKey,
            String status,
            int attemptCount,
            int maxAttempts,
            Instant acceptedAt,
            Instant dispatchedAt,
            Instant acknowledgedAt,
            Instant completedAt,
            JsonNode output,
            String failureCode,
            String failureMessage) {

        /**
         * 判断命令是否已进入终态。
         *
         * @return 终态返回 true
         */
        @JsonIgnore
        public boolean isTerminal() {
            return "SUCCEEDED".equals(status)
                    || "SUCCESS".equals(status)
                    || "FAILED".equals(status)
                    || "EXPIRED".equals(status)
                    || "CANCELLED".equals(status);
        }
    }

    /**
     * 下发平台期望属性闭集请求体（对齐 {@code OpenDevicePropertySetRequest}，2 字段闭集）。
     *
     * @param expectedModelVersionId 可选预期当前绑定物模型版本 ID（传入则严格 CAS，省略按当前绑定模型校验）
     * @param properties             1..50 个非空可写属性键值对（严格保留十进制数值精度）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PropertySetRequest(
            UUID expectedModelVersionId,
            Map<String, Object> properties) {

        /**
         * 紧凑构造器：保护性复制属性映射。
         */
        public PropertySetRequest {
            properties = properties == null ? Map.of() : Map.copyOf(properties);
        }

        /**
         * 单参便捷构造器：默认 {@code expectedModelVersionId = null}。
         *
         * @param properties 期望下发的属性键值对
         */
        public PropertySetRequest(Map<String, Object> properties) {
            this(null, properties);
        }
    }

    /**
     * 平台期望属性下发受理回执（对齐 {@code OpenDevicePropertyDownlinkResponse}，精确 7 字段，202 仅证明同事务受理）。
     *
     * @param operationId    平台属性原操作 ID
     * @param projectId      所属项目 ID
     * @param deviceId       目标设备 ID
     * @param modelVersionId 受理时冻结物模型版本 ID
     * @param kind           平台属性操作类型（固定 {@code DOWNLINK}）
     * @param acceptedAt     平台数据库受理时刻（UTC）
     * @param commandId      同事务关联设备命令 ID
     */
    public record PropertySetAccepted(
            UUID operationId,
            UUID projectId,
            UUID deviceId,
            UUID modelVersionId,
            String kind,
            Instant acceptedAt,
            UUID commandId) {
    }
}
