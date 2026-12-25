package io.thingslink.sdk.core.model;

import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.model.DeviceKind;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.model.NetworkType;
import io.thingslink.sdk.openapi.model.PayloadProtocol;
import io.thingslink.sdk.openapi.model.PropertyDataType;
import io.thingslink.sdk.openapi.model.PropertyDirection;
import io.thingslink.sdk.openapi.model.ThingModelChangeLevel;
import io.thingslink.sdk.openapi.model.ThingModelDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 声明式物模型规范（支持 Java 流式 Builder 与标准 JSON 模板两种建模方式）。
 *
 * <p>配合 {@code ThingsLinkClient.models().syncAndPublish(spec)} 可在应用启动或 CI 中一键幂等
 * 同步设备类型、属性/事件/命令定义并发布不可变版本，告别手工点击控制台网页。
 */
public final class ThingModelSpec {

    private static final Set<PayloadProtocol> DIRECT_PROTOCOLS = EnumSet.of(
            PayloadProtocol.STANDARD,
            PayloadProtocol.MODBUS_RTU_PASSTHROUGH,
            PayloadProtocol.MODBUS_TCP_PASSTHROUGH,
            PayloadProtocol.OTHER);

    private static final Set<PayloadProtocol> GATEWAY_PROTOCOLS = EnumSet.of(
            PayloadProtocol.STANDARD_GATEWAY,
            PayloadProtocol.MODBUS_RTU_CLOUD_GATEWAY,
            PayloadProtocol.EDGE_MODBUS_RTU_GATEWAY,
            PayloadProtocol.CUSTOM_GATEWAY);

    private static final Set<PayloadProtocol> SUB_DEVICE_PROTOCOLS = EnumSet.of(
            PayloadProtocol.STANDARD,
            PayloadProtocol.MODBUS_RTU_PASSTHROUGH,
            PayloadProtocol.OTHER);

    private final String typeKey;
    private final String name;
    private final String description;
    private final DeviceKind deviceKind;
    private final PayloadProtocol payloadProtocol;
    private final NetworkType networkType;
    private final String targetVersion;
    private final ThingModelChangeLevel changeLevel;
    private final List<ThingModelDtos.PropertyDefinitionRequest> properties;
    private final List<ThingModelDtos.EventDefinitionRequest> events;
    private final List<ThingModelDtos.CommandDefinitionRequest> commands;

    private ThingModelSpec(Builder builder) {
        this.typeKey = UuidV7Generator.requireDeviceTypeKey(builder.typeKey, "typeKey");
        if (builder.name == null || builder.name.isBlank()) {
            throw new IllegalArgumentException("设备类型显示名称不能为空");
        }
        this.name = builder.name.trim();
        this.description = builder.description;
        this.deviceKind = Objects.requireNonNull(builder.deviceKind, "deviceKind 不能为空");
        this.payloadProtocol = builder.payloadProtocol != null
                ? builder.payloadProtocol
                : defaultPayloadProtocol(this.deviceKind);
        requireCompatibleProtocol(this.deviceKind, this.payloadProtocol);
        this.networkType = Objects.requireNonNull(builder.networkType, "networkType 不能为空");
        this.targetVersion = builder.targetVersion == null ? "1.0.0" : UuidV7Generator.requireSemVer(builder.targetVersion);
        this.changeLevel = Objects.requireNonNull(builder.changeLevel, "changeLevel 不能为空");
        this.properties = List.copyOf(builder.properties);
        this.events = List.copyOf(builder.events);
        this.commands = List.copyOf(builder.commands);
    }

    /**
     * 创建流式物模型规范构建器。
     *
     * @param typeKey 设备类型唯一标识键
     * @param name    设备类型显示名称
     * @return 构建器实例
     */
    public static Builder builder(String typeKey, String name) {
        return new Builder(typeKey, name);
    }

