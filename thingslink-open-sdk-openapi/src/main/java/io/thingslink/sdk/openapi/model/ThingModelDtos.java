package io.thingslink.sdk.openapi.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 公开 API 设备类型、物模型成员定义、不可变版本与产品凭据 DTO 集合（严格对齐开放契约）。
 */
public final class ThingModelDtos {

    private ThingModelDtos() {
    }

    /**
     * 设备类型公开安全投影（对齐 {@code OpenDeviceTypeResponse}，不含产品密钥摘要）。
     *
     * @param id                       设备类型 ID
     * @param typeKey                  项目内唯一设备类型标识符
     * @param name                     显示名称
     * @param deviceKind               设备形态（DIRECT / GATEWAY / SUB_DEVICE）
     * @param payloadProtocol          设备报文载荷协议
     * @param networkType              设备通信方式
     * @param version                  设备类型元数据版本号
     * @param status                   生命周期状态（DRAFT / PUBLISHED）
     * @param productKey               公开产品识别码（未签发产品凭据时为 null）
     * @param latestModelVersionId     最新不可变物模型版本 ID（草稿时为 null）
     * @param latestModelVersionNumber 最新不可变物模型语义版本号（草稿时为 null）
     * @param createdAt                创建时刻（UTC）
     */
    public record DeviceTypeSummary(
            UUID id,
            String typeKey,
            String name,
            DeviceKind deviceKind,
            String payloadProtocol,
            NetworkType networkType,
            int version,
            String status,
            String productKey,
            UUID latestModelVersionId,
            String latestModelVersionNumber,
            Instant createdAt) {
    }

