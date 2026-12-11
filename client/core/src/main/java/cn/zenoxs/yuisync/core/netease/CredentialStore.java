package cn.zenoxs.yuisync.core.netease;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

/**
 * 网易云凭据文件（默认 {@code config/yuisync-netease.secret}）：独立于普通配置，POSIX 系统下权限固定为 {@code 0600}，
 * 原子写入。Windows 等非 POSIX 文件系统退化为普通文件（位于用户自己的游戏目录中）。线程安全。
 */
public final class CredentialStore {
    private static final Logger LOG = Logger.getLogger("YuiSync/Netease");
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    private final Path file;
    private NeteaseCredentials current;
    private boolean loaded;

    public CredentialStore(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    /** 当前凭据（首次调用时从磁盘读取）；未登录返回空。 */
    public synchronized Optional<NeteaseCredentials> current() {
        if (!loaded) {
            loaded = true;
            current = read();
        }
        return Optional.ofNullable(current);
    }

    private NeteaseCredentials read() {
        if (!Files.isRegularFile(file)) return null;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            Map<String, String> cookies = new LinkedHashMap<>();
            o.getAsJsonObject("cookies").entrySet().forEach(e -> cookies.put(e.getKey(), e.getValue().getAsString()));
            long at = o.has("savedAtMs") ? o.get("savedAtMs").getAsLong() : 0;
            enforcePermissions(file);
            return new NeteaseCredentials(cookies, at);
        } catch (IOException | RuntimeException e) {
            // 不输出文件内容，只说明损坏。
            LOG.warning("网易云凭据文件损坏，已忽略：" + e.getClass().getSimpleName());
            return null;
        }
    }

    /** 合并新 Cookie 并原子落盘（权限 0600）。 */
    public synchronized NeteaseCredentials update(Map<String, String> newCookies) throws IOException {
        Map<String, String> merged = new LinkedHashMap<>(current().map(NeteaseCredentials::cookies).orElse(Map.of()));
        merged.putAll(newCookies);
        NeteaseCredentials c = new NeteaseCredentials(merged, System.currentTimeMillis());
        write(c);
        current = c;
        return c;
    }

    private void write(NeteaseCredentials c) throws IOException {
        JsonObject o = new JsonObject();
        JsonObject cookies = new JsonObject();
        c.cookies().forEach(cookies::addProperty);
        o.add("cookies", cookies);
        o.addProperty("savedAtMs", c.savedAtMs());
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = createOwnerOnlyTemp(dir);
        try {
            Files.writeString(tmp, o.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            enforcePermissions(file);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Path createOwnerOnlyTemp(Path dir) throws IOException {
        try {
            return Files.createTempFile(dir, ".yuisync-netease", ".tmp", PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        } catch (UnsupportedOperationException e) {
            return Files.createTempFile(dir, ".yuisync-netease", ".tmp");
        } catch (FileAlreadyExistsException e) {
            throw new IOException(e);
        }
    }

    private static void enforcePermissions(Path p) {
        try {
            Files.setPosixFilePermissions(p, OWNER_ONLY);
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统
        }
    }

    /** 退出登录：删除凭据文件并清空内存。 */
    public synchronized void clear() throws IOException {
        current = null;
        loaded = true;
        Files.deleteIfExists(file);
    }
}