    /**
     * 从标准物模型 JSON 模板加载声明式规范。
     *
     * @param json 模板 JSON 文本（含 typeKey / name / properties / events / commands）
     * @return 解析后的不可变物模型规范
     */
    public static ThingModelSpec fromJson(String json) {
        JsonNode root = ThingsLinkJson.readTree(json);
        String typeKey = root.path("typeKey").asString("");
        String name = root.path("name").asString("");
        Builder builder = builder(typeKey, name);
        if (root.hasNonNull("description")) {
            builder.description(root.path("description").asString());
        }
        if (root.hasNonNull("deviceKind")) {
            builder.deviceKind(DeviceKind.valueOf(root.path("deviceKind").asString()));
        }
        if (root.hasNonNull("payloadProtocol")) {
            builder.payloadProtocol(PayloadProtocol.valueOf(root.path("payloadProtocol").asString()));
        }
        if (root.hasNonNull("networkType")) {
            builder.networkType(NetworkType.valueOf(root.path("networkType").asString()));
        }
        if (root.hasNonNull("targetVersion")) {
            builder.targetVersion(root.path("targetVersion").asString());
        }
        if (root.hasNonNull("changeLevel")) {
            builder.changeLevel(ThingModelChangeLevel.valueOf(root.path("changeLevel").asString()));
        }

        JsonNode props = root.path("properties");
        if (props.isArray()) {
            for (JsonNode p : props) {
                PropertyDirection accessType = PropertyDirection.valueOf(
                        p.hasNonNull("accessType") ? p.path("accessType").asString() : p.path("direction").asString("REPORT"));
                PropertyDataType dataType = PropertyDataType.valueOf(p.path("dataType").asString("TEXT"));
                Integer decimalPlaces = p.hasNonNull("decimalPlaces") ? p.path("decimalPlaces").asInt()
                        : (p.hasNonNull("scale") ? p.path("scale").asInt() : null);
                BigDecimal minVal = p.hasNonNull("minimumValue") ? p.path("minimumValue").decimalValue()
                        : (p.hasNonNull("min") ? p.path("min").decimalValue() : null);
                BigDecimal maxVal = p.hasNonNull("maximumValue") ? p.path("maximumValue").decimalValue()
                        : (p.hasNonNull("max") ? p.path("max").decimalValue() : null);
                String schema = p.hasNonNull("schema") ? p.path("schema").asString()
                        : (p.hasNonNull("schemaJson") ? p.path("schemaJson").asString() : null);
                builder.property(new ThingModelDtos.PropertyDefinitionRequest(
                        p.path("propertyKey").asString(),
                        p.path("name").asString(p.path("propertyKey").asString()),
                        accessType,
                        dataType,
                        optionalText(p, "unit"),
                        decimalPlaces,
                        minVal,
                        maxVal,
                        optionalStringList(p.path("enumOptions")),
                        optionalText(p, "onLabel"),
                        optionalText(p, "offLabel"),
                        schema,
                        p.hasNonNull("sortOrder") ? p.path("sortOrder").asInt() : null,
                        optionalText(p, "description"),
                        p.hasNonNull("defaultValue") ? p.path("defaultValue").decimalValue() : null,
                        optionalText(p, "switchEncoding"),
                        optionalText(p, "compositeProfile"),
                        p.hasNonNull("numericStep") ? p.path("numericStep").decimalValue() : null,
                        optionalText(p, "textDefaultValue")
                ));
            }
        }

        JsonNode evts = root.path("events");
        if (evts.isArray()) {
            for (JsonNode e : evts) {
                List<ThingModelDtos.EventParameterRequest> parameters = null;
                if (e.hasNonNull("parameters") && e.path("parameters").isArray()) {
                    parameters = new ArrayList<>();
                    for (JsonNode param : e.path("parameters")) {
                        parameters.add(new ThingModelDtos.EventParameterRequest(
                                param.path("parameterKey").asString(),
                                param.path("name").asString(param.path("parameterKey").asString()),
                                PropertyDataType.valueOf(param.path("dataType").asString("TEXT")),
                                param.hasNonNull("required") ? param.path("required").booleanValue() : null,
                                optionalStringList(param.path("enumOptions")),
                                param.hasNonNull("sortOrder") ? param.path("sortOrder").asInt() : null,
                                optionalText(param, "schema"),
                                optionalText(param, "description"),
                                optionalText(param, "compositeProfile")
                        ));
                    }
                }
                builder.event(new ThingModelDtos.EventDefinitionRequest(
                        e.path("eventKey").asString(),
                        e.path("name").asString(e.path("eventKey").asString()),
                        EventLevel.valueOf(e.path("level").asString("INFO")),
                        optionalText(e, "description"),
                        e.hasNonNull("sortOrder") ? e.path("sortOrder").asInt() : null,
                        parameters
                ));
            }
        }

        JsonNode cmds = root.path("commands");
        if (cmds.isArray()) {
            for (JsonNode c : cmds) {
                String inputSchema = c.hasNonNull("inputSchema") ? c.path("inputSchema").asString()
                        : optionalText(c, "inputSchemaJson");
                String outputSchema = c.hasNonNull("outputSchema") ? c.path("outputSchema").asString()
                        : optionalText(c, "outputSchemaJson");
                builder.command(new ThingModelDtos.CommandDefinitionRequest(
                        c.path("commandKey").asString(),
                        c.path("name").asString(c.path("commandKey").asString()),
                        optionalText(c, "description"),
                        inputSchema,
                        outputSchema,
                        c.hasNonNull("timeoutSeconds") ? c.path("timeoutSeconds").asInt() : 30,
                        c.hasNonNull("sortOrder") ? c.path("sortOrder").asInt() : null
                ));
            }
        }
        return builder.build();
    }

