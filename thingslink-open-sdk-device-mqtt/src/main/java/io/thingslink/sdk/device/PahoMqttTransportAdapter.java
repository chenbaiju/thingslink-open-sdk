package io.thingslink.sdk.device;

import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于 Eclipse Paho MQTT 3.1.1 的生产级设备传输适配器。
 *
 * <p>默认强制 {@code ssl://}、{@code mqtts://} 或 {@code wss://} 且开启完整 TLS 主机名校验，
 * 并自动将标准 {@code mqtts://} 归一化为 Paho 兼容的 {@code ssl://}（测试明文模式下同步将
 * {@code mqtt://} 归一化为 {@code tcp://}）；所有上行发布强制 {@code qos=1}、{@code retained=false}；
 * 禁用 Paho 内置非守护重连定时器，统一由独立守护线程按指数退避调度断线重连并派发重连回调，
 * 彻底消除 Paho 1.2.5 {@code MQTT Reconnect:} 非守护线程泄漏与回调线程死锁风险。
 */
public final class PahoMqttTransportAdapter implements MqttTransportAdapter {

    private static final Logger log = LoggerFactory.getLogger(PahoMqttTransportAdapter.class);
    private static final long INITIAL_RECONNECT_DELAY_MS = 1_000L;
    private static final long MAX_RECONNECT_DELAY_MS = 32_000L;

    private final String brokerUri;
    private final ScheduledExecutorService reconnectExecutor;
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicInteger consecutiveReconnectFailures = new AtomicInteger(0);

    private volatile MqttClient client;
    private volatile char[] activePassword;
    private volatile char[] storedPassword;
    private volatile ScheduledFuture<?> pendingReconnectTask;

    private String savedUsername;
    private String savedClientId;
    private Duration savedConnectTimeout;
    private int savedKeepAliveSec;
    private Listener savedListener;

    /**
     * 构造 Paho MQTT 传输适配器。
     *
     * @param brokerUri              Broker 连接地址（支持 {@code ssl://}、{@code mqtts://} 或 {@code wss://}，如 {@code mqtts://api.thingslink.io:8883}）
     * @param allowInsecurePlainMqtt 测试用：是否允许明文 {@code tcp://}、{@code mqtt://} 或 {@code ws://}
     */
    public PahoMqttTransportAdapter(String brokerUri, boolean allowInsecurePlainMqtt) {
        this.brokerUri = normalizeBrokerUri(brokerUri, allowInsecurePlainMqtt);
        this.reconnectExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "thingslink-device-mqtt-reconnect");
            thread.setDaemon(true);
            return thread;
        });
    }

    String brokerUri() {
        return brokerUri;
    }

    static String normalizeBrokerUri(String brokerUri, boolean allowInsecurePlainMqtt) {
        if (brokerUri == null || brokerUri.isBlank()) {
            throw new IllegalArgumentException("brokerUri 不能为空");
        }
        String trimmed = brokerUri.trim();
        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd <= 0 || schemeEnd + 3 >= trimmed.length()) {
            throw new IllegalArgumentException("brokerUri 缺少合法协议与主机地址");
        }
        String scheme = trimmed.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String remainder = trimmed.substring(schemeEnd + 3);
        if (remainder.isBlank()) {
            throw new IllegalArgumentException("brokerUri 缺少合法主机地址");
        }
        return switch (scheme) {
            case "ssl", "mqtts" -> "ssl://" + remainder;
            case "wss" -> "wss://" + remainder;
            case "tcp", "mqtt" -> {
                if (!allowInsecurePlainMqtt) {
                    throw new IllegalArgumentException("设备 MQTT 生产接入强制使用 ssl://、mqtts:// 或 wss:// 安全传输");
                }
                yield "tcp://" + remainder;
            }
            case "ws" -> {
                if (!allowInsecurePlainMqtt) {
                    throw new IllegalArgumentException("设备 MQTT 生产接入强制使用 ssl://、mqtts:// 或 wss:// 安全传输");
                }
                yield "ws://" + remainder;
            }
            default -> throw new IllegalArgumentException(
                    "设备 MQTT 生产接入强制使用 ssl://、mqtts:// 或 wss:// 安全传输，不支持协议: " + scheme + "://");
        };
    }

    @Override
    public void connect(
            String username,
            char[] password,
            String clientId,
            Duration connectTimeout,
            int keepAliveSec,
            Listener listener) {
        Objects.requireNonNull(listener, "listener 不能为空");
        Objects.requireNonNull(password, "password 不能为空");
        Objects.requireNonNull(connectTimeout, "connectTimeout 不能为空");
        synchronized (lifecycleLock) {
            if (closed.get()) {
                throw new IllegalStateException("设备 MQTT 传输适配器已关闭，无法重新连接");
            }
            cancelPendingReconnectLocked();
            MqttClient previous = this.client;
            this.client = null;
            closeQuietly(previous);
            clearActivePasswordLocked(this.activePassword);
            clearStoredPasswordLocked();

            char[] savedPass = Arrays.copyOf(password, password.length);
            this.savedUsername = username;
            this.storedPassword = savedPass;
            this.savedClientId = clientId;
            this.savedConnectTimeout = connectTimeout;
            this.savedKeepAliveSec = keepAliveSec;
            this.savedListener = listener;
            this.consecutiveReconnectFailures.set(0);

            try {
                openClientLocked(username, savedPass, clientId, connectTimeout, keepAliveSec, listener);
            } catch (RuntimeException ex) {
                clearStoredPasswordLocked();
                throw ex;
            }
        }
    }

    private void openClientLocked(
            String username,
            char[] passwordSource,
            String clientId,
            Duration connectTimeout,
            int keepAliveSec,
            Listener listener) {
        MqttClient mqttClient = null;
        char[] passwordCopy = Arrays.copyOf(passwordSource, passwordSource.length);
        try {
            mqttClient = new MqttClient(brokerUri, clientId, new MemoryPersistence());
            final MqttClient boundClient = mqttClient;
            mqttClient.setCallback(new MqttCallback() {
                @Override
                public void connectionLost(Throwable cause) {
                    boolean active;
                    synchronized (lifecycleLock) {
                        active = !closed.get() && client == boundClient;
                    }
                    if (!active) {
                        return;
                    }
                    try {
                        listener.onDisconnected(cause);
                    } catch (RuntimeException ex) {
                        log.warn("设备 MQTT 断连回调执行异常: {}", ex.getMessage());
                    }
                    synchronized (lifecycleLock) {
                        if (!closed.get() && client == boundClient) {
                            scheduleReconnectLocked();
                        }
                    }
                }

                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    listener.onMessage(topic, message.getPayload());
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                }
            });

            MqttConnectOptions options = new MqttConnectOptions();
            options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
            options.setCleanSession(true);
            // 显式关闭 Paho 内置自动重连，彻底杜绝其创建永不停止的非守护 MQTT Reconnect Timer 线程
            options.setAutomaticReconnect(false);
            options.setConnectionTimeout((int) Math.max(1, connectTimeout.toSeconds()));
            options.setKeepAliveInterval(keepAliveSec);
            options.setUserName(username);
            options.setPassword(passwordCopy);
            options.setHttpsHostnameVerificationEnabled(true);

            // 必须在 connect 之前绑定客户端引用，防止建连期间 requireClient 看到空引用
            this.client = mqttClient;
            this.activePassword = passwordCopy;
            mqttClient.connect(options);
        } catch (MqttException ex) {
            this.client = null;
            clearActivePasswordLocked(passwordCopy);
            closeQuietly(mqttClient);
            throw new IllegalStateException("连接 ThingsLink 设备 MQTT Broker 失败: " + ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            this.client = null;
            clearActivePasswordLocked(passwordCopy);
            closeQuietly(mqttClient);
            throw ex;
        }
    }

    private void scheduleReconnectLocked() {
        if (closed.get()) {
            return;
        }
        if (pendingReconnectTask != null && !pendingReconnectTask.isDone()) {
            return;
        }
        long delayMs = computeReconnectDelayMs();
        try {
            pendingReconnectTask = reconnectExecutor.schedule(this::runReconnectTask, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // 适配器已进入关闭流程，忽略迟到的重连调度
        }
    }

    private void runReconnectTask() {
        Listener callbackToNotify = null;
        synchronized (lifecycleLock) {
            this.pendingReconnectTask = null;
            if (closed.get() || isConnected() || this.storedPassword == null || this.savedListener == null) {
                return;
            }
            MqttClient staleClient = this.client;
            this.client = null;
            closeQuietly(staleClient);
            clearActivePasswordLocked(this.activePassword);
            try {
                openClientLocked(
                        this.savedUsername,
                        this.storedPassword,
                        this.savedClientId,
                        this.savedConnectTimeout,
                        this.savedKeepAliveSec,
                        this.savedListener);
                if (closed.get()) {
                    MqttClient created = this.client;
                    this.client = null;
                    closeQuietly(created);
                    clearActivePasswordLocked(this.activePassword);
                    return;
                }
                this.consecutiveReconnectFailures.set(0);
                callbackToNotify = this.savedListener;
            } catch (RuntimeException ex) {
                int failures = this.consecutiveReconnectFailures.incrementAndGet();
                long nextDelayMs = computeReconnectDelayMs();
                log.warn("设备 MQTT 守护线程重连失败（第 {} 次），{} ms 后重试: {}", failures, nextDelayMs, ex.getMessage());
                scheduleReconnectLocked();
            }
        }
        if (callbackToNotify != null && !closed.get()) {
            try {
                callbackToNotify.onConnected(true);
            } catch (RuntimeException ex) {
                log.warn("设备 MQTT 重连回调执行异常: {}", ex.getMessage());
            }
        }
    }

    private long computeReconnectDelayMs() {
        int shift = Math.min(5, Math.max(0, consecutiveReconnectFailures.get()));
        return Math.min(MAX_RECONNECT_DELAY_MS, INITIAL_RECONNECT_DELAY_MS * (1L << shift));
    }

    @Override
    public void subscribeQos1(String topicFilter) {
        MqttClient active = requireClient();
        try {
            active.subscribe(topicFilter, 1);
        } catch (MqttException ex) {
            throw new IllegalStateException("订阅设备下行主题失败 [" + topicFilter + "]: " + ex.getMessage(), ex);
        }
    }

    @Override
    public void publishQos1(String topic, byte[] payload) {
        MqttClient active = requireClient();
        try {
            MqttMessage msg = new MqttMessage(payload);
            msg.setQos(1);
            msg.setRetained(false);
            active.publish(topic, msg);
        } catch (MqttException ex) {
            throw new IllegalStateException("发布 MQTT 上行消息失败 [" + topic + "]: " + ex.getMessage(), ex);
        }
    }

    @Override
    public boolean isConnected() {
        MqttClient active = this.client;
        return active != null && active.isConnected();
    }

    @Override
    public void close() {
        closed.set(true);
        synchronized (lifecycleLock) {
            cancelPendingReconnectLocked();
            MqttClient active = this.client;
            this.client = null;
            closeQuietly(active);
            clearActivePasswordLocked(this.activePassword);
            clearStoredPasswordLocked();
        }
        reconnectExecutor.shutdownNow();
    }

    private void cancelPendingReconnectLocked() {
        ScheduledFuture<?> task = this.pendingReconnectTask;
        this.pendingReconnectTask = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    private void clearActivePasswordLocked(char[] candidate) {
        char[] current = this.activePassword;
        this.activePassword = null;
        if (current != null) {
            Arrays.fill(current, '\0');
        }
        if (candidate != null && candidate != current) {
            Arrays.fill(candidate, '\0');
        }
    }

    private void clearStoredPasswordLocked() {
        char[] stored = this.storedPassword;
        this.storedPassword = null;
        if (stored != null) {
            Arrays.fill(stored, '\0');
        }
    }

    private static void closeQuietly(MqttClient target) {
        if (target == null) {
            return;
        }
        try {
            if (target.isConnected()) {
                target.disconnect(2000);
            }
        } catch (MqttException ex) {
            try {
                target.disconnectForcibly(500, 500, false);
            } catch (MqttException ignored) {
                // 静默强制断开，避免掩盖主清理流程
            }
        } catch (RuntimeException ignored) {
            // 静默处理异常状态
        }
        try {
            target.close(true);
        } catch (MqttException | RuntimeException ignored) {
            // 静默强制关闭底层 Paho 资源
        }
    }

    private MqttClient requireClient() {
        MqttClient active = this.client;
        if (active == null) {
            throw new IllegalStateException("设备 MQTT 客户端尚未连接");
        }
        return active;
    }
}
