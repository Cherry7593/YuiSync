package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.JavaSoundOutput;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeState;
import cn.zenoxs.yuisync.core.config.YuiSyncConfig;
import cn.zenoxs.yuisync.core.lyrics.LyricTimeline;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.CoverCache;
import cn.zenoxs.yuisync.core.netease.CredentialStore;
import cn.zenoxs.yuisync.core.netease.FavoritesStore;
import cn.zenoxs.yuisync.core.netease.NeteaseApi;
import cn.zenoxs.yuisync.core.netease.NeteaseClient;
import cn.zenoxs.yuisync.core.netease.NeteaseMusicSource;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.ui.LyricsCache;
import cn.zenoxs.yuisync.mod.ui.UiTextures;
import net.minecraft.ChatFormatting;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Mod 会话：持有配置、网易云客户端与 {@link YuiSyncClient}（启动即创建，本地私人房间离线可用），以及界面共享状态
 * （社交 / 网易云 / 纹理 / 歌词）。所有阻塞操作都在后台线程执行，绝不占用 Minecraft 主线程。
 */
public final class YuiSyncSession {
    static final URI NETEASE_BASE = URI.create("https://music.163.com");
    /** 封面统一取图尺寸（房间页与 HUD 共用同一张纹理）。 */
    public static final int COVER_PX = 160;

    /** 最近一条提示（界面内轻提示用）。 */
    public record Notice(String text, boolean error, long atMs) {
    }

    private final YuiSyncConfig config;
    private final HttpClient neteaseHttp;
    private final NeteaseClient netease;
    private final NeteaseMusicSource neteaseSource;
    private final CoverCache covers;
    private final ScheduledExecutorService background;
    private final ExecutorService imagePool;
    /** 配置落盘专用（渲染线程上绝不写盘）；连续修改合并为一次写入。 */
    private final ExecutorService io;
    private final java.util.concurrent.atomic.AtomicBoolean savePending = new java.util.concurrent.atomic.AtomicBoolean();
    private final YuiSyncClient client;
    private final SocialState social;
    private final NeteaseState ncm;
    private final UiTextures textures;
    private final LyricsCache lyrics;
    private final FavoritesStore favorites;
    /** 当前 MC 服务器会话的 {@code yuisync:bridge} 状态（服务器推送地址临时生效，不落盘）。 */
    private final ServerBridgeState bridge;
    /** 最近一次发起的连接（一键进房在连接中时复用，避免重复重连）。 */
    private volatile CompletableFuture<Void> lastConnect;
    private volatile boolean closing;
    private volatile boolean focused = true;
    private volatile boolean devAuth;
    private volatile Notice lastNotice;
    private int fmTicks;