    /**
     * 按平台不可变物模型规范生成标准三段 JSON 快照对象（{@code properties} / {@code events} / {@code commands}）。
     *
     * <p>严格遵守服务端不可变快照闭集与分类型字段收敛规则：
     * <ul>
     *     <li>{@code properties.<key>} 按 {@code dataType} 仅输出对应类型合法字段（{@code NUMBER} 输出单位/小数位/范围/默认值/步进，
     *     {@code SWITCH} 输出开关文案及非缺省 {@code BOOLEAN} 的 {@code switchEncoding}，{@code TEXT} 输出 {@code textDefaultValue}，
     *     {@code ENUM} 输出非空 {@code enum}，{@code OBJECT}/{@code LIST} 输出非空 {@code schema}，{@code LIST} 输出 {@code compositeProfile}）；</li>
     *     <li>{@code events.<key>} 严格仅输出 {@code level} 与 {@code parameters}（不含 {@code description}），
     *     参数字段同样按 {@code dataType} 收敛；</li>
     *     <li>{@code commands.<key>} 仅在 {@code inputSchema}/{@code outputSchema} 非空白时解析写入。</li>
     * </ul>
     *
     * @return 标准三段不可变物模型快照 JSON 对象节点
     */
    public JsonNode toModelSnapshot() {
        ObjectNode root = ThingsLinkJson.mapper().createObjectNode();

        ObjectNode propsNode = root.putObject("properties");
        for (ThingModelDtos.PropertyDefinitionRequest prop : properties) {
            PropertyDataType dataType = prop.dataType();
            ObjectNode item = propsNode.putObject(prop.propertyKey());
            item.put("dataType", dataType.name());
            item.put("accessType", prop.accessType().name());
            putIfNotNull(item, "description", prop.description());

            if (dataType == PropertyDataType.NUMBER) {
                putIfNotNull(item, "unit", prop.unit());
                if (prop.decimalPlaces() != null) {
                    item.put("decimalPlaces", prop.decimalPlaces());
                }
                if (prop.minimumValue() != null) {
                    item.put("minimum", prop.minimumValue());
                }
                if (prop.maximumValue() != null) {
                    item.put("maximum", prop.maximumValue());
                }
                if (prop.defaultValue() != null) {
                    item.put("defaultValue", prop.defaultValue());
                }
                if (prop.numericStep() != null) {
                    item.put("numericStep", prop.numericStep());
                }
            } else if (dataType == PropertyDataType.TEXT) {
                putIfNotNull(item, "textDefaultValue", prop.textDefaultValue());
            } else if (dataType == PropertyDataType.SWITCH) {
                putIfNotNull(item, "onLabel", prop.onLabel());
                putIfNotNull(item, "offLabel", prop.offLabel());
                if (prop.switchEncoding() != null
                        && !prop.switchEncoding().isBlank()
                        && !"BOOLEAN".equals(prop.switchEncoding())) {
                    item.put("switchEncoding", prop.switchEncoding());
                }
            } else if (dataType == PropertyDataType.ENUM) {
                if (prop.enumOptions() != null && !prop.enumOptions().isEmpty()) {
                    ArrayNode enumArr = item.putArray("enum");
                    for (String opt : prop.enumOptions()) {
                        enumArr.add(opt);
                    }
                }
            } else if (dataType == PropertyDataType.OBJECT || dataType == PropertyDataType.LIST) {
                if (prop.schema() != null && !prop.schema().isBlank()) {
                    item.set("schema", ThingsLinkJson.readTree(prop.schema()));
                }
                if (dataType == PropertyDataType.LIST
                        && prop.compositeProfile() != null
                        && !prop.compositeProfile().isBlank()) {
                    item.put("compositeProfile", prop.compositeProfile());
                }
            }
        }

        ObjectNode eventsNode = root.putObject("events");
        for (ThingModelDtos.EventDefinitionRequest evt : events) {
            ObjectNode evtNode = eventsNode.putObject(evt.eventKey());
            evtNode.put("level", evt.level().name());
            ObjectNode paramsNode = evtNode.putObject("parameters");
            if (evt.parameters() != null) {
                for (ThingModelDtos.EventParameterRequest param : evt.parameters()) {
                    PropertyDataType paramType = param.dataType();
                    ObjectNode pNode = paramsNode.putObject(param.parameterKey());
                    pNode.put("dataType", paramType.name());
                    pNode.put("required", Boolean.TRUE.equals(param.required()));
                    putIfNotNull(pNode, "description", param.description());
                    if (paramType == PropertyDataType.ENUM
                            && param.enumOptions() != null
                            && !param.enumOptions().isEmpty()) {
                        ArrayNode enumArr = pNode.putArray("enum");
                        for (String opt : param.enumOptions()) {
                            enumArr.add(opt);
                        }
                    }
                    if ((paramType == PropertyDataType.OBJECT || paramType == PropertyDataType.LIST)
                            && param.schema() != null
                            && !param.schema().isBlank()) {
                        pNode.set("schema", ThingsLinkJson.readTree(param.schema()));
                    }
                    if (paramType == PropertyDataType.OBJECT
                            && param.compositeProfile() != null
                            && !param.compositeProfile().isBlank()) {
                        pNode.put("compositeProfile", param.compositeProfile());
                    }
                }
            }
        }

        ObjectNode commandsNode = root.putObject("commands");
        for (ThingModelDtos.CommandDefinitionRequest cmd : commands) {
            ObjectNode cmdNode = commandsNode.putObject(cmd.commandKey());
            cmdNode.put("name", cmd.name());
            putIfNotNull(cmdNode, "description", cmd.description());
            if (cmd.inputSchema() != null && !cmd.inputSchema().isBlank()) {
                cmdNode.set("inputSchema", ThingsLinkJson.readTree(cmd.inputSchema()));
            }
            if (cmd.outputSchema() != null && !cmd.outputSchema().isBlank()) {
                cmdNode.set("outputSchema", ThingsLinkJson.readTree(cmd.outputSchema()));
            }
            cmdNode.put("timeoutSeconds", cmd.timeoutSeconds() != null ? cmd.timeoutSeconds() : 30);
        }

        return root;
    }

