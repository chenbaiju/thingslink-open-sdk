package io.thingslink.sdk.core.client;

import io.thingslink.sdk.core.http.ThingsLinkHttpTransport;
import io.thingslink.sdk.openapi.alarm.OpenAlarmDtos;

import java.util.Objects;

/**
 * 公开 API 设备告警只读查询客户端（需 {@code alarm:read} Scope）。
 */
public final class AlarmClient {

    private final ThingsLinkHttpTransport transport;

    /**
     * 构造告警查询客户端。
     *
     * @param transport 受控 HTTP 传输器
     */
    public AlarmClient(ThingsLinkHttpTransport transport) {
        this.transport = Objects.requireNonNull(transport, "传输器不能为空");
    }

    /**
     * 按设备与模型版本只读查询告警分页结果（{@code POST /api/open/v1/alarms/query}）。
     *
     * <p>发起网络请求前执行本地快速校验：设备数必须在 {@code 1..20} 之间，
     * {@code conditionStates}、{@code ackStates}、{@code severities} 均不能为空，
     * 可选 {@code limit} 须在 {@code 1..50} 之间。
     *
     * @param request 告警查询条件
     * @return 告警游标分页结果
     */
    public OpenAlarmDtos.AlarmPage query(OpenAlarmDtos.AlarmQueryRequest request) {
        Objects.requireNonNull(request, "告警查询请求不能为空");
        if (request.devices().isEmpty() || request.devices().size() > 20) {
            throw new IllegalArgumentException("告警查询设备列表数量必须在 1..20 之间");
        }
        if (request.conditionStates().isEmpty()) {
            throw new IllegalArgumentException("告警查询 conditionStates 不能为空，请至少指定一种条件状态或使用 AlarmQueryRequest.allStates");
        }
        if (request.ackStates().isEmpty()) {
            throw new IllegalArgumentException("告警查询 ackStates 不能为空，请至少指定一种确认状态或使用 AlarmQueryRequest.allStates");
        }
        if (request.severities().isEmpty()) {
            throw new IllegalArgumentException("告警查询 severities 不能为空，请至少指定一种告警级别或使用 AlarmQueryRequest.allStates");
        }
        if (request.limit() != null && (request.limit() < 1 || request.limit() > 50)) {
            throw new IllegalArgumentException("告警查询分页条数 limit 必须在 1..50 之间");
        }
        return transport.postReadOnly("/api/open/v1/alarms/query", request, OpenAlarmDtos.AlarmPage.class);
    }
}
