package io.thingslink.sdk.openapi.device;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.thingslink.sdk.openapi.model.DeviceAccessProtocol;
import io.thingslink.sdk.openapi.model.EventLevel;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 公开 API 设备目录、当前值、历史、建档、拓扑、接入配置、事件与连接参数 DTO 集合。
 */
public final class OpenDeviceDtos {

    private OpenDeviceDtos() {
    }

    /**
     * 设备目录分页条目（对齐 {@code OpenDeviceItem}）。
     *
     * @param deviceId              设备 ID
     * @param name                  设备名称
     * @param deviceStatus          当前在线/生命周期状态
     * @param currentModelVersionId 当前绑定的不可变物模型版本 ID（可空）
     * @param createdAt             创建时间
     */
    public record DeviceItem(
            UUID deviceId,
            String name,
            String deviceStatus,
            UUID currentModelVersionId,
            Instant createdAt) {
    }

    /**
     * 设备安全元数据详情（对齐 {@code OpenDeviceDetail}）。
     *
     * @param deviceId              设备 ID
     * @param name                  设备名称
     * @param deviceStatus          当前状态
     * @param currentModelVersionId 当前绑定的不可变物模型版本 ID（可空）
     * @param createdAt             创建时间
     * @param lastOnlineAt          最近在线时刻（可空）
     */
    public record DeviceDetail(
            UUID deviceId,
            String name,
            String deviceStatus,
            UUID currentModelVersionId,
            Instant createdAt,
            Instant lastOnlineAt) {
    }