    /**
     * 获取设备类型键。
     *
     * @return 类型键
     */
    public String typeKey() {
        return typeKey;
    }

    /**
     * 获取设备类型名称。
     *
     * @return 显示名称
     */
    public String name() {
        return name;
    }

    /**
     * 获取设备类型描述（本地建模元数据）。
     *
     * @return 描述文本（可空）
     */
    public String description() {
        return description;
    }

    /**
     * 获取设备形态。
     *
     * @return 设备形态
     */
    public DeviceKind deviceKind() {
        return deviceKind;
    }

    /**
     * 获取设备报文载荷协议。
     *
     * @return 载荷协议枚举
     */
    public PayloadProtocol payloadProtocol() {
        return payloadProtocol;
    }

    /**
     * 获取联网方式。
     *
     * @return 联网方式
     */
    public NetworkType networkType() {
        return networkType;
    }

    /**
     * 获取目标语义版本号。
     *
     * @return 语义化版本号
     */
    public String targetVersion() {
        return targetVersion;
    }

    /**
     * 获取新版本发布的语义变更级别（默认 {@link ThingModelChangeLevel#MINOR}）。
     *
     * @return 变更级别
     */
    public ThingModelChangeLevel changeLevel() {
        return changeLevel;
    }

    /**
     * 获取属性定义清单。
     *
     * @return 不可变属性定义列表
     */
    public List<ThingModelDtos.PropertyDefinitionRequest> properties() {
        return properties;
    }

