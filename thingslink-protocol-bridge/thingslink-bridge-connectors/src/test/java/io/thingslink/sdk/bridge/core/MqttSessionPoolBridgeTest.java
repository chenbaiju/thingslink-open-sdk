package io.thingslink.sdk.bridge.core;

import io.thingslink.sdk.bridge.connectors.HttpVendorWebhookBridgeAdapter;
import io.thingslink.sdk.bridge.spi.BridgeUplinkMessage;
import io.thingslink.sdk.bridge.spi.DeviceIdentityResolver;
import io.thingslink.sdk.bridge.spi.ProtocolConverter;
import io.thingslink.sdk.device.MqttTransportAdapter;
import io.thingslink.sdk.device.ThingsLinkMqttDevice;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link MqttSessionPoolBridge} 与 {@link HttpVendorWebhookBridgeAdapter} 全链路桥接、
 * fail-closed 鉴权、单机熔断保护与回调正文大小守卫测试。
 */
class MqttSessionPoolBridgeTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Test
    void forwardsPropertiesAndIndependentEventsEndToEndViaHttpVendorWebhookAdapter() {
        UUID propMsgId = UuidV7Generator.generate();
        UUID eventMsgId = UuidV7Generator.generate();
        FakeTransport fakeTransport = new FakeTransport();
        AtomicInteger sessionFactoryCalls = new AtomicInteger();

        DeviceIdentityResolver resolver = rawId -> {
            if ("vendor-imei-001".equals(rawId)) {
                return Optional.of(new DeviceIdentityResolver.ResolvedDeviceIdentity(
                        "proj01", "proj_secret", "lock_01", "token_lock_01", "1.0.0"));
            }
            return Optional.empty();
        };

        ProtocolConverter converter = (rawId, deviceKey, rawFrame) -> {
            JsonNode payload = ThingsLinkJson.readTree(rawFrame);
            return List.of(
                    new BridgeUplinkMessage.PropertyTelemetry(
                            propMsgId, deviceKey, FIXED_NOW,
                            Map.of("battery", payload.path("battery").intValue())),
                    new BridgeUplinkMessage.EventReport(
                            eventMsgId, deviceKey, "door_unlock", FIXED_NOW,
                            Map.of("userId", payload.path("userId").asString())));
        };

        DualDimensionRateLimiter limiter = new DualDimensionRateLimiter(
                10, 50, Duration.ofSeconds(60), 3, Duration.ofSeconds(30), FIXED_CLOCK);

        try (MqttSessionPoolBridge bridge = new MqttSessionPoolBridge(
                resolver, converter, limiter, identity -> {
                    sessionFactoryCalls.incrementAndGet();
                    ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                            .projectKey(identity.projectKey())
                            .projectSecret(identity.projectSecret())
                            .deviceKey(identity.deviceKey())
                            .accessToken(identity.accessToken())
                            .modelVersion(identity.modelVersion())
                            .clock(FIXED_CLOCK)
                            .transportAdapter(fakeTransport)
                            .build();
                    device.connectAndAwaitReady(Duration.ofSeconds(3));
                    return device;
                })) {
            HttpVendorWebhookBridgeAdapter adapter = new HttpVendorWebhookBridgeAdapter(bridge);

            byte[] vendorBody = "{\"battery\":95,\"userId\":\"u-1001\"}".getBytes(StandardCharsets.UTF_8);
            MqttSessionPoolBridge.ForwardResult first = adapter.acceptCallback("vendor-imei-001", vendorBody);

            assertThat(first.forwardedCount()).isEqualTo(2);
            assertThat(first.rejectedCount()).isZero();
            assertThat(first.lastDecision()).isEqualTo(DualDimensionRateLimiter.Decision.ALLOWED);
            assertThat(bridge.activeSessionCount()).isEqualTo(1);
            assertThat(sessionFactoryCalls.get()).isEqualTo(1);

            assertThat(fakeTransport.published).hasSize(2);
            assertThat(fakeTransport.published.get(0).topic()).isEqualTo("tc/v1/proj01/lock_01/up/property/report");
            JsonNode propEnvelope = ThingsLinkJson.readTree(fakeTransport.published.get(0).payload());
            assertThat(propEnvelope.path("messageId").asString()).isEqualTo(propMsgId.toString());
            assertThat(propEnvelope.path("payload").path("battery").intValue()).isEqualTo(95);

            assertThat(fakeTransport.published.get(1).topic()).isEqualTo("tc/v1/proj01/lock_01/up/event/door_unlock");
            JsonNode eventEnvelope = ThingsLinkJson.readTree(fakeTransport.published.get(1).payload());
            assertThat(eventEnvelope.size()).isEqualTo(4);
            assertThat(eventEnvelope.path("messageId").asString()).isEqualTo(eventMsgId.toString());
            assertThat(eventEnvelope.path("modelVersion").asString()).isEqualTo("1.0.0");
            assertThat(eventEnvelope.path("params").path("userId").asString()).isEqualTo("u-1001");

            // 同一设备后续报文复用既有会话，不重复建连
            adapter.acceptCallback("vendor-imei-001", vendorBody);
            assertThat(sessionFactoryCalls.get()).isEqualTo(1);
            assertThat(bridge.activeSessionCount()).isEqualTo(1);
        }
        assertThat(fakeTransport.connected).isFalse();
    }

    @Test
    void rejectsUnregisteredDevicesFailClosedOpensSingleDeviceCircuitBreakerAndRejectsOversizedCallbacks() {
        FakeTransport transport1 = new FakeTransport();
        FakeTransport transport2 = new FakeTransport();

        DeviceIdentityResolver resolver = rawId -> switch (rawId) {
            case "vendor-faulty-01" -> Optional.of(new DeviceIdentityResolver.ResolvedDeviceIdentity(
                    "proj01", "proj_secret", "faulty_lock", "token_faulty", "1.0.0"));
            case "vendor-healthy-02" -> Optional.of(new DeviceIdentityResolver.ResolvedDeviceIdentity(
                    "proj01", "proj_secret", "healthy_lock", "token_healthy", "1.0.0"));
            default -> Optional.empty();
        };

        ProtocolConverter converter = (rawId, deviceKey, rawFrame) -> List.of(
                new BridgeUplinkMessage.PropertyTelemetry(
                        UuidV7Generator.generate(), deviceKey, FIXED_NOW,
                        Map.of("p1", 1, "p2", 2, "p3", 3)));

        // 单窗口最多 2 条消息、5 个数据点，连续超限 2 次即触发单机熔断保护客户 PAYG 钱包
        DualDimensionRateLimiter limiter = new DualDimensionRateLimiter(
                2, 5, Duration.ofSeconds(10), 2, Duration.ofSeconds(30), FIXED_CLOCK);

        try (MqttSessionPoolBridge bridge = new MqttSessionPoolBridge(
                resolver, converter, limiter, identity -> {
                    FakeTransport target = "faulty_lock".equals(identity.deviceKey()) ? transport1 : transport2;
                    ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                            .projectKey(identity.projectKey())
                            .projectSecret(identity.projectSecret())
                            .deviceKey(identity.deviceKey())
                            .accessToken(identity.accessToken())
                            .modelVersion(identity.modelVersion())
                            .clock(FIXED_CLOCK)
                            .transportAdapter(target)
                            .build();
                    device.connectAndAwaitReady(Duration.ofSeconds(3));
                    return device;
                })) {
            HttpVendorWebhookBridgeAdapter adapter = new HttpVendorWebhookBridgeAdapter(bridge);
            byte[] smallBody = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);

            // 1. 未登记设备 fail-closed 拒绝，零会话创建、零 MQTT 发布
            MqttSessionPoolBridge.ForwardResult unregistered = adapter.acceptCallback("unknown-imei-999", smallBody);
            assertThat(unregistered.forwardedCount()).isZero();
            assertThat(unregistered.rejectedCount()).isEqualTo(1);
            assertThat(bridge.activeSessionCount()).isZero();
            assertThat(transport1.published).isEmpty();
            assertThat(transport2.published).isEmpty();

            // 2. 故障设备连续超限触发单机熔断（第 1 条 3 点放行；第 2 条 3+3>5 限流；第 3 条连续第 2 次超限触发 CIRCUIT_OPEN）
            var r1 = adapter.acceptCallback("vendor-faulty-01", smallBody);
            assertThat(r1.forwardedCount()).isEqualTo(1);
            assertThat(r1.lastDecision()).isEqualTo(DualDimensionRateLimiter.Decision.ALLOWED);

            var r2 = adapter.acceptCallback("vendor-faulty-01", smallBody);
            assertThat(r2.forwardedCount()).isZero();
            assertThat(r2.rejectedCount()).isEqualTo(1);
            assertThat(r2.lastDecision()).isEqualTo(DualDimensionRateLimiter.Decision.DATAPOINT_RATE_LIMITED);

            var r3 = adapter.acceptCallback("vendor-faulty-01", smallBody);
            assertThat(r3.forwardedCount()).isZero();
            assertThat(r3.rejectedCount()).isEqualTo(1);
            assertThat(r3.lastDecision()).isEqualTo(DualDimensionRateLimiter.Decision.CIRCUIT_OPEN);

            // 熔断后继续发送依然直接拦截，transport1 仅实际发布过第 1 条消息
            var r4 = adapter.acceptCallback("vendor-faulty-01", smallBody);
            assertThat(r4.lastDecision()).isEqualTo(DualDimensionRateLimiter.Decision.CIRCUIT_OPEN);
            assertThat(transport1.published).hasSize(1);

            // 3. 故障单机熔断不影响同一桥接实例下的其他健康设备
            var healthyResult = adapter.acceptCallback("vendor-healthy-02", smallBody);
            assertThat(healthyResult.forwardedCount()).isEqualTo(1);
            assertThat(healthyResult.lastDecision()).isEqualTo(DualDimensionRateLimiter.Decision.ALLOWED);
            assertThat(transport2.published).hasSize(1);

            // 4. 超过 64 KiB 回调正文、空正文与空白设备标识拒绝
            byte[] oversized = new byte[HttpVendorWebhookBridgeAdapter.MAX_CALLBACK_BYTES + 1];
            assertThatThrownBy(() -> adapter.acceptCallback("vendor-healthy-02", oversized))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("65536");
            assertThatThrownBy(() -> adapter.acceptCallback("vendor-healthy-02", new byte[0]))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> adapter.acceptCallback("   ", smallBody))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(transport2.published).hasSize(1);
        }
    }

    @Test
    void enforcesMaxActiveSessionsCapWhilePreservingExistingSessions() {
        FakeTransport sharedTransport = new FakeTransport();
        AtomicInteger factoryCalls = new AtomicInteger();

        DeviceIdentityResolver resolver = rawId -> Optional.of(new DeviceIdentityResolver.ResolvedDeviceIdentity(
                "proj01", "proj_secret", "dev_" + rawId, "token_" + rawId, "1.0.0"));
        ProtocolConverter converter = (rawId, deviceKey, rawFrame) -> List.of(
                new BridgeUplinkMessage.PropertyTelemetry(
                        UuidV7Generator.generate(), deviceKey, FIXED_NOW, Map.of("temp", 22)));
        DualDimensionRateLimiter limiter = new DualDimensionRateLimiter(
                20, 100, Duration.ofSeconds(60), 5, Duration.ofSeconds(30), FIXED_CLOCK);

        assertThatThrownBy(() -> new MqttSessionPoolBridge(resolver, converter, limiter, id -> null, 0))
                .isInstanceOf(IllegalArgumentException.class);

        try (MqttSessionPoolBridge bridge = new MqttSessionPoolBridge(
                resolver, converter, limiter, identity -> {
                    factoryCalls.incrementAndGet();
                    ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                            .projectKey(identity.projectKey())
                            .projectSecret(identity.projectSecret())
                            .deviceKey(identity.deviceKey())
                            .accessToken(identity.accessToken())
                            .modelVersion(identity.modelVersion())
                            .clock(FIXED_CLOCK)
                            .transportAdapter(sharedTransport)
                            .build();
                    device.connectAndAwaitReady(Duration.ofSeconds(3));
                    return device;
                }, 2)) {
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            assertThat(bridge.maxActiveSessions()).isEqualTo(2);

            // 前 2 台设备顺利建连并转发
            var r1 = bridge.handleSouthboundFrame("01", body);
            var r2 = bridge.handleSouthboundFrame("02", body);
            assertThat(r1.forwardedCount()).isEqualTo(1);
            assertThat(r2.forwardedCount()).isEqualTo(1);
            assertThat(bridge.activeSessionCount()).isEqualTo(2);
            assertThat(factoryCalls.get()).isEqualTo(2);

            // 第 3 台新设备触发会话池上限被拒绝，不创建新会话也不发布 MQTT
            var r3 = bridge.handleSouthboundFrame("03", body);
            assertThat(r3.forwardedCount()).isZero();
            assertThat(r3.rejectedCount()).isEqualTo(1);
            assertThat(bridge.activeSessionCount()).isEqualTo(2);
            assertThat(factoryCalls.get()).isEqualTo(2);
            assertThat(sharedTransport.published).hasSize(2);

            // 既有活跃设备继续正常转发不受影响
            var r1Again = bridge.handleSouthboundFrame("01", body);
            assertThat(r1Again.forwardedCount()).isEqualTo(1);
            assertThat(r1Again.rejectedCount()).isZero();
            assertThat(bridge.activeSessionCount()).isEqualTo(2);
            assertThat(factoryCalls.get()).isEqualTo(2);
            assertThat(sharedTransport.published).hasSize(3);
        }
    }

    private record PublishedFrame(String topic, byte[] payload) {
    }

    private static final class FakeTransport implements MqttTransportAdapter {
        final List<PublishedFrame> published = new CopyOnWriteArrayList<>();
        boolean connected;

        @Override
        public void connect(String username, char[] password, String clientId, Duration timeout, int keepAliveSec, Listener listener) {
            this.connected = true;
        }

        @Override
        public void subscribeQos1(String topicFilter) {
        }

        @Override
        public void publishQos1(String topic, byte[] payload) {
            published.add(new PublishedFrame(topic, payload));
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public void close() {
            connected = false;
        }
    }
}
