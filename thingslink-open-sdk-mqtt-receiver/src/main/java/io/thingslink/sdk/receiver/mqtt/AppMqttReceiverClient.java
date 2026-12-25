package io.thingslink.sdk.receiver.mqtt;

import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.exception.ThingsLinkApiException;
import io.thingslink.sdk.core.exception.ThingsLinkException;
import io.thingslink.sdk.openapi.error.ThingsLinkErrorCodes;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 业务端项目级 App MQTT（{@code ProjectMqttView}）实时上报接收客户端。
 *
 * <p>无需配置公网域名或 HTTPS Webhook 回调地址，开发机与内网服务即可主动连入 ThingsLink
 * 独立应用 EMQX Broker，实时接收 {@code ATTRIBUTES}、{@code EVENT}、{@code COMMAND_REPLY}、
 * {@code DATA}、{@code ALARM}、{@code ONLINE} 全部 6 大消息族。支持 API Key 即刻引导、延迟引导及
 * 密钥轮换后的受控凭据刷新与平滑重连。
 */
public final class AppMqttReceiverClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AppMqttReceiverClient.class);
    private static final long INITIAL_RECONNECT_DELAY_MS = 1_000L;
    private static final long MAX_RECONNECT_DELAY_MS = 60_000L;

    private final ThingsLinkClient apiClient;
    private final boolean autoInitialize;
    private final String brokerOverride;
    private final boolean allowInsecurePlainMqtt;
    private final boolean customTopicFilters;
    private final ThingsLinkEventDispatcher dispatcher;
    private final ResyncCallback resyncCallback;
    private final Duration connectTimeout;
    private final int keepAliveSeconds;

    private final Object lifecycleLock = new Object();
    private final ScheduledExecutorService workerExecutor;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<Instant> lastDisconnectedAt = new AtomicReference<>();
    private final AtomicInteger consecutiveReconnectFailures = new AtomicInteger(0);

    private volatile String brokerUri;
    private volatile UUID viewKey;
    private volatile String username;
    private volatile char[] password;
    private volatile char[] activeConnectPassword;
    private volatile List<String> topicFilters;
    private volatile ScheduledFuture<?> pendingReconnectTask;
    private volatile MqttClient mqttClient;

    private AppMqttReceiverClient(Builder builder) {
        this.apiClient = builder.apiClient;
        this.autoInitialize = builder.autoInitialize;
        this.allowInsecurePlainMqtt = builder.allowInsecurePlainMqtt;
        this.brokerOverride = (builder.brokerOverride != null && !builder.brokerOverride.isBlank())
                ? validateBrokerUri(builder.brokerOverride, this.allowInsecurePlainMqtt)
                : null;
        this.dispatcher = Objects.requireNonNull(builder.dispatcher, "事件分发器不能为空");
        this.resyncCallback = builder.resyncCallback;
        this.connectTimeout = builder.connectTimeout;
        this.keepAliveSeconds = builder.keepAliveSeconds;
        this.workerExecutor = createWorkerExecutor();

        if (builder.lazyBootstrap) {
            Objects.requireNonNull(this.apiClient, "延迟引导模式必须提供 ThingsLinkClient");
            this.customTopicFilters = false;
            this.topicFilters = List.of();
        } else {
            this.brokerUri = validateBrokerUri(builder.brokerUri, builder.allowInsecurePlainMqtt);
            this.viewKey = Objects.requireNonNull(builder.viewKey, "viewKey 不能为空");
            this.username = builder.username != null && !builder.username.isBlank()
                    ? builder.username.trim()
                    : (ProjectMqttViewTopicBuilder.VIEW_PREFIX + builder.viewKey);
            if (builder.password == null || builder.password.isEmpty()) {
                throw new IllegalArgumentException("App MQTT 订阅密码不能为空");
            }
            this.password = builder.password.toCharArray();
            this.customTopicFilters = !builder.topicFilters.isEmpty();
            this.topicFilters = this.customTopicFilters
                    ? List.copyOf(builder.topicFilters)
                    : List.of(ProjectMqttViewTopicBuilder.projectAllEventsFilter(this.viewKey));
        }
    }

    /**
     * 使用纯 API Key 引导自动拉取项目 App MQTT View 凭据并构造接收客户端。
     *
     * <p>若项目尚未初始化 App MQTT View 且 {@code autoInitialize} 为 true，则自动执行一次幂等初始化；
     * 客户端同时保留引导参数，支持后续调用 {@link #refreshCredentialsAndReconnect()} 完成密钥轮换自愈。
     *
     * @param client                 已认证的北向 API Key 客户端
     * @param dispatcher             统一事件分发器
     * @param autoInitialize         未初始化时是否自动调用初始化端点
     * @param brokerOverride         可选手动覆盖 Broker 地址（服务端未返回地址时必填）
     * @param allowInsecurePlainMqtt 是否允许本机测试明文 {@code tcp://}
     * @param resyncCallback         断线重连补拉回调（可空）
     * @return 可启动的 App MQTT 接收客户端
     */
    public static AppMqttReceiverClient fromApiKeyClient(
            ThingsLinkClient client,
            ThingsLinkEventDispatcher dispatcher,
            boolean autoInitialize,
            String brokerOverride,
            boolean allowInsecurePlainMqtt,
            ResyncCallback resyncCallback) {
        Objects.requireNonNull(client, "ThingsLinkClient 不能为空");
        Objects.requireNonNull(dispatcher, "事件分发器不能为空");
        OpenRealtimeDtos.ApplicationMqttCredentials creds = fetchCredentialsFromApi(client, autoInitialize);
        OpenRealtimeDtos.ApplicationMqttIdentity identity = creds.identity();
        String uri = resolveBrokerUri(identity, brokerOverride);
        return builder()
                .apiBootstrap(client, autoInitialize, brokerOverride, false)
                .brokerUri(uri)
                .allowInsecurePlainMqtt(allowInsecurePlainMqtt)
                .viewKey(identity.viewKey())
                .username(creds.projectViewKey())
                .password(creds.projectViewSecret())
                .dispatcher(dispatcher)
                .resyncCallback(resyncCallback)
                .build();
    }

    /**
     * 使用纯 API Key 创建延迟引导的 App MQTT 接收客户端。
     *
     * <p>构造期间不发起任何网络请求，直到首次调用 {@link #start()} 或 {@link #refreshCredentialsAndReconnect()}
     * 时才拉取或自动初始化项目订阅凭据，避免远端短暂抖动在 Spring Bean 装配阶段拖垮宿主应用启动。
     *
     * @param client                 已认证的北向 API Key 客户端
     * @param dispatcher             统一事件分发器
     * @param autoInitialize         未初始化时是否自动调用初始化端点
     * @param brokerOverride         可选手动覆盖 Broker 地址
     * @param allowInsecurePlainMqtt 是否允许本机测试明文 {@code tcp://}
     * @param resyncCallback         断线重连补拉回调（可空）
     * @return 延迟引导的 App MQTT 接收客户端
     */
    public static AppMqttReceiverClient lazyFromApiKeyClient(
            ThingsLinkClient client,
            ThingsLinkEventDispatcher dispatcher,
            boolean autoInitialize,
            String brokerOverride,
            boolean allowInsecurePlainMqtt,
            ResyncCallback resyncCallback) {
        Objects.requireNonNull(client, "ThingsLinkClient 不能为空");
        Objects.requireNonNull(dispatcher, "事件分发器不能为空");
        return builder()
                .apiBootstrap(client, autoInitialize, brokerOverride, true)
                .allowInsecurePlainMqtt(allowInsecurePlainMqtt)
                .dispatcher(dispatcher)
                .resyncCallback(resyncCallback)
                .build();
    }

    /**
     * 创建流式构建器。
     *
     * @return 构建器实例
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 连接独立应用 EMQX Broker 并订阅目标主题过滤器（QoS 1，cleanSession=true）。
     *
     * <p>首次连接在调用线程上执行一次订阅；后续自动重连统一交由后台守护线程异步重订阅并触发补拉回调，
     * 杜绝 Paho 回调线程死锁与首次重复订阅。
     */
    public void start() {
        synchronized (lifecycleLock) {
            if (closed.get()) {
                throw new IllegalStateException("App MQTT 接收客户端已关闭，无法重复启动");
            }
            if (started.get()) {
                return;
            }
            if (this.password == null) {
                OpenRealtimeDtos.ApplicationMqttCredentials creds = fetchCredentialsFromApi(apiClient, autoInitialize);
                applyCredentialsLocked(creds);
            }
            connectAndSubscribeLocked();
            started.set(true);
            log.info("App MQTT 实时接收已就绪 [broker={}, filters={}]", brokerUri, topicFilters.size());
        }
    }

    /**
     * 重新从北向开放 API 拉取最新 App MQTT 订阅凭据，擦除旧密码并在已启动状态下平滑重建连接与触发补拉。
     *
     * <p>适用于项目订阅密钥轮换后的主动自愈；仅支持通过 {@link #fromApiKeyClient} 或
     * {@link #lazyFromApiKeyClient} 构造的客户端。
     */
    public void refreshCredentialsAndReconnect() {
        if (apiClient == null) {
            throw new IllegalStateException("仅 API Key 引导模式创建的 App MQTT 客户端支持凭据刷新");
        }
        boolean shouldResync = false;
        Instant resyncSince = null;
        synchronized (lifecycleLock) {
            if (closed.get()) {
                throw new IllegalStateException("App MQTT 接收客户端已关闭，无法刷新凭据");
            }
            cancelPendingReconnectLocked();
            OpenRealtimeDtos.ApplicationMqttCredentials creds = fetchCredentialsFromApi(apiClient, autoInitialize);
            applyCredentialsLocked(creds);
            consecutiveReconnectFailures.set(0);
            if (started.get()) {
                disconnectCurrentClientLocked();
                connectAndSubscribeLocked();
                shouldResync = true;
                Instant recorded = lastDisconnectedAt.getAndSet(null);
                resyncSince = recorded != null ? recorded : Instant.now();
                log.info("App MQTT 凭据刷新并平滑重连完成 [broker={}, filters={}]", brokerUri, topicFilters.size());
            } else {
                log.info("App MQTT 凭据已刷新 [broker={}, filters={}]", brokerUri, topicFilters.size());
            }
        }
        if (shouldResync && resyncCallback != null) {
            try {
                resyncCallback.onResyncRequired(resyncSince);
            } catch (RuntimeException failure) {
                log.error("凭据刷新重连后补拉回调执行失败: {}", failure.getMessage(), failure);
            }
        }
    }

    /**
     * 处理收到的单条 App MQTT 帧并分发至统一监听器（同时供单元测试直接驱动）。
     *
     * @param topic   入站主题
     * @param payload UTF-8 原始字节载荷
     */
    public void handleIncomingMessage(String topic, byte[] payload) {
        try {
            ProjectMqttViewFrameDecoder.decode(topic, payload).ifPresent(dispatcher::dispatch);
        } catch (RuntimeException ex) {
            log.warn("解码 App MQTT 帧失败 [topic={}]: {}", topic, ex.getMessage());
        }
    }

    /**
     * 判断当前 App MQTT 会话是否处于已连接状态。
     *
     * @return 已连接返回 true
     */
    public boolean isConnected() {
        MqttClient client = this.mqttClient;
        return client != null && client.isConnected();
    }

    /**
     * 获取当前配置的订阅主题过滤器列表。
     *
     * @return 不可变主题过滤器列表
     */
    public List<String> topicFilters() {
        return topicFilters;
    }

    UUID currentViewKey() {
        return viewKey;
    }

    String currentUsername() {
        return username;
    }

    String currentBrokerUri() {
        return brokerUri;
    }

    boolean hasPasswordMatching(String candidate) {
        if (candidate == null) {
            return false;
        }
        synchronized (lifecycleLock) {
            if (this.password == null) {
                return false;
            }
            byte[] actual = new String(this.password).getBytes(StandardCharsets.UTF_8);
            byte[] expected = candidate.getBytes(StandardCharsets.UTF_8);
            try {
                return MessageDigest.isEqual(actual, expected);
            } finally {
                Arrays.fill(actual, (byte) 0);
                Arrays.fill(expected, (byte) 0);
            }
        }
    }

    private void connectAndSubscribeLocked() {
        String clientId = "tl-sdk-view-" + UuidV7Generator.generate();
        MqttClient client = null;
        char[] passwordCopy = Arrays.copyOf(this.password, this.password.length);
        try {
            client = new MqttClient(brokerUri, clientId, new MemoryPersistence());
            final MqttClient boundClient = client;
            client.setCallback(new MqttCallback() {
                @Override
                public void connectionLost(Throwable cause) {
                    boolean shouldReconnect;
                    synchronized (lifecycleLock) {
                        shouldReconnect = !closed.get() && started.get() && mqttClient == boundClient;
                        if (shouldReconnect) {
                            lastDisconnectedAt.compareAndSet(null, Instant.now());
                            scheduleReconnectLocked(computeReconnectDelayMs());
                        }
                    }
                    if (shouldReconnect) {
                        log.warn("App MQTT 连接已断开，已调度后台守护线程重连: {}",
                                cause != null ? cause.getMessage() : "unknown");
                    }
                }

                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    handleIncomingMessage(topic, message.getPayload());
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                    // 仅订阅消费，不主动发布业务上行
                }
            });

            MqttConnectOptions options = new MqttConnectOptions();
            options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
            options.setCleanSession(true);
            // 显式关闭 Paho 内置自动重连，彻底杜绝其泄漏非守护 MQTT Reconnect Timer 线程
            options.setAutomaticReconnect(false);
            options.setConnectionTimeout((int) Math.max(1, connectTimeout.toSeconds()));
            options.setKeepAliveInterval(keepAliveSeconds);
            options.setUserName(username);
            options.setPassword(passwordCopy);
            options.setHttpsHostnameVerificationEnabled(true);

            this.mqttClient = client;
            this.activeConnectPassword = passwordCopy;
            client.connect(options);
            if (closed.get()) {
                this.mqttClient = null;
                clearActiveConnectPasswordLocked(passwordCopy);
                closeClientQuietly(client);
                return;
            }
            subscribeAll(client);
        } catch (MqttException ex) {
            this.mqttClient = null;
            clearActiveConnectPasswordLocked(passwordCopy);
            closeClientQuietly(client);
            throw new ThingsLinkException("连接 ThingsLink App MQTT Broker 失败: " + ex.getMessage(), ex);
        } catch (RuntimeException ex) {
            this.mqttClient = null;
            clearActiveConnectPasswordLocked(passwordCopy);
            closeClientQuietly(client);
            throw ex;
        }
    }

    private void scheduleReconnectLocked(long delayMs) {
        if (closed.get() || !started.get()) {
            return;
        }
        if (pendingReconnectTask != null && !pendingReconnectTask.isDone()) {
            return;
        }
        try {
            pendingReconnectTask = workerExecutor.schedule(this::runReconnectTask, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // 客户端已进入关闭流程
        }
    }

    private void runReconnectTask() {
        boolean shouldResync = false;
        Instant resyncSince = null;
        synchronized (lifecycleLock) {
            this.pendingReconnectTask = null;
            if (closed.get() || !started.get() || isConnected()) {
                return;
            }
            disconnectCurrentClientLocked();
            try {
                connectAndSubscribeLocked();
                consecutiveReconnectFailures.set(0);
                Instant recorded = lastDisconnectedAt.getAndSet(null);
                resyncSince = recorded != null ? recorded : Instant.now();
                shouldResync = true;
                log.info("App MQTT 后台守护线程重连成功 [broker={}, filters={}]", brokerUri, topicFilters.size());
            } catch (RuntimeException firstFailure) {
                int failures = consecutiveReconnectFailures.incrementAndGet();
                boolean shouldRefresh = apiClient != null
                        && (isAuthenticationFailure(firstFailure) || failures >= 2);
                if (shouldRefresh) {
                    log.warn("App MQTT 重连失败（第 {} 次，原因={}），立即拉取最新轮换凭据重试",
                            failures, firstFailure.getMessage());
                    try {
                        OpenRealtimeDtos.ApplicationMqttCredentials creds =
                                fetchCredentialsFromApi(apiClient, autoInitialize);
                        applyCredentialsLocked(creds);
                        disconnectCurrentClientLocked();
                        connectAndSubscribeLocked();
                        consecutiveReconnectFailures.set(0);
                        Instant recorded = lastDisconnectedAt.getAndSet(null);
                        resyncSince = recorded != null ? recorded : Instant.now();
                        shouldResync = true;
                        log.info("App MQTT 凭据自动刷新并重连成功 [broker={}, filters={}]",
                                brokerUri, topicFilters.size());
                    } catch (RuntimeException refreshFailure) {
                        long nextDelayMs = computeReconnectDelayMs();
                        log.warn("后台刷新 App MQTT 凭据并重连失败（第 {} 次），{} ms 后重试: {}",
                                failures, nextDelayMs, refreshFailure.getMessage());
                        scheduleReconnectLocked(nextDelayMs);
                    }
                } else {
                    long nextDelayMs = computeReconnectDelayMs();
                    log.warn("App MQTT 后台重连失败（第 {} 次），{} ms 后重试: {}",
                            failures, nextDelayMs, firstFailure.getMessage());
                    scheduleReconnectLocked(nextDelayMs);
                }
            }
        }
        if (shouldResync && !closed.get() && resyncCallback != null) {
            try {
                resyncCallback.onResyncRequired(resyncSince);
            } catch (RuntimeException failure) {
                log.error("断线重连后补拉回调执行失败: {}", failure.getMessage(), failure);
            }
        }
    }

    private long computeReconnectDelayMs() {
        int shift = Math.min(6, Math.max(0, consecutiveReconnectFailures.get()));
        return Math.min(MAX_RECONNECT_DELAY_MS, INITIAL_RECONNECT_DELAY_MS * (1L << shift));
    }

    private static boolean isAuthenticationFailure(Throwable cause) {
        Throwable cursor = cause;
        while (cursor != null) {
            if (cursor instanceof MqttException mqttEx) {
                int code = mqttEx.getReasonCode();
                if (code == MqttException.REASON_CODE_FAILED_AUTHENTICATION
                        || code == MqttException.REASON_CODE_NOT_AUTHORIZED
                        || code == MqttException.REASON_CODE_INVALID_CLIENT_ID) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void applyCredentialsLocked(OpenRealtimeDtos.ApplicationMqttCredentials creds) {
        OpenRealtimeDtos.ApplicationMqttIdentity identity = Objects.requireNonNull(
                creds.identity(), "服务端返回的 App MQTT 身份对象不能为空");
        String resolvedUri = validateBrokerUri(resolveBrokerUri(identity, brokerOverride), allowInsecurePlainMqtt);
        UUID resolvedViewKey = Objects.requireNonNull(identity.viewKey(), "服务端返回的 viewKey 不能为空");
        String resolvedUser = creds.projectViewKey() != null && !creds.projectViewKey().isBlank()
                ? creds.projectViewKey().trim()
                : (ProjectMqttViewTopicBuilder.VIEW_PREFIX + resolvedViewKey);
        if (creds.projectViewSecret() == null || creds.projectViewSecret().isEmpty()) {
            throw new IllegalStateException("服务端返回的 App MQTT 订阅密码不能为空");
        }
        char[] newPassword = creds.projectViewSecret().toCharArray();
        char[] oldPassword = this.password;
        this.brokerUri = resolvedUri;
        this.viewKey = resolvedViewKey;
        this.username = resolvedUser;
        this.password = newPassword;
        if (!customTopicFilters) {
            this.topicFilters = List.of(ProjectMqttViewTopicBuilder.projectAllEventsFilter(resolvedViewKey));
        }
        if (oldPassword != null) {
            Arrays.fill(oldPassword, '\0');
        }
    }

    private static OpenRealtimeDtos.ApplicationMqttCredentials fetchCredentialsFromApi(
            ThingsLinkClient client,
            boolean autoInitialize) {
        try {
            return client.realtime().getApplicationMqttCredentials();
        } catch (ThingsLinkApiException notFound) {
            if (autoInitialize && (notFound.httpStatus() == 404
                    || notFound.errorCode() == ThingsLinkErrorCodes.RESOURCE_NOT_FOUND)) {
                UUID operationId = UuidV7Generator.generate();
                client.realtime().initializeApplicationMqtt("init-app-mqtt:" + operationId, operationId);
                return client.realtime().getApplicationMqttCredentials();
            }
            throw notFound;
        }
    }

    private static String resolveBrokerUri(OpenRealtimeDtos.ApplicationMqttIdentity identity, String brokerOverride) {
        if (brokerOverride != null && !brokerOverride.isBlank()) {
            return brokerOverride.trim();
        }
        if (identity != null && identity.brokerTls() != null && !identity.brokerTls().isBlank()) {
            return identity.brokerTls().trim();
        }
        if (identity != null && identity.brokerWss() != null && !identity.brokerWss().isBlank()) {
            return identity.brokerWss().trim();
        }
        return null;
    }

    private void subscribeAll(MqttClient client) {
        List<String> currentFilters = this.topicFilters;
        if (currentFilters == null || currentFilters.isEmpty()) {
            return;
        }
        try {
            String[] filters = currentFilters.toArray(String[]::new);
            int[] qos = new int[filters.length];
            Arrays.fill(qos, 1);
            client.subscribe(filters, qos);
        } catch (MqttException ex) {
            log.error("订阅 App MQTT 主题失败: {}", ex.getMessage(), ex);
        }
    }

    private void disconnectCurrentClientLocked() {
        MqttClient client = this.mqttClient;
        this.mqttClient = null;
        closeClientQuietly(client);
        clearActiveConnectPasswordLocked(this.activeConnectPassword);
    }

    private void clearActiveConnectPasswordLocked(char[] candidate) {
        char[] current = this.activeConnectPassword;
        this.activeConnectPassword = null;
        if (current != null) {
            Arrays.fill(current, '\0');
        }
        if (candidate != null && candidate != current) {
            Arrays.fill(candidate, '\0');
        }
    }

    private void cancelPendingReconnectLocked() {
        ScheduledFuture<?> task = this.pendingReconnectTask;
        this.pendingReconnectTask = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    private static void closeClientQuietly(MqttClient client) {
        if (client == null) {
            return;
        }
        try {
            if (client.isConnected()) {
                client.disconnect(2000);
            }
        } catch (MqttException ex) {
            try {
                client.disconnectForcibly(500, 500, false);
            } catch (MqttException ignored) {
                // 静默强制断开，避免掩盖主清理流程
            }
        } catch (RuntimeException ignored) {
            // 静默处理异常状态
        }
        try {
            client.close(true);
        } catch (MqttException | RuntimeException ignored) {
            // 静默强制释放底层 Paho 线程池与连接资源
        }
    }

    private static ScheduledExecutorService createWorkerExecutor() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "thingslink-app-mqtt-worker");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 断开连接、释放后台守护线程与客户端资源并擦除内存中的订阅密码。
     */
    @Override
    public void close() {
        closed.set(true);
        started.set(false);
        synchronized (lifecycleLock) {
            cancelPendingReconnectLocked();
            disconnectCurrentClientLocked();
            char[] stored = this.password;
            this.password = null;
            if (stored != null) {
                Arrays.fill(stored, '\0');
            }
        }
        workerExecutor.shutdownNow();
    }

    private static String validateBrokerUri(String uri, boolean allowInsecurePlainMqtt) {
        if (uri == null || uri.isBlank()) {
            throw new IllegalArgumentException("App MQTT Broker 地址不能为空");
        }
        String trimmed = uri.trim();
        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd <= 0 || schemeEnd + 3 >= trimmed.length()) {
            throw new IllegalArgumentException("App MQTT Broker 地址缺少合法协议与主机地址");
        }
        String scheme = trimmed.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String remainder = trimmed.substring(schemeEnd + 3);
        if (remainder.isBlank()) {
            throw new IllegalArgumentException("App MQTT Broker 地址缺少合法主机地址");
        }
        return switch (scheme) {
            case "ssl", "mqtts" -> "ssl://" + remainder;
            case "wss" -> "wss://" + remainder;
            case "tcp", "mqtt" -> {
                if (!allowInsecurePlainMqtt) {
                    throw new IllegalArgumentException("生产环境 App MQTT 强制使用 ssl://、mqtts:// 或 wss:// 安全传输");
                }
                yield "tcp://" + remainder;
            }
            case "ws" -> {
                if (!allowInsecurePlainMqtt) {
                    throw new IllegalArgumentException("生产环境 App MQTT 强制使用 ssl://、mqtts:// 或 wss:// 安全传输");
                }
                yield "ws://" + remainder;
            }
            default -> throw new IllegalArgumentException(
                    "生产环境 App MQTT 强制使用 ssl://、mqtts:// 或 wss:// 安全传输，不支持协议: " + scheme + "://");
        };
    }

    /**
     * {@link AppMqttReceiverClient} 流式构建器。
     */
    public static final class Builder {
        private ThingsLinkClient apiClient;
        private boolean autoInitialize = true;
        private String brokerOverride;
        private boolean lazyBootstrap = false;
        private String brokerUri;
        private boolean allowInsecurePlainMqtt = false;
        private UUID viewKey;
        private String username;
        private String password;
        private final List<String> topicFilters = new ArrayList<>();
        private ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        private ResyncCallback resyncCallback;
        private Duration connectTimeout = Duration.ofSeconds(10);
        private int keepAliveSeconds = 45;

        private Builder() {
        }

        private Builder apiBootstrap(
                ThingsLinkClient apiClient,
                boolean autoInitialize,
                String brokerOverride,
                boolean lazyBootstrap) {
            this.apiClient = apiClient;
            this.autoInitialize = autoInitialize;
            this.brokerOverride = brokerOverride;
            this.lazyBootstrap = lazyBootstrap;
            return this;
        }

        /**
         * 设置应用 EMQX Broker 地址（支持 {@code ssl://}、{@code mqtts://} 或 {@code wss://}，自动将 {@code mqtts://} 归一化为 {@code ssl://}）。
         *
         * @param brokerUri Broker 地址
         * @return 当前构建器
         */
        public Builder brokerUri(String brokerUri) {
            this.brokerUri = brokerUri;
            return this;
        }

        /**
         * 是否允许本地测试明文 {@code tcp://}、{@code mqtt://} 或 {@code ws://}。
         *
         * @param allow 是否允许
         * @return 当前构建器
         */
        public Builder allowInsecurePlainMqtt(boolean allow) {
            this.allowInsecurePlainMqtt = allow;
            return this;
        }

        /**
         * 设置项目订阅视图 {@code viewKey}。
         *
         * @param viewKey 视图 UUID
         * @return 当前构建器
         */
        public Builder viewKey(UUID viewKey) {
            this.viewKey = viewKey;
            return this;
        }

        /**
         * 设置应用 MQTT 专用用户名（默认自动推导为 {@code tl-view-v1:<viewKey>}）。
         *
         * @param username 用户名
         * @return 当前构建器
         */
        public Builder username(String username) {
            this.username = username;
            return this;
        }

        /**
         * 设置应用 MQTT 专用密码。
         *
         * @param password 订阅密码
         * @return 当前构建器
         */
        public Builder password(String password) {
            this.password = password;
            return this;
        }

        /**
         * 仅订阅指定设备的全部消息族（可多次添加）。
         *
         * @param deviceId 设备 ID
         * @return 当前构建器
         */
        public Builder subscribeDevice(UUID deviceId) {
            Objects.requireNonNull(this.viewKey, "请先设置 viewKey 再添加设备订阅过滤器");
            this.topicFilters.add(ProjectMqttViewTopicBuilder.deviceAllEventsFilter(this.viewKey, deviceId));
            return this;
        }

        /**
         * 仅订阅项目中指定消息族（可多次添加）。
         *
         * @param family 消息族
         * @return 当前构建器
         */
        public Builder subscribeFamily(ProjectMqttViewFamily family) {
            Objects.requireNonNull(this.viewKey, "请先设置 viewKey 再添加消息族订阅过滤器");
            this.topicFilters.add(ProjectMqttViewTopicBuilder.projectFamilyFilter(this.viewKey, family));
            return this;
        }

        /**
         * 绑定统一入站事件分发器。
         *
         * @param dispatcher 事件分发器
         * @return 当前构建器
         */
        public Builder dispatcher(ThingsLinkEventDispatcher dispatcher) {
            this.dispatcher = dispatcher;
            return this;
        }

        /**
         * 注册断线重连后的 REST 补拉回调。
         *
         * @param resyncCallback 补拉回调
         * @return 当前构建器
         */
        public Builder resyncCallback(ResyncCallback resyncCallback) {
            this.resyncCallback = resyncCallback;
            return this;
        }

        /**
         * 设置连接超时时间。
         *
         * @param connectTimeout 超时时长
         * @return 当前构建器
         */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        /**
         * 设置 MQTT 心跳保活间隔秒数。
         *
         * @param keepAliveSeconds 保活秒数
         * @return 当前构建器
         */
        public Builder keepAliveSeconds(int keepAliveSeconds) {
            this.keepAliveSeconds = keepAliveSeconds;
            return this;
        }

        /**
         * 构建 App MQTT 接收客户端。
         *
         * @return 客户端实例
         */
        public AppMqttReceiverClient build() {
            return new AppMqttReceiverClient(this);
        }
    }
}