    YuiSyncSession() {
        Path configDir = McBridge.configDir();
        this.config = YuiSyncConfig.load(configDir.resolve("yuisync.json"));
        this.favorites = new FavoritesStore(configDir.resolve("yuisync-favorites"));
        Path dataDir = McBridge.gameDir().resolve("yuisync");
        this.neteaseHttp = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(10)).build();
        this.netease = new NeteaseClient(new NeteaseApi(neteaseHttp, NETEASE_BASE,
                new CredentialStore(configDir.resolve("yuisync-netease.secret"))));
        this.background = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "yuisync-netease"));
        this.imagePool = Executors.newSingleThreadExecutor(r -> {
            Thread t = daemon(r, "yuisync-image");
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        this.io = Executors.newSingleThreadExecutor(r -> daemon(r, "yuisync-io"));
        this.client = YuiSyncClient.builder()
                .username(McBridge.username())
                .audioOutput(() -> new JavaSoundOutput(config.audioDevice()))
                .cacheDir(dataDir.resolve("cache"))
                .cacheMaxBytes(config.cacheLimitBytes())
                .notices(this::notice)
                .build();
        this.bridge = client.bridge();
        try {
            this.neteaseSource = new NeteaseMusicSource(netease, neteaseHttp, client.audioCache());
            this.covers = new CoverCache(neteaseHttp, dataDir.resolve("covers"), CoverCache.DEFAULT_MAX_BYTES);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        client.sources().register("netease", neteaseSource);
        client.setVolume(config.volume());
        applyDuck();
        this.social = new SocialState(this);
        this.ncm = new NeteaseState(this, netease, neteaseSource, background);
        // 私人漫游跟随房间快照（房间事件线程回调，不阻塞）：界面关闭后也会持续续歌，切房 / 退房 / 失权自动停。
        client.rooms().addSnapshotListener(s -> ncm.fm().onRoomSnapshot(s, client.selfUuid()));
        this.textures = new UiTextures(covers, imagePool, COVER_PX);
        this.lyrics = new LyricsCache(t -> {
            if (!neteaseSource.supports(t)) return LyricTimeline.EMPTY;
            try {
                return netease.lyrics(Long.parseLong(t.trackId()));
            } catch (IOException e) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }, background, 16);
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public YuiSyncClient client() {
        return client;
    }

    public YuiSyncConfig config() {
        return config;
    }

    public NeteaseClient netease() {
        return netease;
    }

    public SocialState social() {
        return social;
    }

    public NeteaseState ncm() {
        return ncm;
    }

    public UiTextures textures() {
        return textures;
    }

    public LyricsCache lyrics() {
        return lyrics;
    }

    // ---------------- 我的收藏（按当前游戏账号隔离，只在本机） ----------------

    public UUID accountId() {
        return McBridge.profileId();
    }

    public FavoritesStore.View favorites(UUID account) {
        return favorites.view(account);
    }

    public CompletableFuture<Void> setFavorite(UUID account, TrackRef track, boolean favorite) {
        return favorites.set(account, track, favorite);
    }

    /** 打开收藏页时调用：上次读取失败则重读。 */
    public void retryFavorites() {
        favorites.retryFailed(McBridge.profileId());
    }

    public ServerBridgeState bridge() {
        return bridge;
    }

    /** 当前 MC 服务器已检测到 YuiSync 服务端插件（收到过合法 {@code SERVER_HELLO}）。 */
    public boolean serverBridgeActive() {
        return bridge.serverHasPlugin();
    }

    /** 在后台线程执行阻塞调用。 */
    public <T> CompletableFuture<T> async(Callable<T> task) {
        CompletableFuture<T> f = new CompletableFuture<>();
        background.execute(() -> {
            try {
                f.complete(task.call());
            } catch (Exception e) {
                f.completeExceptionally(e);
            }
        });
        return f;
    }

    /** 异步落盘配置（可在任意线程调用，短时间内多次修改只写一次）。 */
    public void saveConfig() {
        if (!savePending.compareAndSet(false, true)) return;
        try {
            io.execute(() -> {
                savePending.set(false);
                config.saveQuietly();
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            savePending.set(false);
        }
    }

    // ---------------- 提示 ----------------

    /** 线程安全：聊天栏提示 + 界面内轻提示。 */
    public void notice(String message) {
        lastNotice = new Notice(message, false, System.currentTimeMillis());
        McBridge.chat(message);
    }

    /** 只在界面内轻提示（不进聊天栏）。 */
    public void toast(String message) {
        lastNotice = new Notice(message, false, System.currentTimeMillis());
    }

    public void toastError(Throwable e) {
        toastError(SyncException.describe(e));
    }

    public void toastError(String message) {
        lastNotice = new Notice(message, true, System.currentTimeMillis());
    }

    public Notice lastNotice() {
        return lastNotice;
    }

    // ---------------- 同步服 ----------------

    /** 玩家手动指定同步服（设置页「保存并重连」/ 指令）：落盘，并在本服会话内优先于服务器推送地址。 */
    public CompletableFuture<Void> connect(String httpUrl, boolean dev) {
        URI uri;
        try {
            uri = URI.create(httpUrl.trim());
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(new SyncException("BAD_URL", "地址格式不对：" + httpUrl));
        }
        if (uri.getScheme() == null || !(uri.getScheme().equals("http") || uri.getScheme().equals("https")) || uri.getHost() == null) {
            return CompletableFuture.failedFuture(new SyncException("BAD_URL", "地址需以 http:// 或 https:// 开头"));
        }
        config.setServerUrl(httpUrl.trim());
        saveConfig();
        String url = config.serverUrl();
        bridge.onManualConnect(url);
        return connectRaw(url, dev);
    }

    /** 以服务器推送的临时地址连接：绝不写入 {@code yuisync.json}。 */
    CompletableFuture<Void> connectTemporary(String url) {
        bridge.onConnectStarted(url, true);
        return connectRaw(url, false);
    }

    /** 恢复到本地保存地址（退服后），不改写配置。 */
    CompletableFuture<Void> connectSaved(String url) {
        bridge.onConnectStarted(url, false);
        return connectRaw(url, false);
    }

    /** 连接（或切换到）指定地址，不改写配置。 */
    private CompletableFuture<Void> connectRaw(String url, boolean dev) {
        devAuth = dev;
        MojangJoinHook hook = dev ? MojangJoinHook.DEV_SKIP : McBridge.mojangJoinHook();
        CompletableFuture<Void> f;
        try {
            // 切换连接会关闭旧连接、重建适配层：放到后台线程，不占用渲染线程。
            f = CompletableFuture.supplyAsync(() -> client.connect(url, hook), io).thenCompose(x -> x);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.failedFuture(new SyncException("CLOSED", "客户端正在关闭"));
        }
        lastConnect = f;
        f.whenComplete((v, e) -> McBridge.onMain(() -> {
            social.attach(client.social());
            if (e == null) social.refreshAll();
        }));
        return f;
    }

    /** 最近一次尚未完成的连接（没有则 null）。 */
    CompletableFuture<Void> pendingConnect() {
        CompletableFuture<Void> f = lastConnect;
        return f == null || f.isDone() ? null : f;
    }

    /** 断开同步服（保留本地私人房间），在后台线程执行。 */
    void disconnectSync() {
        bridge.onDisconnected();
        lastConnect = null;
        try {
            io.execute(() -> {
                client.disconnect();
                McBridge.onMain(() -> social.attach(client.social()));
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // 正在关闭：shutdown() 会关闭连接
        }
    }

    boolean closing() {
        return closing;
    }

    /** 大厅「重连」：正在使用本服临时推送地址时重连它，否则用已保存的地址。 */
    public CompletableFuture<Void> reconnect() {
        String saved = config.serverUrl();
        String url = bridge.reconnectTargetUrl(saved);
        if (url == null) {
            return CompletableFuture.failedFuture(new SyncException("NO_SERVER", "请先在设置里填写同步服务器地址"));
        }
        bridge.onConnectStarted(url, bridge.isTemporaryTarget(url, saved));
        return connectRaw(url, devAuth);
    }

    /** 启动时若已配置同步服则自动连接（失败只提示，不影响私人房间）。 */
    void autoConnect() {
        String url = config.serverUrl();
        if (url == null || url.isBlank()) return;
        connectSaved(url).exceptionally(e -> {
            if (!SyncException.hasCode(e, "CLOSED")) McBridge.chat(Messages.Lobby.SYNC_DISCONNECTED + "：" + SyncException.describe(e), ChatFormatting.GRAY);
            return null;
        });
    }

    // ---------------- 网易云登录（指令入口） ----------------

    void startLogin() {
        ncm.startLogin(true);
    }

    CompletableFuture<Void> logout() {
        return ncm.logout();
    }

    // ---------------- 音频与缓存 ----------------

    /**
     * 主线程 tick：等切服完成后再检查自动入房；私人漫游每秒兜底检查一次（空闲时没有新快照）。
     */
    void onClientTick() {
        if (!closing && pendingConnect() == null) client.tryJoinOfficial(config.autoJoinOfficial());
        if (++fmTicks < 20) return;
        fmTicks = 0;
        if (ncm.fm().active()) ncm.fm().onRoomSnapshot(client.rooms().snapshot(), client.selfUuid());
    }

    /** 每个客户端 tick 由主线程调用；仅在焦点变化时更新。 */
    void onWindowFocus(boolean nowFocused) {
        if (nowFocused == focused) return;
        focused = nowFocused;
        applyDuck();
    }

    public void applyDuck() {
        client.setDuckFactor(config.duckFactor(focused));
    }

    /** 实时调音量（拖动中）；{@code persist} 时落盘。 */
    public void setVolume(int percent, boolean persist) {
        config.setVolume(percent);
        if (persist) saveConfig();
        client.setVolume(config.volume());
    }

    void setVolume(int percent) {
        setVolume(percent, true);
    }

    CompletableFuture<JavaSoundOutput.DeviceStatus> audioDevice(String name) {
        var result = client.engine().audioDevice(name);
        if (name == null) return result;
        return result.thenApply(status -> {
            config.setAudioDevice(status.configured());
            saveConfig();
            return status;
        });
    }

    public void setDuck(boolean on) {
        config.setDuckOnUnfocus(on);
        saveConfig();
        applyDuck();
    }

    public void setCacheLimitMb(int mb) {
        config.setCacheLimitMb(mb);
        saveConfig();
        long bytes = config.cacheLimitBytes();
        background.execute(() -> client.audioCache().setMaxBytes(bytes));
    }

    public CompletableFuture<Long> clearCache() {
        return async(() -> client.audioCache().clear());
    }

    void shutdown() {
        closing = true;
        io.shutdownNow();
        config.saveQuietly();
        favorites.close();
        ncm.cancelLogin();
        background.shutdownNow();
        imagePool.shutdownNow();
        textures.close();
        client.close();
        neteaseSource.shutdown();
        covers.close();
        neteaseHttp.shutdownNow();
    }
}
