package cn.zenoxs.yuisync.core.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * 客户端配置（{@code config/yuisync.json}）。首次加载即原子落盘；读入后自动补全缺失项并把越界值收敛到合法范围。
 * 不保存任何凭据（网易云 Cookie 在独立的 {@code yuisync-netease.secret}）。线程安全。
 */
public final class YuiSyncConfig {
    private static final Logger LOG = Logger.getLogger("YuiSync/Config");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public enum Theme { DARK, LIGHT }

    public enum HudAnchor { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

    /** HUD 缩放与透明度的可调范围（与设置页滑块一致）。 */
    public static final double HUD_SCALE_MIN = 0.7;
    public static final double HUD_SCALE_MAX = 1.4;
    public static final double HUD_OPACITY_MIN = 0.3;
    /** 默认公共同步服地址（开箱即用；用户可改为自建服或清空仅用本地私人房间）。 */
    public static final String DEFAULT_SERVER_URL = "https://sync.zenoxs.cn";
    /** 缓存上限可调范围（MB）。 */
    public static final int CACHE_MIN_MB = 64;
    public static final int CACHE_MAX_MB = 16_384;

    /** 磁盘上的 JSON 结构（字段名即配置键）。 */
    static final class Data {
        String serverUrl = DEFAULT_SERVER_URL;
        String audioDevice = "";
        boolean autoJoinOfficial;
        int volume = 80;
        boolean duckOnUnfocus = true;
        double duckRatio = 0.3;
        int cacheLimitMb = 500;
        String theme = Theme.DARK.name();
        boolean hudEnabled = true;
        String hudAnchor = HudAnchor.TOP_RIGHT.name();
        double hudScale = 1.0;
        double hudOpacity = 0.85;
    }

    private final Path file;
    private final Object writeLock = new Object();
    private Data data;

    private YuiSyncConfig(Path file, Data data) {
        this.file = file;
        this.data = data;
    }

    /** 加载配置；文件不存在、损坏或含越界值时写回规范化后的完整配置。 */
    public static YuiSyncConfig load(Path file) {
        Data d = null;
        String original = null;
        if (Files.isRegularFile(file)) {
            try {
                original = Files.readString(file, StandardCharsets.UTF_8);
                d = GSON.fromJson(original, Data.class);
            } catch (IOException | JsonParseException e) {
                LOG.warning("配置文件损坏，已备份并恢复默认：" + e.getMessage());
                backup(file);
                original = null;
            }
        }
        if (d == null) d = new Data();
        normalize(d);
        YuiSyncConfig cfg = new YuiSyncConfig(file, d);
        if (original == null || !original.equals(GSON.toJson(d))) {
            try {
                cfg.save();
            } catch (IOException e) {
                LOG.warning("写入配置失败：" + e.getMessage());
            }
        }
        return cfg;
    }

    private static void backup(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // 备份失败直接覆盖
        }
    }

    static void normalize(Data d) {
        if (d.serverUrl == null) d.serverUrl = "";
        d.serverUrl = d.serverUrl.trim();
        d.audioDevice = d.audioDevice == null ? "" : d.audioDevice.strip();
        d.volume = clamp(d.volume, 0, 100);
        d.duckRatio = clamp(finite(d.duckRatio, 0.3), 0.0, 1.0);
        d.cacheLimitMb = clamp(d.cacheLimitMb, CACHE_MIN_MB, CACHE_MAX_MB);
        d.theme = enumName(Theme.class, d.theme, Theme.DARK);
        d.hudAnchor = enumName(HudAnchor.class, d.hudAnchor, HudAnchor.TOP_RIGHT);
        d.hudScale = clamp(finite(d.hudScale, 1.0), HUD_SCALE_MIN, HUD_SCALE_MAX);
        d.hudOpacity = clamp(finite(d.hudOpacity, 0.85), HUD_OPACITY_MIN, 1.0);
    }

    private static double finite(double v, double fallback) {
        return Double.isFinite(v) ? v : fallback;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static <E extends Enum<E>> String enumName(Class<E> type, String v, E fallback) {
        if (v == null) return fallback.name();
        try {
            return Enum.valueOf(type, v.trim().toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException e) {
            return fallback.name();
        }
    }

    /**
     * 原子写入（临时文件 + rename）。只在序列化快照时短暂持有数据锁，磁盘写入在锁外进行（由独立写锁保证先后顺序），
     * 渲染线程读取配置不会被慢磁盘阻塞。
     */
    public void save() throws IOException {
        synchronized (writeLock) {
            String json;
            synchronized (this) {
                json = GSON.toJson(data);
            }
            write(json);
        }
    }

    private void write(String json) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".yuisync", ".json.tmp");
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 尽力保存（UI 调用，不抛异常）。 */
    public void saveQuietly() {
        try {
            save();
        } catch (IOException e) {
            LOG.warning("写入配置失败：" + e.getMessage());
        }
    }

    public Path file() {
        return file;
    }

    // ---------------- 读取 ----------------

    public synchronized String serverUrl() {
        return data.serverUrl;
    }

    public synchronized String audioDevice() {
        return data.audioDevice;
    }

    public synchronized boolean autoJoinOfficial() {
        return data.autoJoinOfficial;
    }

    public synchronized int volume() {
        return data.volume;
    }

    public synchronized boolean duckOnUnfocus() {
        return data.duckOnUnfocus;
    }

    public synchronized double duckRatio() {
        return data.duckRatio;
    }

    public synchronized int cacheLimitMb() {
        return data.cacheLimitMb;
    }

    public synchronized long cacheLimitBytes() {
        return data.cacheLimitMb * 1024L * 1024L;
    }

    public synchronized Theme theme() {
        return Theme.valueOf(data.theme);
    }

    public synchronized boolean hudEnabled() {
        return data.hudEnabled;
    }

    public synchronized HudAnchor hudAnchor() {
        return HudAnchor.valueOf(data.hudAnchor);
    }

    public synchronized double hudScale() {
        return data.hudScale;
    }

    public synchronized double hudOpacity() {
        return data.hudOpacity;
    }

    // ---------------- 修改（自动收敛，需调用 save） ----------------

    public synchronized void setServerUrl(String v) {
        data.serverUrl = v;
        normalize(data);
    }

    public synchronized void setAudioDevice(String v) {
        data.audioDevice = v;
        normalize(data);
    }

    public synchronized void setAutoJoinOfficial(boolean v) {
        data.autoJoinOfficial = v;
    }

    public synchronized void setVolume(int v) {
        data.volume = v;
        normalize(data);
    }

    public synchronized void setDuckOnUnfocus(boolean v) {
        data.duckOnUnfocus = v;
    }

    public synchronized void setDuckRatio(double v) {
        data.duckRatio = v;
        normalize(data);
    }

    public synchronized void setCacheLimitMb(int v) {
        data.cacheLimitMb = v;
        normalize(data);
    }

    public synchronized void setTheme(Theme t) {
        data.theme = t.name();
    }

    public synchronized void setHudEnabled(boolean v) {
        data.hudEnabled = v;
    }

    public synchronized void setHudAnchor(HudAnchor a) {
        data.hudAnchor = a.name();
    }

    public synchronized void setHudScale(double v) {
        data.hudScale = v;
        normalize(data);
    }

    public synchronized void setHudOpacity(double v) {
        data.hudOpacity = v;
        normalize(data);
    }

    /** 失焦时应使用的音量倍率（未开启失焦降音时恒为 1）。 */
    public synchronized float duckFactor(boolean windowFocused) {
        return windowFocused || !data.duckOnUnfocus ? 1f : (float) data.duckRatio;
    }
}
