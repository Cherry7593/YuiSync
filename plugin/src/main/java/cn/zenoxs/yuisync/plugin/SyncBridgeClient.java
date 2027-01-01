package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import static cn.zenoxs.yuisync.plugin.TrackText.obj;
import static cn.zenoxs.yuisync.plugin.TrackText.str;

/**
 * YuiSync 同步服桥接客户端（对接 {@code server/src/bridge}）。
 *
 * <ul>
 *   <li>{@code /bridge/ws?v=1}：以 {@code Authorization: Bearer} 头直连，建连即收 {@code BRIDGE_SNAPSHOT}，
 *       之后按 {@code BRIDGE_CHANNEL_TRACK} / {@code BRIDGE_PLAYER_LISTENING} 增量维护本地缓存；
 *       断线指数退避重连，重连后以新快照整体替换缓存。</li>
 *   <li>{@code GET /api/v1/bridge/rooms/:roomIdOrCode}、{@code POST /api/v1/bridge/channel/control}：异步 HTTP。</li>
 *   <li>{@code GET/POST /api/v1/bridge/channel/idle-playlist}：查询或更新空闲歌单，更新超时 65 秒。</li>
 * </ul>
 *
 * <p>线程模型：所有网络 I/O 与回调都跑在本实例私有的守护线程池里（线程名前缀 {@value #THREAD_NAME_PREFIX}），
 * 绝不阻塞调用线程；{@link #channel()} / {@link #listening(UUID)} 为无锁 O(1) 读，可在 MC 主线程直接调用。
 * {@code onChannel} 在桥接线程上回调，插件需自行切回主线程。{@link #close()} 关闭连接并回收全部线程。
 *
 * <p>缓存只反映「当前连接上」已同步的状态：未连上或断线期间一律视为空缓存（返回 null），避免展示过期数据。
 * 返回给调用方的 {@link JsonObject} 均为深拷贝，可随意修改。
 */
public final class SyncBridgeClient implements AutoCloseable {

    /** 本类创建的所有线程名前缀（测试据此检查线程残留）。 */
    static final String THREAD_NAME_PREFIX = "YuiSync-Bridge-";

    private static final Logger LOG = Logger.getLogger(SyncBridgeClient.class.getName());
    private static final AtomicInteger INSTANCE_SEQ = new AtomicInteger();
    private static final Set<String> ACTIONS = Set.of("skip", "pause", "resume");
    private static final int MAX_ACTOR_NAME = 64;
    private static final int MAX_ROOM_KEY = 64;
    /** 单条 WS 消息上限（字符），防止异常大帧撑爆内存。 */
    private static final int MAX_MESSAGE_CHARS = 4 * 1024 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration IDLE_UPDATE_TIMEOUT = Duration.ofSeconds(65);
    private static final String IDLE_PATH = "/api/v1/bridge/channel/idle-playlist";
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(2);

    private final String httpBase;
    private final URI wsUri;
    private final String authHeader;
    private final Consumer<JsonObject> onChannel;
    private final long reconnectMinMs;
    private final long reconnectMaxMs;
    private final long pingIntervalMs;
    private final String threadPrefix;

    private final Object lock = new Object();
    // ---- 以下字段受 lock 保护 ----
    private Consumer<SyncBridgeClient> onConnected;
    private boolean started;
    private boolean closedLocked;
    /** 连接代次：每次发起连接 / 判定断线都会自增，旧连接的迟到事件据此丢弃。 */
    private long generation;
    private WebSocket socket;
    private int failures;
    private ScheduledFuture<?> reconnectTask;
    private ScheduledFuture<?> watchdogTask;
    private HttpClient http;
    private ScheduledThreadPoolExecutor executor;

    private long lastInboundNanos;

    /** null 唯一表示未就绪；重连快照与断线清空通过一次引用替换发布。 */
    private volatile BridgeSnapshot snapshot;

    /**
     * @param base      同步服 HTTP 基址，如 {@code http://127.0.0.1:8787}（可带路径前缀，不带结尾斜杠亦可）
     * @param token     {@code YUISYNC_BRIDGE_TOKEN}
     * @param onChannel 官方频道开始播放新曲目时回调（桥接线程上调用，负载为 BRIDGE_CHANNEL_TRACK 视图）
     */
    public SyncBridgeClient(URI base, String token, Consumer<JsonObject> onChannel) {
        this(base, token, onChannel, Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(20));
    }