    /**
     * 设备类型游标分页结果（对齐 {@code OpenDeviceTypePageResponse}）。
     *
     * @param items      当前页设备类型列表
     * @param nextCursor 下一页游标，末页为 null
     * @param hasMore    是否存在更多页
     */
    public record DeviceTypePage(
            List<DeviceTypeSummary> items,
            String nextCursor,
            boolean hasMore) {

        /**
         * 紧凑构造器：规整条目列表为不可变集合。
         */
        public DeviceTypePage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * 创建草稿设备类型请求载荷（对齐 {@code OpenCreateDeviceTypeRequest}，严格闭集 5 字段）。
     *
     * @param typeKey         项目内唯一设备类型稳定标识符（{@code ^[a-z][a-z0-9_]{0,63}$}）
     * @param name            设备类型显示名称
     * @param deviceKind      设备分类
     * @param payloadProtocol 设备报文协议（须符合设备分类兼容矩阵）
     * @param networkType     设备通信方式
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CreateDeviceTypeRequest(
            String typeKey,
            String name,
            DeviceKind deviceKind,
            PayloadProtocol payloadProtocol,
            NetworkType networkType) {
    }

    /**
     * 为草稿设备类型新增属性定义请求载荷（对齐 {@code OpenCreatePropertyDefinitionRequest}，19 字段闭集）。
     *
     * @param propertyKey      属性标识符
     * @param name             属性显示名称
     * @param accessType       属性数据流向
     * @param dataType         属性数据类型
     * @param unit             数值属性可选计量单位
     * @param decimalPlaces    数值属性可选保留小数位数（0..10）
     * @param minimumValue     数值属性可选下界
     * @param maximumValue     数值属性可选上界
     * @param enumOptions      枚举属性可选值列表（1..100 项，非枚举类型传 null）
     * @param onLabel          开关属性开启展示文案
     * @param offLabel         开关属性关闭展示文案
     * @param schema           复合属性（OBJECT / LIST）JSON Schema 文本
     * @param sortOrder        展示排序号（省略默认 0）
     * @param description      可选属性说明
     * @param defaultValue     数值属性可选默认声明值
     * @param switchEncoding   开关属性可选编码（BOOLEAN / NUMBER / TEXT）
     * @param compositeProfile 列表属性可选复合 Profile（BASIC_MIXED_LIST_V1）
     * @param numericStep      数值属性可选步进声明
     * @param textDefaultValue 文本属性可选默认声明值
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PropertyDefinitionRequest(
            String propertyKey,
            String name,
            PropertyDirection accessType,
            PropertyDataType dataType,
            String unit,
            Integer decimalPlaces,
            BigDecimal minimumValue,
            BigDecimal maximumValue,
            List<String> enumOptions,
            String onLabel,
            String offLabel,
            String schema,
            Integer sortOrder,
            String description,
            BigDecimal defaultValue,
            String switchEncoding,
            String compositeProfile,
            BigDecimal numericStep,
            String textDefaultValue) {

        /**
         * 紧凑构造器：保护性复制非空枚举选项列表（保持 null 不变以便序列化省略）。
         */
        public PropertyDefinitionRequest {
            enumOptions = enumOptions == null ? null : List.copyOf(enumOptions);
        }

        /**
         * 构造数值型属性定义请求。
         *
         * @param propertyKey   属性键
         * @param name          显示名称
         * @param accessType    数据流向
         * @param unit          可选单位
         * @param decimalPlaces 可选小数位数
         * @param minimumValue  可选最小值
         * @param maximumValue  可选最大值
         * @return 属性定义请求
         */
        public static PropertyDefinitionRequest number(
                String propertyKey,
                String name,
                PropertyDirection accessType,
                String unit,
                Integer decimalPlaces,
                BigDecimal minimumValue,
                BigDecimal maximumValue) {
            return new PropertyDefinitionRequest(
                    propertyKey, name, accessType, PropertyDataType.NUMBER,
                    unit, decimalPlaces, minimumValue, maximumValue,
                    null, null, null, null, null, null, null, null, null, null, null);
        }

        /**
         * 构造开关型属性定义请求。
         *
         * @param propertyKey 属性键
         * @param name        显示名称
         * @param accessType  数据流向
         * @param onLabel     可选开启文案
         * @param offLabel    可选关闭文案
         * @return 属性定义请求
         */
        public static PropertyDefinitionRequest switchProperty(
                String propertyKey,
                String name,
                PropertyDirection accessType,
                String onLabel,
                String offLabel) {
            return new PropertyDefinitionRequest(
                    propertyKey, name, accessType, PropertyDataType.SWITCH,
                    null, null, null, null, null, onLabel, offLabel,
                    null, null, null, null, null, null, null, null);
        }

        /**
         * 构造文本型属性定义请求。
         *
         * @param propertyKey 属性键
         * @param name        显示名称
         * @param accessType  数据流向
         * @return 属性定义请求
         */
        public static PropertyDefinitionRequest text(
                String propertyKey,
                String name,
                PropertyDirection accessType) {
            return new PropertyDefinitionRequest(
                    propertyKey, name, accessType, PropertyDataType.TEXT,
                    null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null);
        }

        /**
         * 构造枚举型属性定义请求。
         *
         * @param propertyKey 属性键
         * @param name        显示名称
         * @param accessType  数据流向
         * @param enumOptions 枚举可选值列表
         * @return 属性定义请求
         */
        public static PropertyDefinitionRequest enumProperty(
                String propertyKey,
                String name,
                PropertyDirection accessType,
                List<String> enumOptions) {
            return new PropertyDefinitionRequest(
                    propertyKey, name, accessType, PropertyDataType.ENUM,
                    null, null, null, null, enumOptions, null, null,
                    null, null, null, null, null, null, null, null);
        }
    }

