package io.thingslink.sdk.receiver.realtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RealtimeTicketReceiverClient} WebSocket 相对端点拼接与 MQTT 票据 Broker 解析单元测试。
 */
class RealtimeTicketEndpointResolutionTest {

    private HttpServer server;
    private String loopbackBaseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        loopbackBaseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void resolvesRelativeAbsoluteAndFallbackWebSocketEndpoints() {
        List<OpenDeviceDtos.CurrentDeviceQuery> devices = sampleDevices();
        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();

        // 1. HTTPS 生产环境：相对路径 "/api/open/v1/realtime/ws" 与空值均派生 wss://api.thingslink.io/...
        try (ThingsLinkClient httpsClient = ThingsLinkClient.create(ThingsLinkClientConfig.builder()
                .baseUrl("https://api.thingslink.io")
                .apiKey("tl_key_prod")
                .maxReadRetries(0)
                .build());
             RealtimeTicketReceiverClient receiver = new RealtimeTicketReceiverClient(
                     httpsClient, OpenRealtimeDtos.RealtimeTicketProtocol.WS, devices,
                     dispatcher, null, Duration.ofSeconds(60))) {
            assertThat(receiver.resolveWebSocketEndpoint("/api/open/v1/realtime/ws"))
                    .isEqualTo("wss://api.thingslink.io/api/open/v1/realtime/ws");
            assertThat(receiver.resolveWebSocketEndpoint(null))
                    .isEqualTo("wss://api.thingslink.io/api/open/v1/realtime/ws");
            assertThat(receiver.resolveWebSocketEndpoint("   "))
                    .isEqualTo("wss://api.thingslink.io/api/open/v1/realtime/ws");
            assertThat(receiver.resolveWebSocketEndpoint("wss://ws.thingslink.io:8443/custom/ws"))
                    .isEqualTo("wss://ws.thingslink.io:8443/custom/ws");
            assertThatThrownBy(() -> receiver.resolveWebSocketEndpoint("http://api.thingslink.io/ws"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // 2. 本地回环 HTTP：相对路径派生 ws://127.0.0.1:<port>/...
        int port = server.getAddress().getPort();
        try (ThingsLinkClient loopbackClient = newLoopbackClient();
             RealtimeTicketReceiverClient receiver = new RealtimeTicketReceiverClient(
                     loopbackClient, OpenRealtimeDtos.RealtimeTicketProtocol.WS, devices,
                     dispatcher, null, Duration.ofSeconds(60))) {
            assertThat(receiver.resolveWebSocketEndpoint("/api/open/v1/realtime/ws"))
                    .isEqualTo("ws://127.0.0.1:" + port + "/api/open/v1/realtime/ws");
            assertThat(receiver.resolveWebSocketEndpoint("ws://127.0.0.1:9001/ws"))
                    .isEqualTo("ws://127.0.0.1:9001/ws");
        }
    }

    @Test
    void resolvesMqttBrokerUriAcrossTicketOverrideIdentityAndPlainGuards() {
        UUID projectId = UuidV7Generator.generate();
        UUID viewKey = UuidV7Generator.generate();
        UUID versionId = UuidV7Generator.generate();
        AtomicInteger identityCalls = new AtomicInteger();
        AtomicReference<String> brokerTlsResponse = new AtomicReference<>("\"mqtts://mqtt-app.thingslink.io:8883\"");
        AtomicReference<String> brokerWssResponse = new AtomicReference<>("\"wss://api.thingslink.io/app-mqtt\"");

        server.createContext("/api/open/v1/realtime/application-mqtt", exchange -> {
            identityCalls.incrementAndGet();
            String resp = """
                    {"projectId":"%s","viewKey":"%s","versionId":"%s","revision":"1","status":"ACTIVE",
                     "brokerTls":%s,"brokerWss":%s,
                     "createdAt":"2026-12-24T00:00:00Z","updatedAt":"2026-12-24T00:00:00Z"}
                    """.formatted(projectId, viewKey, versionId, brokerTlsResponse.get(), brokerWssResponse.get());
            sendJson(exchange, 200, resp);
        });

        List<OpenDeviceDtos.CurrentDeviceQuery> devices = sampleDevices();
        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();

        try (ThingsLinkClient loopbackClient = newLoopbackClient()) {
            // 1. 票据自带 endpoint（最高优先级）且自动归一化 mqtts:// -> ssl://，不触发 identity 查询
            try (RealtimeTicketReceiverClient receiver = new RealtimeTicketReceiverClient(
                    loopbackClient, OpenRealtimeDtos.RealtimeTicketProtocol.MQTT, devices,
                    dispatcher, null, Duration.ofSeconds(60), "mqtts://override.thingslink.io:8883")) {
                assertThat(receiver.resolveMqttBrokerUri(mqttTicket("mqtts://ticket.thingslink.io:8883")))
                        .isEqualTo("ssl://ticket.thingslink.io:8883");
                assertThat(identityCalls.get()).isZero();

                // 2. 票据 endpoint == null 时优先采用 7 参构造传入的 mqttBrokerUri，仍不触发 identity 查询
                assertThat(receiver.resolveMqttBrokerUri(mqttTicket(null)))
                        .isEqualTo("ssl://override.thingslink.io:8883");
                assertThat(identityCalls.get()).isZero();
            }

            // 3. 票据 endpoint == null 且构造未传 mqttBrokerUri 时回退调用 application-mqtt identity
            try (RealtimeTicketReceiverClient fallbackReceiver = new RealtimeTicketReceiverClient(
                    loopbackClient, OpenRealtimeDtos.RealtimeTicketProtocol.MQTT, devices,
                    dispatcher, null, Duration.ofSeconds(60))) {
                // 3a. identity 返回 brokerTls（mqtts://）-> 归一化为 ssl://
                assertThat(fallbackReceiver.resolveMqttBrokerUri(mqttTicket(null)))
                        .isEqualTo("ssl://mqtt-app.thingslink.io:8883");
                assertThat(identityCalls.get()).isEqualTo(1);

                // 3b. identity 仅返回 brokerWss -> 直接采用 wss://api.thingslink.io/app-mqtt
                brokerTlsResponse.set("null");
                assertThat(fallbackReceiver.resolveMqttBrokerUri(mqttTicket(null)))
                        .isEqualTo("wss://api.thingslink.io/app-mqtt");
                assertThat(identityCalls.get()).isEqualTo(2);

                // 3c. identity 的 brokerTls 与 brokerWss 均为空 -> 抛出明确中文 IllegalStateException
                brokerWssResponse.set("null");
                assertThatThrownBy(() -> fallbackReceiver.resolveMqttBrokerUri(mqttTicket(null)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("MQTT Broker");
                assertThat(identityCalls.get()).isEqualTo(3);

                // 4. 本地回环允许 mqtt://127.0.0.1:1883 -> tcp://127.0.0.1:1883，但始终拒绝公网明文 mqtt://
                assertThat(fallbackReceiver.resolveMqttBrokerUri(mqttTicket("mqtt://127.0.0.1:1883")))
                        .isEqualTo("tcp://127.0.0.1:1883");
                assertThatThrownBy(() -> fallbackReceiver.resolveMqttBrokerUri(mqttTicket("mqtt://api.thingslink.io:1883")))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("ssl://");
            }
        }

        // 5. 生产 HTTPS 客户端未开启 allowInsecureLoopback 时，即使回环明文 mqtt:// 也被拒绝
        try (ThingsLinkClient httpsClient = ThingsLinkClient.create(ThingsLinkClientConfig.builder()
                .baseUrl("https://api.thingslink.io")
                .apiKey("tl_key_prod")
                .maxReadRetries(0)
                .build());
             RealtimeTicketReceiverClient prodReceiver = new RealtimeTicketReceiverClient(
                     httpsClient, OpenRealtimeDtos.RealtimeTicketProtocol.MQTT, devices,
                     dispatcher, null, Duration.ofSeconds(60))) {
            assertThat(prodReceiver.resolveMqttBrokerUri(mqttTicket("MQTTS://api.thingslink.io:8883")))
                    .isEqualTo("ssl://api.thingslink.io:8883");
            assertThatThrownBy(() -> prodReceiver.resolveMqttBrokerUri(mqttTicket("mqtt://127.0.0.1:1883")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ssl://");
        }
    }

    private ThingsLinkClient newLoopbackClient() {
        return ThingsLinkClient.create(ThingsLinkClientConfig.builder()
                .baseUrl(loopbackBaseUrl)
                .apiKey("tl_key_loopback")
                .allowInsecureLoopback(true)
                .maxReadRetries(0)
                .build());
    }

    private static List<OpenDeviceDtos.CurrentDeviceQuery> sampleDevices() {
        return List.of(new OpenDeviceDtos.CurrentDeviceQuery(
                UuidV7Generator.generate(), UuidV7Generator.generate(), List.of("voltage")));
    }

    private static OpenRealtimeDtos.RealtimeTicketIssued mqttTicket(String endpoint) {
        UUID ticketId = UuidV7Generator.generate();
        return new OpenRealtimeDtos.RealtimeTicketIssued(
                ticketId,
                "cred_secret",
                Instant.now().plusSeconds(300),
                OpenRealtimeDtos.RealtimeTicketProtocol.MQTT,
                "u_ticket",
                "tl-rt-" + ticketId,
                "tc/app/v1/" + ticketId + "/events",
                endpoint,
                null);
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