    /**
     * 设备目录游标分页结果（对齐 {@code OpenDevicePage}）。
     *
     * @param items      当前页设备列表
     * @param nextCursor 下一页游标（无更多页时为 null）
     * @param hasMore    是否存在下一页
     */
    public record DevicePage(
            List<DeviceItem> items,
            String nextCursor,
            boolean hasMore) {

        /**
         * 紧凑构造器：规整为不可变列表。
         */
        public DevicePage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * 完整不可变物模型快照（对齐 {@code OpenDeviceModel}）。
     *
     * @param versionId       物模型版本 ID
     * @param deviceTypeId    所属设备类型 ID
     * @param versionNumber   语义化版本号
     * @param digestAlgorithm 摘要算法
     * @param digest          快照摘要
     * @param publishedAt     发布时刻
     * @param snapshot        完整不可变模型快照 JSON 节点
     */
    public record DeviceModel(
            UUID versionId,
            UUID deviceTypeId,
            String versionNumber,
            String digestAlgorithm,
            String digest,
            Instant publishedAt,
            JsonNode snapshot) {
    }

    /**
     * 批量当前值查询的单个设备子项（对齐 {@code OpenCurrentDeviceRequest}）。
     *
     * @param deviceId               设备 ID
     * @param expectedModelVersionId 期望匹配的不可变物模型版本 ID
     * @param propertyKeys           待查询属性键列表（1..50）
     */
    public record CurrentDeviceQuery(
            UUID deviceId,
            UUID expectedModelVersionId,
            List<String> propertyKeys) {

        /**
         * 紧凑构造器：复制属性键列表。
         */
        public CurrentDeviceQuery {
            propertyKeys = propertyKeys == null ? List.of() : List.copyOf(propertyKeys);
        }
    }

    /**
     * 批量当前值查询请求体（对齐 {@code OpenCurrentRequest}）。
     *
     * @param devices 设备查询列表（1..20）
     */
    public record CurrentValuesRequest(List<CurrentDeviceQuery> devices) {

        /**
         * 紧凑构造器：复制设备查询列表。
         */
        public CurrentValuesRequest {
            devices = devices == null ? List.of() : List.copyOf(devices);
        }
    }

    /**
     * 单个属性的当前值状态条目（兼容 {@code VALUE} 与四种无值状态）。
     *
     * @param propertyKey            属性键
     * @param state                  状态值（VALUE / NO_VALUE / SOURCE_VERSION_UNKNOWN / SOURCE_MODEL_MISMATCH / CONTRACT_MISMATCH）
     * @param value                  精确 JSON 值节点（仅 VALUE 时非空）
     * @param occurredAt             设备采集时刻（仅 VALUE 时非空）
     * @param reportedModelVersionId 上报来源物模型版本 ID（仅 VALUE 时非空）
     */
    public record PropertyValueItem(
            String propertyKey,
            String state,
            JsonNode value,
            Instant occurredAt,
            UUID reportedModelVersionId) {

        /**
         * 判断当前属性是否包含有效采集值。
         *
         * @return 状态为 VALUE 且值节点非空时返回 true
         */
        public boolean hasValue() {
            return "VALUE".equals(state) && value != null && !value.isNull();
        }

        /**
         * 以高精度 {@link BigDecimal} 读取数值型属性值。
         *
         * @return 数值，非数值或无值时返回空
         */
        public Optional<BigDecimal> decimalValue() {
            if (!hasValue() || !value.isNumber()) {
                return Optional.empty();
            }
            return Optional.of(value.decimalValue());
        }
    }

    /**
     * 单台设备的当前值查询结果（对齐 {@code OpenDeviceCurrentValueDeviceItem}）。
     *
     * @param deviceId 设备 ID
     * @param status   可用状态（AVAILABLE / MODEL_MISMATCH / NOT_AVAILABLE）
     * @param values   属性结果列表
     */
    public record DeviceCurrentValues(
            UUID deviceId,
            String status,
            List<PropertyValueItem> values) {

        /**
         * 紧凑构造器：复制属性值列表。
         */
        public DeviceCurrentValues {
            values = values == null ? List.of() : List.copyOf(values);
        }
    }

    /**
     * 批量当前值查询响应（对齐 {@code OpenCurrentValuesResponse}）。
     *
     * @param devices 按请求顺序排列的设备结果
     */
    public record CurrentValuesResponse(List<DeviceCurrentValues> devices) {

        /**
         * 紧凑构造器：复制设备结果列表。
         */
        public CurrentValuesResponse {
            devices = devices == null ? List.of() : List.copyOf(devices);
        }
    }

    /**
     * 版本化属性历史单个采样点（对齐 {@code OpenPropertyHistoryPoint}）。
     *
     * @param ts                  采样时间戳
     * @param value               数值（沿平台既有 double 口径）
     * @param sampleCount         聚合样本数（十进制字符串）
     * @param thingModelVersionId 来源物模型版本 ID
     * @param modelVersion        来源语义版本号
     */
    public record PropertyHistoryPoint(
            Instant ts,
            Double value,
            String sampleCount,
            UUID thingModelVersionId,
            String modelVersion) {
    }

    /**
     * 版本化属性历史查询响应（对齐 {@code OpenPropertyHistoryResult}）。
     *
     * @param requestedGranularity 请求时间粒度
     * @param actualGranularity    服务端实际采用粒度
     * @param aggregation          聚合方式
     * @param points               有界历史点列表（最多 2000 点）
     */
    public record PropertyHistoryResult(
            String requestedGranularity,
            String actualGranularity,
            String aggregation,
            List<PropertyHistoryPoint> points) {

        /**
         * 紧凑构造器：复制采样点列表。
         */
        public PropertyHistoryResult {
            points = points == null ? List.of() : List.copyOf(points);
        }
    }

    /**
     * 创建设备实例请求载荷（对齐 {@code OpenCreateDeviceRequest}，5 字段闭集）。
     *
     * @param deviceTypeId 可选同项目设备类型 ID
     * @param deviceKey    可选项目内唯一设备协议键（省略时由服务端生成不可变标识）
     * @param name         设备显示名称（1..128 字符）
     * @param description  可选设备说明（最多 500 字符）
     * @param location     可选设备位置（最多 255 字符）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateDeviceRequest(
            UUID deviceTypeId,
            String deviceKey,
            String name,
            String description,
            String location) {
    }

    /**
     * 更新设备基础资料请求载荷（对齐 {@code OpenUpdateDeviceRequest}，3 字段闭集，不可变更 {@code deviceKey}）。
     *
     * @param name        设备名称（1..128 字符）
     * @param description 可选设备说明（最多 500 字符）
     * @param location    可选设备位置（最多 255 字符）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UpdateDeviceRequest(
            String name,
            String description,
            String location) {

        /**
         * 2 参便捷构造器：默认 {@code location = null}。
         *
         * @param name        设备名称
         * @param description 设备说明
         */
        public UpdateDeviceRequest(String name, String description) {
            this(name, description, null);
        }
    }