    /** 可调重连退避与心跳间隔（测试用）。 */
    SyncBridgeClient(URI base, String token, Consumer<JsonObject> onChannel,
                     Duration reconnectMin, Duration reconnectMax, Duration pingInterval) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(token, "token");
        this.onChannel = Objects.requireNonNull(onChannel, "onChannel");
        String trimmed = token.trim();
        if (trimmed.isEmpty() || trimmed.chars().anyMatch(c -> c <= 0x20 || c > 0x7e)) {
            throw new IllegalArgumentException("桥接令牌不能为空或包含空白 / 控制字符");
        }
        String scheme = base.getScheme() == null ? "" : base.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("同步服地址必须是 http(s):// URL");
        }
        if (base.getRawAuthority() == null || base.getHost() == null || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null) {
            throw new IllegalArgumentException("同步服地址缺少主机名");
        }
        String path = base.getRawPath() == null ? "" : base.getRawPath();
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        this.httpBase = scheme + "://" + base.getRawAuthority() + path;
        this.wsUri = URI.create((scheme.equals("https") ? "wss" : "ws") + "://" + base.getRawAuthority() + path + "/bridge/ws?v=1");
        this.authHeader = "Bearer " + trimmed;
        this.reconnectMinMs = Math.max(1, reconnectMin.toMillis());
        this.reconnectMaxMs = Math.max(this.reconnectMinMs, reconnectMax.toMillis());
        this.pingIntervalMs = Math.max(10, pingInterval.toMillis());
        this.threadPrefix = THREAD_NAME_PREFIX + INSTANCE_SEQ.incrementAndGet() + "-";
    }

    // =========================================================================
    // 生命周期

    /** 启动后台连接（幂等，非阻塞）。已关闭的实例不可再启动。 */
    public void start() {
        start(ignored -> {});
    }

    /** 仅在每次连接的第一个已认证快照后回调，包括自动重连。 */
    void start(Consumer<SyncBridgeClient> onConnected) {
        synchronized (lock) {
            if (closedLocked) throw new IllegalStateException("SyncBridgeClient 已关闭");
            if (started) return;
            this.onConnected = Objects.requireNonNull(onConnected);
            started = true;
            // JDK Cleaner 持有 HttpClientImpl 及其 executor，工厂若捕获 this 会反向保活
            // HttpClientFacade 本身，导致 Cleaner 永远无法清理，连带旧插件加载器一起泄漏。
            ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(2,
                    Thread.ofPlatform().name(threadPrefix, 1).daemon(true)
                            .inheritInheritableThreadLocals(false).factory());
            ex.setRemoveOnCancelPolicy(true);
            ex.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            ex.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
            executor = ex;
            http = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1) // 明文 h2c Upgrade 会被同步服的 WS 升级路由拒绝
                    .executor(ex)
                    .connectTimeout(CONNECT_TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            watchdogTask = ex.scheduleWithFixedDelay(this::watchdog, pingIntervalMs, pingIntervalMs, TimeUnit.MILLISECONDS);
            ex.execute(this::connect);
        }
    }

    /**
     * 关闭连接、取消重连并回收全部线程（幂等）。在非桥接线程上调用时会等待线程退出（最多数秒）；
     * 在 {@code onChannel} 回调内调用则只发起关闭、不等待，避免自锁。
     */
    @Override
    public void close() {
        WebSocket ws;
        HttpClient h;
        ScheduledThreadPoolExecutor ex;
        synchronized (lock) {
            if (closedLocked) return;
            closedLocked = true;
            onConnected = null;
            generation++;
            ws = socket;
            socket = null;
            cancel(reconnectTask);
            cancel(watchdogTask);
            reconnectTask = null;
            watchdogTask = null;
            snapshot = null;
            h = http;
            http = null;
            ex = executor;
            executor = null;
        }
        // 在本实例线程（或 HttpClient 选择器线程）上关闭时不能等待自己退出。
        String threadName = Thread.currentThread().getName();
        boolean ownThread = threadName.startsWith(threadPrefix) || threadName.endsWith("-SelectorManager");
        if (ws != null) {
            try {
                CompletableFuture<WebSocket> f = ws.sendClose(WebSocket.NORMAL_CLOSURE, "plugin shutdown");
                if (!ownThread) f.get(CLOSE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // 关闭帧发不出去无所谓，下面直接 abort。
            }
            ws.abort();
        }
        if (h != null) {
            h.shutdownNow();
            if (!ownThread) {
                try {
                    h.awaitTermination(CLOSE_WAIT);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (ex != null) {
            ex.shutdownNow();
            if (!ownThread) {
                try {
                    ex.awaitTermination(CLOSE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    // =========================================================================
    // 缓存读取（无锁 O(1)）

    /** 已认证且已收到快照的连接存活中。 */
    public boolean connected() {
        return snapshot != null;
    }

    /**
     * 官方频道视图（快照里的 {@code officialChannel} 或最近一次 {@code BRIDGE_CHANNEL_TRACK}）。
     * 频道未启用时为 {@code enabled: false} 的完整对象；未连接 / 未同步时返回 null。
     */
    public JsonObject channel() {
        BridgeSnapshot current = snapshot;
        return current == null ? null : current.channel();
    }

    /** 玩家此刻「正在听」视图（PlayerListeningView）；不在任何房间、断线宽限中或缓存为空时返回 null。 */
    public JsonObject listening(UUID uuid) {
        BridgeSnapshot current = snapshot;
        return current == null || uuid == null ? null : current.listening(uuid);
    }

    // =========================================================================
    // HTTP

    /** 按 roomId 或房间码（大小写不敏感）查房间；房间不存在时以 null 完成。 */
    public CompletableFuture<JsonObject> room(String roomIdOrCode) {
        String key = roomIdOrCode == null ? "" : roomIdOrCode.trim();
        if (key.isEmpty()) return CompletableFuture.failedFuture(new IllegalArgumentException("房间号不能为空"));
        // 服务端 roomId / 房间码都不超过 64 字符：超长必然不存在，不必发请求。
        if (key.length() > MAX_ROOM_KEY) return CompletableFuture.completedFuture(null);
        String encoded = URLEncoder.encode(key, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(httpBase + "/api/v1/bridge/rooms/" + encoded)).GET();
        return send(b, true);
    }

    /**
     * 管理员级控制官方频道：{@code skip} / {@code pause} / {@code resume}。
     * 成功返回服务端结果（{@code ok, action, stateVersion, status, currentTrack}）；
     * 服务端拒绝时以 {@link BridgeHttpException} 异常完成（例如 409 {@code NOTHING_TO_PLAY}）。
     */
    public CompletableFuture<JsonObject> control(String action, String actorName) {
        if (action == null || !ACTIONS.contains(action)) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("action 仅支持 skip / pause / resume"));
        }
        JsonObject body = new JsonObject();
        body.addProperty("action", action);
        String actor = sanitizeActor(actorName);
        if (actor != null) body.addProperty("actorName", actor);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(httpBase + "/api/v1/bridge/channel/control"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        return send(b, false);
    }

    CompletableFuture<IdlePlaylist> idlePlaylist() {
        return send(HttpRequest.newBuilder(URI.create(httpBase + IDLE_PATH)).GET(), false)
                .thenApply(IdlePlaylist::parse);
    }

    CompletableFuture<IdlePlaylist> setIdlePlaylist(String source, boolean shuffle) {
        String url = IdlePlaylistConfig.normalize(source);
        if (url == null) return CompletableFuture.failedFuture(new IllegalArgumentException(IdlePlaylistConfig.INVALID_SOURCE));
        return updateIdle("set", url, shuffle);
    }

    CompletableFuture<IdlePlaylist> shuffleIdlePlaylist(boolean shuffle) {
        return updateIdle("shuffle", null, shuffle);
    }

    CompletableFuture<IdlePlaylist> refreshIdlePlaylist(boolean shuffle) {
        return updateIdle("refresh", null, shuffle);
    }

    private CompletableFuture<IdlePlaylist> updateIdle(String action, String url, boolean shuffle) {
        JsonObject body = new JsonObject();
        body.addProperty("action", action);
        if (url != null) body.addProperty("source", url);
        body.addProperty("shuffle", shuffle);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(httpBase + IDLE_PATH))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        return send(request, false, IDLE_UPDATE_TIMEOUT).thenApply(json -> {
            IdlePlaylist result = IdlePlaylist.parse(json);
            if (!result.enabled() || result.shuffle() != shuffle || (url != null && !url.equals(result.url()))) {
                throw new BridgeHttpException(200, "BAD_RESPONSE", "同步服返回的空闲歌单与请求不一致");
            }
            return result;
        });
    }

    private CompletableFuture<JsonObject> send(HttpRequest.Builder builder, boolean nullOn404) {
        return send(builder, nullOn404, REQUEST_TIMEOUT);
    }

    private CompletableFuture<JsonObject> send(HttpRequest.Builder builder, boolean nullOn404, Duration timeout) {
        HttpClient h;
        synchronized (lock) {
            if (closedLocked) return CompletableFuture.failedFuture(new IllegalStateException("SyncBridgeClient 已关闭"));
            h = http;
        }
        if (h == null) return CompletableFuture.failedFuture(new IllegalStateException("SyncBridgeClient 尚未 start()"));
        HttpRequest req = builder
                .header("Authorization", authHeader)
                .header("Accept", "application/json")
                .timeout(timeout)
                .build();
        try {
            return h.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                    .thenApply(resp -> handleResponse(resp, nullOn404));
        } catch (RuntimeException e) {
            // 与 close() 竞争时客户端可能已关闭。
            return CompletableFuture.failedFuture(e);
        }
    }

    private static JsonObject handleResponse(HttpResponse<String> resp, boolean nullOn404) {
        int status = resp.statusCode();
        if (status == 404 && nullOn404) return null;
        JsonObject json = parseObject(resp.body());
        if (status >= 200 && status < 300) {
            if (json == null) throw new BridgeHttpException(status, "BAD_RESPONSE", "同步服返回了非 JSON 对象");
            return json;
        }
        String code = json == null ? null : str(json, "error");
        String message = json == null ? null : str(json, "message");
        throw new BridgeHttpException(status, code == null ? "HTTP_" + status : code, message == null ? "同步服请求失败" : message);
    }

    // =========================================================================
    // WebSocket 连接管理

    private void connect() {
        long gen;
        HttpClient h;
        synchronized (lock) {
            if (closedLocked) return;
            reconnectTask = null;
            gen = ++generation;
            h = http;
        }
        try {
            h.newWebSocketBuilder()
                    .header("Authorization", authHeader)
                    .connectTimeout(CONNECT_TIMEOUT)
                    .buildAsync(wsUri, new Conn(gen))
                    .whenComplete((ws, err) -> {
                        if (err != null) {
                            onDisconnect(gen, describe(err));
                            return;
                        }
                        boolean stale;
                        synchronized (lock) {
                            stale = closedLocked || gen != generation;
                        }
                        if (stale) ws.abort();
                    });
        } catch (RuntimeException e) {
            onDisconnect(gen, describe(e));
        }
    }

    /** 判定代次 gen 的连接已失效：清空缓存并按退避重连。旧代次 / 已关闭时忽略。 */
    private void onDisconnect(long gen, String reason) {
        WebSocket old;
        boolean wasConnected;
        int attempt;
        long delay;
        synchronized (lock) {
            if (closedLocked || gen != generation) return;
            generation++;
            old = socket;
            socket = null;
            wasConnected = snapshot != null;
            snapshot = null;
            attempt = ++failures;
            delay = backoffMs(attempt);
            try {
                reconnectTask = executor.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                return;
            }
        }
        if (old != null) old.abort();
        if (wasConnected || attempt == 1) {
            LOG.warning("YuiSync 同步服桥接连接断开（" + reason + "），" + delay + "ms 后重连");
        } else {
            LOG.fine("YuiSync 同步服桥接重连失败（第 " + attempt + " 次：" + reason + "），" + delay + "ms 后重试");
        }
    }

    private long backoffMs(int attempt) {
        int shift = Math.min(attempt - 1, 20);
        long base = Math.min(reconnectMaxMs, reconnectMinMs << shift);
        // ±20% 抖动，避免多服同时重连。
        double jitter = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        return Math.max(1, Math.min(reconnectMaxMs, Math.round(base * jitter)));
    }

    /** 客户端侧心跳：定期发 ping，超过 3 个周期没有任何入站帧视为半开连接并重连。 */
    private void watchdog() {
        WebSocket ws;
        long gen;
        long idleMs;
        synchronized (lock) {
            if (closedLocked || socket == null) return;
            ws = socket;
            gen = generation;
            idleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastInboundNanos);
        }
        if (idleMs > pingIntervalMs * 3) {
            onDisconnect(gen, "心跳超时");
            return;
        }
        try {
            ws.sendPing(ByteBuffer.allocate(0));
        } catch (RuntimeException ignored) {
            // 输出端已关闭或上一次 ping 未完成：交给 onClose / 超时处理。
        }
    }

    // =========================================================================
    // 消息处理

    private void onMessage(long gen, String text) {
        JsonObject frame = parseObject(text);
        if (frame == null) {
            LOG.fine("忽略无法解析的桥接帧");
            return;
        }
        String op = str(frame, "op");
        JsonObject d = obj(frame, "d");
        if (!frame.has("v") || !new com.google.gson.JsonPrimitive(1).equals(frame.get("v")) || op == null || d == null) return;
        JsonObject announce = null;
        Consumer<SyncBridgeClient> ready = null;
        synchronized (lock) {
            if (closedLocked || gen != generation) return;
            switch (op) {
                case "BRIDGE_SNAPSHOT" -> {
                    if (snapshot == null) {
                        ready = onConnected;
                        LOG.info("已连接 YuiSync 同步服桥接");
                    }
                    snapshot = new BridgeSnapshot(d);
                    failures = 0;
                }
                case "BRIDGE_CHANNEL_TRACK" -> {
                    if (snapshot != null) announce = snapshot.updateChannel(d);
                }
                case "BRIDGE_PLAYER_LISTENING" -> {
                    if (snapshot != null) snapshot.updatePlayers(d);
                }
                case "ERROR" -> LOG.warning("YuiSync 同步服桥接错误: " + str(d, "code") + " " + str(d, "message"));
                default -> LOG.fine("忽略未知桥接操作: " + op);
            }
        }
        if (ready != null) {
            try {
                ready.accept(this);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "桥接连接回调异常", e);
            }
        }
        if (announce != null) {
            try {
                onChannel.accept(announce);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "官方频道播报回调异常", e);
            }
        }
    }

    private final class Conn implements WebSocket.Listener {
        private final long gen;
        private StringBuilder fragments;

        private boolean touch(WebSocket ws) {
            synchronized (lock) {
                if (gen != generation || ws != socket) return false;
                lastInboundNanos = System.nanoTime();
                return true;
            }
        }

        Conn(long gen) {
            this.gen = gen;
        }

        @Override
        public void onOpen(WebSocket ws) {
            boolean current;
            synchronized (lock) {
                current = !closedLocked && gen == generation;
                if (current) {
                    socket = ws;
                    lastInboundNanos = System.nanoTime();
                }
            }
            if (!current) {
                ws.abort();
                return;
            }
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (!touch(ws)) return null;
            int length = fragments == null ? 0 : fragments.length();
            if (data.length() > MAX_MESSAGE_CHARS - length) {
                fragments = null;
                onDisconnect(gen, "收到超大消息");
                return null;
            }
            if (last && fragments == null) {
                onMessage(gen, data.toString());
            } else {
                if (fragments == null) fragments = new StringBuilder();
                fragments.append(data);
                if (last) {
                    String text = fragments.toString();
                    fragments = null;
                    onMessage(gen, text);
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            if (touch(ws)) ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
            if (touch(ws)) ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket ws, ByteBuffer message) {
            if (touch(ws)) ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            onDisconnect(gen, "服务端关闭 " + statusCode + (reason == null || reason.isEmpty() ? "" : " " + reason));
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            onDisconnect(gen, describe(error));
        }
    }

    // =========================================================================
    // 工具

    /** 同步服 HTTP 接口返回非 2xx 时的异常；{@link #errorCode()} 为服务端 {@code error} 字段。 */
    public static final class BridgeHttpException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;
        private final String errorCode;

        public BridgeHttpException(int status, String errorCode, String message) {
            super(message);
            this.status = status;
            this.errorCode = errorCode;
        }

        public int status() {
            return status;
        }

        public String errorCode() {
            return errorCode;
        }

        @Override
        public String toString() {
            return "BridgeHttpException{" + status + " " + errorCode + ": " + getMessage() + "}";
        }
    }

    private static String sanitizeActor(String actorName) {
        if (actorName == null) return null;
        String s = actorName.replaceAll("[\\u0000-\\u001f\\u007f]", "").trim();
        if (s.isEmpty()) return null;
        if (s.length() > MAX_ACTOR_NAME) {
            int end = MAX_ACTOR_NAME;
            if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
            s = s.substring(0, end);
        }
        return s;
    }

    private static JsonObject parseObject(String text) {
        if (text == null || text.isEmpty()) return null;
        try {
            JsonElement e = JsonParser.parseString(text);
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (JsonParseException | IllegalStateException e) {
            return null;
        }
    }

    private static void cancel(ScheduledFuture<?> f) {
        if (f != null) f.cancel(false);
    }

    private static String describe(Throwable t) {
        Throwable root = t;
        while ((root instanceof java.util.concurrent.CompletionException
                || root instanceof java.util.concurrent.ExecutionException) && root.getCause() != null) {
            root = root.getCause();
        }
        if (root instanceof java.net.http.WebSocketHandshakeException hs) {
            return "握手被拒 HTTP " + hs.getResponse().statusCode();
        }
        String msg = root.getMessage();
        return root.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }
}
