package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.ui.CoverHosts;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * 「我的收藏」：每个游戏账号一个本机 JSON（{@code <目录>/<玩家 UUID>.json}），按网易云歌曲 ID 去重，新收藏在前。
 * <p>
 * 只保存歌曲 ID 与展示元数据，绝不保存凭据、音频或音频直链，也不联网。所有读写都在同一个后台线程上按提交顺序执行；
 * 每次修改先重读磁盘再原子替换，落盘成功后才更新 {@link View}。文件读不懂时报错并原样保留，绝不覆盖。
 */
public final class FavoritesStore implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("YuiSync/Favorites");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final int VERSION = 1;
    private static final long CLOSE_WAIT_MS = 3000;
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)MUSIC_[UA]\\b|__csrf");
    /** {@link NeteaseClient#clean} 只去掉带协议的链接，这里补上无协议地址；普通歌名里的 // 不受影响。 */
    private static final Pattern BARE_LINK = Pattern.compile("(?i)//[a-z0-9-]+(\\.[a-z0-9-]+)+/|music\\.(126\\.net|163\\.com)");

    public enum State { LOADING, READY, FAILED }

    /** 某个账号收藏的不可变视图，渲染线程可直接读取。 */
    public record View(State state, List<NeteaseTrack> tracks, Set<Long> ids) {
        private static final View LOADING = new View(State.LOADING, List.of(), Set.of());
        private static final View FAILED = new View(State.FAILED, List.of(), Set.of());

        public boolean contains(TrackRef track) {
            return ids.contains(songId(track));
        }
    }

    private final Path dir;
    private final ExecutorService io;
    private final Map<UUID, View> views = new ConcurrentHashMap<>();

    public FavoritesStore(Path dir) {
        this(dir, Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "yuisync-favorites");
            t.setDaemon(true);
            return t;
        }));
    }

    /** @param io 必须是单线程执行器（落盘顺序由它保证） */
    FavoritesStore(Path dir, ExecutorService io) {
        this.dir = dir;
        this.io = io;
    }

    /** 网易云歌曲 ID；不是网易云曲目时返回 0（不可收藏）。 */
    public static long songId(TrackRef t) {
        if (t == null || !NeteaseTrack.SOURCE.equals(t.source()) || !NeteaseTrack.digits(t.trackId(), 19)) return 0;
        try {
            return Long.parseLong(t.trackId());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 当前视图，不阻塞；首次访问某账号时在后台加载。 */
    public View view(UUID account) {
        View v = views.get(account);
        if (v != null) return v;
        if (views.putIfAbsent(account, View.LOADING) == null) load(account);
        return views.get(account);
    }

    /** 上次读取失败时重试（玩家可能已修好文件）；其他状态不做任何事。 */
    public void retryFailed(UUID account) {
        if (views.replace(account, View.FAILED, View.LOADING)) load(account);
    }

    private void load(UUID account) {
        try {
            io.execute(() -> {
                try {
                    readAndPublish(account);
                } catch (SyncException ignored) {
                    // 已发布 FAILED 视图
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 正在关闭
        }
    }

    /**
     * 收藏 / 取消收藏（幂等，表达目标状态而非翻转，重复点击不会乱）。落盘成功后完成；失败时收藏保持原样，
     * 异常信息是可直接展示的玩家文案。
     */
    public CompletableFuture<Void> set(UUID account, TrackRef track, boolean favorite) {
        NeteaseTrack item = sanitize(track);
        if (item == null) return CompletableFuture.failedFuture(saveFailed(null));
        CompletableFuture<Void> f = new CompletableFuture<>();
        try {
            io.execute(() -> {
                try {
                    apply(account, item, favorite);
                    f.complete(null);
                } catch (RuntimeException e) {
                    f.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            f.completeExceptionally(saveFailed(e));
        }
        return f;
    }

    private void apply(UUID account, NeteaseTrack item, boolean favorite) {
        View cur = readAndPublish(account);
        if (cur.ids().contains(item.id()) == favorite) return;
        List<NeteaseTrack> next = new ArrayList<>(cur.tracks());
        if (favorite) next.add(0, item);
        else next.removeIf(t -> t.id() == item.id());
        try {
            write(file(account), next);
        } catch (IOException | RuntimeException e) {
            LOG.warning("写入收藏失败：" + e.getClass().getSimpleName());
            throw saveFailed(e);
        }
        views.put(account, ready(next));
    }

    private View readAndPublish(UUID account) {
        try {
            View v = ready(read(file(account)));
            views.put(account, v);
            return v;
        } catch (IOException | RuntimeException e) {
            // 不输出文件内容，只说明读不了。
            LOG.warning("读取收藏失败，已保留原文件：" + e.getClass().getSimpleName());
            views.put(account, View.FAILED);
            throw new SyncException("FAVORITES_READ", Messages.Favorites.READ_FAILED, e);
        }
    }

    private static SyncException saveFailed(Throwable cause) {
        return new SyncException("FAVORITES_SAVE", Messages.Favorites.SAVE_FAILED, cause);
    }

    private static View ready(List<NeteaseTrack> tracks) {
        Map<Long, NeteaseTrack> byId = new LinkedHashMap<>();
        for (NeteaseTrack t : tracks) byId.putIfAbsent(t.id(), t);
        return new View(State.READY, List.copyOf(byId.values()), Set.copyOf(byId.keySet()));
    }

    Path file(UUID account) {
        return dir.resolve(account + ".json");
    }

    // ======================= 编解码 =======================

    /** 房间曲目来自其他成员：只留 ID 与净化后的展示信息；不可收藏时返回 null。 */
    private static NeteaseTrack sanitize(TrackRef t) {
        long id = songId(t);
        if (id <= 0) return null;
        String title = display(t.title());
        List<String> artists = t.artists().stream().map(FavoritesStore::display).filter(a -> !a.isEmpty()).toList();
        return new NeteaseTrack(id, new TrackRef(NeteaseTrack.SOURCE, Long.toString(id), title.isEmpty() ? "未知歌曲" : title,
                artists, t.durationMs(), cover(t.coverUrl())), null, false);
    }

    /** 展示文本；疑似夹带凭据或地址时整段丢弃（返回空串）。 */
    private static String display(String s) {
        String t = NeteaseClient.clean(s);
        return CREDENTIAL.matcher(t).find() || BARE_LINK.matcher(t).find() ? "" : t;
    }

    /** 网易云音频直链与封面同属一个 CDN 域名：除域名外还要求路径是图片且不带参数。 */
    private static String cover(String url) {
        String u = NeteaseClient.httpsImage(url);
        if (u == null || !CoverHosts.allowed(u) || CREDENTIAL.matcher(u).find()) return null;
        URI uri = URI.create(u);
        return uri.getRawQuery() == null && uri.getRawFragment() == null ? u : null;
    }

    /** 文件不存在为空列表；任何结构、类型或版本不符都抛异常（不做宽松转换），由调用方保留原文件。 */
    private static List<NeteaseTrack> read(Path file) throws IOException {
        String json;
        try {
            json = Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return List.of();
        }
        // 不用 JsonParser：它会切到宽松模式，接受注释、单引号等非标准 JSON。
        JsonReader reader = new JsonReader(new StringReader(json));
        JsonObject root = GSON.getAdapter(JsonElement.class).read(reader).getAsJsonObject();
        if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("收藏文件末尾有多余内容");
        if (integer(root.get("version")) != VERSION) throw new IOException("不支持的收藏文件版本");
        List<NeteaseTrack> out = new ArrayList<>();
        for (JsonElement e : root.getAsJsonArray("tracks")) {
            JsonObject o = e.getAsJsonObject();
            List<String> artists = new ArrayList<>();
            for (JsonElement a : o.getAsJsonArray("artists")) artists.add(string(a));
            NeteaseTrack t = sanitize(new TrackRef(NeteaseTrack.SOURCE, string(o.get("id")), string(o.get("title")),
                    artists, integer(o.get("durationMs")), o.has("coverUrl") ? string(o.get("coverUrl")) : null));
            if (t == null) throw new IOException("收藏条目的歌曲 ID 无效");
            out.add(t);
        }
        return out;
    }

    private static String string(JsonElement e) throws IOException {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw new IOException("收藏文件字段类型不符");
        return e.getAsString();
    }

    /** 只接受精确整数：getAsInt / getAsLong 会把小数截断、把超大数回绕。 */
    private static long integer(JsonElement e) throws IOException {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber() || !NeteaseTrack.digits(e.getAsString(), 18)) {
            throw new IOException("收藏文件字段类型不符");
        }
        return Long.parseLong(e.getAsString());
    }

    private static void write(Path file, List<NeteaseTrack> tracks) throws IOException {
        JsonArray list = new JsonArray();
        for (NeteaseTrack t : tracks) {
            JsonObject o = new JsonObject();
            o.addProperty("id", t.ref().trackId());
            o.addProperty("title", t.ref().title());
            JsonArray artists = new JsonArray();
            t.ref().artists().forEach(artists::add);
            o.add("artists", artists);
            o.addProperty("durationMs", t.ref().durationMs());
            if (t.ref().coverUrl() != null) o.addProperty("coverUrl", t.ref().coverUrl());
            list.add(o);
        }
        JsonObject root = new JsonObject();
        root.addProperty("version", VERSION);
        root.add("tracks", list);

        Path parent = file.getParent();
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".favorites", ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(GSON.toJson(root).getBytes(StandardCharsets.UTF_8));
                while (buf.hasRemaining()) ch.write(buf);
                ch.force(true);
            }
            // 不退化为普通替换：文件系统不支持原子替换时宁可报保存失败，也不冒丢掉旧收藏的风险。
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 等已提交的修改落盘后关闭（最多 3 秒）。 */
    @Override
    public void close() {
        io.shutdown();
        try {
            if (!io.awaitTermination(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS)) LOG.warning("收藏未能在退出前全部写完");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