    /**
     * 公开 API 设备实例安全投影（对齐 {@code OpenDeviceRecordResponse}，11 字段，不含凭据明文或摘要）。
     *
     * @param id                    设备 ID
     * @param deviceTypeId          关联设备类型 ID（可空）
     * @param gatewayId             当前绑定网关设备 ID（可空）
     * @param deviceKey             项目内唯一且不可变的设备标识
     * @param name                  设备名称
     * @param description           设备说明（可空）
     * @param status                设备状态
     * @param location              设备位置（可空）
     * @param currentModelVersionId 当前绑定不可变物模型版本 ID（可空）
     * @param lastOnlineAt          最近在线时刻（可空）
     * @param createdAt             创建时刻（UTC）
     */
    public record DeviceRecord(
            UUID id,
            UUID deviceTypeId,
            UUID gatewayId,
            String deviceKey,
            String name,
            String description,
            String status,
            String location,
            UUID currentModelVersionId,
            Instant lastOnlineAt,
            Instant createdAt) {
    }

    /**
     * 显式向前升级设备物模型绑定请求载荷（对齐 {@code OpenUpgradeThingModelBindingRequest}，3 必填 UUID）。
     *
     * @param expectedCurrentVersionId 预期当前绑定的物模型版本 ID（CAS）
     * @param targetVersionId          同设备类型下严格更高的目标版本 ID
     * @param transitionKey            客户端稳定幂等键 UUID
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UpgradeThingModelBindingRequest(
            UUID expectedCurrentVersionId,
            UUID targetVersionId,
            UUID transitionKey) {
    }

    /**
     * 物模型绑定升级不可变转换事实（对齐 {@code OpenThingModelBindingTransitionResponse}，7 字段）。
     *
     * @param id             转换事实 ID
     * @param deviceId       目标设备 ID
     * @param fromVersionId  升级前版本 ID（首次绑定可为 null）
     * @param toVersionId    升级后目标版本 ID
     * @param transitionKey  幂等转换键
     * @param transitionType 服务端固定转换类型（INITIAL / UPGRADE）
     * @param effectiveAt    服务端生效时刻（UTC）
     */
    public record ThingModelBindingTransition(
            UUID id,
            UUID deviceId,
            UUID fromVersionId,
            UUID toVersionId,
            UUID transitionKey,
            String transitionType,
            Instant effectiveAt) {
    }

    /**
     * 设备接入配置安全视图（对齐 {@code OpenDeviceAccessConfigurationResponse}，7 字段，不含任何秘密）。
     *
     * @param protocol          当前传输协议
     * @param enabled           当前启停开关
     * @param configVersion     配置版本号（十进制字符串）
     * @param credentialVersion 凭据版本号（十进制字符串）
     * @param configured        是否已有显式持久化配置
     * @param allowedProtocols  该设备类型允许的接入协议列表
     * @param canManage         当前调用主体是否具备写/管理资格
     */
    public record DeviceAccessConfig(
            DeviceAccessProtocol protocol,
            boolean enabled,
            String configVersion,
            String credentialVersion,
            boolean configured,
            List<String> allowedProtocols,
            boolean canManage) {

        /**
         * 紧凑构造器：保护性复制允许协议列表。
         */
        public DeviceAccessConfig {
            allowedProtocols = allowedProtocols == null ? List.of() : List.copyOf(allowedProtocols);
        }
    }

    /**
     * 修改设备接入配置请求（对齐 {@code OpenChangeDeviceAccessConfigurationRequest}，3 字段闭集，严格 CAS 版本号）。
     *
     * @param expectedConfigVersion 期望当前配置版本号（十进制字符串，防 64 位精度丢失）
     * @param protocol              目标接入传输协议
     * @param enabled               是否启用该设备接入
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UpdateDeviceAccessConfigRequest(
            String expectedConfigVersion,
            DeviceAccessProtocol protocol,
            boolean enabled) {
    }

    /**
     * 绑定或换绑子设备到网关请求体（对齐 {@code OpenBindDeviceTopologyRequest}，2 字段闭集）。
     *
     * @param subDeviceId 目标子设备 ID
     * @param gatewayId   目标网关设备 ID
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeviceTopologyRequest(
            UUID subDeviceId,
            UUID gatewayId) {
    }

    /**
     * 网关-子设备有效拓扑绑定投影（对齐 {@code OpenDeviceTopologyResponse}，9 字段）。
     *
     * @param id               拓扑绑定 ID
     * @param gatewayDeviceId  网关设备 ID
     * @param subDeviceId      子设备 ID
     * @param bindSource       绑定来源
     * @param onlineStatus     子设备在线状态
     * @param boundAt          绑定时刻（UTC）
     * @param unboundAt        解绑时刻（有效绑定为 null）
     * @param subDeviceAddress 可选子设备地址
     * @param addressRevision  独立地址代次（十进制字符串）
     */
    public record DeviceTopology(
            UUID id,
            UUID gatewayDeviceId,
            UUID subDeviceId,
            String bindSource,
            String onlineStatus,
            Instant boundAt,
            Instant unboundAt,
            String subDeviceAddress,
            String addressRevision) {
    }

