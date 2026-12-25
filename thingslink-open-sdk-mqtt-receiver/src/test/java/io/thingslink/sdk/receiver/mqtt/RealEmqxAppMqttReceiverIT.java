package io.thingslink.sdk.receiver.mqtt;

import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 直连真实 EMQX 容器的业务端 {@link AppMqttReceiverClient} 全 6 大消息族与断线重连补拉集成测试。
 */
@Testcontainers
class RealEmqxAppMqttReceiverIT {

    private static final String DEFAULT_EMQX_IMAGE = "emqx/emqx:6.3.1";
    private static final DockerImageName EMQX_IMAGE = DockerImageName.parse(
            System.getenv().getOrDefault("THINGSLINK_IT_EMQX_IMAGE", DEFAULT_EMQX_IMAGE));

    @Container
    static final GenericContainer<?> emqx = new GenericContainer<>(EMQX_IMAGE)
            .withExposedPorts(1883, 18083)
            .waitingFor(Wait.forHttp("/status").forPort(18083).forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(90)));

    @Test
    void receivesAllSixProjectMqttViewFamiliesAndResubscribesAfterRealReconnectWithoutDeadlock() throws Exception {
        String directBrokerUri = "tcp://" + emqx.getHost() + ":" + emqx.getMappedPort(1883);
        UUID viewKey = UuidV7Generator.generate();
        UUID deviceId = UuidV7Generator.generate();

        CountDownLatch initialSixLatch = new CountDownLatch(6);
        CountDownLatch postReconnectLatch = new CountDownLatch(1);
        CountDownLatch resyncLatch = new CountDownLatch(1);

        CopyOnWriteArrayList<ThingsLinkInboundEvent.PropertyReportMessage> properties = new CopyOnWriteArrayList<>();
        AtomicReference<ThingsLinkInboundEvent.DeviceEventMessage> eventRef = new AtomicReference<>();
        AtomicReference<ThingsLinkInboundEvent.CommandReplyMessage> commandReplyRef = new AtomicReference<>();
        AtomicReference<ThingsLinkInboundEvent.DeviceDataMessage> dataRef = new AtomicReference<>();
        AtomicReference<ThingsLinkInboundEvent.AlarmEventMessage> alarmRef = new AtomicReference<>();
        AtomicReference<ThingsLinkInboundEvent.DevicePresenceMessage> presenceRef = new AtomicReference<>();
        AtomicReference<Instant> resyncSinceRef = new AtomicReference<>();

        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        dispatcher.onPropertyReport(msg -> {
            properties.add(msg);
            if (properties.size() == 1) {
                initialSixLatch.countDown();
            } else {
                postReconnectLatch.countDown();
            }
        });
        dispatcher.onDeviceEvent(msg -> {
            eventRef.set(msg);
            initialSixLatch.countDown();
        });
        dispatcher.onCommandReply(msg -> {
            commandReplyRef.set(msg);
            initialSixLatch.countDown();
        });
        dispatcher.onData(msg -> {
            dataRef.set(msg);
            initialSixLatch.countDown();
        });
        dispatcher.onAlarm(msg -> {
            alarmRef.set(msg);
            initialSixLatch.countDown();
        });
        dispatcher.onPresence(msg -> {
            presenceRef.set(msg);
            initialSixLatch.countDown();
        });

        try (TcpForwardingProxy proxy = new TcpForwardingProxy(emqx.getHost(), emqx.getMappedPort(1883));
             ManagedPahoClient publisher = connectPublisher(directBrokerUri);
             AppMqttReceiverClient receiver = AppMqttReceiverClient.builder()
                     .brokerUri("tcp://127.0.0.1:" + proxy.localPort())
                     .allowInsecurePlainMqtt(true)
                     .viewKey(viewKey)
                     .password("view_secret_it_123456")
                     .keepAliveSeconds(5)
                     .dispatcher(dispatcher)
                     .resyncCallback(since -> {
                         resyncSinceRef.set(since);
                         resyncLatch.countDown();
                     })
                     .build()) {
            receiver.start();
            assertThat(receiver.isConnected()).isTrue();

            long ts = 1766560000123L;
            // 1. 模拟服务端向真实 EMQX 发布全部 6 大 ProjectMqttViewFamily 消息族
            publishJson(publisher.client(),
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ATTRIBUTES),
                    "{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-IT\"},\"ts\":" + ts
                            + ",\"attributes\":{\"voltage\":220.50,\"energy\":9007199254740993.1250}}");
            publishJson(publisher.client(),
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.EVENT),
                    "{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-IT\"},\"ts\":" + (ts + 1)
                            + ",\"event\":{\"method\":\"overload\",\"id\":\"evt-it-1\",\"params\":{\"current\":63.25}}}");
            publishJson(publisher.client(),
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.COMMAND_REPLY),
                    "{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-IT\"},\"ts\":" + (ts + 2)
                            + ",\"command_reply\":{\"method\":\"switchRelay\",\"id\":\"cmd-it-1\",\"params\":{\"ok\":true}}}");
            String b64 = Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
            publishJson(publisher.client(),
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.DATA),
                    "{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-IT\"},\"ts\":" + (ts + 3)
                            + ",\"data\":{\"id\":\"data-it-1\",\"protocol\":\"MQTT\",\"stream\":\"raw\",\"format\":\"TEXT\",\"payloadBytes\":5,\"payloadBase64\":\"" + b64 + "\",\"text\":\"hello\"}}");
            publishJson(publisher.client(),
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ALARM),
                    "{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-IT\"},\"ts\":" + (ts + 4)
                            + ",\"rule\":{\"id\":\"rule-it-1\",\"name\":\"过压告警\"},\"alarm\":{\"ts\":" + (ts + 4) + ",\"status\":1,\"level\":3}}");
            publishJson(publisher.client(),
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ONLINE),
                    "{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-IT\"},\"ts\":" + (ts + 5)
                            + ",\"online\":{\"status\":\"online\"}}");

            assertThat(initialSixLatch.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(properties).hasSize(1);
            assertThat(properties.getFirst().deviceId()).isEqualTo(deviceId);
            assertThat(properties.getFirst().decimalValue("voltage")).isEqualTo(new BigDecimal("220.50"));
            assertThat(properties.getFirst().decimalValue("energy")).isEqualTo(new BigDecimal("9007199254740993.1250"));

            assertThat(eventRef.get()).isNotNull();
            assertThat(eventRef.get().eventKey()).isEqualTo("overload");
            assertThat(eventRef.get().params().path("current").decimalValue()).isEqualTo(new BigDecimal("63.25"));

            assertThat(commandReplyRef.get()).isNotNull();
            assertThat(commandReplyRef.get().commandKey()).isEqualTo("switchRelay");
            assertThat(commandReplyRef.get().replyId()).isEqualTo("cmd-it-1");

            assertThat(dataRef.get()).isNotNull();
            assertThat(dataRef.get().stream()).isEqualTo("raw");
            assertThat(dataRef.get().text()).isEqualTo("hello");

            assertThat(alarmRef.get()).isNotNull();
            assertThat(alarmRef.get().active()).isTrue();
            assertThat(alarmRef.get().level()).isEqualTo(3);

            assertThat(presenceRef.get()).isNotNull();
            assertThat(presenceRef.get().online()).isTrue();

            // 2. 通过本机 TCP 透传代理触发真实断连与 Paho 自动重连
            proxy.cutConnections();
            waitUntil(() -> !receiver.isConnected(), Duration.ofSeconds(5));
            proxy.resume();

            // 3. 验证重连后后台守护线程异步重订阅并触发 ResyncCallback（无回调线程死锁）
            assertThat(resyncLatch.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(resyncSinceRef.get()).isNotNull();
            assertThat(receiver.isConnected()).isTrue();

            // 4. 重连后继续发布新消息验证订阅通道恢复正常
            publishJson(publisher.client(),
                    ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ATTRIBUTES),
                    "{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-IT\"},\"ts\":" + (ts + 1000)
                            + ",\"attributes\":{\"voltage\":231.75}}");
            assertThat(postReconnectLatch.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(properties).hasSize(2);
            assertThat(properties.get(1).decimalValue("voltage")).isEqualTo(new BigDecimal("231.75"));
        }
        // 断线重连与 close() 后，全 JVM 绝不能残留 Paho 非守护 MQTT Reconnect 线程
        assertThat(Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .filter(name -> name.startsWith("MQTT Reconnect:"))
                .toList()).isEmpty();
    }

    private static ManagedPahoClient connectPublisher(String brokerUri) throws Exception {
        MqttClient client = new MqttClient(brokerUri, "tl-it-app-pub-" + UUID.randomUUID(), new MemoryPersistence());
        MqttConnectOptions options = new MqttConnectOptions();
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setCleanSession(true);
        options.setConnectionTimeout(10);
        client.connect(options);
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

    /**
     * 本机 TCP 透传代理，用于确定性触发 App MQTT 连接中断并保持固定端口完成自动重连。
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
