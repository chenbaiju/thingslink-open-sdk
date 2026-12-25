package io.thingslink.sdk.device;

import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ThingsLinkMqttDeviceProtocolTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Test
    void enforcesPersistedReceiptExactReplayAndClockSkewGuard() {
        FakeTransport transport = new FakeTransport();
        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .projectSecret("proj_secret_xyz")
                .deviceKey("meter_01")
                .accessToken("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                .modelVersion("1.0.0")
                .clock(FIXED_CLOCK)
                .transportAdapter(transport)
                .build()) {

            device.connectAndAwaitReady(Duration.ofSeconds(5));
            assertThat(device.isReady()).isTrue();
            assertThat(transport.lastUsername).isEqualTo("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
            assertThat(transport.subscribedTopics).containsExactly("tc/v1/proj01/meter_01/down/#");

            // 拒绝领先超过 5 分钟的未来时间戳
            assertThatThrownBy(() -> device.reportProperties(FIXED_NOW.plus(Duration.ofMinutes(6)), Map.of("voltage", 220)))
                    .isInstanceOf(IllegalArgumentException.class);

            // 上报属性：PUBACK != PERSISTED
            UplinkFuture future = device.reportProperties(Map.of("voltage", 220.5));
            assertThat(future.isBrokerAcked()).isTrue();
            assertThat(future.isPersisted()).isFalse();
            assertThat(device.inflightCount()).isEqualTo(1);
            byte[] firstSentBytes = transport.published.getLast().payload();

            // 模拟断线重连后原样原 UUIDv7 重传
            transport.simulateReconnect();
            byte[] replayedBytes = transport.published.getLast().payload();
            assertThat(replayedBytes).isEqualTo(firstSentBytes);

            // 模拟平台下发 down/uplink/receipt -> PERSISTED 确认
            String receiptJson = "{\"messageId\":\"" + future.messageId()
                    + "\",\"modelVersion\":\"1.0.0\",\"kind\":\"PROPERTY\",\"status\":\"PERSISTED\"}";
            transport.deliverDownlink("tc/v1/proj01/meter_01/down/uplink/receipt", receiptJson);

            UplinkReceipt receipt = future.awaitPersisted(Duration.ofSeconds(2));
            assertThat(receipt.isPersisted()).isTrue();
            assertThat(device.inflightCount()).isZero();
        }
    }

    @Test
    void enforcesEventEnvelopeAndPersistsCommandDeduplicationAcrossRestart(@TempDir Path tempDir) {
        Path dedupFile = tempDir.resolve("cmd-dedup.jsonl");
        FakeTransport transport = new FakeTransport();
        AtomicInteger relayActuations = new AtomicInteger();

        UUID commandId = UuidV7Generator.generate();
        String downTopic = "tc/v1/proj01/meter_01/down/command/" + commandId;
        String downBody = "{\"targetDeviceKey\":\"meter_01\",\"commandKey\":\"switchRelay\",\"input\":{\"on\":true},\"attempt\":1}";

        // 首次启动：收到命令执行一次物理动作并持久化回复
        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_01")
                .accessToken("token_abc")
                .authMode(MqttAuthMode.LEGACY_COMPOSITE)
                .modelVersion("1.0.0")
                .clock(FIXED_CLOCK)
                .deduplicationStore(CommandDeduplicationStores.fileBacked(dedupFile))
                .transportAdapter(transport)
                .onCommand("switchRelay", ctx -> {
                    relayActuations.incrementAndGet();
                    ctx.replyAck();
                    ctx.replySuccess(Map.of("state", "ON"));
                })
                .build()) {
            device.connectAndAwaitReady(Duration.ofSeconds(5));
            assertThat(transport.lastUsername).isEqualTo("proj01/meter_01");

            // 事件禁止显式 null 参数
            assertThatThrownBy(() -> device.reportEvent("overload", java.util.Collections.singletonMap("current", null)))
                    .isInstanceOf(IllegalArgumentException.class);

            // 合法事件上报封闭 4 字段校验
            UplinkFuture evtFuture = device.reportEvent("overload", Map.of("current", 63.5));
            JsonNode evtNode = ThingsLinkJson.readTree(evtFuture.exactPayloadBytes());
            assertThat(evtNode.size()).isEqualTo(4);
            assertThat(evtNode.path("modelVersion").asString()).isEqualTo("1.0.0");

            // 下发命令 -> 触发 1 次物理动作 + 发布 ACK 与 SUCCESS
            transport.deliverDownlink(downTopic, downBody);
            assertThat(relayActuations.get()).isEqualTo(1);
        }

        // 模拟设备重启后收到 QoS 1 重复投递的同一 commandId -> 不再次触发物理动作，直接重发 SUCCESS 回复
        FakeTransport transportAfterRestart = new FakeTransport();
        try (ThingsLinkMqttDevice restarted = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_01")
                .accessToken("token_abc")
                .modelVersion("1.0.0")
                .clock(FIXED_CLOCK)
                .deduplicationStore(CommandDeduplicationStores.fileBacked(dedupFile))
                .transportAdapter(transportAfterRestart)
                .onCommand("switchRelay", ctx -> {
                    relayActuations.incrementAndGet();
                    ctx.replySuccess(Map.of("state", "SHOULD_NOT_RUN"));
                })
                .build()) {
            restarted.connectAndAwaitReady(Duration.ofSeconds(5));
            transportAfterRestart.deliverDownlink(downTopic, downBody);
            assertThat(relayActuations.get()).isEqualTo(1);
            assertThat(transportAfterRestart.published).hasSize(1);
            JsonNode replayedReply = ThingsLinkJson.readTree(transportAfterRestart.published.getFirst().payload());
            assertThat(replayedReply.path("status").asString()).isEqualTo("SUCCESS");
            assertThat(replayedReply.path("output").path("state").asString()).isEqualTo("ON");
        }
    }

    @Test
    void syncsPlatformTimeWithHexNonce() {
        FakeTransport transport = new FakeTransport();
        transport.onPublishHook = (topic, payload) -> {
            if (topic.endsWith("/up/time/request")) {
                String reqId = ThingsLinkJson.readTree(payload).path("requestId").asString();
                String reply = "{\"requestId\":\"" + reqId + "\",\"serverTimeMs\":1766560000999,\"resolutionMs\":1}";
                transport.deliverDownlink("tc/v1/proj01/meter_01/down/time/reply", reply);
            }
        };

        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_01")
                .accessToken("token_abc")
                .transportAdapter(transport)
                .build()) {
            device.connectAndAwaitReady(Duration.ofSeconds(5));
            DeviceProvisioningDtos.DeviceTimeResponse time = device.syncPlatformTime(Duration.ofSeconds(2));
            assertThat(time.serverTimeMs()).isEqualTo(1766560000999L);
            assertThat(time.resolutionMs()).isEqualTo(1);
        }
    }

    @Test
    void awaitPersistedHalfTimeoutAutoQueriesUplinkReceiptAndCompletes() {
        FakeTransport transport = new FakeTransport();
        AtomicInteger queryCount = new AtomicInteger();

        transport.onPublishHook = (topic, payload) -> {
            if (topic.equals("tc/v1/proj01/meter_01/up/uplink/receipt/query")) {
                queryCount.incrementAndGet();
                JsonNode q = ThingsLinkJson.readTree(payload);
                String msgId = q.path("messageId").asString();
                assertThat(q.path("modelVersion").asString()).isEqualTo("1.0.0");
                assertThat(q.path("kind").asString()).isEqualTo("PROPERTY");
                String receiptJson = "{\"messageId\":\"" + msgId
                        + "\",\"modelVersion\":\"1.0.0\",\"kind\":\"PROPERTY\",\"status\":\"PERSISTED\"}";
                transport.deliverDownlink("tc/v1/proj01/meter_01/down/uplink/receipt", receiptJson);
            }
        };

        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_01")
                .accessToken("token_abc")
                .modelVersion("1.0.0")
                .clock(FIXED_CLOCK)
                .transportAdapter(transport)
                .build()) {
            device.connectAndAwaitReady(Duration.ofSeconds(5));

            // 初始不主动下发回执 -> awaitPersisted 半程超时自动发 up/uplink/receipt/query 后获得 PERSISTED
            UplinkFuture future = device.reportProperties(Map.of("voltage", 220.5));
            UplinkReceipt receipt = future.awaitPersisted(Duration.ofMillis(200));
            assertThat(receipt.isPersisted()).isTrue();
            assertThat(receipt.messageId()).isEqualTo(future.messageId());
            assertThat(queryCount.get()).isEqualTo(1);
            assertThat(device.inflightCount()).isZero();

            // 若补查后仍无回执，超时抛出异常
            transport.onPublishHook = null;
            UplinkFuture neverConfirmed = device.reportProperties(Map.of("voltage", 221.0));
            assertThatThrownBy(() -> neverConfirmed.awaitPersisted(Duration.ofMillis(60)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("PERSISTED");
            assertThat(transport.published.getLast().topic())
                    .isEqualTo("tc/v1/proj01/meter_01/up/uplink/receipt/query");
        }
    }

    @Test
    void downPropertySetPersistsDeduplicationAndPublishesPropertySetReply(@TempDir Path tempDir) {
        Path dedupFile = tempDir.resolve("prop-set-dedup.jsonl");
        FakeTransport transport = new FakeTransport();
        AtomicInteger applyCount = new AtomicInteger();

        UUID requestId = UuidV7Generator.generate();
        String downTopic = "tc/v1/proj01/meter_01/down/property/set";
        String downBody = "{\"requestId\":\"" + requestId
                + "\",\"targetDeviceKey\":\"meter_01\",\"properties\":{\"targetTemp\":24},\"attempt\":1}";
        String wrongTargetBody = "{\"requestId\":\"" + UuidV7Generator.generate()
                + "\",\"targetDeviceKey\":\"other_meter\",\"properties\":{\"targetTemp\":20},\"attempt\":1}";

        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_01")
                .accessToken("token_abc")
                .modelVersion("1.0.0")
                .clock(FIXED_CLOCK)
                .deduplicationStore(CommandDeduplicationStores.fileBacked(dedupFile))
                .transportAdapter(transport)
                .onPropertySet(ctx -> {
                    applyCount.incrementAndGet();
                    assertThat(ctx.requestId()).isEqualTo(requestId);
                    assertThat(ctx.targetDeviceKey()).isEqualTo("meter_01");
                    assertThat(ctx.properties().path("targetTemp").intValue()).isEqualTo(24);
                    ctx.replyAck();
                    ctx.replySuccess(Map.of("targetTemp", 24));
                })
                .build()) {
            device.connectAndAwaitReady(Duration.ofSeconds(5));

            // 目标设备键不匹配时必须忽略
            transport.deliverDownlink(downTopic, wrongTargetBody);
            assertThat(applyCount.get()).isZero();
            assertThat(transport.published).isEmpty();

            // 首次合法下发 -> 执行 1 次并回复 ACK + SUCCESS 至 up/property/set/reply
            transport.deliverDownlink(downTopic, downBody);
            assertThat(applyCount.get()).isEqualTo(1);
            assertThat(transport.published).hasSize(2);
            assertThat(transport.published.get(0).topic()).isEqualTo("tc/v1/proj01/meter_01/up/property/set/reply");
            JsonNode ackNode = ThingsLinkJson.readTree(transport.published.get(0).payload());
            JsonNode okNode = ThingsLinkJson.readTree(transport.published.get(1).payload());
            assertThat(ackNode.path("status").asString()).isEqualTo("ACK");
            assertThat(ackNode.path("requestId").asString()).isEqualTo(requestId.toString());
            assertThat(okNode.path("status").asString()).isEqualTo("SUCCESS");
            assertThat(okNode.path("output").path("targetTemp").intValue()).isEqualTo(24);
        }

        // 重启后收到同一 requestId 重投 -> 绝不重复执行副作用，直接重发持久化 SUCCESS 回复
        FakeTransport restartedTransport = new FakeTransport();
        try (ThingsLinkMqttDevice restarted = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_01")
                .accessToken("token_abc")
                .modelVersion("1.0.0")
                .clock(FIXED_CLOCK)
                .deduplicationStore(CommandDeduplicationStores.fileBacked(dedupFile))
                .transportAdapter(restartedTransport)
                .onPropertySet(ctx -> {
                    applyCount.incrementAndGet();
                    ctx.replySuccess(Map.of("targetTemp", 99));
                })
                .build()) {
            restarted.connectAndAwaitReady(Duration.ofSeconds(5));
            restartedTransport.deliverDownlink(downTopic, downBody);

            assertThat(applyCount.get()).isEqualTo(1);
            assertThat(restartedTransport.published).hasSize(1);
            assertThat(restartedTransport.published.getFirst().topic())
                    .isEqualTo("tc/v1/proj01/meter_01/up/property/set/reply");
            JsonNode replayed = ThingsLinkJson.readTree(restartedTransport.published.getFirst().payload());
            assertThat(replayed.path("requestId").asString()).isEqualTo(requestId.toString());
            assertThat(replayed.path("status").asString()).isEqualTo("SUCCESS");
            assertThat(replayed.path("output").path("targetTemp").intValue()).isEqualTo(24);
        }
    }

    @Test
    void enforcesRuntimeLogsBoundaryGatewaySubDeviceOperationsAnd64KiBEventLimit() {
        FakeTransport transport = new FakeTransport();
        try (ThingsLinkMqttDevice gateway = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("gw_01")
                .accessToken("token_gw")
                .modelVersion("1.0.0")
                .clock(FIXED_CLOCK)
                .transportAdapter(transport)
                .build()) {
            gateway.connectAndAwaitReady(Duration.ofSeconds(5));

            // 1. reportRuntimeLogs 1..8 条边界校验 + 黄金线格式（sequence/uptimeMs 字符串、component 字段、无 tag）
            UUID bootId = UUID.randomUUID();
            assertThatThrownBy(() -> gateway.reportRuntimeLogs(bootId, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            List<DeviceProvisioningDtos.DeviceRuntimeLogEntry> nineLogs = new ArrayList<>();
            for (int i = 1; i <= 9; i++) {
                nineLogs.add(DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(
                        i, i * 100L, FIXED_NOW, "INFO", "mqtt", "msg-" + i));
            }
            assertThatThrownBy(() -> gateway.reportRuntimeLogs(bootId, nineLogs))
                    .isInstanceOf(IllegalArgumentException.class);

            gateway.reportRuntimeLogs(bootId, nineLogs.subList(0, 1));
            gateway.reportRuntimeLogs(bootId, nineLogs.subList(0, 8));
            assertThat(transport.published).hasSize(2);
            assertThat(transport.published.get(0).topic()).isEqualTo("tc/v1/proj01/gw_01/up/log");
            JsonNode eightLogPayload = ThingsLinkJson.readTree(transport.published.get(1).payload());
            assertThat(UuidV7Generator.isValidUuidV7(eightLogPayload.path("messageId").asString())).isTrue();
            assertThat(eightLogPayload.path("bootId").asString()).isEqualTo(bootId.toString());
            assertThat(eightLogPayload.path("entries")).hasSize(8);
            JsonNode firstEntry = eightLogPayload.path("entries").get(0);
            assertThat(firstEntry.path("sequence").isString()).isTrue();
            assertThat(firstEntry.path("sequence").asString()).isEqualTo("1");
            assertThat(firstEntry.path("uptimeMs").isString()).isTrue();
            assertThat(firstEntry.path("uptimeMs").asString()).isEqualTo("100");
            assertThat(firstEntry.path("component").asString()).isEqualTo("mqtt");
            assertThat(firstEntry.has("tag")).isFalse();

            // 运行日志批次超 12288 字节本地拒发（1024 个双引号经 JSON 转义后每条超 2048 字节，8 条约 17 KiB）
            int countBeforeOversizeLogs = transport.published.size();
            String escapedHeavyMessage = "\"".repeat(DeviceProvisioningDtos.DeviceRuntimeLogEntry.MAX_MESSAGE_UTF8_BYTES);
            List<DeviceProvisioningDtos.DeviceRuntimeLogEntry> oversizeLogBatch = new ArrayList<>();
            for (int i = 1; i <= 8; i++) {
                oversizeLogBatch.add(DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(
                        i, i * 10L, FIXED_NOW, "ERROR", "diag", escapedHeavyMessage));
            }
            assertThatThrownBy(() -> gateway.reportRuntimeLogs(bootId, oversizeLogBatch))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("12288");
            assertThat(transport.published).hasSize(countBeforeOversizeLogs);

            // 2. 网关拓扑与子设备管理：addSubDevice / registerSubDevice / reportSubDeviceBatch（含可选 modelVersion）
            UUID addId = gateway.addSubDevice("sub_meter_01");
            assertThat(UuidV7Generator.isValidUuidV7(addId)).isTrue();
            assertThat(transport.published.getLast().topic()).isEqualTo("tc/v1/proj01/gw_01/up/topo/add");
            JsonNode addNode = ThingsLinkJson.readTree(transport.published.getLast().payload());
            assertThat(addNode.path("messageId").asString()).isEqualTo(addId.toString());
            assertThat(addNode.path("subDeviceKey").asString()).isEqualTo("sub_meter_01");

            UUID regId = gateway.registerSubDevice("sub_meter_02", "子电表2", "sub_meter_type");
            assertThat(UuidV7Generator.isValidUuidV7(regId)).isTrue();
            assertThat(transport.published.getLast().topic()).isEqualTo("tc/v1/proj01/gw_01/up/sub/register");
            JsonNode regNode = ThingsLinkJson.readTree(transport.published.getLast().payload());
            assertThat(regNode.path("subDeviceKey").asString()).isEqualTo("sub_meter_02");
            assertThat(regNode.path("name").asString()).isEqualTo("子电表2");
            assertThat(regNode.path("deviceTypeKey").asString()).isEqualTo("sub_meter_type");

            assertThatThrownBy(() -> gateway.reportSubDeviceBatch(List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            UUID batchMsgId = UuidV7Generator.generate();
            gateway.reportSubDeviceBatch(List.of(
                    new ThingsLinkMqttDevice.SubDeviceBatchItem(batchMsgId, "sub_meter_01", FIXED_NOW, Map.of("voltage", 220.1), "2.1.0"),
                    new ThingsLinkMqttDevice.SubDeviceBatchItem(null, "sub_meter_02", FIXED_NOW, Map.of("voltage", 221.2))));
            assertThat(transport.published.getLast().topic()).isEqualTo("tc/v1/proj01/gw_01/up/batch/report");
            JsonNode batchNode = ThingsLinkJson.readTree(transport.published.getLast().payload());
            assertThat(batchNode.path("devices")).hasSize(2);
            assertThat(batchNode.path("devices").get(0).path("messageId").asString()).isEqualTo(batchMsgId.toString());
            assertThat(batchNode.path("devices").get(0).path("deviceKey").asString()).isEqualTo("sub_meter_01");
            assertThat(batchNode.path("devices").get(0).path("modelVersion").asString()).isEqualTo("2.1.0");
            assertThat(UuidV7Generator.isValidUuidV7(batchNode.path("devices").get(1).path("messageId").asString())).isTrue();
            assertThat(batchNode.path("devices").get(1).has("modelVersion")).isFalse();

            assertThatThrownBy(() -> gateway.reportSubDeviceBatch(List.of(
                    new ThingsLinkMqttDevice.SubDeviceBatchItem(null, "sub_meter_01", FIXED_NOW, Map.of("v", 1), "bad-ver"))))
                    .isInstanceOf(IllegalArgumentException.class);

            // 3. 超过 64 KiB 独立事件载荷本地拦截（绝不发往 Broker）
            int countBeforeOversize = transport.published.size();
            String hugeBlob = "z".repeat(ThingsLinkMqttDevice.MAX_EVENT_PAYLOAD_BYTES + 128);
            assertThatThrownBy(() -> gateway.reportEvent("oversize_event", Map.of("detail", hugeBlob)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("64 KiB");
            assertThat(transport.published).hasSize(countBeforeOversize);
        }
    }

    @Test
    void propertyReportIncludesModelVersionWhenConfiguredAndOmitsWhenAbsent() {
        FakeTransport versionedTransport = new FakeTransport();
        try (ThingsLinkMqttDevice versioned = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_v")
                .accessToken("token_v")
                .modelVersion("1.1.0")
                .clock(FIXED_CLOCK)
                .transportAdapter(versionedTransport)
                .build()) {
            versioned.connectAndAwaitReady(Duration.ofSeconds(5));
            versioned.reportProperties(Map.of("voltage", 220.5));
            JsonNode body = ThingsLinkJson.readTree(versionedTransport.published.getFirst().payload());
            assertThat(body.path("modelVersion").asString()).isEqualTo("1.1.0");
            assertThat(body.path("payload").path("voltage").decimalValue().toPlainString()).isEqualTo("220.5");
        }

        FakeTransport unversionedTransport = new FakeTransport();
        try (ThingsLinkMqttDevice unversioned = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_legacy")
                .accessToken("token_l")
                .clock(FIXED_CLOCK)
                .transportAdapter(unversionedTransport)
                .build()) {
            unversioned.connectAndAwaitReady(Duration.ofSeconds(5));
            unversioned.reportProperties(Map.of("voltage", 219.0));
            JsonNode body = ThingsLinkJson.readTree(unversionedTransport.published.getFirst().payload());
            assertThat(body.has("modelVersion")).isFalse();
        }
    }

    @Test
    void enforcesSingleInitialSubscriptionAndBoundedInflightEvictionTtlReplayCapAndCancel() {
        MutableClock clock = new MutableClock(FIXED_NOW);
        FakeTransport transport = new FakeTransport();
        transport.emitInitialConnectCallback = true;

        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj01")
                .deviceKey("meter_bounded")
                .accessToken("token_b")
                .modelVersion("1.0.0")
                .clock(clock)
                .maxInflightUplinks(2)
                .inflightTtl(Duration.ofSeconds(30))
                .maxReplayAttempts(2)
                .transportAdapter(transport)
                .build()) {
            // 1. 即使传输层在 connect 内触发 onConnected(false)，首次建连仍只执行 1 次 subscribeQos1
            device.connectAndAwaitReady(Duration.ofSeconds(5));
            assertThat(transport.subscribedTopics).containsExactly("tc/v1/proj01/meter_bounded/down/#");

            // 2. 达到 maxInflightUplinks=2 时，第 3 条淘汰最早记录并使其句柄异常完成
            UplinkFuture f1 = device.reportProperties(Map.of("v", 1));
            UplinkFuture f2 = device.reportProperties(Map.of("v", 2));
            assertThat(device.inflightCount()).isEqualTo(2);

            UplinkFuture f3 = device.reportProperties(Map.of("v", 3));
            assertThat(device.inflightCount()).isEqualTo(2);
            assertThatThrownBy(() -> f1.awaitPersisted(Duration.ofMillis(100)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("淘汰");

            // 3. cancelTracking() 显式放弃追踪并从在途表移除，后续重连不再重传
            f2.cancelTracking();
            assertThat(device.inflightCount()).isEqualTo(1);

            // 4. 重连重传：maxReplayAttempts=2，前 2 次原样重传 f3，第 3 次超限移出在途并异常结束
            int publishedBeforeReplay = transport.published.size();
            transport.simulateReconnect();
            assertThat(transport.subscribedTopics).hasSize(2);
            assertThat(transport.published).hasSize(publishedBeforeReplay + 1);
            assertThat(transport.published.getLast().payload()).isEqualTo(f3.exactPayloadBytes());

            transport.simulateReconnect();
            assertThat(transport.published).hasSize(publishedBeforeReplay + 2);
            assertThat(transport.published.getLast().payload()).isEqualTo(f3.exactPayloadBytes());

            // 第 3 次重连达到 maxReplayAttempts 上限 -> 停止重放并移除
            transport.simulateReconnect();
            assertThat(transport.published).hasSize(publishedBeforeReplay + 2);
            assertThat(device.inflightCount()).isZero();
            assertThatThrownBy(() -> f3.awaitPersisted(Duration.ofMillis(100)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("最大重传次数");

            // 5. inflightTtl=30s：推进时钟超过 TTL 后触发清理并使过期消息失败
            UplinkFuture f4 = device.reportProperties(Map.of("v", 4));
            assertThat(device.inflightCount()).isEqualTo(1);
            clock.advance(Duration.ofSeconds(31));
            int countBeforeExpiredReplay = transport.published.size();
            device.replayUnconfirmedUplinks();
            assertThat(device.inflightCount()).isZero();
            assertThat(transport.published).hasSize(countBeforeExpiredReplay);
            assertThatThrownBy(() -> f4.awaitPersisted(Duration.ofMillis(100)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("存活窗口");
        }
    }

    @Test
    void pahoTransportNormalizesMqttsAndGuardsPlainMqttSchemes() {
        try (PahoMqttTransportAdapter mqtts = new PahoMqttTransportAdapter("mqtts://api.thingslink.io:8883", false);
             PahoMqttTransportAdapter upperMqtts = new PahoMqttTransportAdapter("MQTTS://api.thingslink.io:8883/custom", false);
             PahoMqttTransportAdapter wss = new PahoMqttTransportAdapter("wss://api.thingslink.io/mqtt", false)) {
            assertThat(mqtts.brokerUri()).isEqualTo("ssl://api.thingslink.io:8883");
            assertThat(upperMqtts.brokerUri()).isEqualTo("ssl://api.thingslink.io:8883/custom");
            assertThat(wss.brokerUri()).isEqualTo("wss://api.thingslink.io/mqtt");
        }

        // 默认拒绝明文 mqtt://、tcp:// 与 ws://
        assertThatThrownBy(() -> new PahoMqttTransportAdapter("mqtt://127.0.0.1:1883", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ssl://");
        assertThatThrownBy(() -> new PahoMqttTransportAdapter("tcp://127.0.0.1:1883", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PahoMqttTransportAdapter("ws://127.0.0.1:8083/mqtt", false))
                .isInstanceOf(IllegalArgumentException.class);

        // 显式允许明文时将 mqtt:// 归一化为 tcp://
        try (PahoMqttTransportAdapter plainMqtt = new PahoMqttTransportAdapter("mqtt://127.0.0.1:1883", true);
             PahoMqttTransportAdapter upperPlainMqtt = new PahoMqttTransportAdapter("MQTT://127.0.0.1:1883", true);
             PahoMqttTransportAdapter plainWs = new PahoMqttTransportAdapter("ws://127.0.0.1:8083/mqtt", true)) {
            assertThat(plainMqtt.brokerUri()).isEqualTo("tcp://127.0.0.1:1883");
            assertThat(upperPlainMqtt.brokerUri()).isEqualTo("tcp://127.0.0.1:1883");
            assertThat(plainWs.brokerUri()).isEqualTo("ws://127.0.0.1:8083/mqtt");
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private record PublishedFrame(String topic, byte[] payload) {
    }

    private static final class FakeTransport implements MqttTransportAdapter {
        String lastUsername;
        final List<String> subscribedTopics = new ArrayList<>();
        final List<PublishedFrame> published = new CopyOnWriteArrayList<>();
        Listener listener;
        boolean connected;
        boolean emitInitialConnectCallback;
        java.util.function.BiConsumer<String, byte[]> onPublishHook;

        @Override
        public void connect(String username, char[] password, String clientId, Duration timeout, int keepAliveSec, Listener listener) {
            this.lastUsername = username;
            this.listener = listener;
            this.connected = true;
            if (emitInitialConnectCallback) {
                listener.onConnected(false);
            }
        }

        @Override
        public void subscribeQos1(String topicFilter) {
            subscribedTopics.add(topicFilter);
        }

        @Override
        public void publishQos1(String topic, byte[] payload) {
            published.add(new PublishedFrame(topic, payload));
            if (onPublishHook != null) {
                onPublishHook.accept(topic, payload);
            }
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public void close() {
            connected = false;
        }

        void deliverDownlink(String topic, String json) {
            listener.onMessage(topic, json.getBytes(StandardCharsets.UTF_8));
        }

        void simulateReconnect() {
            listener.onConnected(true);
        }
    }
}
