package io.thingslink.sdk.device;

import io.thingslink.sdk.openapi.json.ThingsLinkJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内置下行命令去重存储实现（提供默认内存有界存储与本地文件持久化 JSONL 存储）。
 */
public final class CommandDeduplicationStores {

    private CommandDeduplicationStores() {
    }

    /**
     * 创建内存有界去重存储（默认最多保留 10,000 条命令记录）。
     *
     * @return 内存去重存储
     */
    public static CommandDeduplicationStore inMemory() {
        return inMemory(10_000);
    }

    /**
     * 创建指定容量的内存去重存储。
     *
     * @param maxEntries 最大保留条目数
     * @return 内存去重存储
     */
    public static CommandDeduplicationStore inMemory(int maxEntries) {
        return new InMemoryStore(maxEntries);
    }

    /**
     * 创建基于本地 JSONL 文件的持久去重存储（进程重启后依然防止重复执行历史命令）。
     *
     * @param filePath 持久化文件路径
     * @return 文件持久去重存储
     */
    public static CommandDeduplicationStore fileBacked(Path filePath) {
        return new FileBackedStore(filePath);
    }

    private static final class InMemoryStore implements CommandDeduplicationStore {
        private final int maxEntries;
        private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
        private final Map<UUID, SavedReply> replies = new ConcurrentHashMap<>();

        private InMemoryStore(int maxEntries) {
            if (maxEntries <= 0) {
                throw new IllegalArgumentException("maxEntries 必须大于零");
            }
            this.maxEntries = maxEntries;
        }

        @Override
        public Optional<SavedReply> findSavedReply(UUID operationId) {
            return Optional.ofNullable(replies.get(operationId));
        }

        @Override
        public boolean tryBeginProcessing(UUID operationId) {
            if (replies.containsKey(operationId)) {
                return false;
            }
            return inFlight.add(operationId);
        }

        @Override
        public void saveReply(UUID operationId, SavedReply reply) {
            if (replies.size() >= maxEntries) {
                replies.clear();
            }
            replies.put(operationId, reply);
            inFlight.remove(operationId);
        }
    }

    private static final class FileBackedStore implements CommandDeduplicationStore {
        private final Path filePath;
        private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
        private final Map<UUID, SavedReply> replies = new ConcurrentHashMap<>();

        private FileBackedStore(Path filePath) {
            this.filePath = Objects.requireNonNull(filePath, "filePath 不能为空");
            loadExisting();
        }

        private void loadExisting() {
            if (!Files.exists(filePath)) {
                return;
            }
            try {
                for (String line : Files.readAllLines(filePath, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) {
                        continue;
                    }
                    PersistedEntry entry = ThingsLinkJson.fromJson(line, PersistedEntry.class);
                    if (entry != null && entry.operationId() != null && entry.reply() != null) {
                        replies.put(entry.operationId(), entry.reply());
                    }
                }
            } catch (IOException ex) {
                throw new IllegalStateException("加载本地命令去重文件失败: " + ex.getMessage(), ex);
            }
        }

        @Override
        public Optional<SavedReply> findSavedReply(UUID operationId) {
            return Optional.ofNullable(replies.get(operationId));
        }

        @Override
        public boolean tryBeginProcessing(UUID operationId) {
            if (replies.containsKey(operationId)) {
                return false;
            }
            return inFlight.add(operationId);
        }

        @Override
        public synchronized void saveReply(UUID operationId, SavedReply reply) {
            replies.put(operationId, reply);
            inFlight.remove(operationId);
            try {
                if (filePath.getParent() != null) {
                    Files.createDirectories(filePath.getParent());
                }
                String line = ThingsLinkJson.toJson(new PersistedEntry(operationId, reply)) + "\n";
                Files.writeString(filePath, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ex) {
                throw new IllegalStateException("写入本地命令去重文件失败: " + ex.getMessage(), ex);
            }
        }

        private record PersistedEntry(UUID operationId, SavedReply reply) {
        }
    }
}
