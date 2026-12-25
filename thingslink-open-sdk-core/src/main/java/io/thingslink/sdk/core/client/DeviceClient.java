package io.thingslink.sdk.core.client;

import io.thingslink.sdk.core.http.ThingsLinkHttpTransport;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.model.DeviceAccessProtocol;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.util.UuidV7Generator;

import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;

/**
 * 公开 API 设备管理、当前值、历史、拓扑、接入配置、事件与连接参数客户端。
 */
public final class DeviceClient {

    private final ThingsLinkHttpTransport transport;

    /**
     * 构造设备客户端。
     *
     * @param transport 受控 HTTP 传输器
     */
    public DeviceClient(ThingsLinkHttpTransport transport) {
        this.transport = Objects.requireNonNull(transport, "传输器不能为空");
    }

    /**
     * 游标分页读取设备目录（{@code GET /api/open/v1/devices}）。
     *
     * @param modelVersionId 可选物模型版本过滤
     * @param cursor         可选分页游标
     * @param limit          分页条数（1..50，可空）
     * @return 设备目录分页结果
     */
    public OpenDeviceDtos.DevicePage list(UUID modelVersionId, String cursor, Integer limit) {
        Map<String, String> params = new LinkedHashMap<>();
        if (modelVersionId != null) {
            params.put("modelVersionId", modelVersionId.toString());
        }
        if (cursor != null && !cursor.isBlank()) {
            params.put("cursor", cursor);
        }
        if (limit != null) {
            params.put("limit", Integer.toString(limit));
        }
        return transport.get("/api/open/v1/devices", params, OpenDeviceDtos.DevicePage.class);
    }

    /**
     * 以惰性游标迭代器顺序遍历项目内所有可见设备。
     *
     * @param modelVersionId 可选物模型版本过滤
     * @param pageSize       每页条数（1..50）
     * @return 设备惰性可迭代视图
     */
    public Iterable<OpenDeviceDtos.DeviceItem> listAll(UUID modelVersionId, int pageSize) {
        if (pageSize < 1 || pageSize > 50) {
            throw new IllegalArgumentException("每页条数必须在 1..50 之间");
        }
        return () -> new Iterator<>() {
            private Iterator<OpenDeviceDtos.DeviceItem> currentBatch = List.<OpenDeviceDtos.DeviceItem>of().iterator();
            private String nextCursor = null;
            private boolean hasMore = true;
            private boolean started = false;

            @Override
            public boolean hasNext() {
                while (!currentBatch.hasNext() && hasMore) {
                    if (started && (nextCursor == null || nextCursor.isBlank())) {
                        hasMore = false;
                        return false;
                    }
                    started = true;
                    OpenDeviceDtos.DevicePage page = list(modelVersionId, nextCursor, pageSize);
                    currentBatch = page.items().iterator();
                    hasMore = page.hasMore();
                    nextCursor = page.nextCursor();
                }
                return currentBatch.hasNext();
            }

            @Override
            public OpenDeviceDtos.DeviceItem next() {
                if (!hasNext()) {
                    throw new NoSuchElementException("没有更多设备记录");
                }
                return currentBatch.next();
            }
        };
    }

