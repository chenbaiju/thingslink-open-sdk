package io.thingslink.sdk.openapi.alarm;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 公开 API 告警查询请求与分页响应 DTO 集合。
 */
public final class OpenAlarmDtos {

    private OpenAlarmDtos() {
    }

    /**
     * 告警查询的设备与期望模型版本条件（对齐 {@code OpenAlarmQueryDeviceRequest}）。
     *
     * @param deviceId               设备 ID
     * @param expectedModelVersionId 期望不可变物模型版本 ID
     */
    public record AlarmQueryDevice(
            UUID deviceId,
            UUID expectedModelVersionId) {
    }

    /**
     * 设备告警只读查询请求（对齐 {@code OpenAlarmQueryRequest}）。
     *
     * @param devices         待查询设备列表（1..20）
     * @param conditionStates 条件状态筛选（PENDING / ACTIVE / CLEARED）
     * @param ackStates       确认状态筛选（UNACKNOWLEDGED / ACKNOWLEDGED）
     * @param severities      级别筛选（CRITICAL / MAJOR / MINOR / WARNING / INFO）
     * @param cursor          可选分页游标
     * @param limit           分页条数（1..50）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AlarmQueryRequest(
            List<AlarmQueryDevice> devices,
            List<String> conditionStates,
            List<String> ackStates,
            List<String> severities,
            String cursor,
            Integer limit) {

        /** 公开告警查询全量条件状态枚举。 */
        public static final List<String> ALL_CONDITION_STATES = List.of("PENDING", "ACTIVE", "CLEARED");
        /** 公开告警查询全量确认状态枚举。 */
        public static final List<String> ALL_ACK_STATES = List.of("UNACKNOWLEDGED", "ACKNOWLEDGED");
        /** 公开告警查询全量告警级别枚举。 */
        public static final List<String> ALL_SEVERITIES = List.of("CRITICAL", "MAJOR", "MINOR", "WARNING", "INFO");

        /**
         * 紧凑构造器：保护性复制集合参数。
         */
        public AlarmQueryRequest {
            devices = devices == null ? List.of() : List.copyOf(devices);
            conditionStates = conditionStates == null ? List.of() : List.copyOf(conditionStates);
            ackStates = ackStates == null ? List.of() : List.copyOf(ackStates);
            severities = severities == null ? List.of() : List.copyOf(severities);
        }

        /**
         * 构造覆盖全部条件状态、确认状态与告警级别的便捷告警查询请求。
         *
         * @param devices 待查询设备列表（1..20）
         * @param cursor  可选分页游标
         * @param limit   可选分页条数（1..50）
         * @return 填充全量必填枚举集合的查询请求
         */
        public static AlarmQueryRequest allStates(List<AlarmQueryDevice> devices, String cursor, Integer limit) {
            return new AlarmQueryRequest(devices, ALL_CONDITION_STATES, ALL_ACK_STATES, ALL_SEVERITIES, cursor, limit);
        }
    }

    /**
     * 告警查询结果单条记录（对齐 {@code AlarmDeviceQueryItem}）。
     *
     * @param id               告警事故 ID
     * @param deviceId         来源设备 ID
     * @param alarmType        告警类型
     * @param severity         告警级别
     * @param conditionState   条件状态
     * @param ackState         确认状态
     * @param firstConditionAt 首次条件成立时间
     * @param activatedAt      激活时间（可空）
     * @param clearedAt        清除时间（可空）
     * @param acknowledgedAt   确认时间（可空）
     * @param lastReceivedAt   最近接收时间
     * @param version          乐观锁版本号
     */
    public record AlarmQueryItem(
            UUID id,
            UUID deviceId,
            String alarmType,
            String severity,
            String conditionState,
            String ackState,
            Instant firstConditionAt,
            Instant activatedAt,
            Instant clearedAt,
            Instant acknowledgedAt,
            Instant lastReceivedAt,
            int version) {
    }

    /**
     * 告警游标分页结果。
     *
     * @param items      当前页告警列表
     * @param nextCursor 下一页游标（无更多页时为 null）
     * @param hasMore    是否存在下一页
     */
    public record AlarmPage(
            List<AlarmQueryItem> items,
            String nextCursor,
            boolean hasMore) {

        /**
         * 紧凑构造器：复制告警条目列表。
         */
        public AlarmPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
