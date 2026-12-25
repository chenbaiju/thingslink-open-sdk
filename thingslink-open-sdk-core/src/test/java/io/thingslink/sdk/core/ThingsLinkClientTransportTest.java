package io.thingslink.sdk.core;

import com.sun.net.httpserver.HttpServer;
import io.thingslink.sdk.core.client.ModelClient;
import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.exception.ThingsLinkIdempotencyConflictException;
import io.thingslink.sdk.core.exception.ThingsLinkQuotaExceededException;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.openapi.command.OpenCommandDtos;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.model.NetworkType;
import io.thingslink.sdk.openapi.model.PayloadProtocol;
import io.thingslink.sdk.openapi.model.PropertyDataType;
import io.thingslink.sdk.openapi.model.PropertyDirection;
import io.thingslink.sdk.openapi.model.ThingModelDtos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ThingsLinkClientTransportTest {

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void configRejectsPlainHttpOutsideExplicitLoopbackOptIn() {
        assertThatThrownBy(() -> ThingsLinkClientConfig.builder()
                .baseUrl("http://api.thingslink.io")
                .apiKey("tl_live_demo")
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ThingsLinkClientConfig.builder()
                .baseUrl("http://127.0.0.1:8080")
                .apiKey("tl_live_demo")
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        ThingsLinkClientConfig ok = ThingsLinkClientConfig.builder()
                .baseUrl("https://api.thingslink.io")
                .apiKey("tl_live_secret_123")
                .build();
        assertThat(ok.toString()).doesNotContain("tl_live_secret_123");
    }

    @Test
    void readRequestsRetryOn429HonoringRetryAfterAndUseOnlyApiKeyHeader() {
        AtomicInteger attempts = new AtomicInteger();
        UUID deviceId = UUID.randomUUID();
        server.createContext("/api/open/v1/devices/" + deviceId, exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Api-Key")).isEqualTo("tl_key_001");
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
            assertThat(exchange.getRequestHeaders().getFirst("Cookie")).isNull();

            if (attempts.incrementAndGet() == 1) {
                byte[] err = "{\"code\":10029,\"message\":\"rate limited\",\"traceId\":\"t1\",\"details\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Retry-After", "0");
                exchange.sendResponseHeaders(429, err.length);
                exchange.getResponseBody().write(err);
            } else {
                byte[] ok = ("{\"deviceId\":\"" + deviceId + "\",\"name\":\"Meter-1\",\"deviceStatus\":\"ONLINE\",\"createdAt\":\"2026-12-24T00:00:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, ok.length);
                exchange.getResponseBody().write(ok);
            }
            exchange.close();
        });

        try (ThingsLinkClient client = newLoopbackClient()) {
            OpenDeviceDtos.DeviceDetail detail = client.devices().get(deviceId);
            assertThat(detail.deviceId()).isEqualTo(deviceId);
            assertThat(detail.name()).isEqualTo("Meter-1");
            assertThat(attempts.get()).isEqualTo(2);
        }
    }

    @Test
    void quotaAndSubscriptionErrorsMapToStructuredQuotaExceededException() {
        server.createContext("/api/open/v1/devices", exchange -> {
            String method = exchange.getRequestMethod();
            if ("POST".equals(method)) {
                byte[] err = "{\"code\":30035,\"message\":\"device limit reached\",\"traceId\":\"tr-dev\",\"details\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, err.length);
                exchange.getResponseBody().write(err);
            } else {
                byte[] err = "{\"code\":50062,\"message\":\"FREE plan excludes OPEN_API\",\"traceId\":\"tr-plan\",\"details\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(403, err.length);
                exchange.getResponseBody().write(err);
            }
            exchange.close();
        });

        try (ThingsLinkClient client = newLoopbackClient()) {
            assertThatThrownBy(() -> client.devices().create("idem-1", UUID.randomUUID(), "dev_01", "D1"))
                    .isInstanceOf(ThingsLinkQuotaExceededException.class)
                    .satisfies(ex -> assertThat(((ThingsLinkQuotaExceededException) ex).reason())
                            .isEqualTo(ThingsLinkQuotaExceededException.QuotaReason.DEVICE_LIMIT_REACHED));

            assertThatThrownBy(() -> client.devices().list(null, null, 10))
                    .isInstanceOf(ThingsLinkQuotaExceededException.class)
                    .satisfies(ex -> assertThat(((ThingsLinkQuotaExceededException) ex).reason())
                            .isEqualTo(ThingsLinkQuotaExceededException.QuotaReason.PLAN_CAPABILITY_OR_PAYG_DENIED));
        }
    }

    @Test
    void commandSubmitAndRecoverQueriesByKeyOn10010AndThrowsOn10009() {
        UUID deviceId = UUID.randomUUID();
        UUID commandId = UUID.randomUUID();

        server.createContext("/api/open/v1/devices/" + deviceId + "/commands/by-key", exchange -> {
            byte[] resp = ("{\"commandId\":\"" + commandId + "\",\"deviceId\":\"" + deviceId
                    + "\",\"commandKey\":\"switchRelay\",\"status\":\"ACCEPTED\",\"attemptCount\":0,\"maxAttempts\":3}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });

        server.createContext("/api/open/v1/devices/" + deviceId + "/commands", exchange -> {
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            if ("order-10010".equals(key)) {
                byte[] err = "{\"code\":10010,\"message\":\"in progress\",\"traceId\":\"t10\",\"details\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(409, err.length);
                exchange.getResponseBody().write(err);
            } else {
                byte[] err = "{\"code\":10009,\"message\":\"conflict\",\"traceId\":\"t09\",\"details\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(409, err.length);
                exchange.getResponseBody().write(err);
            }
            exchange.close();
        });

        try (ThingsLinkClient client = newLoopbackClient()) {
            OpenCommandDtos.CommandResult recovered = client.commands().submitAndRecover(
                    deviceId, "order-10010", "switchRelay", Map.of("on", true));
            assertThat(recovered.commandId()).isEqualTo(commandId);
            assertThat(recovered.status()).isEqualTo("ACCEPTED");

            assertThatThrownBy(() -> client.commands().submitAndRecover(
                    deviceId, "order-10009", "switchRelay", Map.of("on", false)))
                    .isInstanceOf(ThingsLinkIdempotencyConflictException.class);
        }
    }

    @Test
    void declarativeThingModelSyncCreatesMembersAndPublishesIdempotently() {
        UUID typeId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        List<String> calls = new ArrayList<>();

        server.createContext("/api/open/v1/device-types", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            calls.add(method + " " + path);
            byte[] resp;
            if ("GET".equals(method) && "/api/open/v1/device-types".equals(path)) {
                resp = "{\"items\":[],\"nextCursor\":null,\"hasMore\":false}".getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && "/api/open/v1/device-types".equals(path)) {
                resp = ("{\"id\":\"" + typeId + "\",\"typeKey\":\"smart_meter_v1\",\"name\":\"智能电表\","
                        + "\"deviceKind\":\"DIRECT\",\"payloadProtocol\":\"STANDARD\",\"networkType\":\"CELLULAR_4G\","
                        + "\"version\":1,\"status\":\"DRAFT\",\"productKey\":null,"
                        + "\"latestModelVersionId\":null,\"latestModelVersionNumber\":null,\"createdAt\":\"2026-12-24T00:00:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/publish")) {
                resp = ("{\"id\":\"" + typeId + "\",\"typeKey\":\"smart_meter_v1\",\"name\":\"智能电表\","
                        + "\"deviceKind\":\"DIRECT\",\"payloadProtocol\":\"STANDARD\",\"networkType\":\"CELLULAR_4G\","
                        + "\"version\":2,\"status\":\"PUBLISHED\",\"productKey\":null,"
                        + "\"latestModelVersionId\":\"" + versionId + "\",\"latestModelVersionNumber\":\"1.0.0\","
                        + "\"createdAt\":\"2026-12-24T00:00:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/properties")) {
                resp = ("{\"id\":\"" + UUID.randomUUID() + "\",\"deviceTypeId\":\"" + typeId
                        + "\",\"propertyKey\":\"voltage\",\"name\":\"电压\",\"accessType\":\"REPORT\",\"dataType\":\"NUMBER\","
                        + "\"unit\":\"V\",\"decimalPlaces\":1,\"minimumValue\":0,\"maximumValue\":500,"
                        + "\"enumOptions\":null,\"onLabel\":null,\"offLabel\":null,\"schema\":null,\"sortOrder\":0,"
                        + "\"description\":null,\"defaultValue\":null,\"switchEncoding\":null,\"compositeProfile\":null,"
                        + "\"numericStep\":null,\"textDefaultValue\":null,\"createdAt\":\"2026-12-24T00:00:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/events")) {
                resp = ("{\"id\":\"" + UUID.randomUUID() + "\",\"deviceTypeId\":\"" + typeId
                        + "\",\"eventKey\":\"overload\",\"name\":\"过载报警\",\"level\":\"WARNING\","
                        + "\"description\":null,\"sortOrder\":0,\"parameters\":[],\"createdAt\":\"2026-12-24T00:00:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith("/commands")) {
                resp = ("{\"id\":\"" + UUID.randomUUID() + "\",\"deviceTypeId\":\"" + typeId
                        + "\",\"commandKey\":\"switchRelay\",\"name\":\"拉合闸\",\"description\":null,"
                        + "\"inputSchema\":\"{\\\"type\\\":\\\"object\\\"}\",\"outputSchema\":null,"
                        + "\"timeoutSeconds\":10,\"sortOrder\":0,\"createdAt\":\"2026-12-24T00:00:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                resp = "{}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });

        ThingModelSpec spec = ThingModelSpec.builder("smart_meter_v1", "智能电表")
                .directDevice()
                .networkType(NetworkType.CELLULAR_4G)
                .reportNumberProperty("voltage", "电压", "V", 1, 0, 500)
                .event("overload", "过载报警", EventLevel.WARNING, e -> e.requiredNumber("current", "电流"))
                .command("switchRelay", "拉合闸", "{\"type\":\"object\"}", 10)
                .build();

        try (ThingsLinkClient client = newLoopbackClient()) {
            ModelClient.SyncedDeviceType synced = client.models().syncAndPublish(spec);
            assertThat(synced.deviceTypeId()).isEqualTo(typeId);
            assertThat(synced.modelVersionId()).isEqualTo(versionId);
            assertThat(synced.changed()).isTrue();
            assertThat(calls).containsExactly(
                    "GET /api/open/v1/device-types",
                    "POST /api/open/v1/device-types",
                    "POST /api/open/v1/device-types/" + typeId + "/properties",
                    "POST /api/open/v1/device-types/" + typeId + "/events",
                    "POST /api/open/v1/device-types/" + typeId + "/commands",
                    "POST /api/open/v1/device-types/" + typeId + "/publish");
        }
    }

    @Test
    void thingModelSpecLoadsFromStandardJsonTemplateAndBuildsThreeSectionSnapshot() {
        String json = """
                {
                  "typeKey": "temp_sensor_v1",
                  "name": "温湿度计",
                  "deviceKind": "DIRECT",
                  "payloadProtocol": "STANDARD",
                  "networkType": "WIFI",
                  "changeLevel": "MINOR",
                  "properties": [
                    {"propertyKey": "temperature", "name": "温度", "accessType": "REPORT", "dataType": "NUMBER", "unit": "C", "decimalPlaces": 1, "minimumValue": -40, "maximumValue": 125}
                  ],
                  "events": [
                    {"eventKey": "overheat", "name": "高温告警", "level": "ERROR", "parameters": [{"parameterKey": "temp", "name": "实测温度", "dataType": "NUMBER", "required": true}]}
                  ],
                  "commands": [
                    {"commandKey": "reboot", "name": "重启", "inputSchema": "{\\"type\\":\\"object\\"}", "timeoutSeconds": 15}
                  ]
                }
                """;
        ThingModelSpec spec = ThingModelSpec.fromJson(json);
        assertThat(spec.typeKey()).isEqualTo("temp_sensor_v1");
        assertThat(spec.properties()).hasSize(1);
        assertThat(spec.events()).hasSize(1);
        assertThat(spec.events().getFirst().level()).isEqualTo(EventLevel.ERROR);
        assertThat(spec.commands()).hasSize(1);

        var snapshot = spec.toModelSnapshot();
        assertThat(snapshot.path("properties").path("temperature").path("minimum").decimalValue()).isEqualByComparingTo("-40");
        assertThat(snapshot.path("properties").path("temperature").path("maximum").decimalValue()).isEqualByComparingTo("125");
        assertThat(snapshot.path("events").path("overheat").path("level").asString()).isEqualTo("ERROR");
        assertThat(snapshot.path("events").path("overheat").path("parameters").path("temp").path("required").booleanValue()).isTrue();
        assertThat(snapshot.path("commands").path("reboot").path("timeoutSeconds").intValue()).isEqualTo(15);
    }

    @Test
    void usagePaused50067MapsToNonRetryablePaygWalletPausedQuotaException() {
        AtomicInteger attempts = new AtomicInteger();
        UUID deviceId = UUID.randomUUID();
        server.createContext("/api/open/v1/devices/" + deviceId, exchange -> {
            attempts.incrementAndGet();
            byte[] err = "{\"code\":50067,\"message\":\"PAYG wallet paused\",\"traceId\":\"tr-pause\",\"details\":[]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(409, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
        });

        try (ThingsLinkClient client = newLoopbackClient()) {
            assertThatThrownBy(() -> client.devices().get(deviceId))
                    .isInstanceOf(ThingsLinkQuotaExceededException.class)
                    .satisfies(ex -> {
                        ThingsLinkQuotaExceededException qe = (ThingsLinkQuotaExceededException) ex;
                        assertThat(qe.httpStatus()).isEqualTo(409);
                        assertThat(qe.errorCode()).isEqualTo(50067);
                        assertThat(qe.reason()).isEqualTo(ThingsLinkQuotaExceededException.QuotaReason.PAYG_WALLET_PAUSED);
                        assertThat(qe.retryable()).isFalse();
                    });
            // 按量欠费停服不可重试，即使 GET 只读接口也仅发 1 次请求
            assertThat(attempts.get()).isEqualTo(1);
        }
    }

    @Test
    void toModelSnapshotEnforcesClosedEventKeysAndDataTypeScopedPropertyFields() {
        ThingModelSpec spec = ThingModelSpec.builder("meter_snapshot_v1", "快照校验电表")
                .directDevice()
                .networkType(NetworkType.CELLULAR_4G)
                // NUMBER 属性附带非 NUMBER 字段，快照必须剔除无关字段
                .property(new ThingModelDtos.PropertyDefinitionRequest(
                        "voltage", "电压", PropertyDirection.REPORT, PropertyDataType.NUMBER,
                        "V", 1, new BigDecimal("0"), new BigDecimal("500"),
                        List.of("IGNORED_ENUM"), "开", "关", "{\"type\":\"object\"}",
                        0, "相电压", new BigDecimal("220.0"), "NUMBER", "BASIC_MIXED_LIST_V1",
                        new BigDecimal("0.1"), "ignored-text"))
                // SWITCH 缺省 BOOLEAN 编码不输出 switchEncoding，仅保留开关文案
                .property(new ThingModelDtos.PropertyDefinitionRequest(
                        "relayClosed", "合闸状态", PropertyDirection.REPORT, PropertyDataType.SWITCH,
                        "V", 1, new BigDecimal("0"), new BigDecimal("1"),
                        List.of("IGNORED"), "合闸", "分闸", "{\"type\":\"object\"}",
                        1, null, new BigDecimal("1"), "BOOLEAN", "BASIC_MIXED_LIST_V1",
                        new BigDecimal("1"), "ignored"))
                // SWITCH 非缺省编码（如 NUMBER）需保留 switchEncoding
                .property(new ThingModelDtos.PropertyDefinitionRequest(
                        "alarmLamp", "告警灯", PropertyDirection.DOWNLINK, PropertyDataType.SWITCH,
                        null, null, null, null, null, "亮", "灭", null,
                        2, null, null, "NUMBER", null, null, null))
                // ENUM / LIST / TEXT 各自保留所属类型字段
                .property(ThingModelDtos.PropertyDefinitionRequest.enumProperty(
                        "phaseMode", "相序模式", PropertyDirection.REPORT, List.of("SINGLE", "THREE")))
                .property(new ThingModelDtos.PropertyDefinitionRequest(
                        "items", "计量项列表", PropertyDirection.REPORT, PropertyDataType.LIST,
                        null, null, null, null, null, null, null,
                        "{\"type\":\"array\"}", 4, null, null, null, "BASIC_MIXED_LIST_V1", null, null))
                .property(new ThingModelDtos.PropertyDefinitionRequest(
                        "firmware", "固件版本", PropertyDirection.REPORT, PropertyDataType.TEXT,
                        "ignored", 1, new BigDecimal("0"), new BigDecimal("10"),
                        null, null, null, null, 5, null, null, null, null, null, "1.0.0"))
                // 事件含 description（供草稿 POST /events 使用），但不可变快照中绝不可出现 description
                .event(new ThingModelDtos.EventDefinitionRequest(
                        "_overload_fault", "过载故障", EventLevel.ERROR, "仅草稿态展示的事件说明", 0,
                        List.of(
                                new ThingModelDtos.EventParameterRequest(
                                        "current", "电流", PropertyDataType.NUMBER, true,
                                        List.of("SHOULD_NOT_EMIT"), 0, "{\"type\":\"object\"}", "实测电流", "BASIC_MIXED_OBJECT_V1"),
                                new ThingModelDtos.EventParameterRequest(
                                        "reason", "原因", PropertyDataType.ENUM, true,
                                        List.of("OVER_CURRENT", "SHORT"), 1, null, null, null),
                                new ThingModelDtos.EventParameterRequest(
                                        "meta", "附加对象", PropertyDataType.OBJECT, false,
                                        null, 2, "{\"type\":\"object\"}", null, "BASIC_MIXED_OBJECT_V1"))))
                // 命令含空白 schema 时不得解析写入
                .command(new ThingModelDtos.CommandDefinitionRequest(
                        "reboot", "重启", "设备重启命令", "   ", "", 15, 0))
                .build();

        JsonNode snapshot = spec.toModelSnapshot();

        // 1. 事件快照闭集校验：仅包含 level 与 parameters，严禁出现 description
        JsonNode evtNode = snapshot.path("events").path("_overload_fault");
        Set<String> evtKeys = new LinkedHashSet<>();
        evtNode.properties().forEach(e -> evtKeys.add(e.getKey()));
        assertThat(evtKeys).containsExactlyInAnyOrder("level", "parameters");
        assertThat(evtNode.has("description")).isFalse();

        // 事件参数按 dataType 收敛
        JsonNode currentParam = evtNode.path("parameters").path("current");
        assertThat(currentParam.has("enum")).isFalse();
        assertThat(currentParam.has("schema")).isFalse();
        assertThat(currentParam.has("compositeProfile")).isFalse();
        assertThat(evtNode.path("parameters").path("reason").path("enum")).hasSize(2);
        assertThat(evtNode.path("parameters").path("meta").path("schema").isObject()).isTrue();
        assertThat(evtNode.path("parameters").path("meta").path("compositeProfile").asString())
                .isEqualTo("BASIC_MIXED_OBJECT_V1");

        // 2. 属性快照按 dataType 严格收敛
        JsonNode voltageNode = snapshot.path("properties").path("voltage");
        assertThat(voltageNode.path("unit").asString()).isEqualTo("V");
        assertThat(voltageNode.path("minimum").decimalValue()).isEqualByComparingTo("0");
        assertThat(voltageNode.path("maximum").decimalValue()).isEqualByComparingTo("500");
        assertThat(voltageNode.path("defaultValue").decimalValue()).isEqualByComparingTo("220.0");
        assertThat(voltageNode.path("numericStep").decimalValue()).isEqualByComparingTo("0.1");
        assertThat(voltageNode.has("enum")).isFalse();
        assertThat(voltageNode.has("schema")).isFalse();
        assertThat(voltageNode.has("onLabel")).isFalse();
        assertThat(voltageNode.has("offLabel")).isFalse();
        assertThat(voltageNode.has("switchEncoding")).isFalse();
        assertThat(voltageNode.has("compositeProfile")).isFalse();
        assertThat(voltageNode.has("textDefaultValue")).isFalse();

        JsonNode relayNode = snapshot.path("properties").path("relayClosed");
        assertThat(relayNode.path("onLabel").asString()).isEqualTo("合闸");
        assertThat(relayNode.path("offLabel").asString()).isEqualTo("分闸");
        assertThat(relayNode.has("switchEncoding")).isFalse();
        assertThat(relayNode.has("unit")).isFalse();
        assertThat(relayNode.has("schema")).isFalse();
        assertThat(relayNode.has("enum")).isFalse();

        assertThat(snapshot.path("properties").path("alarmLamp").path("switchEncoding").asString()).isEqualTo("NUMBER");
        assertThat(snapshot.path("properties").path("phaseMode").path("enum")).hasSize(2);
        assertThat(snapshot.path("properties").path("items").path("schema").isObject()).isTrue();
        assertThat(snapshot.path("properties").path("items").path("compositeProfile").asString())
                .isEqualTo("BASIC_MIXED_LIST_V1");
        JsonNode fwNode = snapshot.path("properties").path("firmware");
        assertThat(fwNode.path("textDefaultValue").asString()).isEqualTo("1.0.0");
        assertThat(fwNode.has("unit")).isFalse();
        assertThat(fwNode.has("minimum")).isFalse();

        // 3. 命令空白 schema 跳过
        JsonNode rebootNode = snapshot.path("commands").path("reboot");
        assertThat(rebootNode.path("name").asString()).isEqualTo("重启");
        assertThat(rebootNode.path("description").asString()).isEqualTo("设备重启命令");
        assertThat(rebootNode.path("timeoutSeconds").intValue()).isEqualTo(15);
        assertThat(rebootNode.has("inputSchema")).isFalse();
        assertThat(rebootNode.has("outputSchema")).isFalse();
    }

    @Test
    void thingModelSpecAutoDerivesGatewayProtocolEnforcesCompatibilityMatrixAndTypeKeyFormat() {
        // 1. 网关省略 payloadProtocol 时自动推导 STANDARD_GATEWAY（Builder 与 fromJson 均一致）
        ThingModelSpec gatewaySpec = ThingModelSpec.builder("gw_demo_v1", "边缘网关")
                .gatewayDevice()
                .networkType(NetworkType.ETHERNET)
                .build();
        assertThat(gatewaySpec.payloadProtocol()).isEqualTo(PayloadProtocol.STANDARD_GATEWAY);

        ThingModelSpec gatewayFromJson = ThingModelSpec.fromJson("""
                {
                  "typeKey": "gw_json_v1",
                  "name": "JSON 网关",
                  "deviceKind": "GATEWAY",
                  "networkType": "ETHERNET"
                }
                """);
        assertThat(gatewayFromJson.payloadProtocol()).isEqualTo(PayloadProtocol.STANDARD_GATEWAY);

        ThingModelSpec subSpec = ThingModelSpec.builder("sub_demo_v1", "子设备").subDevice().build();
        assertThat(subSpec.payloadProtocol()).isEqualTo(PayloadProtocol.STANDARD);

        // 2. 设备分类与报文协议不兼容矩阵本地 fail-fast 拦截
        assertThatThrownBy(() -> ThingModelSpec.builder("gw_bad_proto", "网关")
                .gatewayDevice()
                .payloadProtocol(PayloadProtocol.STANDARD)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不兼容");

        assertThatThrownBy(() -> ThingModelSpec.builder("sub_bad_proto", "子设备")
                .subDevice()
                .payloadProtocol(PayloadProtocol.MODBUS_TCP_PASSTHROUGH)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不兼容");

        assertThatThrownBy(() -> ThingModelSpec.builder("direct_bad_proto", "直连设备")
                .directDevice()
                .payloadProtocol(PayloadProtocol.STANDARD_GATEWAY)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不兼容");

        // 3. 非法大写/连字符/数字开头 typeKey 在 build() 时立即拒绝
        assertThatThrownBy(() -> ThingModelSpec.builder("Bad-Key", "非法键").directDevice().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("typeKey");
        assertThatThrownBy(() -> ThingModelSpec.builder("1_meter", "数字开头").directDevice().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("typeKey");
        assertThatThrownBy(() -> ThingModelSpec.builder("smart-meter", "含连字符").directDevice().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("typeKey");
    }

    private ThingsLinkClient newLoopbackClient() {
        return ThingsLinkClient.create(ThingsLinkClientConfig.builder()
                .baseUrl(baseUrl)
                .apiKey("tl_key_001")
                .allowInsecureLoopback(true)
                .maxReadRetries(2)
                .maxRetryDelay(Duration.ofMillis(200))
                .build());
    }
}
