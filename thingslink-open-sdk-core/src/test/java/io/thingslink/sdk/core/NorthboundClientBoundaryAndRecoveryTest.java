package io.thingslink.sdk.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.thingslink.sdk.core.client.ModelClient;
import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.exception.ThingsLinkApiException;
import io.thingslink.sdk.core.exception.ThingsLinkException;
import io.thingslink.sdk.core.exception.ThingsLinkQuotaExceededException;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.openapi.alarm.OpenAlarmDtos;
import io.thingslink.sdk.openapi.command.OpenCommandDtos;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.model.DeviceAccessProtocol;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.model.NetworkType;
import io.thingslink.sdk.openapi.model.ThingModelChangeLevel;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 北向核心客户端全端点契约、传输层边界保护、命令故障恢复与物模型版本同步集成测试。
 */
class NorthboundClientBoundaryAndRecoveryTest {

    private HttpServer server;
    private ExecutorService serverExecutor;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(serverExecutor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    @Test
    void deviceListAllIteratesMultiplePagesTerminatesOnEmptyPageAndRejectsInvalidPageSize() {
        UUID modelVerId = UuidV7Generator.generate();
        UUID d1 = UuidV7Generator.generate();
        UUID d2 = UuidV7Generator.generate();
        UUID d3 = UuidV7Generator.generate();
        List<Map<String, String>> queries = new CopyOnWriteArrayList<>();

        server.createContext("/api/open/v1/devices", exchange -> {
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            queries.add(q);
            String cursor = q.get("cursor");
            String body;
            if (cursor == null) {
                body = """
                        {"items":[
                          {"deviceId":"%s","name":"Meter-1","deviceStatus":"ONLINE","currentModelVersionId":"%s","createdAt":"2026-12-24T00:00:00Z"},
                          {"deviceId":"%s","name":"Meter-2","deviceStatus":"OFFLINE","currentModelVersionId":"%s","createdAt":"2026-12-24T00:01:00Z"}
                        ],"nextCursor":"cur-p2","hasMore":true}
                        """.formatted(d1, modelVerId, d2, modelVerId);
            } else if ("cur-p2".equals(cursor)) {
                // 中间空页但仍有游标时应继续翻页；随后末页正常终止
                body = """
                        {"items":[],"nextCursor":"cur-p3","hasMore":true}
                        """;
            } else if ("cur-p3".equals(cursor)) {
                body = """
                        {"items":[
                          {"deviceId":"%s","name":"Meter-3","deviceStatus":"ONLINE","currentModelVersionId":"%s","createdAt":"2026-12-24T00:02:00Z"}
                        ],"nextCursor":null,"hasMore":false}
                        """.formatted(d3, modelVerId);
            } else {
                body = "{\"items\":[],\"nextCursor\":null,\"hasMore\":false}";
            }
            sendJson(exchange, 200, body);
        });

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofSeconds(5))) {
            // 非法 pageSize 本地直接拦截
            assertThatThrownBy(() -> client.devices().listAll(modelVerId, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.devices().listAll(modelVerId, -5))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.devices().listAll(modelVerId, 51))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(queries).isEmpty();

            List<OpenDeviceDtos.DeviceItem> collected = new ArrayList<>();
            var iterator = client.devices().listAll(modelVerId, 2).iterator();
            while (iterator.hasNext()) {
                collected.add(iterator.next());
            }
            assertThatThrownBy(iterator::next).isInstanceOf(NoSuchElementException.class);

            assertThat(collected).extracting(OpenDeviceDtos.DeviceItem::deviceId)
                    .containsExactly(d1, d2, d3);
            assertThat(queries).hasSize(3);
            assertThat(queries.get(0)).containsEntry("modelVersionId", modelVerId.toString())
                    .containsEntry("limit", "2")
                    .doesNotContainKey("cursor");
            assertThat(queries.get(1)).containsEntry("cursor", "cur-p2");
            assertThat(queries.get(2)).containsEntry("cursor", "cur-p3");
        }
    }

    @Test
    void deviceListAllTerminatesImmediatelyWhenFirstPageIsEmptyOrHasBlankCursor() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/api/open/v1/devices", exchange -> {
            int idx = calls.incrementAndGet();
            if (idx == 1) {
                sendJson(exchange, 200, "{\"items\":[],\"nextCursor\":null,\"hasMore\":false}");
            } else {
                // 防御性测试：服务端误返回 hasMore=true 但 nextCursor 为空白时也必须安全终止
                sendJson(exchange, 200, "{\"items\":[],\"nextCursor\":\"   \",\"hasMore\":true}");
            }
        });

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofSeconds(5))) {
            assertThat(client.devices().listAll(null, 10)).isEmpty();
            assertThat(calls.get()).isEqualTo(1);

            assertThat(client.devices().listAll(null, 10)).isEmpty();
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    @Test
    void verifiesAllDeviceClientQueryEventAccessConfigUpgradeAndTopologyEndpoints() {
        UUID deviceId = UuidV7Generator.generate();
        UUID deviceTypeId = UuidV7Generator.generate();
        UUID modelVersionId = UuidV7Generator.generate();
        UUID targetVersionId = UuidV7Generator.generate();
        UUID transitionKey = UuidV7Generator.generate();
        UUID transitionId = UuidV7Generator.generate();
        UUID eventMsgId = UuidV7Generator.generate();
        UUID gatewayId = UuidV7Generator.generate();
        UUID subDeviceId = UuidV7Generator.generate();
        UUID topologyId = UuidV7Generator.generate();
        UUID propSetOpId = UuidV7Generator.generate();
        UUID propSetCmdId = UuidV7Generator.generate();
        UUID projectId = UuidV7Generator.generate();
        Instant from = Instant.parse("2026-12-24T08:00:00Z");
        Instant to = Instant.parse("2026-12-24T09:00:00Z");

        // 1. POST /api/open/v1/devices/current-values/query
        server.createContext("/api/open/v1/devices/current-values/query", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(req.path("devices").get(0).path("deviceId").asString()).isEqualTo(deviceId.toString());
            assertThat(req.path("devices").get(0).path("expectedModelVersionId").asString()).isEqualTo(modelVersionId.toString());
            assertThat(req.path("devices").get(0).path("propertyKeys").get(0).asString()).isEqualTo("voltage");
            String resp = """
                    {"devices":[{"deviceId":"%s","status":"AVAILABLE","values":[
                      {"propertyKey":"voltage","state":"VALUE","value":220.50,"occurredAt":"2026-12-24T08:30:00Z","reportedModelVersionId":"%s"},
                      {"propertyKey":"current","state":"NO_VALUE"}
                    ]}]}
                    """.formatted(deviceId, modelVersionId);
            sendJson(exchange, 200, resp);
        });

        // 2. GET /api/open/v1/devices/{deviceId}/history
        server.createContext("/api/open/v1/devices/" + deviceId + "/history", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            assertThat(q).containsEntry("expectedModelVersionId", modelVersionId.toString())
                    .containsEntry("propertyKey", "voltage")
                    .containsEntry("from", from.toString())
                    .containsEntry("to", to.toString())
                    .containsEntry("granularity", "ONE_MINUTE")
                    .containsEntry("aggregation", "AVG");
            String resp = """
                    {"requestedGranularity":"ONE_MINUTE","actualGranularity":"ONE_MINUTE","aggregation":"AVG",
                     "points":[{"ts":"2026-12-24T08:01:00Z","value":221.25,"sampleCount":"6","thingModelVersionId":"%s","modelVersion":"1.0.0"}]}
                    """.formatted(modelVersionId);
            sendJson(exchange, 200, resp);
        });

        // 3. GET /api/open/v1/devices/{deviceId}/events & /events/{messageId}（14 字段 + 5 字段分页 + 7 查询参数）
        server.createContext("/api/open/v1/devices/" + deviceId + "/events", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            String path = exchange.getRequestURI().getPath();
            String itemJson = """
                    {"messageId":"%s","deviceId":"%s","deviceTypeId":"%s","eventKey":"overload",
                     "level":"ERROR","thingModelVersionId":"%s","modelVersion":"1.0.0","eligibility":"CURRENT",
                     "occurredAt":"2026-12-24T08:15:00Z","receivedAt":"2026-12-24T08:15:01Z","acceptedAt":"2026-12-24T08:15:01Z",
                     "params":{"current":68.50},"paramsRedacted":false,"currentDefinitionName":"过载报警"}
                    """.formatted(eventMsgId, deviceId, deviceTypeId, modelVersionId);
            if (path.endsWith("/events/" + eventMsgId)) {
                sendJson(exchange, 200, itemJson);
            } else {
                Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
                assertThat(q).containsEntry("eventKey", "overload")
                        .containsEntry("level", "ERROR")
                        .containsEntry("thingModelVersionId", modelVersionId.toString())
                        .containsEntry("from", from.toString())
                        .containsEntry("to", to.toString())
                        .containsEntry("cursor", "evt-cur-1")
                        .containsEntry("limit", "25");
                String page = """
                        {"items":[%s],"nextCursor":"evt-cur-2","windowFrom":"2026-12-24T08:00:00Z",
                         "windowTo":"2026-12-24T09:00:00Z","retentionDays":90}
                        """.formatted(itemJson);
                sendJson(exchange, 200, page);
            }
        });

        // 4. GET /api/open/v1/devices/{deviceId}/connection-access
        server.createContext("/api/open/v1/devices/" + deviceId + "/connection-access", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            String resp = """
                    {"deviceId":"%s","accessToken":"secret_tok_64","projectKey":"secret_proj_key",
                     "mqtt":null,"mqttTls":"ssl://api.thingslink.io:8883","mqttWss":"wss://api.thingslink.io/mqtt",
                     "http":null,"https":"https://api.thingslink.io","tcp":null}
                    """.formatted(deviceId);
            sendJson(exchange, 200, resp);
        });

        // 5. PUT /api/open/v1/devices/{deviceId}/access-config（7 字段响应 + 3 字段 CAS 请求）
        server.createContext("/api/open/v1/devices/" + deviceId + "/access-config", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("PUT");
            JsonNode body = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(body.path("expectedConfigVersion").asString()).isEqualTo("7");
            assertThat(body.path("protocol").asString()).isEqualTo("MQTT");
            assertThat(body.path("enabled").booleanValue()).isFalse();
            sendJson(exchange, 200, """
                    {"protocol":"MQTT","enabled":false,"configVersion":"8","credentialVersion":"1",
                     "configured":true,"allowedProtocols":["MQTT"],"canManage":true}
                    """);
        });

        // 6. POST /api/open/v1/devices/{deviceId}/thing-model-binding/upgrades（无非契约头 + 3 UUID 请求）
        server.createContext("/api/open/v1/devices/" + deviceId + "/thing-model-binding/upgrades", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key")).isNull();
            JsonNode body = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(body.path("expectedCurrentVersionId").asString()).isEqualTo(modelVersionId.toString());
            assertThat(body.path("targetVersionId").asString()).isEqualTo(targetVersionId.toString());
            assertThat(body.path("transitionKey").asString()).isEqualTo(transitionKey.toString());
            sendJson(exchange, 200, """
                    {"id":"%s","deviceId":"%s","fromVersionId":"%s","toVersionId":"%s",
                     "transitionKey":"%s","transitionType":"UPGRADE","effectiveAt":"2026-12-24T09:00:00Z"}
                    """.formatted(transitionId, deviceId, modelVersionId, targetVersionId, transitionKey));
        });

        // 7. POST /api/open/v1/devices/{deviceId}/properties/set（7 字段 202 回执）
        server.createContext("/api/open/v1/devices/" + deviceId + "/properties/set", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key")).isEqualTo("pset-1");
            JsonNode body = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(body.path("expectedModelVersionId").asString()).isEqualTo(modelVersionId.toString());
            assertThat(body.path("properties").path("targetTemp").decimalValue()).isEqualByComparingTo("24.5");
            sendJson(exchange, 202, """
                    {"operationId":"%s","projectId":"%s","deviceId":"%s","modelVersionId":"%s",
                     "kind":"DOWNLINK","acceptedAt":"2026-12-24T09:00:00Z","commandId":"%s"}
                    """.formatted(propSetOpId, projectId, deviceId, modelVersionId, propSetCmdId));
        });

        // 8. POST /api/open/v1/device-topologies 与 DELETE /api/open/v1/device-topologies/{subDeviceId}
        List<String> topoCalls = new CopyOnWriteArrayList<>();
        server.createContext("/api/open/v1/device-topologies", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("POST".equals(method) && "/api/open/v1/device-topologies".equals(path)) {
                JsonNode body = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
                assertThat(body.path("gatewayId").asString()).isEqualTo(gatewayId.toString());
                assertThat(body.path("subDeviceId").asString()).isEqualTo(subDeviceId.toString());
                topoCalls.add("BIND");
                sendJson(exchange, 201, """
                        {"id":"%s","gatewayDeviceId":"%s","subDeviceId":"%s","bindSource":"API",
                         "onlineStatus":"ONLINE","boundAt":"2026-12-24T09:00:00Z","unboundAt":null,
                         "subDeviceAddress":null,"addressRevision":"1"}
                        """.formatted(topologyId, gatewayId, subDeviceId));
            } else if ("DELETE".equals(method) && ("/api/open/v1/device-topologies/" + subDeviceId).equals(path)) {
                assertThat(exchange.getRequestURI().getRawQuery()).isNull();
                assertThat(exchange.getRequestBody().readAllBytes()).isEmpty();
                topoCalls.add("UNBIND:" + subDeviceId);
                sendJson(exchange, 204, "");
            } else {
                sendJson(exchange, 405, "{}");
            }
        });

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofSeconds(5))) {
            var currentResp = client.devices().queryCurrentValues(new OpenDeviceDtos.CurrentValuesRequest(
                    List.of(new OpenDeviceDtos.CurrentDeviceQuery(deviceId, modelVersionId, List.of("voltage", "current")))));
            assertThat(currentResp.devices()).hasSize(1);
            assertThat(currentResp.devices().getFirst().values().get(0).decimalValue()).contains(new BigDecimal("220.50"));
            assertThat(currentResp.devices().getFirst().values().get(1).hasValue()).isFalse();

            var history = client.devices().getHistory(
                    deviceId, modelVersionId, "voltage", from, to, "ONE_MINUTE", "AVG");
            assertThat(history.actualGranularity()).isEqualTo("ONE_MINUTE");
            assertThat(history.points()).hasSize(1);
            assertThat(history.points().getFirst().sampleCount()).isEqualTo("6");

            var eventsPage = client.devices().listEvents(
                    deviceId, "overload", EventLevel.ERROR, modelVersionId, from, to, "evt-cur-1", 25);
            assertThat(eventsPage.items()).hasSize(1);
            assertThat(eventsPage.items().getFirst().messageId()).isEqualTo(eventMsgId);
            assertThat(eventsPage.items().getFirst().eligibility()).isEqualTo("CURRENT");
            assertThat(eventsPage.retentionDays()).isEqualTo(90);
            assertThat(eventsPage.hasMore()).isTrue();

            var eventDetail = client.devices().getEvent(deviceId, eventMsgId);
            assertThat(eventDetail.eventKey()).isEqualTo("overload");
            assertThat(eventDetail.level()).isEqualTo(EventLevel.ERROR);
            assertThat(eventDetail.params().path("current").decimalValue()).isEqualTo(new BigDecimal("68.50"));

            var access = client.devices().getConnectionAccess(deviceId);
            assertThat(access.mqttTls()).isEqualTo("ssl://api.thingslink.io:8883");
            assertThat(access.accessToken()).isEqualTo("secret_tok_64");
            assertThat(access.toString()).doesNotContain("secret_tok_64").doesNotContain("secret_proj_key");

            var updatedCfg = client.devices().updateAccessConfig(deviceId, "7", DeviceAccessProtocol.MQTT, false);
            assertThat(updatedCfg.enabled()).isFalse();
            assertThat(updatedCfg.configVersion()).isEqualTo("8");
            assertThat(updatedCfg.protocol()).isEqualTo(DeviceAccessProtocol.MQTT);

            var transition = client.devices().upgradeModelBinding(deviceId, modelVersionId, targetVersionId, transitionKey);
            assertThat(transition.id()).isEqualTo(transitionId);
            assertThat(transition.transitionType()).isEqualTo("UPGRADE");

            var propSet = client.commands().setProperties(
                    deviceId, "pset-1", modelVersionId, Map.of("targetTemp", new BigDecimal("24.5")));
            assertThat(propSet.operationId()).isEqualTo(propSetOpId);
            assertThat(propSet.commandId()).isEqualTo(propSetCmdId);
            assertThat(propSet.kind()).isEqualTo("DOWNLINK");

            var topology = client.devices().bindTopology(gatewayId, subDeviceId);
            assertThat(topology.id()).isEqualTo(topologyId);
            assertThat(topology.addressRevision()).isEqualTo("1");

            client.devices().unbindTopology(subDeviceId);
            @SuppressWarnings("deprecation")
            Runnable legacyUnbind = () -> client.devices().unbindTopology(gatewayId, subDeviceId);
            legacyUnbind.run();
            assertThat(topoCalls).containsExactly("BIND", "UNBIND:" + subDeviceId, "UNBIND:" + subDeviceId);
        }
    }

    @Test
    void verifiesAlarmQueryAndAllFiveRealtimeClientEndpoints() {
        UUID deviceId = UuidV7Generator.generate();
        UUID modelVersionId = UuidV7Generator.generate();
        UUID alarmId = UuidV7Generator.generate();
        UUID ticketId = UuidV7Generator.generate();
        UUID projectId = UuidV7Generator.generate();
        UUID viewKey = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        UUID operationId = UuidV7Generator.generate();

        // AlarmClient.query
        server.createContext("/api/open/v1/alarms/query", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(req.path("devices").get(0).path("deviceId").asString()).isEqualTo(deviceId.toString());
            assertThat(req.path("conditionStates").get(0).asString()).isEqualTo("ACTIVE");
            assertThat(req.path("limit").intValue()).isEqualTo(15);
            String resp = """
                    {"items":[{"id":"%s","deviceId":"%s","alarmType":"OVER_TEMP","severity":"CRITICAL",
                      "conditionState":"ACTIVE","ackState":"UNACKNOWLEDGED","firstConditionAt":"2026-12-24T09:00:00Z",
                      "activatedAt":"2026-12-24T09:00:01Z","clearedAt":null,"acknowledgedAt":null,
                      "lastReceivedAt":"2026-12-24T09:00:05Z","version":2}],"nextCursor":"alm-c2","hasMore":true}
                    """.formatted(alarmId, deviceId);
            sendJson(exchange, 200, resp);
        });

        // Realtime 1: POST /api/open/v1/realtime/tickets
        server.createContext("/api/open/v1/realtime/tickets", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key")).isEqualTo("rt-idem-1");
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(req.path("protocol").asString()).isEqualTo("WS");
            assertThat(req.path("eventTypes").get(0).asString()).isEqualTo("device.property.report");
            String resp = """
                    {"ticketId":"%s","credential":"secret_rt_cred","expiresAt":"2026-12-24T10:05:00Z",
                     "protocol":"WS","username":null,"clientId":null,"topic":null,
                     "endpoint":"wss://api.thingslink.io/api/open/v1/realtime/ws","subprotocol":"tc-realtime-v1"}
                    """.formatted(ticketId);
            sendJson(exchange, 201, resp);
        });

        // Realtime 2/3/4: /api/open/v1/realtime/application-mqtt*
        server.createContext("/api/open/v1/realtime/application-mqtt", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("GET".equals(method) && path.equals("/api/open/v1/realtime/application-mqtt")) {
                String resp = """
                        {"projectId":"%s","viewKey":"%s","versionId":"%s","revision":"1","status":"ACTIVE",
                         "brokerTls":"ssl://mqtt-app.thingslink.io:8883","brokerWss":"wss://mqtt-app.thingslink.io/mqtt",
                         "createdAt":"2026-12-24T00:00:00Z","updatedAt":"2026-12-24T00:00:00Z"}
                        """.formatted(projectId, viewKey, versionId);
                sendJson(exchange, 200, resp);
            } else if ("POST".equals(method) && path.equals("/api/open/v1/realtime/application-mqtt/initialize")) {
                assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key")).isEqualTo("init-idem-1");
                JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
                assertThat(req.path("operationId").asString()).isEqualTo(operationId.toString());
                String resp = """
                        {"operationId":"%s","kind":"INITIALIZE","expectedVersionId":null,"expectedRevision":null,
                         "viewKey":"%s","versionId":"%s","revision":"1",
                         "status":"ACTIVE","acceptedAt":"2026-12-24T00:00:00Z"}
                        """.formatted(operationId, viewKey, versionId);
                sendJson(exchange, 200, resp);
            } else if ("GET".equals(method) && path.equals("/api/open/v1/realtime/application-mqtt/credentials")) {
                String resp = """
                        {"identity":{"projectId":"%s","viewKey":"%s","versionId":"%s","revision":"1","status":"ACTIVE",
                         "brokerTls":"ssl://mqtt-app.thingslink.io:8883","brokerWss":"wss://mqtt-app.thingslink.io/mqtt",
                         "createdAt":"2026-12-24T00:00:00Z","updatedAt":"2026-12-24T00:00:00Z"},
                         "projectViewKey":"tl-view-v1:%s","projectViewSecret":"super_secret_view_pwd"}
                        """.formatted(projectId, viewKey, versionId, viewKey);
                sendJson(exchange, 200, resp);
            } else {
                sendJson(exchange, 404, "{}");
            }
        });

        // Realtime 5: GET /api/open/v1/devices/{deviceId}/application-mqtt-locator
        server.createContext("/api/open/v1/devices/" + deviceId + "/application-mqtt-locator", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            String resp = "{\"deviceId\":\"" + deviceId + "\",\"deviceViewToken\":\"tlv1_0123456789abcdefghijkl\"}";
            sendJson(exchange, 200, resp);
        });

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofSeconds(5))) {
            var alarmPage = client.alarms().query(new OpenAlarmDtos.AlarmQueryRequest(
                    List.of(new OpenAlarmDtos.AlarmQueryDevice(deviceId, modelVersionId)),
                    List.of("ACTIVE"), List.of("UNACKNOWLEDGED"), List.of("CRITICAL"), null, 15));
            assertThat(alarmPage.items()).hasSize(1);
            assertThat(alarmPage.items().getFirst().id()).isEqualTo(alarmId);
            assertThat(alarmPage.hasMore()).isTrue();
            assertThat(alarmPage.nextCursor()).isEqualTo("alm-c2");

            var ticket = client.realtime().issueTicket("rt-idem-1", new OpenRealtimeDtos.RealtimeTicketRequest(
                    OpenRealtimeDtos.RealtimeTicketProtocol.WS,
                    List.of("device.property.report"),
                    List.of(new OpenDeviceDtos.CurrentDeviceQuery(deviceId, modelVersionId, List.of("voltage")))));
            assertThat(ticket.ticketId()).isEqualTo(ticketId);
            assertThat(ticket.subprotocol()).isEqualTo("tc-realtime-v1");
            assertThat(ticket.toString()).doesNotContain("secret_rt_cred");

            var identity = client.realtime().getApplicationMqttIdentity();
            assertThat(identity.viewKey()).isEqualTo(viewKey);
            assertThat(identity.brokerTls()).isEqualTo("ssl://mqtt-app.thingslink.io:8883");

            var receipt = client.realtime().initializeApplicationMqtt("init-idem-1", operationId);
            assertThat(receipt.operationId()).isEqualTo(operationId);
            assertThat(receipt.kind()).isEqualTo("INITIALIZE");
            assertThat(receipt.expectedVersionId()).isNull();
            assertThat(receipt.expectedRevision()).isNull();

            var creds = client.realtime().getApplicationMqttCredentials();
            assertThat(creds.projectViewKey()).isEqualTo("tl-view-v1:" + viewKey);
            assertThat(creds.projectViewSecret()).isEqualTo("super_secret_view_pwd");
            assertThat(creds.toString()).doesNotContain("super_secret_view_pwd");

            var locator = client.realtime().getDeviceApplicationMqttLocator(deviceId);
            assertThat(locator.deviceId()).isEqualTo(deviceId);
            assertThat(locator.deviceViewToken()).isEqualTo("tlv1_0123456789abcdefghijkl");
        }
    }

    @Test
    void transportEnforcesBodySizeLimitsAndNeverBlindlyRetriesWriteOperations() {
        UUID deviceId = UuidV7Generator.generate();
        AtomicInteger oversizeRequestHits = new AtomicInteger();
        AtomicInteger write429Hits = new AtomicInteger();
        AtomicInteger write503Hits = new AtomicInteger();
        AtomicInteger put429Hits = new AtomicInteger();
        AtomicInteger put503Hits = new AtomicInteger();
        AtomicInteger delete429Hits = new AtomicInteger();
        AtomicInteger delete503Hits = new AtomicInteger();

        // 1. > 256 KiB 请求体发送前本地拒绝（服务端命中必须为 0）
        server.createContext("/api/open/v1/devices/" + deviceId + "/commands", exchange -> {
            oversizeRequestHits.incrementAndGet();
            sendJson(exchange, 202, "{}");
        });

        // 2. > 4 MiB 响应体流式中断防 OOM
        server.createContext("/api/open/v1/devices/" + deviceId, exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0); // 分块流式输出
                byte[] chunk = "a".repeat(32_768).getBytes(StandardCharsets.UTF_8);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("{\"name\":\"".getBytes(StandardCharsets.UTF_8));
                    // 总输出 4.5 MiB > 4 MiB 上限
                    for (int i = 0; i < 144; i++) {
                        out.write(chunk);
                    }
                    out.write("\"}".getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // 客户端主动中止流式读取触发对端写关闭属于预期现象
                }
            } else if ("PUT".equals(exchange.getRequestMethod())) {
                String bodyText = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (bodyText.contains("case-429")) {
                    put429Hits.incrementAndGet();
                    exchange.getResponseHeaders().add("Retry-After", "0");
                    sendJson(exchange, 429, "{\"code\":10029,\"message\":\"rate limited\",\"traceId\":\"p429\",\"details\":[]}");
                } else {
                    put503Hits.incrementAndGet();
                    sendJson(exchange, 503, "{\"code\":10000,\"message\":\"unavailable\",\"traceId\":\"p503\",\"details\":[]}");
                }
            }
        });

        // 3. POST 写操作遇 429/503 绝不盲目重试
        server.createContext("/api/open/v1/devices", exchange -> {
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            if ("post-429".equals(key)) {
                write429Hits.incrementAndGet();
                exchange.getResponseHeaders().add("Retry-After", "0");
                sendJson(exchange, 429, "{\"code\":10029,\"message\":\"rate limited\",\"traceId\":\"w429\",\"details\":[]}");
            } else {
                write503Hits.incrementAndGet();
                sendJson(exchange, 503, "{\"code\":10000,\"message\":\"unavailable\",\"traceId\":\"w503\",\"details\":[]}");
            }
        });

        // 4. DELETE 写操作遇 429/503 绝不盲目重试
        UUID sub429 = UuidV7Generator.generate();
        UUID sub503 = UuidV7Generator.generate();
        server.createContext("/api/open/v1/device-topologies", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (("/api/open/v1/device-topologies/" + sub429).equals(path)) {
                delete429Hits.incrementAndGet();
                exchange.getResponseHeaders().add("Retry-After", "0");
                sendJson(exchange, 429, "{\"code\":10029,\"message\":\"rate limited\",\"traceId\":\"d429\",\"details\":[]}");
            } else {
                delete503Hits.incrementAndGet();
                sendJson(exchange, 503, "{\"code\":10000,\"message\":\"unavailable\",\"traceId\":\"d503\",\"details\":[]}");
            }
        });

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofSeconds(5))) {
            // 超 256 KiB 请求体本地直接拒绝
            String oversizedBlob = "x".repeat(ThingsLinkClientConfig.DEFAULT_MAX_REQUEST_BODY_BYTES + 100);
            assertThatThrownBy(() -> client.commands().submit(
                    deviceId, "idem-big", "pushConfig", Map.of("blob", oversizedBlob)))
                    .isInstanceOf(ThingsLinkException.class)
                    .hasMessageContaining("超过平台限制");
            assertThat(oversizeRequestHits.get()).isZero();

            // 超 4 MiB 响应体流式读取中断
            assertThatThrownBy(() -> client.devices().get(deviceId))
                    .isInstanceOf(ThingsLinkException.class)
                    .hasMessageContaining("超过客户端安全上限");

            // POST 429 / 503 仅尝试 1 次（绝不重试）
            assertThatThrownBy(() -> client.devices().create("post-429", UUID.randomUUID(), "dev_429", "D"))
                    .isInstanceOf(ThingsLinkQuotaExceededException.class);
            assertThat(write429Hits.get()).isEqualTo(1);

            assertThatThrownBy(() -> client.devices().create("post-503", UUID.randomUUID(), "dev_503", "D"))
                    .isInstanceOf(ThingsLinkApiException.class)
                    .satisfies(ex -> assertThat(((ThingsLinkApiException) ex).httpStatus()).isEqualTo(503));
            assertThat(write503Hits.get()).isEqualTo(1);

            // PUT 429 / 503 仅尝试 1 次（绝不重试）
            assertThatThrownBy(() -> client.devices().update(deviceId, new OpenDeviceDtos.UpdateDeviceRequest("case-429", "d")))
                    .isInstanceOf(ThingsLinkQuotaExceededException.class);
            assertThat(put429Hits.get()).isEqualTo(1);

            assertThatThrownBy(() -> client.devices().update(deviceId, new OpenDeviceDtos.UpdateDeviceRequest("case-503", "d")))
                    .isInstanceOf(ThingsLinkApiException.class);
            assertThat(put503Hits.get()).isEqualTo(1);

            // DELETE 429 / 503 仅尝试 1 次（绝不重试）
            assertThatThrownBy(() -> client.devices().unbindTopology(sub429))
                    .isInstanceOf(ThingsLinkQuotaExceededException.class);
            assertThat(delete429Hits.get()).isEqualTo(1);

            assertThatThrownBy(() -> client.devices().unbindTopology(sub503))
                    .isInstanceOf(ThingsLinkApiException.class);
            assertThat(delete503Hits.get()).isEqualTo(1);
        }
    }

    @Test
    void alarmClientEnforcesFailFastParameterBoundsAndSupportsAllStatesFactory() {
        UUID deviceId = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        AtomicInteger serverHits = new AtomicInteger();

        server.createContext("/api/open/v1/alarms/query", exchange -> {
            serverHits.incrementAndGet();
            JsonNode req = ThingsLinkJson.readTree(exchange.getRequestBody().readAllBytes());
            assertThat(req.path("conditionStates")).hasSize(3);
            assertThat(req.path("ackStates")).hasSize(2);
            assertThat(req.path("severities")).hasSize(5);
            assertThat(req.has("cursor")).isFalse();
            sendJson(exchange, 200, "{\"items\":[],\"nextCursor\":null,\"hasMore\":false}");
        });

        var validDevice = new OpenAlarmDtos.AlarmQueryDevice(deviceId, versionId);
        List<OpenAlarmDtos.AlarmQueryDevice> twentyOneDevices = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            twentyOneDevices.add(new OpenAlarmDtos.AlarmQueryDevice(UuidV7Generator.generate(), versionId));
        }

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofSeconds(5))) {
            // 1. 设备数 0 或 > 20 本地拦截
            assertThatThrownBy(() -> client.alarms().query(
                    OpenAlarmDtos.AlarmQueryRequest.allStates(List.of(), null, 10)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.alarms().query(
                    OpenAlarmDtos.AlarmQueryRequest.allStates(twentyOneDevices, null, 10)))
                    .isInstanceOf(IllegalArgumentException.class);

            // 2. 必填枚举集合任一为空本地拦截
            assertThatThrownBy(() -> client.alarms().query(new OpenAlarmDtos.AlarmQueryRequest(
                    List.of(validDevice), List.of(), List.of("UNACKNOWLEDGED"), List.of("CRITICAL"), null, 10)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("conditionStates");
            assertThatThrownBy(() -> client.alarms().query(new OpenAlarmDtos.AlarmQueryRequest(
                    List.of(validDevice), List.of("ACTIVE"), List.of(), List.of("CRITICAL"), null, 10)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ackStates");
            assertThatThrownBy(() -> client.alarms().query(new OpenAlarmDtos.AlarmQueryRequest(
                    List.of(validDevice), List.of("ACTIVE"), List.of("UNACKNOWLEDGED"), List.of(), null, 10)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("severities");

            // 3. limit 越界（0 或 51）本地拦截
            assertThatThrownBy(() -> client.alarms().query(
                    OpenAlarmDtos.AlarmQueryRequest.allStates(List.of(validDevice), null, 0)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("limit");
            assertThatThrownBy(() -> client.alarms().query(
                    OpenAlarmDtos.AlarmQueryRequest.allStates(List.of(validDevice), null, 51)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("limit");

            // 以上全部非法调用必须零网络请求
            assertThat(serverHits.get()).isZero();

            // 4. 使用 AlarmQueryRequest.allStates 合法调用成功
            var page = client.alarms().query(
                    OpenAlarmDtos.AlarmQueryRequest.allStates(List.of(validDevice), null, 20));
            assertThat(page.items()).isEmpty();
            assertThat(serverHits.get()).isEqualTo(1);
        }
    }

    @Test
    void commandSubmitAndRecoverHandles10014TombstoneDisconnectAndTimeout() {
        UUID deviceId = UuidV7Generator.generate();
        UUID tombstoneCmdId = UuidV7Generator.generate();
        UUID disconnectCmdId = UuidV7Generator.generate();
        UUID timeoutCmdId = UuidV7Generator.generate();
        List<String> recoveredKeys = new CopyOnWriteArrayList<>();

        server.createContext("/api/open/v1/devices/" + deviceId + "/commands/by-key", exchange -> {
            String key = parseQuery(exchange.getRequestURI().getRawQuery()).get("idempotencyKey");
            recoveredKeys.add(key);
            if ("idem-10014".equals(key)) {
                sendJson(exchange, 200, commandResultJson(tombstoneCmdId, deviceId, "SUCCEEDED"));
            } else if ("idem-disconnect-hit".equals(key)) {
                sendJson(exchange, 200, commandResultJson(disconnectCmdId, deviceId, "DISPATCHED"));
            } else if ("idem-timeout-hit".equals(key)) {
                sendJson(exchange, 200, commandResultJson(timeoutCmdId, deviceId, "ACCEPTED"));
            } else {
                sendJson(exchange, 404,
                        "{\"code\":10004,\"message\":\"command not found\",\"traceId\":\"nf\",\"details\":[]}");
            }
        });

        server.createContext("/api/open/v1/devices/" + deviceId + "/commands", exchange -> {
            String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            if ("idem-10014".equals(key)) {
                sendJson(exchange, 409,
                        "{\"code\":10014,\"message\":\"idempotency tombstone\",\"traceId\":\"t14\",\"details\":[]}");
            } else if ("idem-disconnect-hit".equals(key) || "idem-disconnect-miss".equals(key)) {
                // 不发响应头直接断开连接，模拟网络中断
                exchange.close();
            } else if ("idem-timeout-hit".equals(key) || "idem-timeout-miss".equals(key)) {
                // 延迟超过客户端 requestTimeout 触发请求超时
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
            }
        });

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofMillis(250))) {
            // 1. 10014 墓碑 -> 经 /commands/by-key 恢复原命令事实
            OpenCommandDtos.CommandResult fromTombstone = client.commands().submitAndRecover(
                    deviceId, "idem-10014", "switchRelay", Map.of("on", true));
            assertThat(fromTombstone.commandId()).isEqualTo(tombstoneCmdId);
            assertThat(fromTombstone.status()).isEqualTo("SUCCEEDED");

            // 2. 网络断连 + /commands/by-key 命中 -> 返回原命令事实
            OpenCommandDtos.CommandResult fromDisconnect = client.commands().submitAndRecover(
                    deviceId, "idem-disconnect-hit", "switchRelay", Map.of("on", true));
            assertThat(fromDisconnect.commandId()).isEqualTo(disconnectCmdId);
            assertThat(fromDisconnect.status()).isEqualTo("DISPATCHED");

            // 3. 网络断连 + /commands/by-key 返回 404 -> 上抛原传输异常（非 404 ApiException）
            assertThatThrownBy(() -> client.commands().submitAndRecover(
                    deviceId, "idem-disconnect-miss", "switchRelay", Map.of("on", true)))
                    .isExactlyInstanceOf(ThingsLinkException.class)
                    .hasMessageContaining("网络失败");

            // 4. 请求超时 + /commands/by-key 命中 -> 返回原命令事实
            OpenCommandDtos.CommandResult fromTimeout = client.commands().submitAndRecover(
                    deviceId, "idem-timeout-hit", "switchRelay", Map.of("on", true));
            assertThat(fromTimeout.commandId()).isEqualTo(timeoutCmdId);
            assertThat(fromTimeout.status()).isEqualTo("ACCEPTED");

            // 5. 请求超时 + /commands/by-key 返回 404 -> 上抛原传输超时异常
            assertThatThrownBy(() -> client.commands().submitAndRecover(
                    deviceId, "idem-timeout-miss", "switchRelay", Map.of("on", true)))
                    .isExactlyInstanceOf(ThingsLinkException.class)
                    .hasMessageContaining("网络失败");

            assertThat(recoveredKeys).containsExactly(
                    "idem-10014",
                    "idem-disconnect-hit",
                    "idem-disconnect-miss",
                    "idem-timeout-hit",
                    "idem-timeout-miss");
        }
    }

    @Test
    void modelSyncAndPublishIsIdempotentOnSameVersionPublishesPublishedTypeDirectlyViaSnapshotAndCoversListEndpoints() {
        UUID typeId = UuidV7Generator.generate();
        UUID v100Id = UuidV7Generator.generate();
        UUID v110Id = UuidV7Generator.generate();
        List<String> calls = new CopyOnWriteArrayList<>();
        List<String> versionBodies = new CopyOnWriteArrayList<>();

        server.createContext("/api/open/v1/device-types", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            calls.add(method + " " + path);
            if ("GET".equals(method) && "/api/open/v1/device-types".equals(path)) {
                String resp = """
                        {"items":[{"id":"%s","typeKey":"smart_meter_v1","name":"智能电表",
                          "deviceKind":"DIRECT","payloadProtocol":"STANDARD","networkType":"CELLULAR_4G",
                          "version":2,"status":"PUBLISHED","productKey":"pk_meter",
                          "latestModelVersionId":"%s","latestModelVersionNumber":"1.0.0",
                          "createdAt":"2026-12-24T00:00:00Z"}],"nextCursor":null,"hasMore":false}
                        """.formatted(typeId, v100Id);
                sendJson(exchange, 200, resp);
            } else if ("POST".equals(method) && path.equals("/api/open/v1/device-types/" + typeId + "/thing-model-versions")) {
                // 已发布类型演进按 (typeId, versionNumber) 精确重放，不发送 Idempotency-Key 头
                assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key")).isNull();
                versionBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String resp = """
                        {"version":{"id":"%s","deviceTypeId":"%s","versionNumber":"1.1.0","changeLevel":"MINOR",
                          "schemaDigest":"sha256-110","digestAlgorithm":"PG_JSONB_TEXT_V1_SHA256",
                          "publishedAt":"2026-12-24T11:00:00Z"},"replayed":false}
                        """.formatted(v110Id, typeId);
                sendJson(exchange, 201, resp);
            } else if ("GET".equals(method) && path.equals("/api/open/v1/device-types/" + typeId + "/properties")) {
                sendJson(exchange, 200, """
                        [{"id":"%s","deviceTypeId":"%s","propertyKey":"voltage","name":"电压",
                          "accessType":"REPORT","dataType":"NUMBER","unit":"V","decimalPlaces":1,
                          "minimumValue":0,"maximumValue":500,"enumOptions":null,"onLabel":null,"offLabel":null,
                          "schema":null,"sortOrder":0,"description":null,"defaultValue":null,"switchEncoding":null,
                          "compositeProfile":null,"numericStep":null,"textDefaultValue":null,"createdAt":"2026-12-24T00:00:00Z"}]
                        """.formatted(UuidV7Generator.generate(), typeId));
            } else if ("GET".equals(method) && path.equals("/api/open/v1/device-types/" + typeId + "/events")) {
                sendJson(exchange, 200, """
                        [{"id":"%s","deviceTypeId":"%s","eventKey":"overload","name":"过载","level":"WARNING",
                          "description":null,"sortOrder":0,"parameters":[],"createdAt":"2026-12-24T00:00:00Z"}]
                        """.formatted(UuidV7Generator.generate(), typeId));
            } else if ("GET".equals(method) && path.equals("/api/open/v1/device-types/" + typeId + "/commands")) {
                sendJson(exchange, 200, """
                        [{"id":"%s","deviceTypeId":"%s","commandKey":"switchRelay","name":"拉合闸",
                          "description":null,"inputSchema":"{\\"type\\":\\"object\\"}","outputSchema":null,
                          "timeoutSeconds":10,"sortOrder":0,"createdAt":"2026-12-24T00:00:00Z"}]
                        """.formatted(UuidV7Generator.generate(), typeId));
            } else if ("GET".equals(method) && path.equals("/api/open/v1/device-types/" + typeId + "/thing-model-versions")) {
                sendJson(exchange, 200, """
                        {"items":[{"id":"%s","deviceTypeId":"%s","versionNumber":"1.1.0","changeLevel":"MINOR",
                          "schemaDigest":"sha256-110","digestAlgorithm":"PG_JSONB_TEXT_V1_SHA256",
                          "publishedAt":"2026-12-24T11:00:00Z","propertyCount":2,"eventCount":1,"commandCount":1,
                          "boundDeviceCount":"3"}],"nextCursor":null,"hasMore":false}
                        """.formatted(v110Id, typeId));
            } else {
                sendJson(exchange, 200, "{}");
            }
        });

        try (ThingsLinkClient client = newLoopbackClient(Duration.ofSeconds(5))) {
            // 1. 幂等二次同步：已发布同版本 1.0.0 -> changed=false 且零写请求
            ThingModelSpec sameSpec = ThingModelSpec.builder("smart_meter_v1", "智能电表")
                    .targetVersion("1.0.0")
                    .directDevice()
                    .networkType(NetworkType.CELLULAR_4G)
                    .reportNumberProperty("voltage", "电压", "V", 1, 0, 500)
                    .build();

            ModelClient.SyncedDeviceType idempotentResult = client.models().syncAndPublish(sameSpec);
            assertThat(idempotentResult.changed()).isFalse();
            assertThat(idempotentResult.deviceTypeId()).isEqualTo(typeId);
            assertThat(idempotentResult.modelVersionId()).isEqualTo(v100Id);
            assertThat(idempotentResult.modelVersion()).isEqualTo("1.0.0");
            assertThat(calls).containsExactly("GET /api/open/v1/device-types");

            // 2. 已发布类型升级目标版本 1.1.0 -> 零调用草稿成员添加端点，直走 /thing-model-versions 提交完整三段快照
            calls.clear();
            ThingModelSpec upgradedSpec = ThingModelSpec.builder("smart_meter_v1", "智能电表")
                    .targetVersion("1.1.0")
                    .changeLevel(ThingModelChangeLevel.MINOR)
                    .directDevice()
                    .networkType(NetworkType.CELLULAR_4G)
                    .reportNumberProperty("voltage", "电压", "V", 1, 0, 500)
                    .reportNumberProperty("powerFactor", "功率因数", "", 2, 0, 1)
                    .event("overload", "过载", EventLevel.WARNING, e -> e.requiredNumber("current", "电流"))
                    .command("switchRelay", "拉合闸", "{\"type\":\"object\"}", 10)
                    .build();

            ModelClient.SyncedDeviceType upgradedResult = client.models().syncAndPublish(upgradedSpec);
            assertThat(upgradedResult.changed()).isTrue();
            assertThat(upgradedResult.modelVersionId()).isEqualTo(v110Id);
            assertThat(upgradedResult.modelVersion()).isEqualTo("1.1.0");
            assertThat(calls).containsExactly(
                    "GET /api/open/v1/device-types",
                    "POST /api/open/v1/device-types/" + typeId + "/thing-model-versions");
            assertThat(versionBodies).hasSize(1);
            JsonNode versionReq = ThingsLinkJson.readTree(versionBodies.getFirst());
            assertThat(versionReq.path("versionNumber").asString()).isEqualTo("1.1.0");
            assertThat(versionReq.path("changeLevel").asString()).isEqualTo("MINOR");
            JsonNode snapshot = versionReq.path("modelSnapshot");
            assertThat(snapshot.path("properties").path("voltage").path("maximum").decimalValue()).isEqualByComparingTo("500");
            assertThat(snapshot.path("events").path("overload").path("parameters").path("current").path("required").booleanValue()).isTrue();
            assertThat(snapshot.path("commands").path("switchRelay").path("timeoutSeconds").intValue()).isEqualTo(10);

            // 3. 核验新增的 4 个物模型只读列表端点
            assertThat(client.models().listProperties(typeId)).hasSize(1);
            assertThat(client.models().listEvents(typeId)).hasSize(1);
            assertThat(client.models().listCommands(typeId)).hasSize(1);
            var verPage = client.models().listThingModelVersions(typeId, null, 20);
            assertThat(verPage.items()).hasSize(1);
            assertThat(verPage.items().getFirst().boundDeviceCount()).isEqualTo("3");
        }
    }

    private ThingsLinkClient newLoopbackClient(Duration requestTimeout) {
        return ThingsLinkClient.create(ThingsLinkClientConfig.builder()
                .baseUrl(baseUrl)
                .apiKey("tl_key_boundary")
                .allowInsecureLoopback(true)
                .connectTimeout(Duration.ofSeconds(3))
                .requestTimeout(requestTimeout)
                .maxReadRetries(2)
                .maxRetryDelay(Duration.ofMillis(100))
                .build());
    }

    private static String commandResultJson(UUID commandId, UUID deviceId, String status) {
        return """
                {"commandId":"%s","deviceId":"%s","commandKey":"switchRelay","status":"%s",
                 "attemptCount":1,"maxAttempts":3,"acceptedAt":"2026-12-24T10:00:00Z"}
                """.formatted(commandId, deviceId, status);
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (status == 204 || bytes.length == 0) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
        exchange.close();
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String val = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                result.put(key, val);
            }
        }
        return result;
    }
}