    /**
     * 设备 MQTT / 标准协议连接参数响应（对齐 {@code OpenDeviceConnectionAccessResponse}，9 字段）。
     *
     * <p>包含高敏令牌与项目连接秘密，{@link #toString()} 已强制脱敏，严禁写入业务日志。
     *
     * @param deviceId    设备 ID
     * @param accessToken 设备连接令牌（MQTT v2 认证模式下作为 Username）
     * @param projectKey  项目连接秘密（MQTT v2 认证模式下作为 Password）
     * @param mqtt        明文 MQTT 接入点（未配置时为 null）
     * @param mqttTls     TLS MQTT 接入点（未配置时为 null）
     * @param mqttWss     WSS MQTT 接入点（未配置时为 null）
     * @param http        HTTP 接入点（未配置时为 null）
     * @param https       HTTPS 接入点（未配置时为 null）
     * @param tcp         TCP 接入点（未配置时为 null）
     */
    public record DeviceConnectionAccess(
            UUID deviceId,
            String accessToken,
            String projectKey,
            String mqtt,
            String mqttTls,
            String mqttWss,
            String http,
            String https,
            String tcp) {

        /**
         * 脱敏文本表示，严禁泄露设备访问令牌与项目连接密钥。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "DeviceConnectionAccess[deviceId=" + deviceId
                    + ", accessToken=[REDACTED], projectKey=[REDACTED], mqttTls=" + mqttTls
                    + ", mqttWss=" + mqttWss + "]";
        }
    }

    /**
     * 单条设备逐次独立事件不可变原事实（对齐 {@code OpenDeviceEventResponse}，精确 14 字段，凭据字段已脱敏）。
     *
     * @param messageId             事件消息 ID
     * @param deviceId              设备 ID
     * @param deviceTypeId          设备类型 ID
     * @param eventKey              物模型事件键
     * @param level                 事件级别（INFO / SUCCESS / WARNING / ERROR）
     * @param thingModelVersionId   发生时冻结物模型版本 ID
     * @param modelVersion          发生时冻结物模型版本号
     * @param eligibility           原发生事实所属模型资格（CURRENT / HISTORY_ONLY）
     * @param occurredAt            设备事件发生时刻（UTC）
     * @param receivedAt            平台接收时刻（UTC）
     * @param acceptedAt            平台入库受理时刻（UTC）
     * @param params                脱敏后的事件参数 JSON 对象节点
     * @param paramsRedacted        参数是否发生敏感字段脱敏移除
     * @param currentDefinitionName 可确证原定义身份时的当前未删除定义名称（可空）
     */
    public record DeviceEventItem(
            UUID messageId,
            UUID deviceId,
            UUID deviceTypeId,
            String eventKey,
            EventLevel level,
            UUID thingModelVersionId,
            String modelVersion,
            String eligibility,
            Instant occurredAt,
            Instant receivedAt,
            Instant acceptedAt,
            JsonNode params,
            boolean paramsRedacted,
            String currentDefinitionName) {
    }

    /**
     * 设备事件历史有效窗口与键集分页响应（对齐 {@code OpenDeviceEventPageResponse}，精确 5 字段）。
     *
     * @param items         当前页事件列表（最多 100 条）
     * @param nextCursor    不透明的下一页游标，末页为 null
     * @param windowFrom    本次生效查询窗口起点（含，UTC）
     * @param windowTo      本次生效查询窗口终点（不含，UTC）
     * @param retentionDays 事件发生时间可读保留天数（固定 90）
     */
    public record DeviceEventPage(
            List<DeviceEventItem> items,
            String nextCursor,
            Instant windowFrom,
            Instant windowTo,
            int retentionDays) {

        /**
         * 紧凑构造器：复制事件列表。
         */
        public DeviceEventPage {
            items = items == null ? List.of() : List.copyOf(items);
        }

        /**
         * 判断是否存在后续事件分页（便捷辅助方法，不参与 JSON 序列化）。
         *
         * @return 存在下一页游标返回 true
         */
        @JsonIgnore
        public boolean hasMore() {
            return nextCursor != null && !nextCursor.isBlank();
        }
    }
}
