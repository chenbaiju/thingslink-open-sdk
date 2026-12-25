package io.thingslink.sdk.device;

import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 直连真实 EMQX 容器的设备端 MQTT 3.1.1 全链路集成测试（使用真实 {@link PahoMqttTransportAdapter}）。
 */
@Testcontainers
class RealEmqxDeviceMqttIT {

    private static final String DEFAULT_EMQX_IMAGE = "emqx/emqx:6.3.1";
    private static final DockerImageName EMQX_IMAGE = DockerImageName.parse(
            System.getenv().getOrDefault("THINGSLINK_IT_EMQX_IMAGE", DEFAULT_EMQX_IMAGE));

    @Container
    static final GenericContainer<?> emqx = new GenericContainer<>(EMQX_IMAGE)
            .withExposedPorts(1883, 18083)
            .waitingFor(Wait.forHttp("/status").forPort(18083).forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(90)));

    @Test
    void connectsToRealEmqxConfirmsPersistedReceiptsAndVerifiesRuntimeLogSixKeyWireFormat() throws Exception {
        String brokerUri = "tcp://" + emqx.getHost() + ":" + emqx.getMappedPort(1883);
        BlockingQueue<ReceivedMessage> observerQueue = new LinkedBlockingQueue<>();

        try (ManagedPahoClient observer = connectObserver(brokerUri, "tc/v1/proj_it/dev_it/up/#", observerQueue);
             ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                     .brokerUri(brokerUri)
                     .allowInsecurePlainMqtt(true)
                     .projectKey("proj_it")
                     .projectSecret("proj_secret_it")
                     .deviceKey("dev_it")
                     .accessToken("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                     .modelVersion("1.1.0")
                     .keepAliveSeconds(15)
                     .build()) {
            // 1. 真实 Paho 建连与订阅：验证 P0-1 修复后零 IllegalStateException、零死锁
            device.connectAndAwaitReady(Duration.ofSeconds(10));
            assertThat(device.isReady()).isTrue();

            // 2. 属性上报携带 modelVersion 与高精度 BigDecimal -> 模拟平台下发 PERSISTED 回执
            UplinkFuture propFuture = device.reportProperties(Map.of(
                    "voltage", new BigDecimal("220.50"),
                    "energy", new BigDecimal("123456789012345.678900")));
            assertThat(propFuture.isBrokerAcked()).isTrue();
            assertThat(device.inflightCount()).isEqualTo(1);

            ReceivedMessage propMsg = observerQueue.poll(10, TimeUnit.SECONDS);
            assertThat(propMsg).isNotNull();
            assertThat(propMsg.topic()).isEqualTo("tc/v1/proj_it/dev_it/up/property/report");
            JsonNode propBody = ThingsLinkJson.readTree(propMsg.payload());
            assertThat(propBody.path("messageId").asString()).isEqualTo(propFuture.messageId().toString());
            assertThat(propBody.path("modelVersion").asString()).isEqualTo("1.1.0");
            assertThat(propBody.path("payload").path("voltage").decimalValue()).isEqualTo(new BigDecimal("220.50"));
            assertThat(propBody.path("payload").path("energy").decimalValue())
                    .isEqualTo(new BigDecimal("123456789012345.678900"));

            publishJson(observer.client(), "tc/v1/proj_it/dev_it/down/uplink/receipt",
                    "{\"messageId\":\"" + propFuture.messageId()
                            + "\",\"modelVersion\":\"1.1.0\",\"kind\":\"PROPERTY\",\"status\":\"PERSISTED\"}");

            UplinkReceipt propReceipt = propFuture.awaitPersisted(Duration.ofSeconds(5));
            assertThat(propReceipt.isPersisted()).isTrue();
            assertThat(device.inflightCount()).isZero();

            // 3. 独立事件上报封闭 4 字段信封 -> PERSISTED 确认
            UplinkFuture evtFuture = device.reportEvent("overload", Map.of("current", new BigDecimal("63.75")));
            ReceivedMessage evtMsg = observerQueue.poll(10, TimeUnit.SECONDS);
            assertThat(evtMsg).isNotNull();
            assertThat(evtMsg.topic()).isEqualTo("tc/v1/proj_it/dev_it/up/event/overload");
            JsonNode evtBody = ThingsLinkJson.readTree(evtMsg.payload());
            assertThat(evtBody.size()).isEqualTo(4);
            assertThat(evtBody.path("modelVersion").asString()).isEqualTo("1.1.0");
            assertThat(evtBody.path("params").path("current").decimalValue()).isEqualTo(new BigDecimal("63.75"));

            publishJson(observer.client(), "tc/v1/proj_it/dev_it/down/uplink/receipt",
                    "{\"messageId\":\"" + evtFuture.messageId()
                            + "\",\"modelVersion\":\"1.1.0\",\"kind\":\"EVENT\",\"status\":\"PERSISTED\"}");
            assertThat(evtFuture.awaitPersisted(Duration.ofSeconds(5)).isPersisted()).isTrue();
            assertThat(device.inflightCount()).isZero();

            // 4. 运行日志 occurredAt=null -> 验证精确 6 键且 "occurredAt": null、绝无 "tag"
            UUID bootId = UUID.randomUUID();
            device.reportRuntimeLogs(bootId, List.of(
                    DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(
                            1L, 5000L, null, "INFO", "mqtt.core", "boot completed")));

            ReceivedMessage logMsg = observerQueue.poll(10, TimeUnit.SECONDS);
            assertThat(logMsg).isNotNull();
            assertThat(logMsg.topic()).isEqualTo("tc/v1/proj_it/dev_it/up/log");
            JsonNode logRoot = ThingsLinkJson.readTree(logMsg.payload());
            assertThat(logRoot.path("bootId").asString()).isEqualTo(bootId.toString());
            assertThat(logRoot.path("entries")).hasSize(1);
            JsonNode entry = logRoot.path("entries").get(0);
            assertThat(entry.size()).isEqualTo(6);
            assertThat(entry.propertyNames()).containsExactlyInAnyOrder(
                    "sequence", "uptimeMs", "occurredAt", "level", "component", "message");
            assertThat(entry.path("sequence").isString()).isTrue();
            assertThat(entry.path("sequence").asString()).isEqualTo("1");
            assertThat(entry.path("uptimeMs").isString()).isTrue();
            assertThat(entry.path("uptimeMs").asString()).isEqualTo("5000");
            assertThat(entry.has("occurredAt")).isTrue();
            assertThat(entry.get("occurredAt").isNull()).isTrue();
            assertThat(entry.path("level").asString()).isEqualTo("INFO");
            assertThat(entry.path("component").asString()).isEqualTo("mqtt.core");
            assertThat(entry.path("message").asString()).isEqualTo("boot completed");
            assertThat(entry.has("tag")).isFalse();
        }
    }

    @Test
    void reconnectsAsynchronouslyReplaysExactBytesAndDeduplicatesCommandsOverRealEmqx() throws Exception {
        String directBrokerUri = "tcp://" + emqx.getHost() + ":" + emqx.getMappedPort(1883);
        BlockingQueue<ReceivedMessage> observerQueue = new LinkedBlockingQueue<>();
        AtomicInteger commandExecutions = new AtomicInteger();

        try (TcpForwardingProxy proxy = new TcpForwardingProxy(emqx.getHost(), emqx.getMappedPort(1883));
             ManagedPahoClient observer = connectObserver(directBrokerUri, "tc/v1/proj_it/dev_reconn/up/#", observerQueue);
             ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                     .brokerUri("tcp://127.0.0.1:" + proxy.localPort())
                     .allowInsecurePlainMqtt(true)
                     .projectKey("proj_it")
                     .projectSecret("proj_secret_it")
                     .deviceKey("dev_reconn")
                     .accessToken("fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
                     .modelVersion("1.1.0")
                     .keepAliveSeconds(5)
                     .onCommand("switchRelay", ctx -> {
                         commandExecutions.incrementAndGet();
                         ctx.replyAck();
                         ctx.replySuccess(Map.of("state", "ON"));
                     })
                     .build()) {
            device.connectAndAwaitReady(Duration.ofSeconds(10));
            assertThat(device.isReady()).isTrue();

            // 1. 上报属性但暂不下发 PERSISTED，记录原始 messageId 与精确载荷字节
            UplinkFuture future = device.reportProperties(Map.of("temperature", new BigDecimal("26.80")));
            ReceivedMessage firstFrame = observerQueue.poll(10, TimeUnit.SECONDS);
            assertThat(firstFrame).isNotNull();
            assertThat(firstFrame.topic()).isEqualTo("tc/v1/proj_it/dev_reconn/up/property/report");
            byte[] originalPayload = firstFrame.payload();

            // 2. 通过本机 TCP 透传代理切断连接触发真实断网，等待断连感知后立即恢复代理供 Paho 自动重连
            proxy.cutConnections();
            waitUntil(() -> !device.isReady(), Duration.ofSeconds(5));
            proxy.resume();

            // 3. 验证 Paho 异步重连不死锁、自动重订阅并严格按原字节原 UUIDv7 重传
            ReceivedMessage replayedFrame = observerQueue.poll(15, TimeUnit.SECONDS);
            assertThat(replayedFrame).isNotNull();
            assertThat(replayedFrame.topic()).isEqualTo("tc/v1/proj_it/dev_reconn/up/property/report");
            assertThat(replayedFrame.payload()).isEqualTo(originalPayload);
            waitUntil(device::isReady, Duration.ofSeconds(10));

            // 4. 下发 PERSISTED 确认原消息落盘
            publishJson(observer.client(), "tc/v1/proj_it/dev_reconn/down/uplink/receipt",
                    "{\"messageId\":\"" + future.messageId()
                            + "\",\"modelVersion\":\"1.1.0\",\"kind\":\"PROPERTY\",\"status\":\"PERSISTED\"}");
            assertThat(future.awaitPersisted(Duration.ofSeconds(5)).isPersisted()).isTrue();
            assertThat(device.inflightCount()).isZero();

            // 5. 验证重连后下行订阅已恢复生效：下发 down/command/{commandId} 收到 ACK + SUCCESS，重复投递仅执行 1 次
            UUID commandId = UuidV7Generator.generate();
            String downCommandTopic = "tc/v1/proj_it/dev_reconn/down/command/" + commandId;
            String expectedReplyTopic = "tc/v1/proj_it/dev_reconn/up/command/" + commandId + "/reply";
            String commandBody = "{\"targetDeviceKey\":\"dev_reconn\",\"commandKey\":\"switchRelay\",\"input\":{\"on\":true},\"attempt\":1}";

            publishJson(observer.client(), downCommandTopic, commandBody);

            ReceivedMessage reply1 = observerQueue.poll(10, TimeUnit.SECONDS);
            ReceivedMessage reply2 = observerQueue.poll(10, TimeUnit.SECONDS);
            assertThat(reply1).isNotNull();
            assertThat(reply2).isNotNull();
            assertThat(reply1.topic()).isEqualTo(expectedReplyTopic);
            assertThat(reply2.topic()).isEqualTo(expectedReplyTopic);
            List<String> statuses = List.of(
                    ThingsLinkJson.readTree(reply1.payload()).path("status").asString(),
                    ThingsLinkJson.readTree(reply2.payload()).path("status").asString());
            assertThat(statuses).containsExactlyInAnyOrder("ACK", "SUCCESS");
            assertThat(commandExecutions.get()).isEqualTo(1);

            // 重复投递同一 commandId -> 直接重发已持久化 SUCCESS 回复，绝不重复触发业务回调
            publishJson(observer.client(), downCommandTopic,
                    "{\"targetDeviceKey\":\"dev_reconn\",\"commandKey\":\"switchRelay\",\"input\":{\"on\":true},\"attempt\":2}");
            ReceivedMessage dedupReply = observerQueue.poll(10, TimeUnit.SECONDS);
            assertThat(dedupReply).isNotNull();
            assertThat(dedupReply.topic()).isEqualTo(expectedReplyTopic);
            JsonNode dedupBody = ThingsLinkJson.readTree(dedupReply.payload());
            assertThat(dedupBody.path("status").asString()).isEqualTo("SUCCESS");
            assertThat(dedupBody.path("output").path("state").asString()).isEqualTo("ON");
            assertThat(commandExecutions.get()).isEqualTo(1);
        }
        // 断线重连与 close() 后，全 JVM 绝不能残留 Paho 非守护 MQTT Reconnect 线程
        assertThat(Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .filter(name -> name.startsWith("MQTT Reconnect:"))
                .toList()).isEmpty();
    }

    private static ManagedPahoClient connectObserver(
            String brokerUri,
            String topicFilter,
            BlockingQueue<ReceivedMessage> sink) throws Exception {
        MqttClient client = new MqttClient(brokerUri, "tl-it-observer-" + UUID.randomUUID(), new MemoryPersistence());
        client.setCallback(new MqttCallback() {
            @Override
            public void connectionLost(Throwable cause) {
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                sink.offer(new ReceivedMessage(topic, message.getPayload()));
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
            }
        });
        MqttConnectOptions options = new MqttConnectOptions();
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setCleanSession(true);
        options.setConnectionTimeout(10);
        client.connect(options);
        client.subscribe(topicFilter, 1);
        return new ManagedPahoClient(client);
    }

    private record ManagedPahoClient(MqttClient client) implements AutoCloseable {
        @Override
        public void close() {
            try {
                if (client.isConnected()) {
                    client.disconnect(1000);
                }
            } catch (Exception ignored) {
            }
            try {
                client.close(true);
            } catch (Exception ignored) {
            }
        }
    }

    private static void publishJson(MqttClient client, String topic, String json) throws Exception {
        MqttMessage msg = new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
        msg.setQos(1);
        msg.setRetained(false);
        client.publish(topic, msg);
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private record ReceivedMessage(String topic, byte[] payload) {
    }

    /**
     * 本机 TCP 透传代理，用于在不变更主机端口的前提下确定性复现真实网络断连与 Paho 自动重连。
     */
    private static final class TcpForwardingProxy implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final String targetHost;
        private final int targetPort;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean accepting = new AtomicBoolean(true);
        private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();

        TcpForwardingProxy(String targetHost, int targetPort) throws IOException {
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            Thread.ofVirtual().start(this::acceptLoop);
        }

        int localPort() {
            return serverSocket.getLocalPort();
        }

        void cutConnections() {
            accepting.set(false);
            for (Socket socket : activeSockets) {
                closeQuietly(socket);
            }
            activeSockets.clear();
        }

        void resume() {
            accepting.set(true);
        }

        private void acceptLoop() {
            while (!closed.get()) {
                try {
                    Socket inbound = serverSocket.accept();
                    if (!accepting.get() || closed.get()) {
                        closeQuietly(inbound);
                        continue;
                    }
                    Socket outbound = new Socket(targetHost, targetPort);
                    activeSockets.add(inbound);
                    activeSockets.add(outbound);
                    Thread.ofVirtual().start(() -> pipe(inbound, outbound));
                    Thread.ofVirtual().start(() -> pipe(outbound, inbound));
                } catch (IOException ignored) {
                    if (closed.get()) {
                        return;
                    }
                }
            }
        }

        private void pipe(Socket from, Socket to) {
            try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                in.transferTo(out);
            } catch (IOException ignored) {
            } finally {
                activeSockets.remove(from);
                activeSockets.remove(to);
                closeQuietly(from);
                closeQuietly(to);
            }
        }

        @Override
        public void close() {
            closed.set(true);
            cutConnections();
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }

        private static void closeQuietly(Socket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
