package io.thingslink.sdk.bridge.core;

import io.thingslink.sdk.bridge.spi.BridgeUplinkMessage;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 桥接内核有界本地持久磁盘队列（JSONL 追加 + 确认压缩）。
 *
 * <p>保证存量设备上行消息在断网或进程重启后严格保留原 UUIDv7 {@code messageId}、原采集时刻与原载荷补发，
 * 队列满时显式返回 false 触发背压告警，绝不静默丢弃报警或开锁事件。
 */
public final class BoundedPersistentUplinkQueue {

    private final Path queueFile;
    private final int maxCapacity;
    private final Deque<QueuedRecord> queue = new ArrayDeque<>();

    /**
     * 打开或创建有界持久磁盘队列并自动恢复未确认记录。
     *
     * @param queueFile   本地持久化文件路径
     * @param maxCapacity 队列最大容量（条数）
     */
    public BoundedPersistentUplinkQueue(Path queueFile, int maxCapacity) {
        this.queueFile = Objects.requireNonNull(queueFile, "queueFile 不能为空");
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("队列最大容量必须大于零");
        }
        this.maxCapacity = maxCapacity;
        restoreFromDisk();
    }

    /**
     * 将一条标准桥接上行消息原子追加落盘。
     *
     * @param message 标准上行消息
     * @return 入队成功返回 true；队列已满触发背压返回 false
     */
    public synchronized boolean enqueue(BridgeUplinkMessage message) {
        Objects.requireNonNull(message, "message 不能为空");
        if (queue.size() >= maxCapacity) {
            return false;
        }
        QueuedRecord record = toRecord(message);
        appendLine(record);
        queue.addLast(record);
        return true;
    }

    /**
     * 查看队首待发送消息但不出队（收到平台 {@code PERSISTED} 回执后才调用 {@link #acknowledgeHead(UUID)}）。
     *
     * @return 队首消息，空队列返回空
     */
    public synchronized Optional<BridgeUplinkMessage> peek() {
        QueuedRecord head = queue.peekFirst();
        return head == null ? Optional.empty() : Optional.of(toMessage(head));
    }

    /**
     * 在确认收到平台 {@code PERSISTED} 业务回执后将队首记录正式出队并重写持久快照。
     *
     * @param messageId 已确认落盘的消息 UUIDv7
     * @return 匹配并出队成功返回 true
     */
    public synchronized boolean acknowledgeHead(UUID messageId) {
        QueuedRecord head = queue.peekFirst();
        if (head == null || !head.messageId().equals(messageId)) {
            return false;
        }
        queue.removeFirst();
        rewriteDiskSnapshot();
        return true;
    }

    /**
     * 获取当前队列积压条数。
     *
     * @return 积压条数
     */
    public synchronized int size() {
        return queue.size();
    }

    private void restoreFromDisk() {
        if (!Files.exists(queueFile)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(queueFile, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.isBlank()) {
                    continue;
                }
                QueuedRecord record = ThingsLinkJson.fromJson(line, QueuedRecord.class);
                if (record != null && record.messageId() != null) {
                    queue.addLast(record);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("恢复桥接持久队列失败: " + ex.getMessage(), ex);
        }
    }

    private void appendLine(QueuedRecord record) {
        try {
            if (queueFile.getParent() != null) {
                Files.createDirectories(queueFile.getParent());
            }
            Files.writeString(queueFile, ThingsLinkJson.toJson(record) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            throw new IllegalStateException("持久化桥接上行消息失败: " + ex.getMessage(), ex);
        }
    }

    private void rewriteDiskSnapshot() {
        Path tmpFile = queueFile.resolveSibling(queueFile.getFileName() + ".tmp");
        try {
            if (queueFile.getParent() != null) {
                Files.createDirectories(queueFile.getParent());
            }
            StringBuilder sb = new StringBuilder();
            for (QueuedRecord rec : queue) {
                sb.append(ThingsLinkJson.toJson(rec)).append('\n');
            }
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(
                    tmpFile,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(tmpFile, queueFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmpFile, queueFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            try {
                Files.deleteIfExists(tmpFile);
            } catch (IOException ignored) {
                // 清理临时文件失败不掩盖主异常
            }
            throw new IllegalStateException("压缩桥接持久队列失败: " + ex.getMessage(), ex);
        }
    }

    private static QueuedRecord toRecord(BridgeUplinkMessage msg) {
        if (msg instanceof BridgeUplinkMessage.PropertyTelemetry prop) {
            return new QueuedRecord("PROPERTY", prop.messageId(), prop.deviceKey(), null, prop.occurredAt(), prop.properties());
        }
        BridgeUplinkMessage.EventReport evt = (BridgeUplinkMessage.EventReport) msg;
        return new QueuedRecord("EVENT", evt.messageId(), evt.deviceKey(), evt.eventKey(), evt.occurredAt(), evt.params());
    }

    private static BridgeUplinkMessage toMessage(QueuedRecord rec) {
        if ("EVENT".equals(rec.kind())) {
            return new BridgeUplinkMessage.EventReport(rec.messageId(), rec.deviceKey(), rec.eventKey(), rec.occurredAt(), rec.payload());
        }
        return new BridgeUplinkMessage.PropertyTelemetry(rec.messageId(), rec.deviceKey(), rec.occurredAt(), rec.payload());
    }

    private record QueuedRecord(
            String kind,
            UUID messageId,
            String deviceKey,
            String eventKey,
            Instant occurredAt,
            Map<String, Object> payload) {
    }
}
