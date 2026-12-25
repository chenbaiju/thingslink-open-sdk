package io.thingslink.sdk.receiver.mqtt;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.core.exception.ThingsLinkApiException;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import io.thingslink.sdk.receiver.realtime.RealtimeTicketReceiverClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AppMqttReceiverClient} 与 {@link RealtimeTicketReceiverClient} 引导初始化、安全传输、
 * 参数边界与全链路消息分发测试。
 */
class AppAndRealtimeReceiverClientTest {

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
    void appMqttFromApiKeyClientAutoInitializesOn404AndRespectsAutoInitializeFlag() {
        UUID projectId = UuidV7Generator.generate();
        UUID viewKey = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        AtomicInteger credFetchCount = new AtomicInteger();
        AtomicInteger initCount = new AtomicInteger();

        server.createContext("/api/open/v1/realtime/application-mqtt", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("GET".equals(method) && path.equals("/api/open/v1/realtime/application-mqtt/credentials")) {
                if (initCount.get() == 0) {
                    credFetchCount.incrementAndGet();
                    sendJson(exchange, 404,
                            "{\"code\":10004,\"message\":\"app mqtt not initialized\",\"traceId\":\"nf\",\"details\":[]}");
                } else {
                    credFetchCount.incrementAndGet();
                    String resp = """
                            {"identity":{"projectId":"%s","viewKey":"%s","versionId":"%s","revision":"1","status":"ACTIVE",
                             "brokerTls":"ssl://mqtt-app.thingslink.io:8883","brokerWss":"wss://mqtt-app.thingslink.io/mqtt",
                             "createdAt":"2026-12-24T00:00:00Z","updatedAt":"2026-12-24T00:00:00Z"},
                             "projectViewKey":"tl-view-v1:%s","projectViewSecret":"view_secret_abc"}
                            """.formatted(projectId, viewKey, versionId, viewKey);
                    sendJson(exchange, 200, resp);
                }
            } else if ("POST".equals(method) && path.equals("/api/open/v1/realtime/application-mqtt/initialize")) {
                assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key")).startsWith("init-app-mqtt:");
                initCount.incrementAndGet();
                String resp = """
                        {"operationId":"%s","kind":"INITIALIZE","expectedVersionId":null,"expectedRevision":null,
                         "viewKey":"%s","versionId":"%s","revision":"1",
                         "status":"ACTIVE","acceptedAt":"2026-12-24T00:00:00Z"}
                        """.formatted(UuidV7Generator.generate(), viewKey, versionId);
                sendJson(exchange, 200, resp);
            } else {
                sendJson(exchange, 404, "{}");
            }
        });

        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        try (ThingsLinkClient apiClient = newLoopbackApiClient()) {
            // 1. autoInitialize=false 时遇 404 直接抛异常，绝不隐式调用 initialize
            assertThatThrownBy(() -> AppMqttReceiverClient.fromApiKeyClient(
                    apiClient, dispatcher, false, null, false, null))
                    .isInstanceOf(ThingsLinkApiException.class)
                    .satisfies(ex -> assertThat(((ThingsLinkApiException) ex).httpStatus()).isEqualTo(404));
            assertThat(initCount.get()).isZero();
            assertThat(credFetchCount.get()).isEqualTo(1);

            // 2. autoInitialize=true 时遇 404 自动调用 initialize 后再重新拉取凭据成功
            try (AppMqttReceiverClient receiver = AppMqttReceiverClient.fromApiKeyClient(
                    apiClient, dispatcher, true, null, false, null)) {
                assertThat(initCount.get()).isEqualTo(1);
                assertThat(credFetchCount.get()).isEqualTo(3);
                assertThat(receiver.topicFilters())
                        .containsExactly(ProjectMqttViewTopicBuilder.projectAllEventsFilter(viewKey));
                assertThat(receiver.isConnected()).isFalse();
            }
        }
    }

    @Test
    void appMqttReceiverEnforcesSecureTransportAndDispatchesIncomingMessages() {
        UUID viewKey = UuidV7Generator.generate();
        UUID deviceId = UuidV7Generator.generate();

        // 默认拒绝明文 tcp:// 与 ws://
        assertThatThrownBy(() -> AppMqttReceiverClient.builder()
                .brokerUri("tcp://mqtt-app.thingslink.io:1883")
                .viewKey(viewKey)
                .password("pwd")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ssl://");

        assertThatThrownBy(() -> AppMqttReceiverClient.builder()
                .brokerUri("ws://mqtt-app.thingslink.io/mqtt")
                .viewKey(viewKey)
                .password("pwd")
                .build())
                .isInstanceOf(IllegalArgumentException.class);

        // 显式放行后允许本地测试明文 tcp://
        try (AppMqttReceiverClient plainClient = AppMqttReceiverClient.builder()
                .brokerUri("tcp://127.0.0.1:1883")
                .allowInsecurePlainMqtt(true)
                .viewKey(viewKey)
                .password("pwd")
                .subscribeDevice(deviceId)
                .subscribeFamily(ProjectMqttViewFamily.ALARM)
                .build()) {
            assertThat(plainClient.topicFilters()).containsExactly(
                    ProjectMqttViewTopicBuilder.deviceAllEventsFilter(viewKey, deviceId),
                    ProjectMqttViewTopicBuilder.projectFamilyFilter(viewKey, ProjectMqttViewFamily.ALARM));
        }

        // handleIncomingMessage 端到端分发至 ThingsLinkEventDispatcher（覆盖全 6 大消息族与异常帧容错）
        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        List<ThingsLinkInboundEvent> received = new CopyOnWriteArrayList<>();
        dispatcher.onAnyEvent(received::add);

        try (AppMqttReceiverClient receiver = AppMqttReceiverClient.builder()
                .brokerUri("wss://mqtt-app.thingslink.io/mqtt")
                .viewKey(viewKey)
                .password("pwd")
                .dispatcher(dispatcher)
                .build()) {
            long ts = 1766560000000L;
            receiver.handleIncomingMessage(
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ATTRIBUTES),
                    ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                            + ",\"attributes\":{\"voltage\":220.50}}").getBytes(StandardCharsets.UTF_8));
            receiver.handleIncomingMessage(
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.EVENT),
                    ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                            + ",\"event\":{\"method\":\"overload\",\"id\":\"evt-1\",\"params\":{\"current\":50.25}}}")
                            .getBytes(StandardCharsets.UTF_8));
            receiver.handleIncomingMessage(
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.COMMAND_REPLY),
                    ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                            + ",\"command_reply\":{\"method\":\"reboot\",\"id\":\"cmd-1\",\"params\":{\"ok\":true}}}")
                            .getBytes(StandardCharsets.UTF_8));
            String b64 = Base64.getEncoder().encodeToString("raw".getBytes(StandardCharsets.UTF_8));
            receiver.handleIncomingMessage(
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.DATA),
                    ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                            + ",\"data\":{\"id\":\"d-1\",\"protocol\":\"MQTT\",\"stream\":\"s1\",\"format\":\"TEXT\",\"payloadBytes\":3,\"payloadBase64\":\"" + b64 + "\"}}")
                            .getBytes(StandardCharsets.UTF_8));
            receiver.handleIncomingMessage(
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ALARM),
                    ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                            + ",\"rule\":{\"id\":\"r-1\",\"name\":\"过压\"},\"alarm\":{\"ts\":" + ts + ",\"status\":1,\"level\":3}}")
                            .getBytes(StandardCharsets.UTF_8));
            receiver.handleIncomingMessage(
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ONLINE),
                    ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                            + ",\"online\":{\"status\":\"offline\"}}").getBytes(StandardCharsets.UTF_8));

            // 畸形 JSON 或未知主题应静默容错不抛出异常
            receiver.handleIncomingMessage("unknown/topic", "{invalid".getBytes(StandardCharsets.UTF_8));
            receiver.handleIncomingMessage(
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ATTRIBUTES),
                    "not-json".getBytes(StandardCharsets.UTF_8));

            assertThat(received).hasSize(6);
            assertThat(received.get(0)).isInstanceOf(ThingsLinkInboundEvent.PropertyReportMessage.class);
            assertThat(((ThingsLinkInboundEvent.PropertyReportMessage) received.get(0)).decimalValue("voltage"))
                    .isEqualTo(new BigDecimal("220.50"));
            assertThat(received.get(1)).isInstanceOf(ThingsLinkInboundEvent.DeviceEventMessage.class);
            assertThat(received.get(2)).isInstanceOf(ThingsLinkInboundEvent.CommandReplyMessage.class);
            assertThat(received.get(3)).isInstanceOf(ThingsLinkInboundEvent.DeviceDataMessage.class);
            assertThat(received.get(4)).isInstanceOf(ThingsLinkInboundEvent.AlarmEventMessage.class);
            assertThat(received.get(5)).isInstanceOf(ThingsLinkInboundEvent.DevicePresenceMessage.class);
            assertThat(((ThingsLinkInboundEvent.DevicePresenceMessage) received.get(5)).online()).isFalse();
        }
    }

    @Test
    void realtimeTicketReceiverEnforcesParameterBoundsIgnoresControlFramesAndDecodesBigDecimal() {
        UUID versionId = UuidV7Generator.generate();
        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();

        try (ThingsLinkClient apiClient = newLoopbackApiClient()) {
            // 1. 设备数为 0 或 null -> 拒绝
            assertThatThrownBy(() -> new RealtimeTicketReceiverClient(
                    apiClient, OpenRealtimeDtos.RealtimeTicketProtocol.WS, List.of(), dispatcher, null, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new RealtimeTicketReceiverClient(
                    apiClient, OpenRealtimeDtos.RealtimeTicketProtocol.WS, null, dispatcher, null, null))
                    .isInstanceOf(IllegalArgumentException.class);

            // 2. 设备数 > 20（21 台）-> 拒绝
            List<OpenDeviceDtos.CurrentDeviceQuery> twentyOneDevices = IntStream.range(0, 21)
                    .mapToObj(i -> new OpenDeviceDtos.CurrentDeviceQuery(
                            UuidV7Generator.generate(), versionId, List.of("voltage")))
                    .toList();
            assertThatThrownBy(() -> new RealtimeTicketReceiverClient(
                    apiClient, OpenRealtimeDtos.RealtimeTicketProtocol.WS, twentyOneDevices, dispatcher, null, null))
                    .isInstanceOf(IllegalArgumentException.class);

            // 3. 总属性数 = 0 或 > 200（5 台 x 41 属性 = 205）-> 拒绝
            assertThatThrownBy(() -> new RealtimeTicketReceiverClient(
                    apiClient,
                    OpenRealtimeDtos.RealtimeTicketProtocol.WS,
                    List.of(new OpenDeviceDtos.CurrentDeviceQuery(UuidV7Generator.generate(), versionId, List.of())),
                    dispatcher, null, null))
                    .isInstanceOf(IllegalArgumentException.class);

            List<String> fortyOneProps = IntStream.range(0, 41).mapToObj(i -> "p_" + i).toList();
            List<OpenDeviceDtos.CurrentDeviceQuery> over200Props = IntStream.range(0, 5)
                    .mapToObj(i -> new OpenDeviceDtos.CurrentDeviceQuery(
                            UuidV7Generator.generate(), versionId, fortyOneProps))
                    .toList();
            assertThatThrownBy(() -> new RealtimeTicketReceiverClient(
                    apiClient, OpenRealtimeDtos.RealtimeTicketProtocol.WS, over200Props, dispatcher, null, null))
                    .isInstanceOf(IllegalArgumentException.class);

            // 4. 合法边界：20 台设备 x 10 属性 = 200 属性 -> 允许构造并测试帧解码
            List<String> tenProps = IntStream.range(0, 10).mapToObj(i -> "p_" + i).toList();
            List<OpenDeviceDtos.CurrentDeviceQuery> exact200 = IntStream.range(0, 20)
                    .mapToObj(i -> new OpenDeviceDtos.CurrentDeviceQuery(
                            UuidV7Generator.generate(), versionId, tenProps))
                    .toList();

            List<ThingsLinkInboundEvent.PropertyReportMessage> dispatched = new ArrayList<>();
            dispatcher.onPropertyReport(dispatched::add);

            try (RealtimeTicketReceiverClient receiver = new RealtimeTicketReceiverClient(
                    apiClient, OpenRealtimeDtos.RealtimeTicketProtocol.WS, exact200, dispatcher, null, Duration.ofSeconds(30))) {
                // READY / PONG 控制帧与空帧应静默忽略
                receiver.handleEventFrame("{\"type\":\"READY\",\"ticketId\":\"t-1\"}",
                        ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
                receiver.handleEventFrame("{\"type\":\"PONG\"}",
                        ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
                receiver.handleEventFrame("   ", ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
                receiver.handleEventFrame("{\"type\":\"UNKNOWN\"}",
                        ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
                assertThat(dispatched).isEmpty();

                // WS 嵌套 event 帧（valueJson 字符串精准 BigDecimal，不裁剪尾随零）
                UUID deviceId = UuidV7Generator.generate();
                String wsFrame = """
                        {
                          "type": "EVENT",
                          "event": {
                            "deviceId": "%s",
                            "recordedAt": "2026-12-24T12:00:00Z",
                            "payload": {
                              "properties": {
                                "voltage": {"valueJson": "220.50"},
                                "energy": {"valueJson": "123456789012345.678900"}
                              }
                            }
                          }
                        }
                        """.formatted(deviceId);
                receiver.handleEventFrame(wsFrame, ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);

                // MQTT 扁平事件帧（直接数值精准 BigDecimal）
                String mqttFrame = """
                        {
                          "deviceId": "%s",
                          "recordedAt": "2026-12-24T12:00:01Z",
                          "payload": {
                            "properties": {
                              "temperature": 26.40
                            }
                          }
                        }
                        """.formatted(deviceId);
                receiver.handleEventFrame(mqttFrame, ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_MQTT);

                assertThat(dispatched).hasSize(2);
                var wsMsg = dispatched.get(0);
                assertThat(wsMsg.channel()).isEqualTo(ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
                assertThat(wsMsg.deviceId()).isEqualTo(deviceId);
                assertThat(wsMsg.decimalValue("voltage")).isEqualTo(new BigDecimal("220.50"));
                assertThat(wsMsg.decimalValue("energy")).isEqualTo(new BigDecimal("123456789012345.678900"));

                var mqttMsg = dispatched.get(1);
                assertThat(mqttMsg.channel()).isEqualTo(ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_MQTT);
                assertThat(mqttMsg.decimalValue("temperature")).isEqualTo(new BigDecimal("26.40"));
            }
        }
    }

    @Test
    void realtimeTicketReceiverDecodesLiveRealtimeEventCodecTopLevelPropertiesAndOccurredAt() {
        UUID projectId = UuidV7Generator.generate();
        UUID deviceId = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        UUID eventId = UuidV7Generator.generate();
        Instant expectedOccurredAt = Instant.parse("2026-12-25T03:16:40.277163Z");

        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        List<ThingsLinkInboundEvent.PropertyReportMessage> dispatched = new ArrayList<>();
        dispatcher.onPropertyReport(dispatched::add);

        try (ThingsLinkClient apiClient = newLoopbackApiClient();
             RealtimeTicketReceiverClient receiver = new RealtimeTicketReceiverClient(
                     apiClient,
                     OpenRealtimeDtos.RealtimeTicketProtocol.WS,
                     List.of(new OpenDeviceDtos.CurrentDeviceQuery(deviceId, versionId, List.of("voltage"))),
                     dispatcher,
                     null,
                     Duration.ofSeconds(60))) {
            // 真后端 RealtimeEventCodec 顶层 properties + occurredAt 线格式（WS 与 MQTT 共用）
            String liveCodecFrame = """
                    {
                      "eventId": "%s",
                      "eventType": "device.property.report",
                      "schemaVersion": 1,
                      "occurredAt": "2026-12-25T03:16:40.277163Z",
                      "recordedAt": "2026-12-25T03:16:41.000000Z",
                      "projectId": "%s",
                      "deviceId": "%s",
                      "thingModelVersionId": "%s",
                      "traceId": "tr-rt-live-01",
                      "properties": {
                        "voltage": {
                          "dataType": "NUMBER",
                          "valueJson": "231.7500",
                          "reportedRevision": "4"
                        }
                      }
                    }
                    """.formatted(eventId, projectId, deviceId, versionId);

            receiver.handleEventFrame(liveCodecFrame, ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
            receiver.handleEventFrame(liveCodecFrame, ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_MQTT);

            assertThat(dispatched).hasSize(2);
            for (int i = 0; i < 2; i++) {
                var msg = dispatched.get(i);
                assertThat(msg.channel()).isEqualTo(i == 0
                        ? ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS
                        : ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_MQTT);
                assertThat(msg.deviceId()).isEqualTo(deviceId);
                assertThat(msg.timestamp()).isEqualTo(expectedOccurredAt);
                assertThat(msg.decimalValue("voltage")).isEqualTo(new BigDecimal("231.7500"));
            }
        }
    }

    @Test
    void lazyAppMqttBootstrapDefersHttpRequestsAndRefreshesRotatedCredentials() {
        UUID projectId = UuidV7Generator.generate();
        UUID viewKey1 = UuidV7Generator.generate();
        UUID viewKey2 = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        AtomicInteger credFetchCount = new AtomicInteger();

        server.createContext("/api/open/v1/realtime/application-mqtt/credentials", exchange -> {
            int call = credFetchCount.incrementAndGet();
            UUID activeViewKey = call == 1 ? viewKey1 : viewKey2;
            String secret = call == 1 ? "rotated_secret_v1" : "rotated_secret_v2";
            String resp = """
                    {"identity":{"projectId":"%s","viewKey":"%s","versionId":"%s","revision":"%d","status":"ACTIVE",
                     "brokerTls":"ssl://mqtt-app.thingslink.io:8883","brokerWss":"wss://mqtt-app.thingslink.io/mqtt",
                     "createdAt":"2026-12-24T00:00:00Z","updatedAt":"2026-12-24T00:00:00Z"},
                     "projectViewKey":"tl-view-v1:%s","projectViewSecret":"%s"}
                    """.formatted(projectId, activeViewKey, versionId, call, activeViewKey, secret);
            sendJson(exchange, 200, resp);
        });

        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        try (ThingsLinkClient apiClient = newLoopbackApiClient();
             AppMqttReceiverClient lazyClient = AppMqttReceiverClient.lazyFromApiKeyClient(
                     apiClient, dispatcher, true, null, false, null)) {
            // 1. 构造期严格零 HTTP 请求
            assertThat(credFetchCount.get()).isZero();
            assertThat(lazyClient.topicFilters()).isEmpty();
            assertThat(lazyClient.currentViewKey()).isNull();

            // 2. 首次刷新凭据拉取第 1 版密钥
            lazyClient.refreshCredentialsAndReconnect();
            assertThat(credFetchCount.get()).isEqualTo(1);
            assertThat(lazyClient.currentViewKey()).isEqualTo(viewKey1);
            assertThat(lazyClient.currentUsername()).isEqualTo("tl-view-v1:" + viewKey1);
            assertThat(lazyClient.hasPasswordMatching("rotated_secret_v1")).isTrue();
            assertThat(lazyClient.topicFilters())
                    .containsExactly(ProjectMqttViewTopicBuilder.projectAllEventsFilter(viewKey1));

            // 3. 服务端轮换密码后，refreshCredentialsAndReconnect 拉取新凭据并擦除旧密码
            lazyClient.refreshCredentialsAndReconnect();
            assertThat(credFetchCount.get()).isEqualTo(2);
            assertThat(lazyClient.currentViewKey()).isEqualTo(viewKey2);
            assertThat(lazyClient.currentUsername()).isEqualTo("tl-view-v1:" + viewKey2);
            assertThat(lazyClient.hasPasswordMatching("rotated_secret_v1")).isFalse();
            assertThat(lazyClient.hasPasswordMatching("rotated_secret_v2")).isTrue();
            assertThat(lazyClient.topicFilters())
                    .containsExactly(ProjectMqttViewTopicBuilder.projectAllEventsFilter(viewKey2));
        }
    }

    @Test
    void realtimeTicketWebSocketGuardsAgainstFramesExceeding256KiB() throws Exception {
        UUID deviceId = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        UUID ticketId = UuidV7Generator.generate();

        CountDownLatch clientDisconnected = new CountDownLatch(1);
        CountDownLatch normalEventReceived = new CountDownLatch(1);
        AtomicBoolean handshakeSawSubprotocol = new AtomicBoolean(false);
        List<ThingsLinkInboundEvent.PropertyReportMessage> received = new CopyOnWriteArrayList<>();

        try (ServerSocket wsServer = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            int wsPort = wsServer.getLocalPort();
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (Socket socket = wsServer.accept()) {
                    socket.setSoTimeout(5_000);
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    String wsKey = null;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        int colon = line.indexOf(':');
                        if (colon > 0) {
                            String name = line.substring(0, colon).trim();
                            String value = line.substring(colon + 1).trim();
                            if ("Sec-WebSocket-Key".equalsIgnoreCase(name)) {
                                wsKey = value;
                            } else if ("Sec-WebSocket-Protocol".equalsIgnoreCase(name)
                                    && value.contains(RealtimeTicketReceiverClient.WS_SUBPROTOCOL)
                                    && value.contains("cred_ws_guard")) {
                                handshakeSawSubprotocol.set(true);
                            }
                        }
                    }
                    String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)));
                    OutputStream out = socket.getOutputStream();
                    String response = "HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + accept + "\r\n"
                            + "Sec-WebSocket-Protocol: " + RealtimeTicketReceiverClient.WS_SUBPROTOCOL + "\r\n\r\n";
                    out.write(response.getBytes(StandardCharsets.UTF_8));
                    out.flush();

                    // 先发一条正常小帧验证通道已连通
                    String normalFrame = """
                            {"type":"EVENT","event":{"deviceId":"%s","recordedAt":"2026-12-24T12:00:00Z",
                             "payload":{"properties":{"voltage":{"valueJson":"220.50"}}}}}
                            """.formatted(deviceId);
                    writeUnmaskedWsFrame(out, 0x81, normalFrame.getBytes(StandardCharsets.UTF_8));
                    normalEventReceived.await(3, TimeUnit.SECONDS);

                    // 再分两片发送总长超过 256 KiB 的异常文本帧（200 KiB + 70 KiB）
                    byte[] part1 = ("{\"type\":\"EVENT\",\"pad\":\"" + "a".repeat(200_000))
                            .getBytes(StandardCharsets.UTF_8);
                    byte[] part2 = ("b".repeat(70_000) + "\"}").getBytes(StandardCharsets.UTF_8);
                    writeUnmaskedWsFrame(out, 0x01, part1);
                    writeUnmaskedWsFrame(out, 0x80, part2);

                    // 等待客户端触发 frameBuffer 256 KiB 防御并主动 abort 断开连接
                    try {
                        byte[] buf = new byte[256];
                        while (socket.getInputStream().read(buf) != -1) {
                            // 消费客户端可能先发的 PING 帧直到 EOF
                        }
                    } catch (IOException ignored) {
                        // 客户端 abort 引发连接重置同样证明已立即切断连接
                    }
                    clientDisconnected.countDown();
                } catch (Exception ignored) {
                    clientDisconnected.countDown();
                }
            });

            server.createContext("/api/open/v1/realtime/tickets", exchange -> {
                String expiresAt = Instant.now().plusSeconds(300).toString();
                String resp = """
                        {"ticketId":"%s","credential":"cred_ws_guard","expiresAt":"%s",
                         "protocol":"WS","endpoint":"ws://127.0.0.1:%d/ws","subprotocol":"tc-realtime-v1"}
                        """.formatted(ticketId, expiresAt, wsPort);
                sendJson(exchange, 200, resp);
            });

            ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
            dispatcher.onPropertyReport(msg -> {
                received.add(msg);
                normalEventReceived.countDown();
            });

            try (ThingsLinkClient apiClient = newLoopbackApiClient();
                 RealtimeTicketReceiverClient receiver = new RealtimeTicketReceiverClient(
                         apiClient,
                         OpenRealtimeDtos.RealtimeTicketProtocol.WS,
                         List.of(new OpenDeviceDtos.CurrentDeviceQuery(deviceId, versionId, List.of("voltage"))),
                         dispatcher,
                         null,
                         Duration.ofSeconds(60))) {
                receiver.start();
                assertThat(normalEventReceived.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(clientDisconnected.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(handshakeSawSubprotocol.get()).isTrue();
                assertThat(received).hasSize(1);
                assertThat(received.getFirst().decimalValue("voltage")).isEqualTo(new BigDecimal("220.50"));

                // 直接投递超 256 KiB 单帧同样被安全丢弃
                receiver.handleEventFrame("{\"deviceId\":\"" + deviceId + "\",\"pad\":\""
                        + "x".repeat(RealtimeTicketReceiverClient.MAX_WS_FRAME_BYTES) + "\"}",
                        ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
                assertThat(received).hasSize(1);
            }
            serverThread.join(2_000);
        }
    }

    @Test
    void appMqttNormalizesMqttsAndFallsBackFromBrokerTlsToBrokerWss() {
        UUID projectId = UuidV7Generator.generate();
        UUID viewKey = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();

        // 1. 直接构建：mqtts:// 归一化为 ssl://；mqtt:// 默认拒绝、允许明文时归一化为 tcp://
        try (AppMqttReceiverClient mqttsClient = AppMqttReceiverClient.builder()
                .brokerUri("mqtts://mqtt-app.thingslink.io:8883")
                .viewKey(viewKey)
                .password("pwd")
                .build();
             AppMqttReceiverClient upperMqttsClient = AppMqttReceiverClient.builder()
                     .brokerUri("MQTTS://mqtt-app.thingslink.io:8883")
                     .viewKey(viewKey)
                     .password("pwd")
                     .build()) {
            assertThat(mqttsClient.currentBrokerUri()).isEqualTo("ssl://mqtt-app.thingslink.io:8883");
            assertThat(upperMqttsClient.currentBrokerUri()).isEqualTo("ssl://mqtt-app.thingslink.io:8883");
        }

        assertThatThrownBy(() -> AppMqttReceiverClient.builder()
                .brokerUri("mqtt://127.0.0.1:1883")
                .viewKey(viewKey)
                .password("pwd")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ssl://");

        try (AppMqttReceiverClient plainMqttClient = AppMqttReceiverClient.builder()
                .brokerUri("mqtt://127.0.0.1:1883")
                .allowInsecurePlainMqtt(true)
                .viewKey(viewKey)
                .password("pwd")
                .build()) {
            assertThat(plainMqttClient.currentBrokerUri()).isEqualTo("tcp://127.0.0.1:1883");
        }

        // 2. API Key 引导：优先 brokerTls（mqtts:// -> ssl://），缺省回退 brokerWss，显式覆盖同样归一化
        AtomicInteger callSeq = new AtomicInteger();
        server.createContext("/api/open/v1/realtime/application-mqtt/credentials", exchange -> {
            int seq = callSeq.incrementAndGet();
            String brokerTlsJson = seq == 1 ? "\"mqtts://mqtt-app.thingslink.io:8883\"" : "null";
            String resp = """
                    {"identity":{"projectId":"%s","viewKey":"%s","versionId":"%s","revision":"1","status":"ACTIVE",
                     "brokerTls":%s,"brokerWss":"wss://api.thingslink.io/app-mqtt",
                     "createdAt":"2026-12-24T00:00:00Z","updatedAt":"2026-12-24T00:00:00Z"},
                     "projectViewKey":"tl-view-v1:%s","projectViewSecret":"view_secret_norm"}
                    """.formatted(projectId, viewKey, versionId, brokerTlsJson, viewKey);
            sendJson(exchange, 200, resp);
        });

        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        try (ThingsLinkClient apiClient = newLoopbackApiClient()) {
            try (AppMqttReceiverClient tlsClient = AppMqttReceiverClient.fromApiKeyClient(
                    apiClient, dispatcher, false, null, false, null)) {
                assertThat(tlsClient.currentBrokerUri()).isEqualTo("ssl://mqtt-app.thingslink.io:8883");
            }
            try (AppMqttReceiverClient wssFallbackClient = AppMqttReceiverClient.fromApiKeyClient(
                    apiClient, dispatcher, false, null, false, null)) {
                assertThat(wssFallbackClient.currentBrokerUri()).isEqualTo("wss://api.thingslink.io/app-mqtt");
            }
            try (AppMqttReceiverClient overrideClient = AppMqttReceiverClient.fromApiKeyClient(
                    apiClient, dispatcher, false, "mqtts://override.thingslink.io:8883", false, null)) {
                assertThat(overrideClient.currentBrokerUri()).isEqualTo("ssl://override.thingslink.io:8883");
            }
        }
    }

    @Test
    void appMqttAutoHealsRotatedCredentialsWithoutPahoReconnectThreadLeak() throws Exception {
        UUID projectId = UuidV7Generator.generate();
        UUID viewKey = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        AtomicInteger credFetchCount = new AtomicInteger();

        server.createContext("/api/open/v1/realtime/application-mqtt/credentials", exchange -> {
            int call = credFetchCount.incrementAndGet();
            String secret = call == 1 ? "rotated_secret_v1" : "rotated_secret_v2";
            String resp = """
                    {"identity":{"projectId":"%s","viewKey":"%s","versionId":"%s","revision":"%d","status":"ACTIVE",
                     "brokerTls":"ssl://mqtt-app.thingslink.io:8883","brokerWss":"wss://mqtt-app.thingslink.io/mqtt",
                     "createdAt":"2026-12-24T00:00:00Z","updatedAt":"2026-12-24T00:00:00Z"},
                     "projectViewKey":"tl-view-v1:%s","projectViewSecret":"%s"}
                    """.formatted(projectId, viewKey, versionId, call, viewKey, secret);
            sendJson(exchange, 200, resp);
        });

        CountDownLatch kickInitialSession = new CountDownLatch(1);
        CountDownLatch resyncLatch = new CountDownLatch(1);
        AtomicReference<Instant> resyncSince = new AtomicReference<>();
        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();

        try (RotatingAuthMqttStub stub = new RotatingAuthMqttStub("rotated_secret_v2", kickInitialSession);
             ThingsLinkClient apiClient = newLoopbackApiClient()) {
            AppMqttReceiverClient receiver = AppMqttReceiverClient.fromApiKeyClient(
                    apiClient,
                    dispatcher,
                    false,
                    "tcp://127.0.0.1:" + stub.localPort(),
                    true,
                    since -> {
                        resyncSince.set(since);
                        resyncLatch.countDown();
                    });
            try {
                receiver.start();
                assertThat(receiver.isConnected()).isTrue();
                assertThat(receiver.hasPasswordMatching("rotated_secret_v1")).isTrue();
                assertThat(credFetchCount.get()).isEqualTo(1);
                assertNoPahoReconnectThreads();

                // 模拟服务端轮换密钥并主动踢线：旧密码重连收到 CONNACK 5 (Not Authorized) 后自动拉新密钥自愈
                kickInitialSession.countDown();

                assertThat(resyncLatch.await(8, TimeUnit.SECONDS)).isTrue();
                assertThat(resyncSince.get()).isNotNull();
                assertThat(receiver.isConnected()).isTrue();
                assertThat(credFetchCount.get()).isEqualTo(2);
                assertThat(receiver.hasPasswordMatching("rotated_secret_v2")).isTrue();
                assertThat(receiver.hasPasswordMatching("rotated_secret_v1")).isFalse();
                assertThat(stub.observedPasswords())
                        .containsExactly("rotated_secret_v1", "rotated_secret_v1", "rotated_secret_v2");
                assertNoPahoReconnectThreads();
            } finally {
                receiver.close();
            }

            assertThat(receiver.isConnected()).isFalse();
            assertNoPahoReconnectThreads();
        }
    }

    private static void assertNoPahoReconnectThreads() {
        List<String> leaked = Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .filter(name -> name.startsWith("MQTT Reconnect:"))
                .toList();
        assertThat(leaked).as("JVM 中绝不应存在 Paho 泄漏的非守护 MQTT Reconnect 线程").isEmpty();
    }

    /**
     * 本机 MQTT 3.1.1 Stub：首次接受旧密码并按信号踢线；重连时对旧密码返回 CONNACK 5（Not Authorized），
     * 对轮换后的新密码返回 CONNACK 0 + SUBACK。
     */
    private static final class RotatingAuthMqttStub implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final String rotatedSecret;
        private final CountDownLatch kickInitialSession;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicInteger connectionSeq = new AtomicInteger(0);
        private final List<String> passwords = new CopyOnWriteArrayList<>();
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();

        RotatingAuthMqttStub(String rotatedSecret, CountDownLatch kickInitialSession) throws IOException {
            this.rotatedSecret = rotatedSecret;
            this.kickInitialSession = kickInitialSession;
            this.serverSocket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            Thread.ofVirtual().start(this::acceptLoop);
        }

        int localPort() {
            return serverSocket.getLocalPort();
        }

        List<String> observedPasswords() {
            return List.copyOf(passwords);
        }

        private void acceptLoop() {
            while (!closed.get()) {
                try {
                    Socket socket = serverSocket.accept();
                    sockets.add(socket);
                    int seq = connectionSeq.incrementAndGet();
                    Thread.ofVirtual().start(() -> handleConnection(socket, seq));
                } catch (IOException ignored) {
                    if (closed.get()) {
                        return;
                    }
                }
            }
        }

        private void handleConnection(Socket socket, int seq) {
            try (Socket s = socket; InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
                MqttPacket connect = readPacket(in);
                if (connect == null || connect.type() != 1) {
                    return;
                }
                String pass = extractConnectPassword(connect.body());
                passwords.add(pass != null ? pass : "");

                if (seq == 1) {
                    out.write(new byte[]{0x20, 0x02, 0x00, 0x00});
                    out.flush();
                    // 先完成首次 SUBSCRIBE -> SUBACK，再等待踢线信号关闭连接
                    MqttPacket sub = readPacket(in);
                    if (sub != null && sub.type() == 8) {
                        writeSubAck(out, sub.body());
                    }
                    kickInitialSession.await(5, TimeUnit.SECONDS);
                    return;
                }

                if (!rotatedSecret.equals(pass)) {
                    // CONNACK 5: Not Authorized（触发 AppMqttReceiverClient 立即刷新轮换凭据）
                    out.write(new byte[]{0x20, 0x02, 0x00, 0x05});
                    out.flush();
                    return;
                }

                out.write(new byte[]{0x20, 0x02, 0x00, 0x00});
                out.flush();
                while (!closed.get()) {
                    MqttPacket pkt = readPacket(in);
                    if (pkt == null || pkt.type() == 14) {
                        return;
                    }
                    if (pkt.type() == 8) {
                        writeSubAck(out, pkt.body());
                    } else if (pkt.type() == 12) {
                        out.write(new byte[]{(byte) 0xD0, 0x00});
                        out.flush();
                    }
                }
            } catch (Exception ignored) {
                // 测试清理或主动踢线结束连接
            } finally {
                sockets.remove(socket);
            }
        }

        private static MqttPacket readPacket(InputStream in) throws IOException {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            int type = (b0 & 0xF0) >>> 4;
            int remLen = 0;
            int mult = 1;
            int b;
            do {
                b = in.read();
                if (b < 0) {
                    return null;
                }
                remLen += (b & 127) * mult;
                mult *= 128;
            } while ((b & 128) != 0);
            byte[] body = in.readNBytes(remLen);
            if (body.length < remLen) {
                return null;
            }
            return new MqttPacket(type, body);
        }

        private static String extractConnectPassword(byte[] body) {
            int pos = 0;
            int protoLen = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
            pos += 2 + protoLen + 1;
            int flags = body[pos++] & 0xFF;
            pos += 2;
            int clientIdLen = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
            pos += 2 + clientIdLen;
            if ((flags & 0x04) != 0) {
                int willTopicLen = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
                pos += 2 + willTopicLen;
                int willMsgLen = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
                pos += 2 + willMsgLen;
            }
            if ((flags & 0x80) != 0) {
                int userLen = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
                pos += 2 + userLen;
            }
            if ((flags & 0x40) != 0) {
                int passLen = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
                pos += 2;
                return new String(body, pos, passLen, StandardCharsets.UTF_8);
            }
            return null;
        }

        private static void writeSubAck(OutputStream out, byte[] body) throws IOException {
            int count = 0;
            int pos = 2;
            while (pos + 2 <= body.length) {
                int filterLen = ((body[pos] & 0xFF) << 8) | (body[pos + 1] & 0xFF);
                pos += 2 + filterLen + 1;
                count++;
            }
            byte[] suback = new byte[4 + count];
            suback[0] = (byte) 0x90;
            suback[1] = (byte) (2 + count);
            suback[2] = body[0];
            suback[3] = body[1];
            for (int i = 0; i < count; i++) {
                suback[4 + i] = 0x01;
            }
            out.write(suback);
            out.flush();
        }

        @Override
        public void close() {
            closed.set(true);
            for (Socket s : sockets) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
            sockets.clear();
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }

        private record MqttPacket(int type, byte[] body) {
        }
    }

    private static void writeUnmaskedWsFrame(OutputStream out, int firstByte, byte[] payload) throws IOException {
        out.write(firstByte);
        int len = payload.length;
        if (len <= 125) {
            out.write(len);
        } else if (len <= 65_535) {
            out.write(126);
            out.write((len >>> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(127);
            out.write(ByteBuffer.allocate(8).putLong(len).array());
        }
        out.write(payload);
        out.flush();
    }

    private ThingsLinkClient newLoopbackApiClient() {
        return ThingsLinkClient.create(ThingsLinkClientConfig.builder()
                .baseUrl(baseUrl)
                .apiKey("tl_key_receiver")
                .allowInsecureLoopback(true)
                .maxReadRetries(0)
                .build());
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }
}
