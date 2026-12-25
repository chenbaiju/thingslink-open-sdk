package io.thingslink.sdk.device;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PahoMqttTransportAdapter} 守护线程指数退避重连与零 Paho 非守护线程泄漏单元测试（不依赖 Docker）。
 */
class PahoMqttTransportAdapterReconnectTest {

    @Test
    void reconnectsViaDaemonExecutorAfterBrokerKickAndLeaksZeroPahoReconnectThreads() throws Exception {
        CountDownLatch kickFirstConnection = new CountDownLatch(1);
        CountDownLatch disconnectedLatch = new CountDownLatch(1);
        CountDownLatch reconnectedLatch = new CountDownLatch(1);
        AtomicInteger initialConnectCallbacks = new AtomicInteger();
        AtomicReference<Thread> reconnectCallbackThread = new AtomicReference<>();

        try (LocalMqttBrokerStub stub = new LocalMqttBrokerStub(kickFirstConnection)) {
            PahoMqttTransportAdapter adapter = new PahoMqttTransportAdapter(
                    "tcp://127.0.0.1:" + stub.localPort(), true);
            try {
                adapter.connect(
                        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                        "proj_secret_test".toCharArray(),
                        "tl-dev-reconnect-test",
                        Duration.ofSeconds(5),
                        30,
                        new MqttTransportAdapter.Listener() {
                            @Override
                            public void onConnected(boolean reconnect) {
                                if (!reconnect) {
                                    initialConnectCallbacks.incrementAndGet();
                                    return;
                                }
                                reconnectCallbackThread.set(Thread.currentThread());
                                adapter.subscribeQos1("tc/v1/proj_test/dev_test/down/#");
                                reconnectedLatch.countDown();
                            }

                            @Override
                            public void onDisconnected(Throwable cause) {
                                disconnectedLatch.countDown();
                            }

                            @Override
                            public void onMessage(String topic, byte[] payload) {
                            }
                        });

                assertThat(adapter.isConnected()).isTrue();
                assertThat(initialConnectCallbacks.get()).isZero();
                assertNoPahoReconnectThreads();

                // 模拟 Broker 主动踢线，验证守护线程在退避后自动重连且绝不产生 Paho 非守护重连线程
                kickFirstConnection.countDown();
                assertThat(disconnectedLatch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(reconnectedLatch.await(8, TimeUnit.SECONDS)).isTrue();
                assertThat(adapter.isConnected()).isTrue();
                assertThat(stub.connectionAttempts()).isGreaterThanOrEqualTo(2);
                assertThat(reconnectCallbackThread.get()).isNotNull();
                assertThat(reconnectCallbackThread.get().isDaemon()).isTrue();
                assertThat(reconnectCallbackThread.get().getName()).isEqualTo("thingslink-device-mqtt-reconnect");
                assertNoPahoReconnectThreads();
            } finally {
                adapter.close();
            }

            assertThat(adapter.isConnected()).isFalse();
            assertNoPahoReconnectThreads();
            assertThat(findLiveThreadsByName("thingslink-device-mqtt-reconnect").stream()
                    .filter(t -> !t.isDaemon())
                    .toList()).isEmpty();
        }
    }

    private static void assertNoPahoReconnectThreads() {
        List<String> leaked = Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .filter(name -> name.startsWith("MQTT Reconnect:"))
                .toList();
        assertThat(leaked).as("JVM 中绝不应存在 Paho 泄漏的非守护 MQTT Reconnect 线程").isEmpty();
    }

    private static List<Thread> findLiveThreadsByName(String exactName) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .filter(t -> exactName.equals(t.getName()))
                .toList();
    }

    /**
     * 轻量本机 MQTT 3.1.1 TCP Stub：首次接受连接并按信号主动踢线，第二次保持连接用于重连验证。
     */
    private static final class LocalMqttBrokerStub implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final CountDownLatch kickFirstConnection;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicInteger attempts = new AtomicInteger(0);
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();

        LocalMqttBrokerStub(CountDownLatch kickFirstConnection) throws IOException {
            this.kickFirstConnection = kickFirstConnection;
            this.serverSocket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            Thread.ofVirtual().start(this::acceptLoop);
        }

        int localPort() {
            return serverSocket.getLocalPort();
        }

        int connectionAttempts() {
            return attempts.get();
        }

        private void acceptLoop() {
            while (!closed.get()) {
                try {
                    Socket socket = serverSocket.accept();
                    sockets.add(socket);
                    int attempt = attempts.incrementAndGet();
                    Thread.ofVirtual().start(() -> handleConnection(socket, attempt));
                } catch (IOException ignored) {
                    if (closed.get()) {
                        return;
                    }
                }
            }
        }

        private void handleConnection(Socket socket, int attempt) {
            try (Socket s = socket; InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
                Packet connect = readPacket(in);
                if (connect == null || connect.type() != 1) {
                    return;
                }
                // CONNACK Accepted (0)
                out.write(new byte[]{0x20, 0x02, 0x00, 0x00});
                out.flush();

                if (attempt == 1) {
                    // 等待测试端确认建连成功后再主动断开 TCP 模拟服务端踢线
                    kickFirstConnection.await(5, TimeUnit.SECONDS);
                    return;
                }

                while (!closed.get()) {
                    Packet pkt = readPacket(in);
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

        private static Packet readPacket(InputStream in) throws IOException {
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
            return new Packet(type, body);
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

        private record Packet(int type, byte[] body) {
        }
    }
}
