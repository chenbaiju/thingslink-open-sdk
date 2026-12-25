package io.thingslink.sdk.device;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 设备下行命令与属性设置去重存储扩展点。
 *
 * <p>严格落实 ThingsLink 铁律：对 QoS 1 重复投递的相同 {@code commandId} / {@code requestId}，
 * 必须直接重发首次保存的业务回复结果，绝不重复驱动继电器/门锁等物理副作用。
 */
public interface CommandDeduplicationStore {

    /**
     * 首次保存的命令/属性设置回复记录。
     *
     * @param status    回复状态（SUCCESS / FAILED）
     * @param output    成功输出对象（可空）
     * @param errorCode 失败错误码（不超过 64 字符，可空）
     * @param message   失败说明（不超过 500 字符，可空）
     */
    record SavedReply(
            String status,
            Map<String, Object> output,
            String errorCode,
            String message) {

        /**
         * 紧凑构造器：保护性复制输出映射。
         */
        public SavedReply {
            output = output == null ? Map.of() : Map.copyOf(output);
        }
    }

    /**
     * 查询指定下行请求是否已有已保存的终态回复。
     *
     * @param operationId 命令 {@code commandId} 或属性设置 {@code requestId}
     * @return 已保存的回复，不存在时返回空
     */
    Optional<SavedReply> findSavedReply(UUID operationId);

    /**
     * 尝试声明开始处理指定下行请求（防止并发重投同时触发物理执行）。
     *
     * @param operationId 命令或请求 UUIDv7
     * @return 首次获得处理权返回 true；若已在处理或已完成返回 false
     */
    boolean tryBeginProcessing(UUID operationId);

    /**
     * 持久化保存终态业务回复结果。
     *
     * @param operationId 命令或请求 UUIDv7
     * @param reply       终态回复对象
     */
    void saveReply(UUID operationId, SavedReply reply);
}
