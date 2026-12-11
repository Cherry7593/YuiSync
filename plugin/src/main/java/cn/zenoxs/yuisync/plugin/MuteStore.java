package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/** 单写者合并连续切换；区域线程只更新内存，从不等磁盘锁。 */
final class MuteStore implements AutoCloseable {
    private final Path file;
    private final Set<UUID> ids = ConcurrentHashMap.newKeySet();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("YuiSync-MuteWriter").daemon(true).inheritInheritableThreadLocals(false).factory());
    private boolean dirty, writing, closed;
    private volatile IOException failure;

    MuteStore(Path file) throws IOException {
        this.file = file;
        try {
            for (JsonElement id : JsonParser.parseString(Files.readString(file)).getAsJsonArray()) {
                ids.add(UUID.fromString(id.getAsString()));
            }
        } catch (NoSuchFileException ignored) {
            // 首次启动，第一次切换时才创建文件。
        } catch (RuntimeException e) {
            throw new IOException("静音列表格式错误，保留原文件", e);
        }
    }

    boolean muted(UUID id) { return ids.contains(id); }

    synchronized boolean toggle(UUID id) {
        if (closed) throw new IllegalStateException("静音存储已关闭");
        boolean muted = ids.add(id);
        if (!muted) ids.remove(id);
        dirty = true;
        if (!writing) {
            writing = true;
            writer.execute(this::drain);
        }
        return muted;
    }

    private void drain() {
        while (true) {
            synchronized (this) {
                if (!dirty) { writing = false; return; }
                dirty = false;
            }
            try {
                JsonArray list = new JsonArray();
                ids.stream().map(UUID::toString).sorted().forEach(list::add);
                Path parent = file.toAbsolutePath().getParent();
                Files.createDirectories(parent);
                Path temp = Files.createTempFile(parent, ".muted-", ".tmp");
                try {
                    Files.writeString(temp, list.toString());
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(temp); }
                failure = null;
            } catch (IOException e) {
                failure = e;
                Logger.getLogger("YuiSync").warning("无法保存静音列表：" + e.getMessage());
            }
        }
    }

    public void close() {
        synchronized (this) {
            closed = true;
            writer.shutdown();
        }
        writer.close(); // 禁用返回前落盘并退出，避免新实例读到旧内容
        if (failure != null) throw new UncheckedIOException(failure);
    }
}
