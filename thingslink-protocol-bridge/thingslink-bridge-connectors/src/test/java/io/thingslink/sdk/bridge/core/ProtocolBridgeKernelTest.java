package io.thingslink.sdk.bridge.core;

import io.thingslink.sdk.bridge.connectors.LengthDelimitedTcpFrameDecoder;
import io.thingslink.sdk.bridge.spi.BridgeUplinkMessage;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolBridgeKernelTest {

    @Test
    void dualDimensionRateLimiterProtectsQuotaAndOpensCircuitForFaultyDevice() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-24T12:00:00Z"), ZoneOffset.UTC);
        DualDimensionRateLimiter limiter = new DualDimensionRateLimiter(
                2, 5, Duration.ofSeconds(10), 2, Duration.ofSeconds(30), clock);

        assertThat(limiter.tryAcquire("lock_01", 3)).isEqualTo(DualDimensionRateLimiter.Decision.ALLOWED);
        // 3 + 3 > 5 -> 触发数据点限流（连续拒绝第 1 次）
        assertThat(limiter.tryAcquire("lock_01", 3)).isEqualTo(DualDimensionRateLimiter.Decision.DATAPOINT_RATE_LIMITED);
        // 再次超限（连续拒绝第 2 次）-> 触发单机熔断保护客户按量钱包
        assertThat(limiter.tryAcquire("lock_01", 3)).isEqualTo(DualDimensionRateLimiter.Decision.CIRCUIT_OPEN);
        // 冷却期内即使 1 个点也被熔断拒绝
        assertThat(limiter.tryAcquire("lock_01", 1)).isEqualTo(DualDimensionRateLimiter.Decision.CIRCUIT_OPEN);
        // 其他健康设备不受影响
        assertThat(limiter.tryAcquire("lock_02", 2)).isEqualTo(DualDimensionRateLimiter.Decision.ALLOWED);
    }

    @Test
    void persistentQueuePreservesExactUuidV7AcrossRestartAndAppliesBackpressure(@TempDir Path tempDir) {
        Path queueFile = tempDir.resolve("bridge-queue.jsonl");
        UUID msgId1 = UuidV7Generator.generate();
        UUID msgId2 = UuidV7Generator.generate();
        Instant now = Instant.parse("2026-12-24T12:00:00Z");

        BoundedPersistentUplinkQueue queue = new BoundedPersistentUplinkQueue(queueFile, 2);
        assertThat(queue.enqueue(new BridgeUplinkMessage.PropertyTelemetry(msgId1, "dev_1", now, Map.of("v", 1)))).isTrue();
        assertThat(queue.enqueue(new BridgeUplinkMessage.EventReport(msgId2, "dev_1", "unlock", now, Map.of("uid", "u1")))).isTrue();
        // 满队触发显式背压拒绝，不静默丢弃
        assertThat(queue.enqueue(new BridgeUplinkMessage.PropertyTelemetry(UuidV7Generator.generate(), "dev_1", now, Map.of("v", 2)))).isFalse();

        // 模拟重启恢复
        BoundedPersistentUplinkQueue restored = new BoundedPersistentUplinkQueue(queueFile, 2);
        assertThat(restored.size()).isEqualTo(2);
        assertThat(restored.peek().orElseThrow().messageId()).isEqualTo(msgId1);
        assertThat(restored.acknowledgeHead(msgId1)).isTrue();
        assertThat(restored.peek().orElseThrow().messageId()).isEqualTo(msgId2);
    }

    @Test
    void persistentQueueAtomicCompactionLeavesNoTempFilesAndRestoresIntact(@TempDir Path tempDir) throws Exception {
        Path queueFile = tempDir.resolve("atomic-queue.jsonl");
        Instant now = Instant.parse("2026-12-24T12:00:00Z");
        UUID id1 = UuidV7Generator.generate();
        UUID id2 = UuidV7Generator.generate();
        UUID id3 = UuidV7Generator.generate();
        UUID id4 = UuidV7Generator.generate();

        BoundedPersistentUplinkQueue queue = new BoundedPersistentUplinkQueue(queueFile, 4);
        assertThat(queue.enqueue(new BridgeUplinkMessage.PropertyTelemetry(id1, "dev_a", now, Map.of("v", 1)))).isTrue();
        assertThat(queue.enqueue(new BridgeUplinkMessage.PropertyTelemetry(id2, "dev_a", now, Map.of("v", 2)))).isTrue();
        assertThat(queue.enqueue(new BridgeUplinkMessage.EventReport(id3, "dev_a", "alarm", now, Map.of("code", 7)))).isTrue();

        assertThat(queue.acknowledgeHead(id1)).isTrue();
        assertThat(queue.enqueue(new BridgeUplinkMessage.PropertyTelemetry(id4, "dev_a", now, Map.of("v", 4)))).isTrue();
        assertThat(queue.acknowledgeHead(id2)).isTrue();

        try (Stream<Path> files = Files.list(tempDir)) {
            List<String> names = files.map(p -> p.getFileName().toString()).toList();
            assertThat(names).containsExactly("atomic-queue.jsonl");
            assertThat(names).noneMatch(name -> name.endsWith(".tmp"));
        }

        // 重启重新加载确认剩余记录顺序与 UUIDv7 完整无损
        BoundedPersistentUplinkQueue reopened = new BoundedPersistentUplinkQueue(queueFile, 4);
        assertThat(reopened.size()).isEqualTo(2);
        assertThat(reopened.peek().orElseThrow().messageId()).isEqualTo(id3);
        assertThat(reopened.acknowledgeHead(id3)).isTrue();
        assertThat(reopened.peek().orElseThrow().messageId()).isEqualTo(id4);
        assertThat(reopened.acknowledgeHead(id4)).isTrue();
        assertThat(reopened.size()).isZero();

        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).containsExactly("atomic-queue.jsonl");
        }
    }

    @Test
    void commandFreshnessGuardRejectsStaleCommands() {
        Instant now = Instant.parse("2026-12-24T12:05:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        CommandFreshnessGuard guard = new CommandFreshnessGuard(Duration.ofSeconds(60), clock);

        UUID freshCmd = UuidV7Generator.generate(now.minusSeconds(20).toEpochMilli());
        UUID staleCmd = UuidV7Generator.generate(now.minusSeconds(120).toEpochMilli());

        assertThat(guard.isFresh(freshCmd)).isTrue();
        assertThat(guard.isFresh(staleCmd)).isFalse();
        assertThat(guard.isFresh(UUID.randomUUID())).isFalse();
    }

    @Test
    void tcpFrameDecoderEnforcesMaxFrameLengthToPreventOom() throws Exception {
        LengthDelimitedTcpFrameDecoder decoder = new LengthDelimitedTcpFrameDecoder(16);
        byte[] framed = decoder.encodeFrame("hello-lock".getBytes(StandardCharsets.UTF_8));
        byte[] decoded = decoder.readNextFrame(new ByteArrayInputStream(framed));
        assertThat(new String(decoded, StandardCharsets.UTF_8)).isEqualTo("hello-lock");

        // 伪造头部声明长度 32 > 上限 16 -> 立即抛出 FrameTooLargeException
        byte[] hugeHeader = new byte[]{0x00, 0x20, 0x01, 0x02};
        assertThatThrownBy(() -> decoder.readNextFrame(new ByteArrayInputStream(hugeHeader)))
                .isInstanceOf(LengthDelimitedTcpFrameDecoder.FrameTooLargeException.class);
    }
}
