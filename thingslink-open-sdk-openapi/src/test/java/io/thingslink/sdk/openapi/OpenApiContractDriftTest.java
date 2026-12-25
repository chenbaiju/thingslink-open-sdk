package io.thingslink.sdk.openapi;

import io.thingslink.sdk.openapi.alarm.OpenAlarmDtos;
import io.thingslink.sdk.openapi.command.OpenCommandDtos;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.error.ApiErrorResponse;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.model.DeviceAccessProtocol;
import io.thingslink.sdk.openapi.model.DeviceKind;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.model.NetworkType;
import io.thingslink.sdk.openapi.model.PayloadProtocol;
import io.thingslink.sdk.openapi.model.PropertyDataType;
import io.thingslink.sdk.openapi.model.PropertyDirection;
import io.thingslink.sdk.openapi.model.ThingModelChangeLevel;
import io.thingslink.sdk.openapi.model.ThingModelDtos;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 现行 {@code docs/openapi.json} 全量公开契约防漂移守卫测试（覆盖全部 39 条 {@code /api/open/v1/*}
 * 操作及 3 条设备动态注册/取证端点）。
 *
 * <p>在主仓构建时自动只读加载 {@code ../docs/openapi.json}（兼容聚合根与子模块运行目录），
 * 逐一核验路径、HTTP 方法、请求参数、请求/响应 Schema、枚举闭集与 SDK DTO 序列化字段 100% 一致；
 * 若处于独立开源检出环境且文件不存在，则通过 JUnit {@link Assumptions} 友好跳过。
 */
class OpenApiContractDriftTest {

    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "delete", "patch");

    private static JsonNode openApiDoc;
    private static JsonNode pathsNode;
    private static JsonNode schemasNode;

    @BeforeAll
    static void loadOpenApiSpec() throws IOException {
        Path specPath = resolveOpenApiSpecPath();
        Assumptions.assumeTrue(
                specPath != null,
                "未在工作区上游路径找到 ../docs/openapi.json（独立开源检出环境允许跳过现行契约防漂移守卫）");
        openApiDoc = ThingsLinkJson.readTree(Files.readAllBytes(specPath));
        pathsNode = openApiDoc.path("paths");
        schemasNode = openApiDoc.path("components").path("schemas");
        assertThat(pathsNode.isObject()).isTrue();
        assertThat(schemasNode.isObject()).isTrue();
    }

    @Test
    void verifiesCompleteCoverageOfAll39OpenApiOperationsWithoutUnwatchedEndpoints() {
        Set<String> expectedOperations = Set.of(
                // 既有 11 条公开操作
                "GET /api/open/v1/devices",
                "GET /api/open/v1/devices/{deviceId}",
                "GET /api/open/v1/models/{versionId}",
                "POST /api/open/v1/devices/current-values/query",
                "GET /api/open/v1/devices/{deviceId}/history",
                "POST /api/open/v1/alarms/query",
                "POST /api/open/v1/devices/{deviceId}/commands",
                "GET /api/open/v1/devices/{deviceId}/commands/{commandId}",
                "GET /api/open/v1/devices/{deviceId}/commands/by-key",
                "POST /api/open/v1/realtime/tickets",
                "GET /api/open/v1/realtime/ws",
                // 设备类型、物模型成员、不可变版本与产品凭据（13 条）
                "GET /api/open/v1/device-types",
                "POST /api/open/v1/device-types",
                "GET /api/open/v1/device-types/{typeId}",
                "GET /api/open/v1/device-types/{typeId}/properties",
                "POST /api/open/v1/device-types/{typeId}/properties",
                "GET /api/open/v1/device-types/{typeId}/events",
                "POST /api/open/v1/device-types/{typeId}/events",
                "GET /api/open/v1/device-types/{typeId}/commands",
                "POST /api/open/v1/device-types/{typeId}/commands",
                "POST /api/open/v1/device-types/{typeId}/publish",
                "GET /api/open/v1/device-types/{typeId}/thing-model-versions",
                "POST /api/open/v1/device-types/{typeId}/thing-model-versions",
                "POST /api/open/v1/device-types/{typeId}/product-credential",
                // 设备治理、绑定升级、接入配置、连接参数与拓扑（8 条）
                "POST /api/open/v1/devices",
                "PUT /api/open/v1/devices/{deviceId}",
                "POST /api/open/v1/devices/{deviceId}/thing-model-binding/upgrades",
                "GET /api/open/v1/devices/{deviceId}/access-config",
                "PUT /api/open/v1/devices/{deviceId}/access-config",
                "GET /api/open/v1/devices/{deviceId}/connection-access",
                "POST /api/open/v1/device-topologies",
                "DELETE /api/open/v1/device-topologies/{subDeviceId}",
                // 设备事件历史、期望属性下发与 App MQTT View（7 条）
                "GET /api/open/v1/devices/{deviceId}/events",
                "GET /api/open/v1/devices/{deviceId}/events/{messageId}",
                "POST /api/open/v1/devices/{deviceId}/properties/set",
                "GET /api/open/v1/realtime/application-mqtt",
                "POST /api/open/v1/realtime/application-mqtt/initialize",
                "GET /api/open/v1/realtime/application-mqtt/credentials",
                "GET /api/open/v1/devices/{deviceId}/application-mqtt-locator"
        );

        Set<String> actualOpenOperations = new LinkedHashSet<>();
        pathsNode.properties().forEach(pathEntry -> {
            String path = pathEntry.getKey();
            if (path.startsWith("/api/open/v1")) {
                pathEntry.getValue().properties().forEach(methodEntry -> {
                    String method = methodEntry.getKey().toLowerCase();
                    if (HTTP_METHODS.contains(method)) {
                        actualOpenOperations.add(method.toUpperCase() + " " + path);
                    }
                });
            }
        });

        assertThat(actualOpenOperations)
                .as("docs/openapi.json 中全部 /api/open/v1/** 操作必须 100% 被本防漂移守卫覆盖")
                .containsExactlyInAnyOrderElementsOf(expectedOperations);
        assertThat(actualOpenOperations).hasSize(39);
    }

    @Test
    void verifiesAllPublicEnumsMatchOpenApiSchemasExactly() {
        JsonNode createTypeProps = requireSchema("OpenCreateDeviceTypeRequest").path("properties");
        assertEnumMatches(DeviceKind.class, createTypeProps.path("deviceKind"));
        assertEnumMatches(PayloadProtocol.class, createTypeProps.path("payloadProtocol"));
        assertEnumMatches(NetworkType.class, createTypeProps.path("networkType"));

        JsonNode createPropProps = requireSchema("OpenCreatePropertyDefinitionRequest").path("properties");
        assertEnumMatches(PropertyDirection.class, createPropProps.path("accessType"));
        assertEnumMatches(PropertyDataType.class, createPropProps.path("dataType"));

        JsonNode createEventProps = requireSchema("OpenCreateEventDefinitionRequest").path("properties");
        assertEnumMatches(EventLevel.class, createEventProps.path("level"));

        JsonNode publishVersionProps = requireSchema("OpenPublishThingModelVersionRequest").path("properties");
        assertEnumMatches(ThingModelChangeLevel.class, publishVersionProps.path("changeLevel"));

        JsonNode accessCfgProps = requireSchema("OpenDeviceAccessConfigurationResponse").path("properties");
        assertEnumMatches(DeviceAccessProtocol.class, accessCfgProps.path("protocol"));
    }

    @Test
    void verifiesDeviceCatalogDetailAndModelSnapshotContracts() {
        JsonNode listOp = requireOperation("/api/open/v1/devices", "get");
        assertThat(parameterNames(listOp, "query")).contains("modelVersionId", "cursor", "limit");
        assertThat(responseSchemaRef(listOp, "200")).isEqualTo("OpenDevicePage");

        JsonNode detailOp = requireOperation("/api/open/v1/devices/{deviceId}", "get");
        assertThat(parameterNames(detailOp, "path")).containsExactly("deviceId");
        assertThat(responseSchemaRef(detailOp, "200")).isEqualTo("OpenDeviceDetail");

        JsonNode modelOp = requireOperation("/api/open/v1/models/{versionId}", "get");
        assertThat(parameterNames(modelOp, "path")).containsExactly("versionId");
        assertThat(responseSchemaRef(modelOp, "200")).isEqualTo("OpenDeviceModel");

        UUID deviceId = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        UUID typeId = UuidV7Generator.generate();
        Instant now = Instant.parse("2026-12-24T10:00:00Z");

        var item = new OpenDeviceDtos.DeviceItem(deviceId, "智能电表-01", "ONLINE", versionId, now);
        assertSchemaMatchesSerializedObject("OpenDeviceItem", item);
        assertThat(roundTrip(item, OpenDeviceDtos.DeviceItem.class)).isEqualTo(item);

        var page = new OpenDeviceDtos.DevicePage(List.of(item), "cur_next_01", true);
        assertSchemaMatchesSerializedObject("OpenDevicePage", page);
        assertThat(roundTrip(page, OpenDeviceDtos.DevicePage.class)).isEqualTo(page);

        var detail = new OpenDeviceDtos.DeviceDetail(deviceId, "智能电表-01", "ONLINE", versionId, now, now.plusSeconds(5));
        assertSchemaMatchesSerializedObject("OpenDeviceDetail", detail);
        assertThat(roundTrip(detail, OpenDeviceDtos.DeviceDetail.class)).isEqualTo(detail);

        JsonNode snapshot = ThingsLinkJson.readTree("{\"properties\":{\"voltage\":{\"dataType\":\"NUMBER\"}}}");
        var model = new OpenDeviceDtos.DeviceModel(versionId, typeId, "1.0.0", "SHA-256", "abcdef123456", now, snapshot);
        assertSchemaMatchesSerializedObject("OpenDeviceModel", model);
        OpenDeviceDtos.DeviceModel decodedModel = roundTrip(model, OpenDeviceDtos.DeviceModel.class);
        assertThat(decodedModel.versionId()).isEqualTo(versionId);
        assertThat(decodedModel.snapshot().path("properties").path("voltage").path("dataType").asString()).isEqualTo("NUMBER");
    }

    @Test
    void verifiesCurrentValuesQueryContractAndClosedStateSetDeserialization() {
        JsonNode op = requireOperation("/api/open/v1/devices/current-values/query", "post");
        assertThat(requestSchemaRef(op)).isEqualTo("OpenCurrentRequest");
        assertThat(responseSchemaRef(op, "200")).isEqualTo("OpenCurrentValuesResponse");

        JsonNode deviceItemSchema = requireSchema("OpenDeviceCurrentValueDeviceItem");
        assertThat(enumValues(deviceItemSchema.path("properties").path("status")))
                .containsExactlyInAnyOrder("AVAILABLE", "MODEL_MISMATCH", "NOT_AVAILABLE");

        JsonNode availableSchema = requireSchema("OpenDeviceCurrentAvailableValueItem");
        assertThat(enumValues(availableSchema.path("properties").path("state")))
                .containsExactly("VALUE");

        JsonNode emptySchema = requireSchema("OpenDeviceCurrentEmptyValueItem");
        assertThat(enumValues(emptySchema.path("properties").path("state")))
                .containsExactlyInAnyOrder(
                        "NO_VALUE", "SOURCE_VERSION_UNKNOWN", "SOURCE_MODEL_MISMATCH", "CONTRACT_MISMATCH");

        UUID deviceId1 = UuidV7Generator.generate();
        UUID deviceId2 = UuidV7Generator.generate();
        UUID expectedVersionId = UuidV7Generator.generate();
        Instant occurredAt = Instant.parse("2026-12-24T10:05:00Z");

        var deviceQuery = new OpenDeviceDtos.CurrentDeviceQuery(
                deviceId1, expectedVersionId, List.of("voltage", "current", "phaseAngle", "legacyProp", "mismatchProp"));
        var request = new OpenDeviceDtos.CurrentValuesRequest(List.of(deviceQuery));
        assertSchemaMatchesSerializedObject("OpenCurrentDeviceRequest", deviceQuery);
        assertSchemaMatchesSerializedObject("OpenCurrentRequest", request);
        assertThat(roundTrip(request, OpenDeviceDtos.CurrentValuesRequest.class)).isEqualTo(request);

        String responseJson = """
                {
                  "devices": [
                    {
                      "deviceId": "%s",
                      "status": "AVAILABLE",
                      "values": [
                        {
                          "propertyKey": "voltage",
                          "state": "VALUE",
                          "value": 220.50,
                          "occurredAt": "%s",
                          "reportedModelVersionId": "%s"
                        },
                        {"propertyKey": "current", "state": "NO_VALUE"},
                        {"propertyKey": "phaseAngle", "state": "CONTRACT_MISMATCH"},
                        {"propertyKey": "legacyProp", "state": "SOURCE_VERSION_UNKNOWN"},
                        {"propertyKey": "mismatchProp", "state": "SOURCE_MODEL_MISMATCH"}
                      ]
                    },
                    {"deviceId": "%s", "status": "MODEL_MISMATCH", "values": []}
                  ]
                }
                """.formatted(deviceId1, occurredAt, expectedVersionId, deviceId2);

        OpenDeviceDtos.CurrentValuesResponse response = ThingsLinkJson.fromJson(
                responseJson, OpenDeviceDtos.CurrentValuesResponse.class);
        assertSchemaMatchesSerializedObject("OpenCurrentValuesResponse", response);
        assertSchemaMatchesSerializedObject("OpenDeviceCurrentValueDeviceItem", response.devices().getFirst());
        assertSchemaMatchesSerializedObject("OpenDeviceCurrentAvailableValueItem", response.devices().getFirst().values().getFirst());

        OpenDeviceDtos.PropertyValueItem voltage = response.devices().getFirst().values().getFirst();
        assertThat(voltage.hasValue()).isTrue();
        assertThat(voltage.decimalValue()).contains(new BigDecimal("220.50"));
        assertThat(response.devices().getFirst().values().get(1).hasValue()).isFalse();
        assertThat(response.devices().getFirst().values().get(2).state()).isEqualTo("CONTRACT_MISMATCH");
    }

    @Test
    void verifiesHistoryAndAlarmQueryContracts() {
        JsonNode historyOp = requireOperation("/api/open/v1/devices/{deviceId}/history", "get");
        assertThat(parameterNames(historyOp, "path")).containsExactly("deviceId");
        assertThat(parameterNames(historyOp, "query")).containsExactlyInAnyOrder(
                "expectedModelVersionId", "propertyKey", "from", "to", "granularity", "aggregation");
        assertThat(responseSchemaRef(historyOp, "200")).isEqualTo("OpenPropertyHistoryResult");

        UUID versionId = UuidV7Generator.generate();
        Instant ts = Instant.parse("2026-12-24T09:00:00Z");
        var point = new OpenDeviceDtos.PropertyHistoryPoint(ts, 221.25, "12", versionId, "1.0.0");
        var history = new OpenDeviceDtos.PropertyHistoryResult("ONE_MINUTE", "ONE_MINUTE", "AVG", List.of(point));
        assertSchemaMatchesSerializedObject("OpenPropertyHistoryPoint", point);
        assertSchemaMatchesSerializedObject("OpenPropertyHistoryResult", history);
        assertThat(roundTrip(history, OpenDeviceDtos.PropertyHistoryResult.class)).isEqualTo(history);

        JsonNode alarmOp = requireOperation("/api/open/v1/alarms/query", "post");
        assertThat(requestSchemaRef(alarmOp)).isEqualTo("OpenAlarmQueryRequest");
        assertThat(responseSchemaRef(alarmOp, "200")).isEqualTo("CursorPageAlarmDeviceQueryItem");

        UUID deviceId = UuidV7Generator.generate();
        UUID alarmId = UuidV7Generator.generate();
        var alarmDevice = new OpenAlarmDtos.AlarmQueryDevice(deviceId, versionId);
        var alarmReq = new OpenAlarmDtos.AlarmQueryRequest(
                List.of(alarmDevice), List.of("ACTIVE", "PENDING"), List.of("UNACKNOWLEDGED"),
                List.of("CRITICAL", "MAJOR"), "cursor_alarm_1", 20);
        assertSchemaMatchesSerializedObject("OpenAlarmQueryDeviceRequest", alarmDevice);
        assertSchemaMatchesSerializedObject("OpenAlarmQueryRequest", alarmReq);
        assertThat(roundTrip(alarmReq, OpenAlarmDtos.AlarmQueryRequest.class)).isEqualTo(alarmReq);

        JsonNode alarmReqSchemaProps = requireSchema("OpenAlarmQueryRequest").path("properties");
        var allStatesReq = OpenAlarmDtos.AlarmQueryRequest.allStates(List.of(alarmDevice), null, 20);
        assertThat(allStatesReq.conditionStates())
                .containsExactlyInAnyOrderElementsOf(enumValues(alarmReqSchemaProps.path("conditionStates").path("items")));
        assertThat(allStatesReq.ackStates())
                .containsExactlyInAnyOrderElementsOf(enumValues(alarmReqSchemaProps.path("ackStates").path("items")));
        assertThat(allStatesReq.severities())
                .containsExactlyInAnyOrderElementsOf(enumValues(alarmReqSchemaProps.path("severities").path("items")));
        assertThat(ThingsLinkJson.readTree(ThingsLinkJson.toJson(allStatesReq)).has("cursor")).isFalse();

        var alarmItem = new OpenAlarmDtos.AlarmQueryItem(
                alarmId, deviceId, "OVER_VOLTAGE", "CRITICAL", "ACTIVE", "UNACKNOWLEDGED",
                ts, ts.plusSeconds(1), null, null, ts.plusSeconds(2), 3);
        var alarmPage = new OpenAlarmDtos.AlarmPage(List.of(alarmItem), "next_alarm_cur", true);
        assertSchemaMatchesSerializedObject("AlarmDeviceQueryItem", alarmItem);
        assertSchemaMatchesSerializedObject("CursorPageAlarmDeviceQueryItem", alarmPage);
        assertThat(roundTrip(alarmPage, OpenAlarmDtos.AlarmPage.class)).isEqualTo(alarmPage);
    }

    @Test
    void verifiesCommandSubmitGetByIdByKeyAndPropertySetContracts() {
        JsonNode submitOp = requireOperation("/api/open/v1/devices/{deviceId}/commands", "post");
        assertThat(parameterNames(submitOp, "path")).containsExactly("deviceId");
        assertThat(parameterNames(submitOp, "header")).contains("Idempotency-Key");
        assertThat(requestSchemaRef(submitOp)).isEqualTo("OpenCommandSubmit");
        assertThat(responseSchemaRef(submitOp, "202")).isEqualTo("OpenCommandResult");

        JsonNode getByIdOp = requireOperation("/api/open/v1/devices/{deviceId}/commands/{commandId}", "get");
        assertThat(parameterNames(getByIdOp, "path")).containsExactlyInAnyOrder("deviceId", "commandId");
        assertThat(responseSchemaRef(getByIdOp, "200")).isEqualTo("OpenCommandResult");

        JsonNode getByKeyOp = requireOperation("/api/open/v1/devices/{deviceId}/commands/by-key", "get");
        assertThat(parameterNames(getByKeyOp, "path")).containsExactly("deviceId");
        assertThat(parameterNames(getByKeyOp, "query")).containsExactly("idempotencyKey");
        assertThat(responseSchemaRef(getByKeyOp, "200")).isEqualTo("OpenCommandResult");

        JsonNode propSetOp = requireOperation("/api/open/v1/devices/{deviceId}/properties/set", "post");
        assertThat(parameterNames(propSetOp, "path")).containsExactly("deviceId");
        assertThat(parameterNames(propSetOp, "header")).contains("Idempotency-Key");
        assertThat(requestSchemaRef(propSetOp)).isEqualTo("OpenDevicePropertySetRequest");
        assertThat(responseSchemaRef(propSetOp, "202")).isEqualTo("OpenDevicePropertyDownlinkResponse");

        var submitReq = new OpenCommandDtos.CommandSubmitRequest("switchRelay", Map.of("on", true));
        assertSchemaMatchesSerializedObject("OpenCommandSubmit", submitReq);

        Instant now = Instant.parse("2026-12-24T10:10:00Z");
        JsonNode output = ThingsLinkJson.readTree("{\"relayState\":\"CLOSED\"}");
        var result = new OpenCommandDtos.CommandResult(
                UuidV7Generator.generate(), UuidV7Generator.generate(), "switchRelay", "SUCCEEDED",
                1, 3, now, now.plusSeconds(1), now.plusSeconds(2), now.plusSeconds(3), output, "NONE", "ok");
        assertSchemaMatchesSerializedObject("OpenCommandResult", result);
        assertThat(roundTrip(result, OpenCommandDtos.CommandResult.class)).isEqualTo(result);

        UUID modelVerId = UuidV7Generator.generate();
        var propSetReq = new OpenCommandDtos.PropertySetRequest(modelVerId, Map.of("targetTemp", new BigDecimal("24.5")));
        assertSchemaMatchesSerializedObject("OpenDevicePropertySetRequest", propSetReq);
        assertThat(ThingsLinkJson.readTree(ThingsLinkJson.toJson(new OpenCommandDtos.PropertySetRequest(Map.of("k", 1))))
                .has("expectedModelVersionId")).isFalse();

        var propSetAccepted = new OpenCommandDtos.PropertySetAccepted(
                UuidV7Generator.generate(), UuidV7Generator.generate(), UuidV7Generator.generate(),
                modelVerId, "DOWNLINK", now, UuidV7Generator.generate());
        assertSchemaMatchesSerializedObject("OpenDevicePropertyDownlinkResponse", propSetAccepted);
        assertThat(roundTrip(propSetAccepted, OpenCommandDtos.PropertySetAccepted.class)).isEqualTo(propSetAccepted);
    }

    @Test
    void verifiesDeviceTypeThingModelVersionsAndProductCredentialContracts() {
        // 13 条设备类型与物模型端点契约校验
        JsonNode listTypesOp = requireOperation("/api/open/v1/device-types", "get");
        assertThat(parameterNames(listTypesOp, "query")).contains("cursor", "limit");
        assertThat(responseSchemaRef(listTypesOp, "200")).isEqualTo("OpenDeviceTypePageResponse");

        JsonNode createTypeOp = requireOperation("/api/open/v1/device-types", "post");
        assertThat(parameterNames(createTypeOp, "header")).contains("Idempotency-Key");
        assertThat(requestSchemaRef(createTypeOp)).isEqualTo("OpenCreateDeviceTypeRequest");
        assertThat(responseSchemaRef(createTypeOp, "201")).isEqualTo("OpenDeviceTypeResponse");

        JsonNode getTypeOp = requireOperation("/api/open/v1/device-types/{typeId}", "get");
        assertThat(parameterNames(getTypeOp, "path")).containsExactly("typeId");
        assertThat(responseSchemaRef(getTypeOp, "200")).isEqualTo("OpenDeviceTypeResponse");

        JsonNode listPropsOp = requireOperation("/api/open/v1/device-types/{typeId}/properties", "get");
        assertThat(responseArrayItemSchemaRef(listPropsOp, "200")).isEqualTo("OpenPropertyDefinitionResponse");

        JsonNode createPropOp = requireOperation("/api/open/v1/device-types/{typeId}/properties", "post");
        assertThat(requestSchemaRef(createPropOp)).isEqualTo("OpenCreatePropertyDefinitionRequest");
        assertThat(responseSchemaRef(createPropOp, "201")).isEqualTo("OpenPropertyDefinitionResponse");

        JsonNode listEventsOp = requireOperation("/api/open/v1/device-types/{typeId}/events", "get");
        assertThat(responseArrayItemSchemaRef(listEventsOp, "200")).isEqualTo("OpenEventDefinitionResponse");

        JsonNode createEventOp = requireOperation("/api/open/v1/device-types/{typeId}/events", "post");
        assertThat(requestSchemaRef(createEventOp)).isEqualTo("OpenCreateEventDefinitionRequest");
        assertThat(responseSchemaRef(createEventOp, "201")).isEqualTo("OpenEventDefinitionResponse");

        JsonNode listCmdsOp = requireOperation("/api/open/v1/device-types/{typeId}/commands", "get");
        assertThat(responseArrayItemSchemaRef(listCmdsOp, "200")).isEqualTo("OpenCommandDefinitionResponse");

        JsonNode createCmdOp = requireOperation("/api/open/v1/device-types/{typeId}/commands", "post");
        assertThat(requestSchemaRef(createCmdOp)).isEqualTo("OpenCreateCommandDefinitionRequest");
        assertThat(responseSchemaRef(createCmdOp, "201")).isEqualTo("OpenCommandDefinitionResponse");

        JsonNode publishTypeOp = requireOperation("/api/open/v1/device-types/{typeId}/publish", "post");
        assertThat(parameterNames(publishTypeOp, "header")).contains("Idempotency-Key");
        assertThat(responseSchemaRef(publishTypeOp, "200")).isEqualTo("OpenDeviceTypeResponse");

        JsonNode listVersOp = requireOperation("/api/open/v1/device-types/{typeId}/thing-model-versions", "get");
        assertThat(parameterNames(listVersOp, "query")).contains("cursor", "limit");
        assertThat(responseSchemaRef(listVersOp, "200")).isEqualTo("OpenThingModelVersionPageResponse");

        JsonNode publishVerOp = requireOperation("/api/open/v1/device-types/{typeId}/thing-model-versions", "post");
        assertThat(requestSchemaRef(publishVerOp)).isEqualTo("OpenPublishThingModelVersionRequest");
        assertThat(responseSchemaRef(publishVerOp, "201")).isEqualTo("OpenThingModelVersionPublishResponse");

        JsonNode prodCredOp = requireOperation("/api/open/v1/device-types/{typeId}/product-credential", "post");
        assertThat(parameterNames(prodCredOp, "header")).contains("Idempotency-Key");
        assertThat(responseSchemaRef(prodCredOp, "201")).isEqualTo("OpenProductCredentialResponse");

        // 全量 DTO 字段集合与往返序列化校验
        UUID typeId = UuidV7Generator.generate();
        UUID verId = UuidV7Generator.generate();
        Instant now = Instant.parse("2026-12-24T12:00:00Z");

        var createTypeReq = new ThingModelDtos.CreateDeviceTypeRequest(
                "smart_meter", "智能电表", DeviceKind.DIRECT, PayloadProtocol.STANDARD, NetworkType.CELLULAR_4G);
        assertSchemaMatchesSerializedObject("OpenCreateDeviceTypeRequest", createTypeReq);
        assertThat(roundTrip(createTypeReq, ThingModelDtos.CreateDeviceTypeRequest.class)).isEqualTo(createTypeReq);

        var typeSummary = new ThingModelDtos.DeviceTypeSummary(
                typeId, "smart_meter", "智能电表", DeviceKind.DIRECT, "STANDARD", NetworkType.CELLULAR_4G,
                1, "PUBLISHED", "pk_meter", verId, "1.0.0", now);
        assertSchemaMatchesSerializedObject("OpenDeviceTypeResponse", typeSummary);
        assertThat(roundTrip(typeSummary, ThingModelDtos.DeviceTypeSummary.class)).isEqualTo(typeSummary);

        var typePage = new ThingModelDtos.DeviceTypePage(List.of(typeSummary), "cur-1", true);
        assertSchemaMatchesSerializedObject("OpenDeviceTypePageResponse", typePage);
        assertThat(roundTrip(typePage, ThingModelDtos.DeviceTypePage.class)).isEqualTo(typePage);

        var propReq = new ThingModelDtos.PropertyDefinitionRequest(
                "voltage", "电压", PropertyDirection.REPORT, PropertyDataType.NUMBER,
                "V", 1, new BigDecimal("0"), new BigDecimal("500"), List.of("A"),
                "开", "关", "{\"type\":\"object\"}", 0, "相电压",
                new BigDecimal("220.0"), "BOOLEAN", "BASIC_MIXED_LIST_V1", new BigDecimal("0.1"), "default");
        assertSchemaMatchesSerializedObject("OpenCreatePropertyDefinitionRequest", propReq);
        assertThat(roundTrip(propReq, ThingModelDtos.PropertyDefinitionRequest.class)).isEqualTo(propReq);

        var propResp = new ThingModelDtos.PropertyDefinitionResponse(
                UuidV7Generator.generate(), typeId, "voltage", "电压", PropertyDirection.REPORT, PropertyDataType.NUMBER,
                "V", 1, new BigDecimal("0"), new BigDecimal("500"), List.of("A"),
                "开", "关", "{\"type\":\"object\"}", 0, "相电压",
                new BigDecimal("220.0"), "BOOLEAN", "BASIC_MIXED_LIST_V1", new BigDecimal("0.1"), "default", now);
        assertSchemaMatchesSerializedObject("OpenPropertyDefinitionResponse", propResp);
        assertThat(roundTrip(propResp, ThingModelDtos.PropertyDefinitionResponse.class)).isEqualTo(propResp);

        var evtParamReq = new ThingModelDtos.EventParameterRequest(
                "current", "电流", PropertyDataType.NUMBER, true, List.of("HIGH"), 0,
                "{\"type\":\"object\"}", "实测电流", "BASIC_MIXED_OBJECT_V1");
        assertSchemaMatchesSerializedObject("OpenCreateEventParameterRequest", evtParamReq);
        var evtReq = new ThingModelDtos.EventDefinitionRequest(
                "overload", "过载", EventLevel.ERROR, "过载报警", 0, List.of(evtParamReq));
        assertSchemaMatchesSerializedObject("OpenCreateEventDefinitionRequest", evtReq);
        assertThat(roundTrip(evtReq, ThingModelDtos.EventDefinitionRequest.class)).isEqualTo(evtReq);

        var evtParamResp = new ThingModelDtos.EventParameterResponse(
                UuidV7Generator.generate(), "current", "电流", PropertyDataType.NUMBER, true,
                List.of("HIGH"), 0, "{\"type\":\"object\"}", "实测电流", "BASIC_MIXED_OBJECT_V1");
        assertSchemaMatchesSerializedObject("OpenEventParameterResponse", evtParamResp);
        var evtResp = new ThingModelDtos.EventDefinitionResponse(
                UuidV7Generator.generate(), typeId, "overload", "过载", EventLevel.ERROR,
                "过载报警", 0, List.of(evtParamResp), now);
        assertSchemaMatchesSerializedObject("OpenEventDefinitionResponse", evtResp);
        assertThat(roundTrip(evtResp, ThingModelDtos.EventDefinitionResponse.class)).isEqualTo(evtResp);

        var cmdReq = new ThingModelDtos.CommandDefinitionRequest(
                "switchRelay", "拉合闸", "控制开关", "{\"type\":\"object\"}", "{\"type\":\"object\"}", 15, 0);
        assertSchemaMatchesSerializedObject("OpenCreateCommandDefinitionRequest", cmdReq);
        assertThat(roundTrip(cmdReq, ThingModelDtos.CommandDefinitionRequest.class)).isEqualTo(cmdReq);

        var cmdResp = new ThingModelDtos.CommandDefinitionResponse(
                UuidV7Generator.generate(), typeId, "switchRelay", "拉合闸", "控制开关",
                "{\"type\":\"object\"}", "{\"type\":\"object\"}", 15, 0, now);
        assertSchemaMatchesSerializedObject("OpenCommandDefinitionResponse", cmdResp);
        assertThat(roundTrip(cmdResp, ThingModelDtos.CommandDefinitionResponse.class)).isEqualTo(cmdResp);

        var pubVerReq = new ThingModelDtos.PublishModelVersionRequest(
                "1.1.0", ThingModelChangeLevel.MINOR, ThingsLinkJson.readTree("{\"properties\":{},\"events\":{},\"commands\":{}}"));
        assertSchemaMatchesSerializedObject("OpenPublishThingModelVersionRequest", pubVerReq);

        var verResp = new ThingModelDtos.ThingModelVersionResponse(
                verId, typeId, "1.1.0", ThingModelChangeLevel.MINOR, "sha256-digest", "PG_JSONB_TEXT_V1_SHA256", now);
        assertSchemaMatchesSerializedObject("OpenThingModelVersionResponse", verResp);
        var pubVerResp = new ThingModelDtos.ThingModelVersionPublishResponse(verResp, false);
        assertSchemaMatchesSerializedObject("OpenThingModelVersionPublishResponse", pubVerResp);
        assertThat(roundTrip(pubVerResp, ThingModelDtos.ThingModelVersionPublishResponse.class)).isEqualTo(pubVerResp);

        var verSummary = new ThingModelDtos.ThingModelVersionSummary(
                verId, typeId, "1.1.0", ThingModelChangeLevel.MINOR, "sha256-digest", "PG_JSONB_TEXT_V1_SHA256",
                now, 3, 1, 1, "12");
        assertSchemaMatchesSerializedObject("OpenThingModelVersionSummaryResponse", verSummary);
        var verPage = new ThingModelDtos.ThingModelVersionPage(List.of(verSummary), "cur-v2", true);
        assertSchemaMatchesSerializedObject("OpenThingModelVersionPageResponse", verPage);
        assertThat(roundTrip(verPage, ThingModelDtos.ThingModelVersionPage.class)).isEqualTo(verPage);

        var prodCred = new ThingModelDtos.ProductCredentialResponse(typeId, "pk_meter", "secret_32_len", false);
        assertSchemaMatchesSerializedObject("OpenProductCredentialResponse", prodCred);
        assertThat(roundTrip(prodCred, ThingModelDtos.ProductCredentialResponse.class)).isEqualTo(prodCred);
    }

    @Test
    void verifiesDeviceGovernanceTopologyAccessConfigAndEventHistoryContracts() {
        // 8 条设备治理端点 + 2 条设备事件历史端点契约校验
        JsonNode createDevOp = requireOperation("/api/open/v1/devices", "post");
        assertThat(parameterNames(createDevOp, "header")).contains("Idempotency-Key");
        assertThat(requestSchemaRef(createDevOp)).isEqualTo("OpenCreateDeviceRequest");
        assertThat(responseSchemaRef(createDevOp, "201")).isEqualTo("OpenDeviceRecordResponse");

        JsonNode updateDevOp = requireOperation("/api/open/v1/devices/{deviceId}", "put");
        assertThat(parameterNames(updateDevOp, "path")).containsExactly("deviceId");
        assertThat(requestSchemaRef(updateDevOp)).isEqualTo("OpenUpdateDeviceRequest");
        assertThat(responseSchemaRef(updateDevOp, "200")).isEqualTo("OpenDeviceRecordResponse");

        JsonNode upgradeOp = requireOperation("/api/open/v1/devices/{deviceId}/thing-model-binding/upgrades", "post");
        assertThat(parameterNames(upgradeOp, "path")).containsExactly("deviceId");
        assertThat(requestSchemaRef(upgradeOp)).isEqualTo("OpenUpgradeThingModelBindingRequest");
        assertThat(responseSchemaRef(upgradeOp, "200")).isEqualTo("OpenThingModelBindingTransitionResponse");

        JsonNode getAccessOp = requireOperation("/api/open/v1/devices/{deviceId}/access-config", "get");
        assertThat(responseSchemaRef(getAccessOp, "200")).isEqualTo("OpenDeviceAccessConfigurationResponse");

        JsonNode putAccessOp = requireOperation("/api/open/v1/devices/{deviceId}/access-config", "put");
        assertThat(requestSchemaRef(putAccessOp)).isEqualTo("OpenChangeDeviceAccessConfigurationRequest");
        assertThat(responseSchemaRef(putAccessOp, "200")).isEqualTo("OpenDeviceAccessConfigurationResponse");

        JsonNode connAccessOp = requireOperation("/api/open/v1/devices/{deviceId}/connection-access", "get");
        assertThat(responseSchemaRef(connAccessOp, "200")).isEqualTo("OpenDeviceConnectionAccessResponse");

        JsonNode bindTopoOp = requireOperation("/api/open/v1/device-topologies", "post");
        assertThat(requestSchemaRef(bindTopoOp)).isEqualTo("OpenBindDeviceTopologyRequest");
        assertThat(responseSchemaRef(bindTopoOp, "201")).isEqualTo("OpenDeviceTopologyResponse");

        JsonNode unbindTopoOp = requireOperation("/api/open/v1/device-topologies/{subDeviceId}", "delete");
        assertThat(parameterNames(unbindTopoOp, "path")).containsExactly("subDeviceId");
        assertThat(unbindTopoOp.path("responses").has("204")).isTrue();

        JsonNode listEvtOp = requireOperation("/api/open/v1/devices/{deviceId}/events", "get");
        assertThat(parameterNames(listEvtOp, "path")).containsExactly("deviceId");
        assertThat(parameterNames(listEvtOp, "query")).containsExactlyInAnyOrder(
                "eventKey", "level", "thingModelVersionId", "from", "to", "cursor", "limit");
        assertThat(responseSchemaRef(listEvtOp, "200")).isEqualTo("OpenDeviceEventPageResponse");

        JsonNode getEvtOp = requireOperation("/api/open/v1/devices/{deviceId}/events/{messageId}", "get");
        assertThat(parameterNames(getEvtOp, "path")).containsExactlyInAnyOrder("deviceId", "messageId");
        assertThat(responseSchemaRef(getEvtOp, "200")).isEqualTo("OpenDeviceEventResponse");

        UUID deviceId = UuidV7Generator.generate();
        UUID typeId = UuidV7Generator.generate();
        UUID gwId = UuidV7Generator.generate();
        UUID ver1 = UuidV7Generator.generate();
        UUID ver2 = UuidV7Generator.generate();
        Instant now = Instant.parse("2026-12-24T12:00:00Z");

        var createDevReq = new OpenDeviceDtos.CreateDeviceRequest(typeId, "meter_01", "电表1", "说明", "A区1层");
        assertSchemaMatchesSerializedObject("OpenCreateDeviceRequest", createDevReq);
        assertThat(roundTrip(createDevReq, OpenDeviceDtos.CreateDeviceRequest.class)).isEqualTo(createDevReq);

        var updateDevReq = new OpenDeviceDtos.UpdateDeviceRequest("电表1-改", "新说明", "B区2层");
        assertSchemaMatchesSerializedObject("OpenUpdateDeviceRequest", updateDevReq);
        assertThat(roundTrip(updateDevReq, OpenDeviceDtos.UpdateDeviceRequest.class)).isEqualTo(updateDevReq);

        var deviceRecord = new OpenDeviceDtos.DeviceRecord(
                deviceId, typeId, gwId, "meter_01", "电表1", "说明", "ONLINE", "A区1层", ver1, now, now);
        assertSchemaMatchesSerializedObject("OpenDeviceRecordResponse", deviceRecord);
        assertThat(roundTrip(deviceRecord, OpenDeviceDtos.DeviceRecord.class)).isEqualTo(deviceRecord);

        UUID transitionKey = UuidV7Generator.generate();
        var upgradeReq = new OpenDeviceDtos.UpgradeThingModelBindingRequest(ver1, ver2, transitionKey);
        assertSchemaMatchesSerializedObject("OpenUpgradeThingModelBindingRequest", upgradeReq);
        assertThat(roundTrip(upgradeReq, OpenDeviceDtos.UpgradeThingModelBindingRequest.class)).isEqualTo(upgradeReq);

        var transitionResp = new OpenDeviceDtos.ThingModelBindingTransition(
                UuidV7Generator.generate(), deviceId, ver1, ver2, transitionKey, "UPGRADE", now);
        assertSchemaMatchesSerializedObject("OpenThingModelBindingTransitionResponse", transitionResp);
        assertThat(roundTrip(transitionResp, OpenDeviceDtos.ThingModelBindingTransition.class)).isEqualTo(transitionResp);

        var accessCfg = new OpenDeviceDtos.DeviceAccessConfig(
                DeviceAccessProtocol.MQTT, true, "3", "1", true, List.of("MQTT", "HTTP"), true);
        assertSchemaMatchesSerializedObject("OpenDeviceAccessConfigurationResponse", accessCfg);
        assertThat(roundTrip(accessCfg, OpenDeviceDtos.DeviceAccessConfig.class)).isEqualTo(accessCfg);

        var changeAccessReq = new OpenDeviceDtos.UpdateDeviceAccessConfigRequest("3", DeviceAccessProtocol.MQTT, false);
        assertSchemaMatchesSerializedObject("OpenChangeDeviceAccessConfigurationRequest", changeAccessReq);
        assertThat(roundTrip(changeAccessReq, OpenDeviceDtos.UpdateDeviceAccessConfigRequest.class)).isEqualTo(changeAccessReq);

        var connAccess = new OpenDeviceDtos.DeviceConnectionAccess(
                deviceId, "tok64", "projSecret", "tcp://mqtt:1883", "ssl://mqtt:8883",
                "wss://mqtt/mqtt", "http://api", "https://api", "tcp://dev:9000");
        assertSchemaMatchesSerializedObject("OpenDeviceConnectionAccessResponse", connAccess);
        assertThat(roundTrip(connAccess, OpenDeviceDtos.DeviceConnectionAccess.class)).isEqualTo(connAccess);

        var bindReq = new OpenDeviceDtos.DeviceTopologyRequest(deviceId, gwId);
        assertSchemaMatchesSerializedObject("OpenBindDeviceTopologyRequest", bindReq);
        var topoResp = new OpenDeviceDtos.DeviceTopology(
                UuidV7Generator.generate(), gwId, deviceId, "API", "ONLINE", now, now, "addr-1", "2");
        assertSchemaMatchesSerializedObject("OpenDeviceTopologyResponse", topoResp);
        assertThat(roundTrip(topoResp, OpenDeviceDtos.DeviceTopology.class)).isEqualTo(topoResp);

        var evtItem = new OpenDeviceDtos.DeviceEventItem(
                UuidV7Generator.generate(), deviceId, typeId, "overload", EventLevel.ERROR, ver1, "1.0.0",
                "CURRENT", now, now, now, ThingsLinkJson.readTree("{\"current\":68.5}"), false, "过载报警");
        assertSchemaMatchesSerializedObject("OpenDeviceEventResponse", evtItem);
        assertThat(roundTrip(evtItem, OpenDeviceDtos.DeviceEventItem.class)).isEqualTo(evtItem);

        var evtPage = new OpenDeviceDtos.DeviceEventPage(List.of(evtItem), "evt-next", now.minusSeconds(3600), now, 90);
        assertSchemaMatchesSerializedObject("OpenDeviceEventPageResponse", evtPage);
        assertThat(evtPage.hasMore()).isTrue();
        assertThat(roundTrip(evtPage, OpenDeviceDtos.DeviceEventPage.class)).isEqualTo(evtPage);
    }

    @Test
    void verifiesRealtimeTicketWsAppMqttViewAndApiErrorContracts() {
        JsonNode ticketOp = requireOperation("/api/open/v1/realtime/tickets", "post");
        assertThat(parameterNames(ticketOp, "header")).contains("Idempotency-Key");
        assertThat(requestSchemaRef(ticketOp)).isEqualTo("PublicRealtimeTicketRequest");
        assertThat(responseSchemaRef(ticketOp, "201")).isEqualTo("PublicRealtimeTicketIssued");

        JsonNode wsOp = requireOperation("/api/open/v1/realtime/ws", "get");
        assertThat(parameterNames(wsOp, "header")).contains("Sec-WebSocket-Protocol");

        JsonNode appIdOp = requireOperation("/api/open/v1/realtime/application-mqtt", "get");
        assertThat(responseSchemaRef(appIdOp, "200")).isEqualTo("OpenApplicationMqttIdentityResponse");

        JsonNode appInitOp = requireOperation("/api/open/v1/realtime/application-mqtt/initialize", "post");
        assertThat(parameterNames(appInitOp, "header")).contains("Idempotency-Key");
        assertThat(requestSchemaRef(appInitOp)).isEqualTo("OpenInitializeApplicationMqttRequest");
        assertThat(responseSchemaRef(appInitOp, "200")).isEqualTo("OpenApplicationMqttOperationResponse");

        JsonNode appCredsOp = requireOperation("/api/open/v1/realtime/application-mqtt/credentials", "get");
        assertThat(responseSchemaRef(appCredsOp, "200")).isEqualTo("OpenApplicationMqttCredentialsResponse");

        JsonNode locatorOp = requireOperation("/api/open/v1/devices/{deviceId}/application-mqtt-locator", "get");
        assertThat(parameterNames(locatorOp, "path")).containsExactly("deviceId");
        assertThat(responseSchemaRef(locatorOp, "200")).isEqualTo("OpenDeviceApplicationMqttLocatorResponse");

        UUID deviceId = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        Instant now = Instant.parse("2026-12-24T10:15:00Z");

        var ticketReq = new OpenRealtimeDtos.RealtimeTicketRequest(
                OpenRealtimeDtos.RealtimeTicketProtocol.WS,
                List.of("device.property.report"),
                List.of(new OpenDeviceDtos.CurrentDeviceQuery(deviceId, versionId, List.of("voltage"))));
        assertSchemaMatchesSerializedObject("PublicRealtimeTicketRequest", ticketReq);

        var ticketIssued = new OpenRealtimeDtos.RealtimeTicketIssued(
                UuidV7Generator.generate(), "rt_secret_credential_token", now,
                OpenRealtimeDtos.RealtimeTicketProtocol.MQTT, "rt-user-1", "rt-client-1",
                "tc/app/v1/ticket/events", "ssl://mqtt-app.thingslink.io:8883", "tc-realtime-v1");
        assertSchemaMatchesSerializedObject("PublicRealtimeTicketIssued", ticketIssued);

        UUID projectId = UuidV7Generator.generate();
        UUID viewKey = UuidV7Generator.generate();
        var identity = new OpenRealtimeDtos.ApplicationMqttIdentity(
                projectId, viewKey, versionId, "1", "ACTIVE",
                "ssl://mqtt-app.thingslink.io:8883", "wss://mqtt-app.thingslink.io/mqtt", now, now);
        assertSchemaMatchesSerializedObject("OpenApplicationMqttIdentityResponse", identity);
        assertThat(roundTrip(identity, OpenRealtimeDtos.ApplicationMqttIdentity.class)).isEqualTo(identity);

        var creds = new OpenRealtimeDtos.ApplicationMqttCredentials(identity, "tl-view-v1:" + viewKey, "s".repeat(86));
        assertSchemaMatchesSerializedObject("OpenApplicationMqttCredentialsResponse", creds);
        assertThat(roundTrip(creds, OpenRealtimeDtos.ApplicationMqttCredentials.class)).isEqualTo(creds);

        var initReq = new OpenRealtimeDtos.ApplicationMqttInitializeRequest(UuidV7Generator.generate());
        assertSchemaMatchesSerializedObject("OpenInitializeApplicationMqttRequest", initReq);

        var opReceipt = new OpenRealtimeDtos.ApplicationMqttOperationReceipt(
                UuidV7Generator.generate(), "INITIALIZE", UuidV7Generator.generate(), "0",
                viewKey, versionId, "1", "ACTIVE", now);
        assertSchemaMatchesSerializedObject("OpenApplicationMqttOperationResponse", opReceipt);
        assertThat(roundTrip(opReceipt, OpenRealtimeDtos.ApplicationMqttOperationReceipt.class)).isEqualTo(opReceipt);

        var locator = new OpenRealtimeDtos.DeviceApplicationMqttLocator(deviceId, "tlv1_0123456789abcdefghijkl");
        assertSchemaMatchesSerializedObject("OpenDeviceApplicationMqttLocatorResponse", locator);
        assertThat(roundTrip(locator, OpenRealtimeDtos.DeviceApplicationMqttLocator.class)).isEqualTo(locator);

        var apiError = new ApiErrorResponse(50067, "usage paused", "trace-001", List.of("payg balance low"));
        assertSchemaMatchesSerializedObject("ApiError", apiError);
        assertThat(roundTrip(apiError, ApiErrorResponse.class)).isEqualTo(apiError);
    }

    @Test
    void verifiesDeviceProvisioningAndSnakeCaseCertificateContracts() {
        JsonNode regOp = requireOperation("/api/v1/emqx/register", "post");
        assertThat(requestSchemaRef(regOp)).isEqualTo("DeviceRegistrationRequest");
        assertThat(first2xxResponseSchemaRef(regOp)).isEqualTo("DeviceRegistrationResponse");

        JsonNode regByIdOp = requireOperation("/api/v1/emqx/register-by-product-identifier", "post");
        assertThat(requestSchemaRef(regByIdOp)).isEqualTo("ProductIdentifierRegistrationRequest");
        assertThat(responseSchemaRef(regByIdOp, "201")).isEqualTo("DeviceRegistrationResponse");

        JsonNode certOp = requireOperation("/device/v1/certificate", "post");
        assertThat(parameterNames(certOp, "header")).contains("Project-Key");
        assertThat(requestSchemaRef(certOp)).isEqualTo("DeviceCertificateRequest");
        assertThat(responseSchemaRef(certOp, "200")).isEqualTo("DeviceCertificateResponse");

        String secret32 = "0123456789abcdef0123456789abcdef";
        var regReq = new DeviceProvisioningDtos.DeviceRegistrationRequest("proj01", "prod01", secret32, "dev_01");
        assertSchemaMatchesSerializedObject("DeviceRegistrationRequest", regReq);

        var regByIdReq = new DeviceProvisioningDtos.ProductIdentifierRegistrationRequest(
                "proj01", "vendor.meter-a", secret32, "dev_02");
        assertSchemaMatchesSerializedObject("ProductIdentifierRegistrationRequest", regByIdReq);

        var regResp = new DeviceProvisioningDtos.DeviceRegistrationResponse(
                UuidV7Generator.generate(), "dev_01", "a".repeat(64));
        assertSchemaMatchesSerializedObject("DeviceRegistrationResponse", regResp);

        var fullCertReq = new DeviceProvisioningDtos.DeviceCertificateRequest("dev_01", "meter_type", "vendor.meter-a");
        assertSchemaMatchesSerializedObject("DeviceCertificateRequest", fullCertReq);
        JsonNode fullCertReqTree = ThingsLinkJson.readTree(ThingsLinkJson.toJson(fullCertReq));
        assertThat(fieldNames(fullCertReqTree))
                .containsExactlyInAnyOrder("device_key", "type_key", "product_identifier");

        UUID certDevId = UuidV7Generator.generate();
        String hexToken64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        var certDevice = new DeviceProvisioningDtos.DeviceCertificateDevice(certDevId, "电表-01", hexToken64, "dev_01");
        assertSchemaMatchesSerializedObject("DeviceCertificateDeviceResponse", certDevice);
        assertThat(certDevice.toString()).doesNotContain(hexToken64);

        var allFieldsResp = new DeviceProvisioningDtos.DeviceCertificateResponse(1, "ok", certDevice, 0);
        assertSchemaMatchesSerializedObject("DeviceCertificateResponse", allFieldsResp);
    }

    private static Path resolveOpenApiSpecPath() {
        List<Path> candidates = List.of(
                Path.of("../docs/openapi.json"),
                Path.of("../../docs/openapi.json"),
                Path.of("docs/openapi.json"));
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        return null;
    }

    private static JsonNode requireOperation(String path, String method) {
        JsonNode pathItem = pathsNode.path(path);
        assertThat(pathItem.isObject()).as("OpenAPI 缺少路径 %s", path).isTrue();
        JsonNode op = pathItem.path(method);
        assertThat(op.isObject()).as("OpenAPI 路径 %s 缺少方法 %s", path, method).isTrue();
        return op;
    }

    private static JsonNode requireSchema(String schemaName) {
        JsonNode schema = schemasNode.path(schemaName);
        assertThat(schema.isObject()).as("OpenAPI 缺少 Schema %s", schemaName).isTrue();
        return schema;
    }

    private static Set<String> parameterNames(JsonNode op, String location) {
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode param : op.path("parameters")) {
            if (location.equals(param.path("in").asString())) {
                names.add(param.path("name").asString());
            }
        }
        return names;
    }

    private static String requestSchemaRef(JsonNode op) {
        JsonNode content = op.path("requestBody").path("content");
        JsonNode schema = content.has("application/json")
                ? content.path("application/json").path("schema")
                : content.path("*/*").path("schema");
        return extractSchemaName(schema.path("$ref").asString());
    }

    private static String responseSchemaRef(JsonNode op, String statusCode) {
        JsonNode resp = op.path("responses").path(statusCode);
        assertThat(resp.isObject()).as("缺少响应码 %s", statusCode).isTrue();
        JsonNode content = resp.path("content");
        JsonNode schema = content.has("application/json")
                ? content.path("application/json").path("schema")
                : content.path("*/*").path("schema");
        return extractSchemaName(schema.path("$ref").asString());
    }

    private static String responseArrayItemSchemaRef(JsonNode op, String statusCode) {
        JsonNode resp = op.path("responses").path(statusCode);
        assertThat(resp.isObject()).as("缺少响应码 %s", statusCode).isTrue();
        JsonNode content = resp.path("content");
        JsonNode schema = content.has("application/json")
                ? content.path("application/json").path("schema")
                : content.path("*/*").path("schema");
        assertThat(schema.path("type").asString()).isEqualTo("array");
        return extractSchemaName(schema.path("items").path("$ref").asString());
    }

    private static String first2xxResponseSchemaRef(JsonNode op) {
        JsonNode responses = op.path("responses");
        for (String code : List.of("200", "201", "202")) {
            if (responses.has(code)) {
                return responseSchemaRef(op, code);
            }
        }
        throw new AssertionError("未找到 2xx 响应定义");
    }

    private static String extractSchemaName(String ref) {
        assertThat(ref).startsWith("#/components/schemas/");
        return ref.substring("#/components/schemas/".length());
    }

    private static void assertSchemaMatchesSerializedObject(String schemaName, Object dto) {
        JsonNode schema = requireSchema(schemaName);
        Set<String> openApiFields = fieldNames(schema.path("properties"));
        JsonNode serialized = ThingsLinkJson.readTree(ThingsLinkJson.toJson(dto));
        Set<String> dtoFields = fieldNames(serialized);
        assertThat(dtoFields)
                .as("SDK DTO %s 序列化字段必须与 OpenAPI Schema %s 完全一致", dto.getClass().getSimpleName(), schemaName)
                .containsExactlyInAnyOrderElementsOf(openApiFields);
    }

    private static <E extends Enum<E>> void assertEnumMatches(Class<E> enumType, JsonNode schemaNode) {
        Set<String> sdkValues = new LinkedHashSet<>();
        Arrays.stream(enumType.getEnumConstants()).forEach(c -> sdkValues.add(c.name()));
        assertThat(sdkValues)
                .as("SDK 枚举 %s 必须与 OpenAPI 枚举定义完全一致", enumType.getSimpleName())
                .containsExactlyInAnyOrderElementsOf(enumValues(schemaNode));
    }

    private static Set<String> fieldNames(JsonNode objectNode) {
        Set<String> names = new LinkedHashSet<>();
        objectNode.properties().forEach(entry -> names.add(entry.getKey()));
        return names;
    }

    private static Set<String> enumValues(JsonNode schemaNode) {
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode item : schemaNode.path("enum")) {
            values.add(item.asString());
        }
        return values;
    }

    private static <T> T roundTrip(T value, Class<T> type) {
        return ThingsLinkJson.fromJson(ThingsLinkJson.toJson(value), type);
    }
}