    /**
     * 获取事件定义清单。
     *
     * @return 不可变事件定义列表
     */
    public List<ThingModelDtos.EventDefinitionRequest> events() {
        return events;
    }

    /**
     * 获取命令定义清单。
     *
     * @return 不可变命令定义列表
     */
    public List<ThingModelDtos.CommandDefinitionRequest> commands() {
        return commands;
    }

    private static PayloadProtocol defaultPayloadProtocol(DeviceKind deviceKind) {
        return deviceKind == DeviceKind.GATEWAY ? PayloadProtocol.STANDARD_GATEWAY : PayloadProtocol.STANDARD;
    }

    private static void requireCompatibleProtocol(DeviceKind deviceKind, PayloadProtocol payloadProtocol) {
        Set<PayloadProtocol> allowed = switch (deviceKind) {
            case DIRECT -> DIRECT_PROTOCOLS;
            case GATEWAY -> GATEWAY_PROTOCOLS;
            case SUB_DEVICE -> SUB_DEVICE_PROTOCOLS;
        };
        if (!allowed.contains(payloadProtocol)) {
            throw new IllegalArgumentException(
                    "设备分类 " + deviceKind + " 与报文协议 " + payloadProtocol + " 不兼容，允许协议集合为 " + allowed);
        }
    }