    /**
     * 公开 API 属性定义响应投影（对齐 {@code OpenPropertyDefinitionResponse}，22 字段）。
     *
     * @param id               属性定义 ID
     * @param deviceTypeId     所属设备类型 ID
     * @param propertyKey      属性标识符
     * @param name             属性显示名称
     * @param accessType       属性数据流向
     * @param dataType         属性数据类型
     * @param unit             计量单位
     * @param decimalPlaces    保留小数位数
     * @param minimumValue     数值下界
     * @param maximumValue     数值上界
     * @param enumOptions      枚举可选值
     * @param onLabel          开关开启文案
     * @param offLabel         开关关闭文案
     * @param schema           复合类型 JSON Schema 文本
     * @param sortOrder        排序号
     * @param description      属性说明
     * @param defaultValue     数值默认声明值
     * @param switchEncoding   开关有效编码
     * @param compositeProfile 列表复合 Profile
     * @param numericStep      数值步进声明
     * @param textDefaultValue 文本默认声明值
     * @param createdAt        创建时刻（UTC）
     */
    public record PropertyDefinitionResponse(
            UUID id,
            UUID deviceTypeId,
            String propertyKey,
            String name,
            PropertyDirection accessType,
            PropertyDataType dataType,
            String unit,
            Integer decimalPlaces,
            BigDecimal minimumValue,
            BigDecimal maximumValue,
            List<String> enumOptions,
            String onLabel,
            String offLabel,
            String schema,
            int sortOrder,
            String description,
            BigDecimal defaultValue,
            String switchEncoding,
            String compositeProfile,
            BigDecimal numericStep,
            String textDefaultValue,
            Instant createdAt) {

        /**
         * 紧凑构造器：保护性复制非空枚举选项列表。
         */
        public PropertyDefinitionResponse {
            enumOptions = enumOptions == null ? null : List.copyOf(enumOptions);
        }
    }

