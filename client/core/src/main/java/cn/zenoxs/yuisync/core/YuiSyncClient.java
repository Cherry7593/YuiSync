package cn.zenoxs.yuisync.core;

import cn.zenoxs.yuisync.core.audio.AudioCache;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.AudioOutput;
import cn.zenoxs.yuisync.core.audio.CompositeMusicSource;
import cn.zenoxs.yuisync.core.audio.HttpWavSource;
import cn.zenoxs.yuisync.core.audio.JavaSoundOutput;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.SharedStreamSource;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeState;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.LocalRoomTransport;
import cn.zenoxs.yuisync.core.room.OnlineRoomTransport;
import cn.zenoxs.yuisync.core.room.RoomController;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.room.VoteSkipResult;
import cn.zenoxs.yuisync.core.sync.AuthSession;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.Protocol;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.sync.TimeSource;
import cn.zenoxs.yuisync.core.sync.social.SocialApi;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * YuiSync 客户端核心门面：组装统一房间控制器、流式音频引擎、音乐来源与（按需的）同步连接。版本中立、零 Minecraft 依赖。
 * <p>
 * 没有同步服时本地私人房间照常可用（产品红线 4）；{@link #connect(String, MojangJoinHook)} 之后才有在线房间与社交。
 * 所有操作都返回 {@link CompletableFuture} 且不阻塞调用线程，可安全地从 Minecraft 主线程调用。
 */
public final class YuiSyncClient implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("YuiSync/Client");
    private final ServerBridgeState bridge = new ServerBridgeState();
    private final Builder cfg;
    private final AudioEngine engine;
    private final CompositeMusicSource sources = new CompositeMusicSource();
    private final RoomController rooms;
    private final AudioCache cache;
    private final HttpClient audioHttp;
    private final Map<String, TrackRef> catalog = new ConcurrentHashMap<>();
    private volatile SyncConnection conn;
    private volatile OnlineRoomTransport online;
    private volatile SocialApi social;
    private volatile HttpWavSource testSource;

    private YuiSyncClient(Builder b) throws IOException {
        this.cfg = b;
        Objects.requireNonNull(b.username, "username");
        this.cache = new AudioCache(b.cacheDir, b.cacheMaxBytes);
        this.audioHttp = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build();
        b.extraSources.forEach(sources::register);
        // 共享音源使用自己的 HTTP 客户端，与本机网易云请求完全隔离。
        SharedStreamSource playable = b.shareHttp == null ? new SharedStreamSource(sources)
                : new SharedStreamSource(sources, b.shareHttp);
        this.engine = new AudioEngine(playable, b.output.get());
        this.rooms = new RoomController(b.time, engine, playable, b.username, b.driftCheckIntervalMs, b.notices);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String httpUrl;
        private String username;
        private MojangJoinHook joinHook = MojangJoinHook.DEV_SKIP;
        private Supplier<AudioOutput> output = JavaSoundOutput::new;
        private Path cacheDir;
        private long cacheMaxBytes = AudioCache.DEFAULT_MAX_BYTES;
        private TimeSource time = TimeSource.monotonic();
        private long driftCheckIntervalMs = 3000;
        private Consumer<String> notices = m -> {
        };
        private SyncConnection.Options syncOptions = SyncConnection.Options.defaults();
        private Supplier<HttpClient> shareHttp;
        private final Map<String, MusicSourceProvider> extraSources = new LinkedHashMap<>();

        /** 默认同步服地址（{@link #connect()} 使用）；可不设，稍后用 {@link #connect(String, MojangJoinHook)} 指定。 */
        public Builder httpUrl(String v) {
            httpUrl = v;
            return this;
        }

        public Builder username(String v) {
            username = v;
            return this;
        }

        public Builder joinHook(MojangJoinHook v) {
            joinHook = v;
            return this;
        }

        public Builder audioOutput(Supplier<AudioOutput> v) {
            output = v;
            return this;
        }

        public Builder cacheDir(Path v) {
            cacheDir = v;
            return this;
        }

        public Builder cacheMaxBytes(long v) {
            cacheMaxBytes = v;
            return this;
        }

        public Builder timeSource(TimeSource v) {
            time = v;
            return this;
        }

        public Builder driftCheckIntervalMs(long v) {
            driftCheckIntervalMs = v;
            return this;
        }

        public Builder notices(Consumer<String> v) {
            notices = v;
            return this;
        }

        public Builder syncOptions(SyncConnection.Options v) {
            syncOptions = v;
            return this;
        }

        /** 替换共享音源专用 HTTP 客户端的创建方式（测试用；不得带 Cookie 或跟随重定向）。 */
        public Builder shareHttp(Supplier<HttpClient> v) {
            shareHttp = v;
            return this;
        }

        /** 额外音乐来源（如网易云），按注册顺序匹配。 */
        public Builder musicSource(String slot, MusicSourceProvider p) {
            extraSources.put(slot, p);
            return this;
        }

        public YuiSyncClient build() {
            Objects.requireNonNull(cacheDir, "cacheDir");
            try {
                return new YuiSyncClient(this);
            } catch (IOException e) {
                throw new UncheckedIOException("无法初始化音频缓存目录", e);
            }
        }
    }

    // ======================= 访问器 =======================

    /** 当前同步连接（未连接过为 null）。 */
    public SyncConnection connection() {
        return conn;
    }

    public ServerBridgeState bridge() {
        return bridge;
    }

    public AudioEngine engine() {
        return engine;
    }

    public RoomController rooms() {
        return rooms;
    }

    public OnlineRoomTransport onlineTransport() {
        return online;
    }

    /** 社交接口（未连接同步服时为 null）。 */
    public SocialApi social() {
        return social;
    }

    public AudioCache audioCache() {
        return cache;
    }

    public HttpClient audioHttp() {
        return audioHttp;
    }

    public CompositeMusicSource sources() {
        return sources;
    }

    // ======================= 连接 =======================

    /** 用 Builder 中的地址与握手连接同步服。 */
    public CompletableFuture<Void> connect() {
        if (cfg.httpUrl == null) return CompletableFuture.failedFuture(new SyncException("NO_SERVER", "未设置同步服地址"));
        return connect(cfg.httpUrl, cfg.joinHook);
    }

    /** 连接（或切换到）指定同步服；若已在旧服务器的在线房间里，当前播放会保留到本地私人房间。 */
    public synchronized CompletableFuture<Void> connect(String httpUrl, MojangJoinHook hook) {
        disconnectInternal(true);
        URI base = URI.create(httpUrl);
        SyncConnection c = new SyncConnection(base, cfg.username, hook, cfg.time, cfg.syncOptions);
        OnlineRoomTransport t = new OnlineRoomTransport(c);
        SocialApi s = new SocialApi(c);
        HttpWavSource tones = HttpWavSource.testTones(audioHttp, cache, c.httpBase());
        this.conn = c;
        this.online = t;
        this.social = s;
        this.testSource = tones;
        sources.register("test", tones);
        rooms.attachOnline(t);
        return c.connect().thenApply(x -> null);
    }

    /** 断开同步服（保留本地私人房间播放）。 */
    public synchronized void disconnect() {
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean notify) {
        if (conn == null) return;
        rooms.detachOnline(notify);
        conn.close();
        HttpWavSource tones = testSource;
        if (tones != null) tones.shutdown();
        sources.register("test", null);
        conn = null;
        online = null;
        social = null;
        testSource = null;
    }

    // ======================= 房间操作 =======================

    public CompletableFuture<RoomSnapshot> createRoom(String name) {
        return createRoom(name, null);
    }

    /** @param visibility {@code FRIENDS}（仅好友 / 受邀）或 {@code PUBLIC} */
    public CompletableFuture<RoomSnapshot> createRoom(String name, String visibility) {
        return bridge.manualRoomChange(rooms.createRoom(name, visibility));
    }

    public CompletableFuture<RoomSnapshot> joinRoom(String code) {
        return bridge.manualRoomChange(rooms.joinRoom(code));
    }

    public CompletableFuture<RoomSnapshot> joinRoomById(String roomId) {
        return bridge.manualRoomChange(rooms.joinRoomById(roomId));
    }

    /** 兼容旧指令和服务器推送：仅房间不存在时尝试另一个标识。 */
    public CompletableFuture<RoomSnapshot> joinRoomWithFallback(String roomId, String roomCode, boolean codeFirst) {
        return bridge.manualRoomChange(rooms.joinRoomWithFallback(roomId, roomCode, codeFirst));
    }

    public CompletableFuture<Void> leaveRoom() {
        return bridge.manualRoomChange(rooms.leaveRoom());
    }

    /** 由 MC 会话在目标连接切换完毕后驱动。直接走 ROOM_JOIN，不依赖聊天、指令或房间码。 */
    public void tryJoinOfficial(boolean enabled) {
        OnlineRoomTransport t = online;
        if (!enabled || t == null || t.connection().state() != SyncConnection.State.CONNECTED) return;
        long generation = t.readyGeneration();
        RoomSnapshot current = t.snapshot();
        var join = bridge.claimOfficialJoin(enabled, generation, current == null ? null : current.roomId());
        if (join == null) return;
        rooms.joinRoomById(join.roomId()).whenComplete((room, error) -> {
            if (t != online || generation != t.readyGeneration() || !bridge.stillCurrent(join)) return;
            if (error != null) {
                LOG.warning("自动加入官方频道失败：" + SyncException.describe(error));
            } else if (join.roomId().equals(room.roomId())) {
                cfg.notices.accept(Messages.Bridge.AUTO_JOINED);
            }
        });
    }

    /** 从同步服测试曲目清单解析 {@code tone-a / tone-b / tone-c}。 */
    public CompletableFuture<TrackRef> resolveTestTrack(String trackId) {
        TrackRef cached = catalog.get(trackId);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        SyncConnection c = conn;
        if (c == null) return CompletableFuture.failedFuture(new SyncException("OFFLINE", "测试曲目需要先连接同步服"));
        HttpRequest req = HttpRequest.newBuilder(c.httpBase().resolve("api/v1/test-audio"))
                .timeout(Duration.ofSeconds(10)).GET().build();
        return c.http().sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(res -> {
            if (res.statusCode() != 200) throw new SyncException("HTTP_" + res.statusCode(), "获取测试曲目清单失败");
            JsonObject o = JsonParser.parseString(res.body()).getAsJsonObject();
            for (JsonElement e : o.getAsJsonArray("tracks")) {
                TrackRef t = Protocol.parseTrack(e.getAsJsonObject());
                catalog.put(t.trackId(), t);
            }
            TrackRef t = catalog.get(trackId);
            if (t == null) throw new SyncException("ITEM_NOT_FOUND", "没有名为 " + trackId + " 的测试曲目");
            return t;
        });
    }

    public CompletableFuture<TrackRef> addTestTrack(String trackId) {
        return resolveTestTrack(trackId).thenCompose(t -> rooms.queueAdd(t).thenApply(x -> t));
    }

    public CompletableFuture<Void> addTrack(TrackRef t) {
        return rooms.queueAdd(t);
    }

    /**
     * 按顺序批量点歌（队列剩余容量或每人待播额度不足时部分加入，个人上限见 {@link BatchAddResult#limitReason()}）。超过队列上限（{@value LocalRoomTransport#MAX_QUEUE} 首）的部分
     * 不会发送，直接计为跳过。
     */
    public CompletableFuture<BatchAddResult> addTracks(List<TrackRef> tracks) {
        return addTracks(tracks, null);
    }

    /** @param expectedRoomId 非 null 时只往该房间加（已切房则 STALE_STATE 失败） */
    public CompletableFuture<BatchAddResult> addTracks(List<TrackRef> tracks, String expectedRoomId) {
        if (tracks != null && tracks.size() > LocalRoomTransport.MAX_QUEUE) {
            int extra = tracks.size() - LocalRoomTransport.MAX_QUEUE;
            return rooms.queueAddBatch(tracks.subList(0, LocalRoomTransport.MAX_QUEUE), expectedRoomId)
                    .thenApply(r -> r.plus(new BatchAddResult(0, extra)));
        }
        return rooms.queueAddBatch(tracks, expectedRoomId);
    }

    public CompletableFuture<Void> removeFromQueue(String itemId) {
        return rooms.queueRemove(itemId);
    }

    /** 置顶待播歌曲（下一首播放）；房间已变化则 STALE_STATE 失败。 */
    public CompletableFuture<Void> pinInQueue(String itemId, String expectedRoomId) {
        return rooms.queuePin(itemId, expectedRoomId);
    }

    /** 开关当前曲目的单曲循环；房间或曲目已变化则 STALE_STATE 失败。 */
    public CompletableFuture<Void> setSingleLoop(boolean enabled, String expectedRoomId, String expectedItemId) {
        return rooms.setSingleLoop(enabled, expectedRoomId, expectedItemId);
    }

    /** 房主修改在线房间设置（null 项不改）。 */
    public CompletableFuture<Void> updateRoomSettings(String name, String visibility, RoomPermissions.Patch permissions) {
        return rooms.updateSettings(name, visibility, permissions);
    }

    /** 同步服签发的本人 UUID（未连接 / 未鉴权为 null）。 */
    public String selfUuid() {
        SyncConnection c = conn;
        AuthSession s = c == null ? null : c.session();
        return s == null ? null : s.uuid();
    }

    /** 同步服连接状态（从未连接为 DISCONNECTED）。 */
    public SyncConnection.State connectionState() {
        SyncConnection c = conn;
        return c == null ? SyncConnection.State.DISCONNECTED : c.state();
    }

    public CompletableFuture<Void> play() {
        return rooms.play();
    }

    public CompletableFuture<Void> pause() {
        return rooms.pause();
    }

    public CompletableFuture<Void> seek(long positionMs) {
        return rooms.seek(positionMs);
    }

    public CompletableFuture<Void> skip() {
        return rooms.skip();
    }

    /** 乐观并发切歌：已不在该房间或时间轴已变化则 STALE_STATE 失败。 */
    public CompletableFuture<Void> skip(String expectedRoomId, long expectedStateVersion) {
        return rooms.skip(expectedRoomId, expectedStateVersion);
    }

    /** 投票切当前曲目（仅在线房间；非在线房间失败，不会切歌）。 */
    public CompletableFuture<VoteSkipResult> voteSkip() {
        return rooms.voteSkip();
    }

    /** 主音量 0–100（平滑过渡）。 */
    public void setVolume(int percent) {
        engine.setVolume(Math.max(0, Math.min(100, percent)) / 100f);
    }

    /** 失焦降音倍率（1 = 不降音），平滑过渡。 */
    public void setDuckFactor(float factor) {
        engine.setDuckFactor(factor);
    }

    /** 测试 / 诊断：模拟网络断线，触发自动重连与 ROOM_RESUME。 */
    public void simulateNetworkDrop() {
        SyncConnection c = conn;
        if (c != null) c.simulateNetworkDrop();
    }

    public StatusReport status() {
        RoomSnapshot s = rooms.snapshot();
        PlaybackTimeline tl = s == null ? null : s.timeline();
        boolean hasTrack = tl != null && tl.currentItem() != null && tl.status() != PlaybackStatus.STOPPED;
        double expected = hasTrack ? rooms.expectedPositionMs() : Double.NaN;
        PlaybackState st = engine.state();
        double actual = hasTrack ? engine.positionMs() : Double.NaN;
        SyncConnection c = conn;
        return new StatusReport(c == null ? SyncConnection.State.DISCONNECTED : c.state(), rooms.inOnlineRoom(),
                s == null ? null : s.name(), s == null ? null : s.roomCode(), s == null ? 0 : s.members().size(),
                tl == null ? PlaybackStatus.STOPPED : tl.status(), st,
                hasTrack ? tl.currentItem().track().title() : null, tl == null ? 0 : tl.stateVersion(),
                c == null ? 0 : c.clock().offsetMs(), c == null ? Double.NaN : c.clock().rttMs(), expected, actual,
                engine.volume());
    }

    @Override
    public void close() {
        synchronized (this) {
            disconnectInternal(false);
        }
        rooms.close();
        engine.close();
        audioHttp.shutdownNow();
    }
}
