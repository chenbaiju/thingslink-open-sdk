package io.thingslink.sdk.receiver.realtime;

import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.core.exception.ThingsLinkException;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import io.thingslink.sdk.receiver.mqtt.ResyncCallback;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 公开短期实时票据接收客户端，兼容带 {@code device_ids} 白名单的子集 API Key。
 *
 * <p>同时支持 {@code WS}（{@code Sec-WebSocket-Protocol: tc-realtime-v1, <credential>}）与
 * {@code MQTT}（{@code tc/app/v1/{ticketId}/events}）两种协议；票据到期前默认提前 60 秒以新
 * {@code Idempotency-Key} 自动换票并串行切换通道，WebSocket 模式自动执行周期性心跳保活与
 * 256 KiB 单帧防 OOM 守卫，凭据绝不落盘或打印日志。
 */
public final class RealtimeTicketReceiverClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RealtimeTicketReceiverClient.class);
    /** 公开实时 WebSocket 固定子协议名称。 */
    public static final String WS_SUBPROTOCOL = "tc-realtime-v1";
    /** WebSocket 文本帧缓冲硬上限（256 KiB），超过即清空缓冲并断开重建以防止异常大帧引发 OOM。 */
    public static final int MAX_WS_FRAME_BYTES = 262_144;
    /** WebSocket 周期性心跳保活默认间隔（30 秒）。 */
    public static final Duration DEFAULT_WS_PING_INTERVAL = Duration.ofSeconds(30);

    private final ThingsLinkClient apiClient;
    private final OpenRealtimeDtos.RealtimeTicketRequest ticketRequest;
    private final ThingsLinkEventDispatcher dispatcher;
    private final ResyncCallback resyncCallback;
    private final Duration renewBeforeExpiry;
    private final Duration wsPingInterval;
    private final String mqttBrokerUri;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object transportLock = new Object();

    private volatile MqttClient activeMqtt;
    private volatile WebSocket activeWs;
    private volatile HttpClient wsHttpClient;
    private volatile AtomicBoolean activeTransportIntentionallyClosed = new AtomicBoolean(false);
    private ScheduledFuture<?> renewalTask;
    private ScheduledFuture<?> pingTask;
    private ScheduledFuture<?> reconnectTask;

    /**
     * 构造短期实时票据接收客户端（MQTT 模式下未显式指定 Broker 时将自动从服务端票据或项目 App MQTT 元数据推导）。
     *
     * @param apiClient         已配置的北向开放 API 客户端
     * @param protocol          目标传输协议（WS 或 MQTT）
     * @param devices           目标设备与期望属性集合（1..20 台设备，总计不超过 200 属性）
     * @param dispatcher        统一入站事件分发器
     * @param resyncCallback    切票或重连后的 REST 补拉回调（可空）
     * @param renewBeforeExpiry 到期前提前换票时长（默认 60 秒）
     */
    public RealtimeTicketReceiverClient(
            ThingsLinkClient apiClient,
            OpenRealtimeDtos.RealtimeTicketProtocol protocol,
            List<OpenDeviceDtos.CurrentDeviceQuery> devices,
            ThingsLinkEventDispatcher dispatcher,
            ResyncCallback resyncCallback,
            Duration renewBeforeExpiry) {
        this(apiClient, protocol, devices, dispatcher, resyncCallback, renewBeforeExpiry, null);
    }

    /**
     * 构造短期实时票据接收客户端，支持在 MQTT 模式下显式指定可选 Broker 覆盖地址。
     *
     * @param apiClient         已配置的北向开放 API 客户端
     * @param protocol          目标传输协议（WS 或 MQTT）
     * @param devices           目标设备与期望属性集合（1..20 台设备，总计不超过 200 属性）
     * @param dispatcher        统一入站事件分发器
     * @param resyncCallback    切票或重连后的 REST 补拉回调（可空）
     * @param renewBeforeExpiry 到期前提前换票时长（默认 60 秒）
     * @param mqttBrokerUri     可选 MQTT Broker 地址（支持 {@code ssl://}、{@code mqtts://}、{@code wss://}；可空）
     */
    public RealtimeTicketReceiverClient(
            ThingsLinkClient apiClient,
            OpenRealtimeDtos.RealtimeTicketProtocol protocol,
            List<OpenDeviceDtos.CurrentDeviceQuery> devices,
            ThingsLinkEventDispatcher dispatcher,
            ResyncCallback resyncCallback,
            Duration renewBeforeExpiry,
            String mqttBrokerUri) {
        this.apiClient = Objects.requireNonNull(apiClient, "ThingsLinkClient 不能为空");
        Objects.requireNonNull(protocol, "protocol 不能为空");
        if (devices == null || devices.isEmpty() || devices.size() > 20) {
            throw new IllegalArgumentException("实时票据设备数必须在 1..20 之间");
        }
        int totalProps = devices.stream().mapToInt(d -> d.propertyKeys().size()).sum();
        if (totalProps < 1 || totalProps > 200) {
            throw new IllegalArgumentException("实时票据总属性数必须在 1..200 之间");
        }
        this.ticketRequest = new OpenRealtimeDtos.RealtimeTicketRequest(
                protocol, List.of("device.property.report"), devices);
        this.dispatcher = Objects.requireNonNull(dispatcher, "事件分发器不能为空");
        this.resyncCallback = resyncCallback;
        this.renewBeforeExpiry = renewBeforeExpiry == null ? Duration.ofSeconds(60) : renewBeforeExpiry;
        this.wsPingInterval = DEFAULT_WS_PING_INTERVAL;
        this.mqttBrokerUri = (mqttBrokerUri != null && !mqttBrokerUri.isBlank()) ? mqttBrokerUri.trim() : null;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "thingslink-realtime-ticket");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 申请首张短期实时票据并建立实时通道，随后自动按票据有效期调度续签。
     */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            connectWithFreshTicket(false);
        } catch (RuntimeException ex) {
            running.set(false);
            synchronized (transportLock) {
                cancelScheduledTasksLocked();
                closeActiveTransportLocked();
            }
            throw ex;
        }
    }

    /**
     * 解码单条实时票据属性事件 JSON 文本并投递至统一事件分发器（同时供单元测试直接驱动）。
     *
     * @param jsonFrame 收到的 UTF-8 帧文本
     * @param channel   来源通道（REALTIME_TICKET_WS 或 REALTIME_TICKET_MQTT）
     */
    public void handleEventFrame(String jsonFrame, ThingsLinkInboundEvent.EventChannel channel) {
        if (jsonFrame == null || jsonFrame.isBlank()) {
            return;
        }
        if (utf8ByteLength(jsonFrame) > MAX_WS_FRAME_BYTES) {
            log.warn("实时事件帧超过 {} 字节上限，已丢弃防 OOM", MAX_WS_FRAME_BYTES);
            return;
        }
        JsonNode root = ThingsLinkJson.readTree(jsonFrame);
        if (root == null || !root.isObject()) {
            return;
        }
        // 忽略 WS 控制帧（READY / PONG）
        String type = root.path("type").asString("");
        if ("READY".equals(type) || "PONG".equals(type)) {
            return;
        }
        JsonNode eventNode = root.has("event") && root.path("event").isObject() ? root.path("event") : root;
        if (!eventNode.path("deviceId").isString()) {
            return;
        }
        UUID deviceId = UUID.fromString(eventNode.path("deviceId").asString());
        Instant ts = parseEventTimestamp(eventNode);
        Map<String, JsonNode> props = new LinkedHashMap<>();
        // 优先对齐服务端 RealtimeEventCodec 顶层 properties，同时向后兼容 payload.properties 结构
        JsonNode topProps = eventNode.path("properties");
        JsonNode propsNode = topProps.isObject() ? topProps : eventNode.path("payload").path("properties");
        if (propsNode.isObject()) {
            propsNode.properties().forEach(entry -> {
                JsonNode vj = entry.getValue().path("valueJson");
                props.put(entry.getKey(), vj.isString() ? ThingsLinkJson.readTree(vj.asString()) : entry.getValue());
            });
        }
        dispatcher.dispatch(new ThingsLinkInboundEvent.PropertyReportMessage(channel, deviceId, null, ts, props));
    }

    private static Instant parseEventTimestamp(JsonNode eventNode) {
        JsonNode occurredAt = eventNode.path("occurredAt");
        if (occurredAt.isString() && !occurredAt.asString().isBlank()) {
            return Instant.parse(occurredAt.asString().trim());
        }
        JsonNode recordedAt = eventNode.path("recordedAt");
        if (recordedAt.isString() && !recordedAt.asString().isBlank()) {
            return Instant.parse(recordedAt.asString().trim());
        }
        return Instant.now();
    }

    private void connectWithFreshTicket(boolean isRenewal) {
        if (!running.get()) {
            return;
        }
        boolean connected = false;
        synchronized (transportLock) {
            if (!running.get()) {
                return;
            }
            // 换票或重连前先取消全部旧定时任务，防止与 onClose/定时续签并发产生双连接泄漏
            cancelScheduledTasksLocked();
            String idempotencyKey = "rt-ticket:" + UuidV7Generator.generate();
            OpenRealtimeDtos.RealtimeTicketIssued issued = apiClient.realtime().issueTicket(idempotencyKey, ticketRequest);
            if (issued.protocol() == OpenRealtimeDtos.RealtimeTicketProtocol.WS) {
                openWebSocketLocked(issued);
            } else {
                openMqttLocked(issued);
            }
            scheduleRenewalLocked(issued.expiresAt());
            connected = true;
        }
        if (connected && isRenewal && resyncCallback != null) {
            try {
                resyncCallback.onResyncRequired(Instant.now());
            } catch (RuntimeException ex) {
                log.error("实时票据续签补拉回调失败: {}", ex.getMessage(), ex);
            }
        }
    }

    private void openWebSocketLocked(OpenRealtimeDtos.RealtimeTicketIssued issued) {
        closeActiveTransportLocked();
        String endpoint = resolveWebSocketEndpoint(issued.endpoint());
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(apiClient.config().connectTimeout())
                .build();
        AtomicBoolean intentionallyClosed = new AtomicBoolean(false);
        this.activeTransportIntentionallyClosed = intentionallyClosed;
        try {
            StringBuilder frameBuffer = new StringBuilder();
            int[] accumulatedBytes = new int[]{0};
            WebSocket ws = client.newWebSocketBuilder()
                    .subprotocols(WS_SUBPROTOCOL, issued.credential())
                    .buildAsync(URI.create(endpoint), new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            int chunkBytes = utf8ByteLength(data);
                            if (accumulatedBytes[0] + chunkBytes > MAX_WS_FRAME_BYTES) {
                                frameBuffer.setLength(0);
                                frameBuffer.trimToSize();
                                accumulatedBytes[0] = 0;
                                log.warn("公开实时 WebSocket 单帧超过 {} 字节上限，已清空缓冲并中止异常连接触发重建",
                                        MAX_WS_FRAME_BYTES);
                                webSocket.abort();
                                if (running.get() && !intentionallyClosed.get()) {
                                    scheduleReconnect(2_000L);
                                }
                                return null;
                            }
                            frameBuffer.append(data);
                            accumulatedBytes[0] += chunkBytes;
                            if (last) {
                                String full = frameBuffer.toString();
                                frameBuffer.setLength(0);
                                accumulatedBytes[0] = 0;
                                handleEventFrame(full, ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS);
                            }
                            webSocket.request(1);
                            return null;
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                            if (running.get() && !intentionallyClosed.get()) {
                                scheduleReconnect(2_000L);
                            }
                            return null;
                        }

                        @Override
                        public void onError(WebSocket webSocket, Throwable error) {
                            log.warn("公开实时 WebSocket 异常: {}", error.getMessage());
                            if (running.get() && !intentionallyClosed.get()) {
                                scheduleReconnect(2_000L);
                            }
                        }
                    }).join();
            this.wsHttpClient = client;
            this.activeWs = ws;
            sendWsPing(ws);
            long pingMs = Math.max(1_000L, wsPingInterval.toMillis());
            this.pingTask = scheduler.scheduleAtFixedRate(
                    () -> sendWsPing(ws), pingMs, pingMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            intentionallyClosed.set(true);
            client.close();
            throw ex;
        }
    }

    private void sendWsPing(WebSocket ws) {
        if (!running.get() || ws != this.activeWs) {
            return;
        }
        try {
            ws.sendText("{\"type\":\"PING\"}", true);
        } catch (RuntimeException ex) {
            log.warn("发送公开实时 WebSocket 心跳保活失败: {}", ex.getMessage());
        }
    }

    private void openMqttLocked(OpenRealtimeDtos.RealtimeTicketIssued issued) {
        closeActiveTransportLocked();
        MqttClient client = null;
        char[] password = issued.credential().toCharArray();
        AtomicBoolean intentionallyClosed = new AtomicBoolean(false);
        this.activeTransportIntentionallyClosed = intentionallyClosed;
        try {
            String brokerUri = resolveMqttBrokerUri(issued);
            String topic = issued.topic() != null && !issued.topic().isBlank()
                    ? issued.topic()
                    : ("tc/app/v1/" + issued.ticketId() + "/events");
            client = new MqttClient(brokerUri, issued.clientId(), new MemoryPersistence());
            client.setCallback(new MqttCallback() {
                @Override
                public void connectionLost(Throwable cause) {
                    if (running.get() && !intentionallyClosed.get()) {
                        scheduleReconnect(2_000L);
                    }
                }

                @Override
                public void messageArrived(String t, MqttMessage message) {
                    handleEventFrame(new String(message.getPayload(), StandardCharsets.UTF_8),
                            ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_MQTT);
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                }
            });
            MqttConnectOptions options = new MqttConnectOptions();
            options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
            options.setCleanSession(true);
            options.setAutomaticReconnect(false);
            options.setUserName(issued.username());
            options.setPassword(password);
            options.setHttpsHostnameVerificationEnabled(true);
            client.connect(options);
            client.subscribe(topic, 1);
            this.activeMqtt = client;
        } catch (MqttException ex) {
            closeMqttQuietly(client);
            throw new ThingsLinkException("实时票据 MQTT 连接失败: " + ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            closeMqttQuietly(client);
            throw ex;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private void scheduleRenewalLocked(Instant expiresAt) {
        if (!running.get() || expiresAt == null) {
            return;
        }
        cancelFuture(this.renewalTask);
        long delayMs = Math.max(5_000L, Duration.between(Instant.now(), expiresAt.minus(renewBeforeExpiry)).toMillis());
        try {
            this.renewalTask = scheduler.schedule(() -> {
                try {
                    connectWithFreshTicket(true);
                } catch (RuntimeException ex) {
                    log.error("实时票据自动续签失败，5 秒后重试: {}", ex.getMessage());
                    scheduleReconnect(5_000L);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // 客户端正在关闭，忽略迟到调度
        }
    }

    private void scheduleReconnect(long delayMs) {
        if (!running.get()) {
            return;
        }
        synchronized (transportLock) {
            if (!running.get()) {
                return;
            }
            if (this.reconnectTask != null && !this.reconnectTask.isDone()) {
                return;
            }
            try {
                this.reconnectTask = scheduler.schedule(() -> {
                    try {
                        connectWithFreshTicket(true);
                    } catch (RuntimeException ex) {
                        log.error("实时票据断线重建失败，5 秒后重试: {}", ex.getMessage());
                        scheduleReconnect(5_000L);
                    }
                }, delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // 客户端正在关闭，忽略迟到调度
            }
        }
    }

    private void cancelScheduledTasksLocked() {
        cancelFuture(this.renewalTask);
        this.renewalTask = null;
        cancelFuture(this.pingTask);
        this.pingTask = null;
        cancelFuture(this.reconnectTask);
        this.reconnectTask = null;
    }

    private void closeActiveTransportLocked() {
        this.activeTransportIntentionallyClosed.set(true);
        cancelFuture(this.pingTask);
        this.pingTask = null;

        WebSocket ws = this.activeWs;
        this.activeWs = null;
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "closing");
            } catch (RuntimeException ignored) {
                ws.abort();
            }
        }
        HttpClient hc = this.wsHttpClient;
        this.wsHttpClient = null;
        if (hc != null) {
            hc.close();
        }
        MqttClient mqtt = this.activeMqtt;
        this.activeMqtt = null;
        closeMqttQuietly(mqtt);
    }

    private static void closeMqttQuietly(MqttClient mqtt) {
        if (mqtt == null) {
            return;
        }
        try {
            if (mqtt.isConnected()) {
                mqtt.disconnect(1000);
            }
        } catch (MqttException ex) {
            try {
                mqtt.disconnectForcibly(500, 500, false);
            } catch (MqttException ignored) {
                // 静默强制断开，避免掩盖主清理流程
            }
        } catch (RuntimeException ignored) {
            // 静默处理异常状态
        }
        try {
            mqtt.close(true);
        } catch (MqttException | RuntimeException ignored) {
            // 静默强制释放底层 Paho 资源
        }
    }

    private static void cancelFuture(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private static int utf8ByteLength(CharSequence seq) {
        int bytes = 0;
        for (int i = 0; i < seq.length(); i++) {
            char c = seq.charAt(i);
            if (c <= 0x7F) {
                bytes += 1;
            } else if (c <= 0x7FF) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < seq.length() && Character.isLowSurrogate(seq.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    String resolveWebSocketEndpoint(String rawEndpoint) {
        if (rawEndpoint == null || rawEndpoint.isBlank()) {
            return toWsEndpoint(apiClient.config().baseUri(), "/api/open/v1/realtime/ws");
        }
        String trimmed = rawEndpoint.trim();
        if (trimmed.startsWith("/")) {
            return toWsEndpoint(apiClient.config().baseUri(), trimmed);
        }
        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd > 0 && schemeEnd + 3 < trimmed.length()) {
            String scheme = trimmed.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
            String remainder = trimmed.substring(schemeEnd + 3);
            if (!remainder.isBlank() && ("wss".equals(scheme) || "ws".equals(scheme))) {
                return scheme + "://" + remainder;
            }
        }
        throw new IllegalArgumentException("实时 WebSocket 端点地址非法: " + trimmed);
    }

    String resolveMqttBrokerUri(OpenRealtimeDtos.RealtimeTicketIssued issued) {
        String candidate = null;
        if (issued != null && issued.endpoint() != null && !issued.endpoint().isBlank()) {
            candidate = issued.endpoint().trim();
        } else if (this.mqttBrokerUri != null && !this.mqttBrokerUri.isBlank()) {
            candidate = this.mqttBrokerUri;
        } else {
            OpenRealtimeDtos.ApplicationMqttIdentity identity = apiClient.realtime().getApplicationMqttIdentity();
            if (identity != null && identity.brokerTls() != null && !identity.brokerTls().isBlank()) {
                candidate = identity.brokerTls().trim();
            } else if (identity != null && identity.brokerWss() != null && !identity.brokerWss().isBlank()) {
                candidate = identity.brokerWss().trim();
            }
        }
        if (candidate == null || candidate.isBlank()) {
            throw new IllegalStateException("实时票据未返回 MQTT Broker 地址，且项目 App MQTT 元数据中无可用接入地址");
        }
        return normalizeMqttBrokerUri(candidate, apiClient.config().allowInsecureLoopback());
    }

    private static String normalizeMqttBrokerUri(String rawUri, boolean allowInsecureLoopback) {
        int schemeEnd = rawUri.indexOf("://");
        if (schemeEnd <= 0 || schemeEnd + 3 >= rawUri.length()) {
            throw new IllegalArgumentException("实时票据 MQTT Broker 地址缺少合法协议与主机地址");
        }
        String scheme = rawUri.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String remainder = rawUri.substring(schemeEnd + 3);
        if (remainder.isBlank()) {
            throw new IllegalArgumentException("实时票据 MQTT Broker 地址缺少合法主机地址");
        }
        return switch (scheme) {
            case "ssl", "mqtts" -> "ssl://" + remainder;
            case "wss" -> "wss://" + remainder;
            case "tcp", "mqtt" -> {
                if (!allowInsecureLoopback || !isLoopbackRemainder(remainder)) {
                    throw new IllegalArgumentException("实时票据 MQTT 生产接入强制使用 ssl://、mqtts:// 或 wss:// 安全传输");
                }
                yield "tcp://" + remainder;
            }
            case "ws" -> {
                if (!allowInsecureLoopback || !isLoopbackRemainder(remainder)) {
                    throw new IllegalArgumentException("实时票据 MQTT 生产接入强制使用 ssl://、mqtts:// 或 wss:// 安全传输");
                }
                yield "ws://" + remainder;
            }
            default -> throw new IllegalArgumentException(
                    "实时票据 MQTT 不支持的传输协议: " + scheme + "://");
        };
    }

    private static boolean isLoopbackRemainder(String remainder) {
        try {
            URI parsed = URI.create("tcp://" + remainder);
            String host = parsed.getHost();
            return "localhost".equalsIgnoreCase(host)
                    || "127.0.0.1".equals(host)
                    || "::1".equals(host)
                    || "[::1]".equals(host);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String toWsEndpoint(URI baseUri, String relativePath) {
        String scheme = "https".equalsIgnoreCase(baseUri.getScheme()) ? "wss" : "ws";
        int port = baseUri.getPort();
        String authority = port > 0 ? (baseUri.getHost() + ":" + port) : baseUri.getHost();
        String path = relativePath.startsWith("/") ? relativePath : ("/" + relativePath);
        return scheme + "://" + authority + path;
    }

    /**
     * 停止自动续签与心跳保活并关闭实时通道。
     */
    @Override
    public void close() {
        running.set(false);
        synchronized (transportLock) {
            cancelScheduledTasksLocked();
            closeActiveTransportLocked();
        }
        scheduler.shutdownNow();
    }
}