    private static void putIfNotNull(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    private static String optionalText(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.path(field).asString() : null;
    }

    private static List<String> optionalStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : node) {
            list.add(item.asString());
        }
        return list;
    }

    private static BigDecimal toBigDecimal(Number number) {
        if (number == null) {
            return null;
        }
        if (number instanceof BigDecimal decimal) {
            return decimal;
        }
        return new BigDecimal(number.toString());
    }

    /**
     * 声明式物模型流式构建器。
     */
    public static final class Builder {
        private final String typeKey;
        private final String name;
        private String description;
        private DeviceKind deviceKind = DeviceKind.DIRECT;
        private PayloadProtocol payloadProtocol = null;
        private NetworkType networkType = NetworkType.WIFI;
        private String targetVersion = "1.0.0";
        private ThingModelChangeLevel changeLevel = ThingModelChangeLevel.MINOR;
        private final List<ThingModelDtos.PropertyDefinitionRequest> properties = new ArrayList<>();
        private final List<ThingModelDtos.EventDefinitionRequest> events = new ArrayList<>();
        private final List<ThingModelDtos.CommandDefinitionRequest> commands = new ArrayList<>();

        private Builder(String typeKey, String name) {
            this.typeKey = typeKey;
            this.name = name;
        }

        /**
         * 设置设备类型描述。
         *
         * @param description 描述文本
         * @return 当前构建器
         */
        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /**
         * 声明为直连设备（独立 MQTT 凭据）。
         *
         * @return 当前构建器
         */
        public Builder directDevice() {
            this.deviceKind = DeviceKind.DIRECT;
            return this;
        }

        /**
         * 声明为网关设备（可挂载并代报子设备）。
         *
         * @return 当前构建器
         */
        public Builder gatewayDevice() {
            this.deviceKind = DeviceKind.GATEWAY;
            return this;
        }

        /**
         * 声明为子设备（必须经由网关接入）。
         *
         * @return 当前构建器
         */
        public Builder subDevice() {
            this.deviceKind = DeviceKind.SUB_DEVICE;
            return this;
        }

        /**
         * 显式指定设备形态。
         *
         * @param deviceKind 设备形态
         * @return 当前构建器
         */
        public Builder deviceKind(DeviceKind deviceKind) {
            this.deviceKind = deviceKind;
            return this;
        }

        /**
         * 指定设备报文载荷协议（省略时按设备分类自动推导：网关默认 {@link PayloadProtocol#STANDARD_GATEWAY}，
         * 直连/子设备默认 {@link PayloadProtocol#STANDARD}）。
         *
         * @param payloadProtocol 载荷协议
         * @return 当前构建器
         */
        public Builder payloadProtocol(PayloadProtocol payloadProtocol) {
            this.payloadProtocol = payloadProtocol;
            return this;
        }

        /**
         * 设置设备联网方式。
         *
         * @param networkType 联网方式
         * @return 当前构建器
         */
        public Builder networkType(NetworkType networkType) {
            this.networkType = networkType;
            return this;
        }

        /**
         * 设置期望发布的语义化版本号（默认 {@code 1.0.0}）。
         *
         * @param targetVersion 目标版本号
         * @return 当前构建器
         */
        public Builder targetVersion(String targetVersion) {
            this.targetVersion = targetVersion;
            return this;
        }

        /**
         * 设置新版本发布的语义变更级别（默认 {@link ThingModelChangeLevel#MINOR}）。
         *
         * @param changeLevel 语义变更级别
         * @return 当前构建器
         */
        public Builder changeLevel(ThingModelChangeLevel changeLevel) {
            this.changeLevel = changeLevel;
            return this;
        }

        /**
         * 添加上报数值型属性定义。
         *
         * @param key   属性键
         * @param name  显示名称
         * @param unit  计量单位
         * @param scale 保留小数位数
         * @param min   最小值
         * @param max   最大值
         * @return 当前构建器
         */
        public Builder reportNumberProperty(String key, String name, String unit, int scale, Number min, Number max) {
            UuidV7Generator.requireMemberKey(key, "propertyKey");
            return property(ThingModelDtos.PropertyDefinitionRequest.number(
                    key, name, PropertyDirection.REPORT, unit, scale, toBigDecimal(min), toBigDecimal(max)));
        }

        /**
         * 添加上报布尔开关型属性定义。
         *
         * @param key  属性键
         * @param name 显示名称
         * @return 当前构建器
         */
        public Builder reportSwitchProperty(String key, String name) {
            UuidV7Generator.requireMemberKey(key, "propertyKey");
            return property(ThingModelDtos.PropertyDefinitionRequest.switchProperty(
                    key, name, PropertyDirection.REPORT, null, null));
        }

        /**
         * 添加上报文本型属性定义。
         *
         * @param key  属性键
         * @param name 显示名称
         * @return 当前构建器
         */
        public Builder reportTextProperty(String key, String name) {
            UuidV7Generator.requireMemberKey(key, "propertyKey");
            return property(ThingModelDtos.PropertyDefinitionRequest.text(key, name, PropertyDirection.REPORT));
        }

        /**
         * 添加云端下行数值控制属性定义。
         *
         * @param key   属性键
         * @param name  显示名称
         * @param unit  计量单位
         * @param scale 保留小数位数
         * @param min   最小值
         * @param max   最大值
         * @return 当前构建器
         */
        public Builder downlinkNumberProperty(String key, String name, String unit, int scale, Number min, Number max) {
            UuidV7Generator.requireMemberKey(key, "propertyKey");
            return property(ThingModelDtos.PropertyDefinitionRequest.number(
                    key, name, PropertyDirection.DOWNLINK, unit, scale, toBigDecimal(min), toBigDecimal(max)));
        }

        /**
         * 添加完整属性定义对象。
         *
         * @param definition 属性定义
         * @return 当前构建器
         */
        public Builder property(ThingModelDtos.PropertyDefinitionRequest definition) {
            Objects.requireNonNull(definition, "属性定义不能为空");
            UuidV7Generator.requireMemberKey(definition.propertyKey(), "propertyKey");
            properties.add(definition);
            return this;
        }

        /**
         * 通过参数构造器添加逐次独立事件定义。
         *
         * @param eventKey       事件键
         * @param name           显示名称
         * @param level          事件级别
         * @param paramsConsumer 事件参数构造回调
         * @return 当前构建器
         */
        public Builder event(String eventKey, String name, EventLevel level, Consumer<EventParamsBuilder> paramsConsumer) {
            UuidV7Generator.requireMemberKey(eventKey, "eventKey");
            EventParamsBuilder paramsBuilder = new EventParamsBuilder();
            if (paramsConsumer != null) {
                paramsConsumer.accept(paramsBuilder);
            }
            List<ThingModelDtos.EventParameterRequest> params = paramsBuilder.build();
            return event(new ThingModelDtos.EventDefinitionRequest(
                    eventKey, name, level, null, null, params.isEmpty() ? null : params));
        }

        /**
         * 添加完整事件定义对象。
         *
         * @param definition 事件定义
         * @return 当前构建器
         */
        public Builder event(ThingModelDtos.EventDefinitionRequest definition) {
            Objects.requireNonNull(definition, "事件定义不能为空");
            UuidV7Generator.requireMemberKey(definition.eventKey(), "eventKey");
            events.add(definition);
            return this;
        }

        /**
         * 添加下行命令定义。
         *
         * @param commandKey      命令键
         * @param name            显示名称
         * @param inputSchemaJson 入参 JSON Schema
         * @param timeoutSeconds  超时秒数
         * @return 当前构建器
         */
        public Builder command(String commandKey, String name, String inputSchemaJson, int timeoutSeconds) {
            return command(new ThingModelDtos.CommandDefinitionRequest(
                    commandKey, name, null, inputSchemaJson, null, timeoutSeconds, null));
        }

        /**
         * 添加完整命令定义对象。
         *
         * @param definition 命令定义
         * @return 当前构建器
         */
        public Builder command(ThingModelDtos.CommandDefinitionRequest definition) {
            Objects.requireNonNull(definition, "命令定义不能为空");
            UuidV7Generator.requireMemberKey(definition.commandKey(), "commandKey");
            commands.add(definition);
            return this;
        }

        /**
         * 构建不可变声明式物模型规范。
         *
         * @return 物模型规范
         */
        public ThingModelSpec build() {
            return new ThingModelSpec(this);
        }
    }

    /**
     * 事件参数定义列表便捷构造器（直接产出标准 {@link ThingModelDtos.EventParameterRequest}）。
     */
    public static final class EventParamsBuilder {
        private final List<ThingModelDtos.EventParameterRequest> parameters = new ArrayList<>();

        private EventParamsBuilder() {
        }

        /**
         * 声明必填数值参数。
         *
         * @param key  参数键
         * @param name 参数显示名称
         * @return 当前构造器
         */
        public EventParamsBuilder requiredNumber(String key, String name) {
            return addParam(key, name, PropertyDataType.NUMBER, true, null);
        }

        /**
         * 声明可选数值参数。
         *
         * @param key  参数键
         * @param name 参数显示名称
         * @return 当前构造器
         */
        public EventParamsBuilder optionalNumber(String key, String name) {
            return addParam(key, name, PropertyDataType.NUMBER, false, null);
        }

        /**
         * 声明必填文本参数。
         *
         * @param key  参数键
         * @param name 参数显示名称
         * @return 当前构造器
         */
        public EventParamsBuilder requiredText(String key, String name) {
            return addParam(key, name, PropertyDataType.TEXT, true, null);
        }

        /**
         * 声明可选文本参数。
         *
         * @param key  参数键
         * @param name 参数显示名称
         * @return 当前构造器
         */
        public EventParamsBuilder optionalText(String key, String name) {
            return addParam(key, name, PropertyDataType.TEXT, false, null);
        }

        /**
         * 声明必填布尔开关参数。
         *
         * @param key  参数键
         * @param name 参数显示名称
         * @return 当前构造器
         */
        public EventParamsBuilder requiredBoolean(String key, String name) {
            return addParam(key, name, PropertyDataType.SWITCH, true, null);
        }

        /**
         * 声明可选布尔开关参数。
         *
         * @param key  参数键
         * @param name 参数显示名称
         * @return 当前构造器
         */
        public EventParamsBuilder optionalBoolean(String key, String name) {
            return addParam(key, name, PropertyDataType.SWITCH, false, null);
        }

        /**
         * 声明必填枚举参数。
         *
         * @param key         参数键
         * @param name        参数显示名称
         * @param enumOptions 枚举可选值列表
         * @return 当前构造器
         */
        public EventParamsBuilder requiredEnum(String key, String name, List<String> enumOptions) {
            return addParam(key, name, PropertyDataType.ENUM, true, enumOptions);
        }

        private EventParamsBuilder addParam(
                String key,
                String name,
                PropertyDataType dataType,
                boolean required,
                List<String> enumOptions) {
            UuidV7Generator.requireMemberKey(key, "eventParamKey");
            String displayName = (name == null || name.isBlank()) ? key : name.trim();
            parameters.add(new ThingModelDtos.EventParameterRequest(
                    key, displayName, dataType, required, enumOptions, parameters.size(), null, null, null));
            return this;
        }

        private List<ThingModelDtos.EventParameterRequest> build() {
            return List.copyOf(parameters);
        }
    }
}