    /**
     * 读取单台设备安全元数据（{@code GET /api/open/v1/devices/{deviceId}}）。
     *
     * @param deviceId 设备 ID
     * @return 设备详情
     */
    public OpenDeviceDtos.DeviceDetail get(UUID deviceId) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        return transport.get("/api/open/v1/devices/" + deviceId, null, OpenDeviceDtos.DeviceDetail.class);
    }

    /**
     * 读取完整不可变物模型版本快照（{@code GET /api/open/v1/models/{versionId}}）。
     *
     * @param modelVersionId 不可变物模型版本 ID
     * @return 完整模型快照
     */
    public OpenDeviceDtos.DeviceModel getModel(UUID modelVersionId) {
        Objects.requireNonNull(modelVersionId, "modelVersionId 不能为空");
        return transport.get("/api/open/v1/models/" + modelVersionId, null, OpenDeviceDtos.DeviceModel.class);
    }

    /**
     * 批量查询精确模型当前值（{@code POST /api/open/v1/devices/current-values/query}）。
     *
     * @param request 批量查询条件（1..20 台设备）
     * @return 当前值响应
     */
    public OpenDeviceDtos.CurrentValuesResponse queryCurrentValues(OpenDeviceDtos.CurrentValuesRequest request) {
        Objects.requireNonNull(request, "当前值查询请求不能为空");
        return transport.postReadOnly("/api/open/v1/devices/current-values/query", request, OpenDeviceDtos.CurrentValuesResponse.class);
    }

    /**
     * 查询设备版本化属性历史（{@code GET /api/open/v1/devices/{deviceId}/history}）。
     *
     * @param deviceId               设备 ID
     * @param expectedModelVersionId 期望物模型版本 ID
     * @param propertyKey            属性键
     * @param from                   起始时刻（UTC）
     * @param to                     结束时刻（UTC）
     * @param granularity            粒度（RAW / ONE_MINUTE / ONE_HOUR / ONE_DAY）
     * @param aggregation            聚合方式（AVG / MIN / MAX / SUM / COUNT）
     * @return 历史采样结果（最多 2000 点）
     */
    public OpenDeviceDtos.PropertyHistoryResult getHistory(
            UUID deviceId,
            UUID expectedModelVersionId,
            String propertyKey,
            Instant from,
            Instant to,
            String granularity,
            String aggregation) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        Objects.requireNonNull(expectedModelVersionId, "expectedModelVersionId 不能为空");
        UuidV7Generator.requireMemberKey(propertyKey, "propertyKey");
        Objects.requireNonNull(from, "from 不能为空");
        Objects.requireNonNull(to, "to 不能为空");

        Map<String, String> params = new LinkedHashMap<>();
        params.put("expectedModelVersionId", expectedModelVersionId.toString());
        params.put("propertyKey", propertyKey);
        params.put("from", from.toString());
        params.put("to", to.toString());
        params.put("granularity", Objects.requireNonNull(granularity, "granularity 不能为空"));
        params.put("aggregation", Objects.requireNonNull(aggregation, "aggregation 不能为空"));
        return transport.get("/api/open/v1/devices/" + deviceId + "/history", params, OpenDeviceDtos.PropertyHistoryResult.class);
    }

    /**
     * 原子创建设备并生成加密接入凭据（{@code POST /api/open/v1/devices}，受套餐设备上限 30035 与按量计费约束）。
     *
     * @param idempotencyKey 必填幂等键
     * @param request        建档请求
     * @return 新建设备安全投影
     */
    public OpenDeviceDtos.DeviceRecord create(String idempotencyKey, OpenDeviceDtos.CreateDeviceRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("创建设备必须提供非空 Idempotency-Key");
        }
        Objects.requireNonNull(request, "创建设备请求不能为空");
        if (request.deviceKey() != null && !request.deviceKey().isBlank()) {
            UuidV7Generator.requireProtocolKey(request.deviceKey(), "deviceKey");
        }
        return transport.postWrite("/api/open/v1/devices", idempotencyKey, request, OpenDeviceDtos.DeviceRecord.class);
    }

    /**
     * 快捷创建设备（必填幂等键）。
     *
     * @param idempotencyKey 必填幂等键
     * @param deviceTypeId   已发布设备类型 ID（可空）
     * @param deviceKey      可选设备协议键
     * @param name           设备显示名称
     * @return 新建设备安全投影
     */
    public OpenDeviceDtos.DeviceRecord create(
            String idempotencyKey,
            UUID deviceTypeId,
            String deviceKey,
            String name) {
        return create(idempotencyKey, new OpenDeviceDtos.CreateDeviceRequest(deviceTypeId, deviceKey, name, null, null));
    }

    /**
     * 更新设备名称、说明与位置（{@code PUT /api/open/v1/devices/{deviceId}}，不可变更 {@code deviceKey}）。
     *
     * @param deviceId 设备 ID
     * @param request  更新请求
     * @return 更新后的设备安全投影
     */
    public OpenDeviceDtos.DeviceRecord update(UUID deviceId, OpenDeviceDtos.UpdateDeviceRequest request) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        Objects.requireNonNull(request, "更新请求不能为空");
        return transport.putWrite("/api/open/v1/devices/" + deviceId, null, request, OpenDeviceDtos.DeviceRecord.class);
    }

    /**
     * 显式向前升级设备绑定的不可变物模型版本（{@code POST /api/open/v1/devices/{deviceId}/thing-model-binding/upgrades}）。
     *
     * @param deviceId                 设备 ID
     * @param expectedCurrentVersionId 预期当前绑定版本 ID（CAS）
     * @param targetVersionId          严格更高的目标物模型版本 ID
     * @param transitionKey            客户端稳定幂等转换键 UUID
     * @return 不可变绑定升级转换事实
     */
    public OpenDeviceDtos.ThingModelBindingTransition upgradeModelBinding(
            UUID deviceId,
            UUID expectedCurrentVersionId,
            UUID targetVersionId,
            UUID transitionKey) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        Objects.requireNonNull(expectedCurrentVersionId, "expectedCurrentVersionId 不能为空");
        Objects.requireNonNull(targetVersionId, "targetVersionId 不能为空");
        Objects.requireNonNull(transitionKey, "transitionKey 不能为空");
        return transport.postWrite(
                "/api/open/v1/devices/" + deviceId + "/thing-model-binding/upgrades",
                null,
                new OpenDeviceDtos.UpgradeThingModelBindingRequest(expectedCurrentVersionId, targetVersionId, transitionKey),
                OpenDeviceDtos.ThingModelBindingTransition.class);
    }

    /**
     * 查询设备接入配置安全视图（{@code GET /api/open/v1/devices/{deviceId}/access-config}）。
     *
     * @param deviceId 设备 ID
     * @return 七字段接入配置安全视图
     */
    public OpenDeviceDtos.DeviceAccessConfig getAccessConfig(UUID deviceId) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        return transport.get("/api/open/v1/devices/" + deviceId + "/access-config", null, OpenDeviceDtos.DeviceAccessConfig.class);
    }

    /**
     * 修改设备接入协议与启停配置（{@code PUT /api/open/v1/devices/{deviceId}/access-config}，停用时立即踢断旧会话）。
     *
     * @param deviceId              设备 ID
     * @param expectedConfigVersion 期望当前配置版本号（十进制字符串，CAS 校验）
     * @param protocol              目标接入传输协议
     * @param enabled               是否允许接入
     * @return 更新后的接入配置安全视图
     */
    public OpenDeviceDtos.DeviceAccessConfig updateAccessConfig(
            UUID deviceId,
            String expectedConfigVersion,
            DeviceAccessProtocol protocol,
            boolean enabled) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        if (expectedConfigVersion == null || expectedConfigVersion.isBlank()) {
            throw new IllegalArgumentException("expectedConfigVersion 不能为空");
        }
        Objects.requireNonNull(protocol, "protocol 不能为空");
        return transport.putWrite(
                "/api/open/v1/devices/" + deviceId + "/access-config",
                null,
                new OpenDeviceDtos.UpdateDeviceAccessConfigRequest(expectedConfigVersion.trim(), protocol, enabled),
                OpenDeviceDtos.DeviceAccessConfig.class);
    }

    /**
     * 读取设备 MQTT 与标准协议连接参数（高敏，需 {@code credential:read} Scope）。
     *
     * @param deviceId 设备 ID
     * @return 九字段连接参数与 Broker 接入端点（已脱敏 {@code toString}）
     */
    public OpenDeviceDtos.DeviceConnectionAccess getConnectionAccess(UUID deviceId) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        return transport.get("/api/open/v1/devices/" + deviceId + "/connection-access", null, OpenDeviceDtos.DeviceConnectionAccess.class);
    }

    /**
     * 绑定或换绑子设备到目标网关（{@code POST /api/open/v1/device-topologies}）。
     *
     * @param gatewayId   目标网关设备 ID
     * @param subDeviceId 目标子设备 ID
     * @return 有效拓扑绑定投影
     */
    public OpenDeviceDtos.DeviceTopology bindTopology(UUID gatewayId, UUID subDeviceId) {
        Objects.requireNonNull(gatewayId, "gatewayId 不能为空");
        Objects.requireNonNull(subDeviceId, "subDeviceId 不能为空");
        return transport.postWrite(
                "/api/open/v1/device-topologies",
                null,
                new OpenDeviceDtos.DeviceTopologyRequest(subDeviceId, gatewayId),
                OpenDeviceDtos.DeviceTopology.class);
    }

    /**
     * 解绑指定子设备的网关拓扑关系（{@code DELETE /api/open/v1/device-topologies/{subDeviceId}}）。
     *
     * @param subDeviceId 子设备 ID
     */
    public void unbindTopology(UUID subDeviceId) {
        Objects.requireNonNull(subDeviceId, "subDeviceId 不能为空");
        transport.deleteWrite("/api/open/v1/device-topologies/" + subDeviceId, null);
    }

    /**
     * 解绑网关与子设备拓扑关系（已废弃，请改用 {@link #unbindTopology(UUID)}）。
     *
     * @param gatewayDeviceId 网关设备 ID（仅作非空兼容校验，服务端按 {@code subDeviceId} 路径唯一解绑）
     * @param subDeviceId     子设备 ID
     */
    @Deprecated
    public void unbindTopology(UUID gatewayDeviceId, UUID subDeviceId) {
        Objects.requireNonNull(gatewayDeviceId, "gatewayDeviceId 不能为空");
        unbindTopology(subDeviceId);
    }

    /**
     * 游标分页查询设备逐次独立事件历史（{@code GET /api/open/v1/devices/{deviceId}/events}，支持全部 7 个查询条件）。
     *
     * @param deviceId            设备 ID
     * @param eventKey            可选事件键过滤
     * @param level               可选事件级别过滤
     * @param thingModelVersionId 可选物模型版本 ID 过滤
     * @param from                可选起始时间（UTC）
     * @param to                  可选结束时间（UTC）
     * @param cursor              可选分页游标
     * @param limit               可选每页条数
     * @return 事件历史分页与有效保留窗口响应
     */
    public OpenDeviceDtos.DeviceEventPage listEvents(
            UUID deviceId,
            String eventKey,
            EventLevel level,
            UUID thingModelVersionId,
            Instant from,
            Instant to,
            String cursor,
            Integer limit) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        Map<String, String> params = new LinkedHashMap<>();
        if (eventKey != null && !eventKey.isBlank()) {
            params.put("eventKey", eventKey);
        }
        if (level != null) {
            params.put("level", level.name());
        }
        if (thingModelVersionId != null) {
            params.put("thingModelVersionId", thingModelVersionId.toString());
        }
        if (from != null) {
            params.put("from", from.toString());
        }
        if (to != null) {
            params.put("to", to.toString());
        }
        if (cursor != null && !cursor.isBlank()) {
            params.put("cursor", cursor);
        }
        if (limit != null) {
            params.put("limit", Integer.toString(limit));
        }
        return transport.get("/api/open/v1/devices/" + deviceId + "/events", params, OpenDeviceDtos.DeviceEventPage.class);
    }

    /**
     * 游标分页查询设备逐次独立事件历史（常用重载，不限定事件级别与物模型版本）。
     *
     * @param deviceId 设备 ID
     * @param eventKey 可选事件键过滤
     * @param from     可选起始时间
     * @param to       可选结束时间
     * @param cursor   可选分页游标
     * @param limit    可选每页条数
     * @return 事件历史分页响应
     */
    public OpenDeviceDtos.DeviceEventPage listEvents(
            UUID deviceId,
            String eventKey,
            Instant from,
            Instant to,
            String cursor,
            Integer limit) {
        return listEvents(deviceId, eventKey, null, null, from, to, cursor, limit);
    }

    /**
     * 按消息 ID 查询单条设备独立事件完整详情（{@code GET /api/open/v1/devices/{deviceId}/events/{messageId}}）。
     *
     * @param deviceId  设备 ID
     * @param messageId 事件消息 UUIDv7
     * @return 14 字段事件原事实详情
     */
    public OpenDeviceDtos.DeviceEventItem getEvent(UUID deviceId, UUID messageId) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        Objects.requireNonNull(messageId, "messageId 不能为空");
        return transport.get("/api/open/v1/devices/" + deviceId + "/events/" + messageId, null, OpenDeviceDtos.DeviceEventItem.class);
    }
}
