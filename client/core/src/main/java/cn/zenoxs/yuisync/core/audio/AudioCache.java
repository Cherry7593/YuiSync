package cn.zenoxs.yuisync.core.audio;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 音频磁盘 LRU 缓存：只有校验完整的下载才会以原子 rename 写入正式文件，截断 / 损坏数据绝不入缓存；
 * 超过容量上限（默认 500MB）按最近使用时间淘汰。线程安全。
 */
public final class AudioCache {
    public static final long DEFAULT_MAX_BYTES = 500L * 1024 * 1024;
    private static final Logger LOG = Logger.getLogger("YuiSync/Cache");
    private static final String SUFFIX = ".audio";
    private static final String TEMP_SUFFIX = ".part";

    private final Path dir;
    private volatile long maxBytes;

    public AudioCache(Path dir, long maxBytes) throws IOException {
        this.dir = dir;
        this.maxBytes = maxBytes;
        Files.createDirectories(dir);
        // 清理上次异常退出遗留的半成品。
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*" + TEMP_SUFFIX)) {
            for (Path p : ds) Files.deleteIfExists(p);
        }
    }

    public Path dir() {
        return dir;
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** 运行中调整容量上限（设置页），立即按新上限淘汰。应在后台线程调用。 */
    public void setMaxBytes(long v) {
        maxBytes = Math.max(0, v);
        evict();
    }

    /**
     * 清空所有已提交的缓存文件（正在写入的 {@code .part} 不动），返回释放的字节数。应在后台线程调用。
     * 被占用的文件（Windows 上正在播放的）跳过。
     */
    public synchronized long clear() {
        long freed = 0;
        for (Entry e : entries()) {
            try {
                Files.deleteIfExists(e.path);
                freed += e.size;
            } catch (IOException ex) {
                LOG.log(Level.FINE, "清理缓存失败（文件可能被占用）", ex);
            }
        }
        return freed;
    }

    public static String keyFor(String raw) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 20);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path fileOf(String key) {
        return dir.resolve(key + SUFFIX);
    }

    /** 命中时刷新最近使用时间。 */
    public synchronized Optional<Path> lookup(String key) {
        Path p = fileOf(key);
        if (!Files.isRegularFile(p)) return Optional.empty();
        try {
            Files.setLastModifiedTime(p, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException e) {
            LOG.log(Level.FINE, "刷新缓存时间失败", e);
        }
        return Optional.of(p);
    }

    public boolean contains(String key) {
        return Files.isRegularFile(fileOf(key));
    }

    public Path createTemp(String key) throws IOException {
        return Files.createTempFile(dir, key + ".", TEMP_SUFFIX);
    }

    /**
     * 校验长度后原子提交。{@code expectedBytes <= 0}（无法校验）或长度不符时丢弃并返回 false。
     */
    public synchronized boolean commit(Path temp, String key, long expectedBytes) {
        try {
            long size = Files.size(temp);
            if (expectedBytes <= 0 || size != expectedBytes) {
                Files.deleteIfExists(temp);
                LOG.fine(() -> "丢弃不完整的缓存 " + key + "：" + size + "/" + expectedBytes);
                return false;
            }
            Path target = fileOf(key);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.setLastModifiedTime(target, FileTime.fromMillis(System.currentTimeMillis()));
            evict();
            return Files.exists(target);
        } catch (IOException e) {
            discard(temp);
            LOG.log(Level.WARNING, "写入音频缓存失败", e);
            return false;
        }
    }

    public void discard(Path temp) {
        try {
            Files.deleteIfExists(temp);
        } catch (IOException ignored) {
            // 下次启动时清理
        }
    }

    public synchronized void remove(String key) {
        try {
            Files.deleteIfExists(fileOf(key));
        } catch (IOException ignored) {
            // 忽略
        }
    }

    public synchronized long totalBytes() {
        long total = 0;
        for (Entry e : entries()) total += e.size;
        return total;
    }

    private record Entry(Path path, long size, long lastUsed) {
    }

    private List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*" + SUFFIX)) {
            for (Path p : ds) {
                try {
                    out.add(new Entry(p, Files.size(p), Files.getLastModifiedTime(p).toMillis()));
                } catch (IOException ignored) {
                    // 并发删除
                }
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "列出缓存失败", e);
        }
        return out;
    }

    /** 按最近使用时间从旧到新淘汰，直到不超过上限。 */
    public synchronized void evict() {
        List<Entry> all = entries();
        long total = all.stream().mapToLong(Entry::size).sum();
        if (total <= maxBytes) return;
        all.sort(Comparator.comparingLong(Entry::lastUsed).thenComparing(e -> e.path.getFileName().toString()));
        for (Entry e : all) {
            if (total <= maxBytes) break;
            try {
                Files.deleteIfExists(e.path);
                total -= e.size;
            } catch (IOException ex) {
                LOG.log(Level.FINE, "淘汰缓存失败（文件可能被占用）", ex);
            }
        }
    }
}