    /**
     * 公开 API 事件参数定义请求（对齐 {@code OpenCreateEventParameterRequest}，9 字段闭集）。
     *
     * @param parameterKey     参数键
     * @param name             参数名称
     * @param dataType         参数数据类型（NUMBER / TEXT / SWITCH / ENUM / OBJECT / LIST）
     * @param required         是否必填（省略默认 false）
     * @param enumOptions      ENUM 可选值列表
     * @param sortOrder        排序号（省略默认 0）
     * @param schema           OBJECT / LIST 参数 JSON Schema 文本
     * @param description      参数说明
     * @param compositeProfile OBJECT 可选复合 Profile（BASIC_MIXED_OBJECT_V1）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EventParameterRequest(
            String parameterKey,
            String name,
            PropertyDataType dataType,
            Boolean required,
            List<String> enumOptions,
            Integer sortOrder,
            String schema,
            String description,
            String compositeProfile) {

        /**
         * 紧凑构造器：保护性复制非空枚举选项列表。
         */
        public EventParameterRequest {
            enumOptions = enumOptions == null ? null : List.copyOf(enumOptions);
        }
    }

    /**
     * 公开 API 事件参数定义投影（对齐 {@code OpenEventParameterResponse}，10 字段）。
     *
     * @param id               参数 ID
     * @param parameterKey     参数键
     * @param name             参数名称
     * @param dataType         参数数据类型
     * @param required         是否必填
     * @param enumOptions      枚举可选值
     * @param sortOrder        排序号
     * @param schema           复合类型 JSON Schema 文本
     * @param description      参数说明
     * @param compositeProfile OBJECT 复合 Profile
     */
    public record EventParameterResponse(
            UUID id,
            String parameterKey,
            String name,
            PropertyDataType dataType,
            boolean required,
            List<String> enumOptions,
            int sortOrder,
            String schema,
            String description,
            String compositeProfile) {

        /**
         * 紧凑构造器：保护性复制非空枚举选项列表。
         */
        public EventParameterResponse {
            enumOptions = enumOptions == null ? null : List.copyOf(enumOptions);
        }
    }

    /**
     * 为草稿设备类型新增事件定义请求载荷（对齐 {@code OpenCreateEventDefinitionRequest}，6 字段闭集）。
     *
     * @param eventKey    事件标识符
     * @param name        事件显示名称
     * @param level       事件级别（INFO / SUCCESS / WARNING / ERROR）
     * @param description 可选事件说明
     * @param sortOrder   事件排序号（省略默认 0）
     * @param parameters  可选事件参数列表（最多 100 项）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EventDefinitionRequest(
            String eventKey,
            String name,
            EventLevel level,
            String description,
            Integer sortOrder,
            List<EventParameterRequest> parameters) {

        /**
         * 紧凑构造器：保护性复制非空参数列表。
         */
        public EventDefinitionRequest {
            parameters = parameters == null ? null : List.copyOf(parameters);
        }
    }

    /**
     * 公开 API 事件定义投影（对齐 {@code OpenEventDefinitionResponse}，9 字段）。
     *
     * @param id           事件定义 ID
     * @param deviceTypeId 所属设备类型 ID
     * @param eventKey     事件标识符
     * @param name         事件显示名称
     * @param level        事件级别
     * @param description  事件说明
     * @param sortOrder    排序号
     * @param parameters   事件参数列表
     * @param createdAt    创建时刻（UTC）
     */
    public record EventDefinitionResponse(
            UUID id,
            UUID deviceTypeId,
            String eventKey,
            String name,
            EventLevel level,
            String description,
            int sortOrder,
            List<EventParameterResponse> parameters,
            Instant createdAt) {

        /**
         * 紧凑构造器：保护性复制参数列表。
         */
        public EventDefinitionResponse {
            parameters = parameters == null ? List.of() : List.copyOf(parameters);
        }
    }

    /**
     * 为草稿设备类型新增命令定义请求载荷（对齐 {@code OpenCreateCommandDefinitionRequest}，7 字段闭集）。
     *
     * @param commandKey     命令标识符
     * @param name           命令显示名称
     * @param description    可选命令说明
     * @param inputSchema    可选输入参数 JSON Schema 文本
     * @param outputSchema   可选输出参数 JSON Schema 文本
     * @param timeoutSeconds 命令超时秒数（1..86400，省略默认 30）
     * @param sortOrder      命令排序号（省略默认 0）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CommandDefinitionRequest(
            String commandKey,
            String name,
            String description,
            String inputSchema,
            String outputSchema,
            Integer timeoutSeconds,
            Integer sortOrder) {
    }

    /**
     * 公开 API 命令定义投影（对齐 {@code OpenCommandDefinitionResponse}，10 字段）。
     *
     * @param id             命令定义 ID
     * @param deviceTypeId   所属设备类型 ID
     * @param commandKey     命令标识符
     * @param name           命令显示名称
     * @param description    命令说明
     * @param inputSchema    输入参数 JSON Schema 文本
     * @param outputSchema   输出参数 JSON Schema 文本
     * @param timeoutSeconds 命令超时秒数
     * @param sortOrder      排序号
     * @param createdAt      创建时刻（UTC）
     */
    public record CommandDefinitionResponse(
            UUID id,
            UUID deviceTypeId,
            String commandKey,
            String name,
            String description,
            String inputSchema,
            String outputSchema,
            int timeoutSeconds,
            int sortOrder,
            Instant createdAt) {
    }

    /**
     * 为已发布设备类型发布完整不可变物模型版本请求载荷（对齐 {@code OpenPublishThingModelVersionRequest}，3 字段闭集）。
     *
     * @param versionNumber 规范语义版本号（例如 {@code 1.1.0}）
     * @param changeLevel   声明语义变更级别（PATCH / MINOR / MAJOR）
     * @param modelSnapshot 完整三段物模型 JSON 对象快照（properties / events / commands）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PublishModelVersionRequest(
            String versionNumber,
            ThingModelChangeLevel changeLevel,
            JsonNode modelSnapshot) {

        /**
         * 便捷构造器：允许传入字符串形式的变更级别（如 {@code "MINOR"}）。
         *
         * @param versionNumber 规范语义版本号
         * @param changeLevel   语义变更级别名称
         * @param modelSnapshot 完整三段物模型 JSON 快照
         */
        public PublishModelVersionRequest(String versionNumber, String changeLevel, JsonNode modelSnapshot) {
            this(versionNumber, ThingModelChangeLevel.valueOf(Objects.requireNonNull(changeLevel, "changeLevel 不能为空")), modelSnapshot);
        }
    }

    /**
     * 不可变物模型版本身份投影（对齐 {@code OpenThingModelVersionResponse}，7 字段）。
     *
     * @param id              物模型版本 ID
     * @param deviceTypeId    所属设备类型 ID
     * @param versionNumber   语义版本号
     * @param changeLevel     变更级别
     * @param schemaDigest    规范快照 SHA-256 摘要
     * @param digestAlgorithm 规范化与摘要算法版本
     * @param publishedAt     发布时刻（UTC）
     */
    public record ThingModelVersionResponse(
            UUID id,
            UUID deviceTypeId,
            String versionNumber,
            ThingModelChangeLevel changeLevel,
            String schemaDigest,
            String digestAlgorithm,
            Instant publishedAt) {
    }

    /**
     * 发布物模型新版本结果（对齐 {@code OpenThingModelVersionPublishResponse}，2 字段）。
     *
     * @param version  不可变物模型版本身份
     * @param replayed 是否为同版本号精确重放
     */
    public record ThingModelVersionPublishResponse(
            ThingModelVersionResponse version,
            boolean replayed) {
    }

    /**
     * 物模型版本列表项摘要（对齐 {@code OpenThingModelVersionSummaryResponse}，11 字段）。
     *
     * @param id               物模型版本 ID
     * @param deviceTypeId     所属设备类型 ID
     * @param versionNumber    语义版本号
     * @param changeLevel      变更级别
     * @param schemaDigest     规范快照 SHA-256 摘要
     * @param digestAlgorithm  规范化与摘要算法版本
     * @param publishedAt      发布时刻（UTC）
     * @param propertyCount    属性定义条数
     * @param eventCount       事件定义条数
     * @param commandCount     命令定义条数
     * @param boundDeviceCount 当前绑定该版本的未删除设备精确数量（十进制整数字符串）
     */
    public record ThingModelVersionSummary(
            UUID id,
            UUID deviceTypeId,
            String versionNumber,
            ThingModelChangeLevel changeLevel,
            String schemaDigest,
            String digestAlgorithm,
            Instant publishedAt,
            int propertyCount,
            int eventCount,
            int commandCount,
            String boundDeviceCount) {
    }

    /**
     * 物模型版本摘要游标分页结果（对齐 {@code OpenThingModelVersionPageResponse}，3 字段）。
     *
     * @param items      按语义版本降序排列的版本摘要列表
     * @param nextCursor 下一页游标，末页为 null
     * @param hasMore    是否存在更多历史版本
     */
    public record ThingModelVersionPage(
            List<ThingModelVersionSummary> items,
            String nextCursor,
            boolean hasMore) {

        /**
         * 紧凑构造器：保护性复制版本摘要列表。
         */
        public ThingModelVersionPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * 一型一密产品注册凭据响应（对齐 {@code OpenProductCredentialResponse}，精确 4 字段，已覆写脱敏 {@code toString}）。
     *
     * <p>首次签发时返回一次性明文 {@code productSecret} 且 {@code replayed=false}；
     * 同 {@code Idempotency-Key} 重放回执遵循防静默轮换合同，{@code productSecret} 为 {@code null} 且 {@code replayed=true}。
     *
     * @param deviceTypeId  设备类型 ID
     * @param productKey    公开产品识别码
     * @param productSecret 仅首次签发返回的一型一密产品密钥明文（同幂等键重放时为 null）
     * @param replayed      是否为同幂等键只读重放回执
     */
    public record ProductCredentialResponse(
            UUID deviceTypeId,
            String productKey,
            String productSecret,
            boolean replayed) {

        /**
         * 脱敏文本表示，严禁在日志中泄露 {@code productSecret}。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "ProductCredentialResponse[deviceTypeId=" + deviceTypeId
                    + ", productKey=" + productKey + ", productSecret=[REDACTED], replayed=" + replayed + "]";
        }
    }
}
