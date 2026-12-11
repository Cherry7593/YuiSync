package cn.zenoxs.yuisync.core.sync;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 同步服 WebSocket 长连接（{@code /ws?v=1}）：AUTH、TIME_PING 对时、reqId 请求关联与超时、断线指数退避重连。
 * <p>
 * 所有连接状态只在单个同步网络线程（{@code yuisync-sync}）上修改；监听器回调也在该线程触发，
 * 调用方不得在回调里做耗时阻塞操作。Minecraft 主线程只通过返回的 {@link CompletableFuture} 获取结果。
 */
public final class SyncConnection implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("YuiSync/Sync");
    private static final int CLOSE_REPLACED = 4002;
    private static final int CLOSE_AUTH_REQUIRED = 4401;

    public enum State { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING, CLOSED }

    /** 收到的一帧（op + 负载）。 */
    public record Frame(String op, JsonObject d) {
    }

    public interface Listener {
        /** 鉴权成功（含重连成功）。 */
        default void onConnected(JsonObject authOk, boolean reconnect) {
        }

        /** 连接断开；{@code willRetry} 表示会自动重连。 */
        default void onDisconnected(String reason, boolean willRetry) {
        }

        /** 不带 reqId 的服务端广播事件。 */
        default void onEvent(String op, JsonObject d) {
        }
    }

    public record Options(Duration requestTimeout, long pingIntervalMs, int coldPings, long coldPingGapMs,
                          long[] backoffMs) {
        public static Options defaults() {
            return new Options(Duration.ofSeconds(8), 30_000, 3, 500, new long[]{1000, 2000, 4000, 8000});
        }
    }

    private final URI httpBase;
    private final URI wsUri;
    private final String username;
    private final MojangJoinHook joinHook;
    private final TimeSource time;
    private final Options options;
    private final ClockSync clock = new ClockSync();
    private final HttpClient http;
    private final AuthApi auth;
    private final ScheduledThreadPoolExecutor loop;
    private volatile State state = State.DISCONNECTED;
    private final List<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile AuthSession session;

    // ---- 以下字段只在 loop 线程访问 ----
    private WebSocket ws;
    private int gen;
    private int closedGen;
    private boolean reconnecting;
    private int attempt;
    private int reqSeq;
    private CompletableFuture<WebSocket> sendChain = CompletableFuture.completedFuture(null);
    private final Map<String, Pending<?>> pending = new HashMap<>();
    private final List<ScheduledFuture<?>> pingTasks = new ArrayList<>();
    private CompletableFuture<JsonObject> connectFuture;
    private JsonObject lastAuthOk;

    public SyncConnection(URI httpBase, String username, MojangJoinHook joinHook, TimeSource time, Options options) {
        this.httpBase = normalize(httpBase);
        this.wsUri = toWsUri(this.httpBase);
        this.username = username;
        this.joinHook = joinHook;
        this.time = time;
        this.options = options;
        // 固定 HTTP/1.1：JDK 默认会对 http:// 请求附带 "Upgrade: h2c"，同步服的 upgrade 监听只接受 /ws，会直接断开连接。
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.auth = new AuthApi(http, this.httpBase, Duration.ofSeconds(15));
        this.loop = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "yuisync-sync");
            t.setDaemon(true);
            return t;
        });
        this.loop.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.loop.setRemoveOnCancelPolicy(true);
    }

    static URI normalize(URI u) {
        String s = u.toString();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return URI.create(s + "/");
    }

    static URI toWsUri(URI http) {
        String scheme = "https".equalsIgnoreCase(http.getScheme()) ? "wss" : "ws";
        return URI.create(scheme + "://" + http.getRawAuthority() + http.getRawPath() + "ws?v=1");
    }

    /** 注册监听器（房间适配层、社交层等可同时监听）。 */
    public void addListener(Listener l) {
        listeners.add(l);
    }

    public URI httpBase() {
        return httpBase;
    }

    public HttpClient http() {
        return http;
    }

    public State state() {
        return state;
    }

    public ClockSync clock() {
        return clock;
    }

    public AuthSession session() {
        return session;
    }

    public TimeSource timeSource() {
        return time;
    }

    /** 按当前时钟偏移估计的服务端时间。 */
    public double serverNowMs() {
        return time.nowMs() + clock.offsetMs();
    }

    // ======================= 连接生命周期 =======================

    /** 登录并建立连接；完成时返回 AUTH_OK 负载。首连失败不会自动重试。 */
    public CompletableFuture<JsonObject> connect() {
        CompletableFuture<JsonObject> f = new CompletableFuture<>();
        submit(f, () -> {
            switch (state) {
                case CONNECTED -> f.complete(lastAuthOk);
                case CLOSED -> f.completeExceptionally(new SyncException("CLOSED", "连接已关闭"));
                case CONNECTING, RECONNECTING -> f.completeExceptionally(new SyncException("BUSY", "正在连接中"));
                default -> {
                    state = State.CONNECTING;
                    reconnecting = false;
                    connectFuture = f;
                    attemptConnect();
                }
            }
        });
        return f;
    }

    private void attemptConnect() {
        try {
            AuthSession s = session;
            if (s == null || s.expiresAtMs() - 60_000 < System.currentTimeMillis()) {
                session = auth.login(username, joinHook);
            }
            openSocket();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            onConnectFailed(e);
        } catch (Exception e) {
            onConnectFailed(e);
        }
    }

    private void openSocket() throws Exception {
        int g = ++gen;
        WebSocket w = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(wsUri, new WsListener(g))
                .get(15, TimeUnit.SECONDS);
        if (state == State.CLOSED) {
            w.abort();
            return;
        }
        ws = w;
        sendChain = CompletableFuture.completedFuture(w);
        JsonObject d = new JsonObject();
        d.addProperty("token", session.token());
        CompletableFuture<Frame> authF = new CompletableFuture<>();
        String reqId = "auth-" + g;
        register(reqId, new Pending<>(authF, Function.identity()));
        sendFrame(Protocol.AUTH, reqId, d);
        authF.whenComplete((frame, err) -> {
            if (g != gen) return;
            if (err != null) {
                if (err instanceof SyncException se && "AUTH_FAILED".equals(se.code())) session = null;
                WebSocket cur = ws;
                if (cur != null) cur.abort();
                onSocketClosed(g, -1, "鉴权失败：" + SyncException.describe(err));
                return;
            }
            onAuthOk(frame.d());
        });
    }

    private void onAuthOk(JsonObject d) {
        boolean wasReconnect = reconnecting;
        state = State.CONNECTED;
        reconnecting = false;
        attempt = 0;
        lastAuthOk = d;
        startPings();
        listeners.forEach(l -> safe(() -> l.onConnected(d, wasReconnect)));
        if (connectFuture != null) {
            connectFuture.complete(d);
            connectFuture = null;
        }
    }

    private void onConnectFailed(Throwable e) {
        WebSocket cur = ws;
        ws = null;
        if (cur != null) cur.abort();
        if (state == State.CLOSED) return;
        if (reconnecting) {
            LOG.log(Level.FINE, "重连失败", e);
            scheduleReconnect();
            return;
        }
        state = State.DISCONNECTED;
        if (connectFuture != null) {
            connectFuture.completeExceptionally(e instanceof SyncException ? e
                    : new SyncException("CONNECT_FAILED", "无法连接同步服：" + SyncException.describe(e), e));
            connectFuture = null;
        }
    }

    private void onSocketClosed(int g, int code, String reason) {
        if (g != gen || closedGen == g) return;
        closedGen = g;
        ws = null;
        stopPings();
        failPending(new SyncException("DISCONNECTED", "与同步服的连接已断开"));
        State prev = state;
        if (prev == State.CLOSED) return;
        if (prev == State.CONNECTING && !reconnecting) {
            onConnectFailed(new SyncException("CONNECT_FAILED", "连接同步服失败：" + reason));
            return;
        }
        if (code == CLOSE_REPLACED) {
            state = State.DISCONNECTED;
            listeners.forEach(l -> safe(() -> l.onDisconnected("账号在其他客户端连接了同步服", false)));
            return;
        }
        if (code == CLOSE_AUTH_REQUIRED) session = null;
        state = State.RECONNECTING;
        boolean notify = !reconnecting;
        reconnecting = true;
        String why = reason == null || reason.isBlank() ? "连接中断" : reason;
        if (notify) listeners.forEach(l -> safe(() -> l.onDisconnected(why, true)));
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        long[] b = options.backoffMs();
        long delay = b[Math.min(attempt, b.length - 1)];
        attempt++;
        state = State.RECONNECTING;
        try {
            loop.schedule(() -> {
                if (state != State.RECONNECTING) return;
                attemptConnect();
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // 已关闭
        }
    }

    /** 测试 / 诊断用：立即模拟网络断线（不发送关闭帧），随后按退避策略自动重连。 */
    public void simulateNetworkDrop() {
        submit(null, () -> {
            WebSocket w = ws;
            if (w == null) return;
            w.abort();
            onSocketClosed(gen, 1006, "网络中断");
        });
    }

    @Override
    public void close() {
        if (state == State.CLOSED) return;
        CompletableFuture<Void> done = new CompletableFuture<>();
        try {
            loop.execute(() -> {
                state = State.CLOSED;
                stopPings();
                failPending(new SyncException("CLOSED", "连接已关闭"));
                if (connectFuture != null) {
                    connectFuture.completeExceptionally(new SyncException("CLOSED", "连接已关闭"));
                    connectFuture = null;
                }
                WebSocket w = ws;
                ws = null;
                if (w != null) {
                    w.sendClose(WebSocket.NORMAL_CLOSURE, "client closing")
                            .orTimeout(1, TimeUnit.SECONDS)
                            .whenComplete((a, b) -> w.abort());
                }
                done.complete(null);
            });
            done.get(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 关闭尽力而为
        } finally {
            state = State.CLOSED;
            loop.shutdown();
            http.shutdownNow();
        }
    }

    // ======================= 请求 / 发送 =======================

    /** 待响应请求：{@code onLoop} 在同步线程上、future 完成之前执行，保证与后续广播帧严格有序。 */
    private record Pending<T>(CompletableFuture<T> future, Function<Frame, T> onLoop) {
        void complete(Frame frame) {
            try {
                future.complete(onLoop.apply(frame));
            } catch (RuntimeException e) {
                future.completeExceptionally(e);
            }
        }
    }

    /** 发送带 reqId 的请求；成功返回响应帧（ACK / ROOM_SNAPSHOT），服务端 ERROR 以 {@link SyncException} 失败。 */
    public CompletableFuture<Frame> request(String op, JsonObject d) {
        return request(op, d, Function.identity());
    }

    /** 同上，响应先在同步线程上经 {@code onLoop} 处理（例如应用房间快照）再完成。 */
    public <T> CompletableFuture<T> request(String op, JsonObject d, Function<Frame, T> onLoop) {
        CompletableFuture<T> f = new CompletableFuture<>();
        submit(f, () -> {
            if (state != State.CONNECTED || ws == null) {
                f.completeExceptionally(new SyncException("OFFLINE", "未连接同步服"));
                return;
            }
            String reqId = "c-" + (++reqSeq);
            register(reqId, new Pending<>(f, onLoop));
            sendFrame(op, reqId, d);
        });
        return f;
    }

    private void register(String reqId, Pending<?> p) {
        CompletableFuture<?> f = p.future();
        pending.put(reqId, p);
        ScheduledFuture<?> t = loop.schedule(() -> {
            if (pending.remove(reqId) != null) {
                f.completeExceptionally(new SyncException("TIMEOUT", "同步服响应超时"));
            }
        }, options.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        f.whenComplete((r, e) -> t.cancel(false));
    }

    private void failPending(SyncException e) {
        List<Pending<?>> all = new ArrayList<>(pending.values());
        pending.clear();
        all.forEach(p -> p.future().completeExceptionally(e));
    }

    private void sendFrame(String op, String reqId, JsonObject d) {
        String text = Protocol.envelope(op, reqId, (long) time.nowMs(), d).toString();
        enqueueSend(() -> text);
    }

    private void enqueueSend(java.util.function.Supplier<String> text) {
        WebSocket w = ws;
        if (w == null) return;
        // java.net.http.WebSocket 要求上一帧发送完成后才能发送下一帧。
        sendChain = sendChain.handle((x, e) -> null).thenCompose(x -> w.sendText(text.get(), true));
    }

    private void startPings() {
        stopPings();
        for (int i = 0; i < options.coldPings(); i++) {
            pingTasks.add(loop.schedule(this::ping, i * options.coldPingGapMs(), TimeUnit.MILLISECONDS));
        }
        pingTasks.add(loop.scheduleAtFixedRate(this::ping, options.pingIntervalMs(), options.pingIntervalMs(),
                TimeUnit.MILLISECONDS));
    }

    private void stopPings() {
        pingTasks.forEach(t -> t.cancel(false));
        pingTasks.clear();
    }

    /** 立即补一次对时采样（例如 Seek 前后想尽快收敛时）。 */
    public void pingNow() {
        submit(null, this::ping);
    }

    private void ping() {
        if (state != State.CONNECTED || ws == null) return;
        // t0 在真正发送前一刻取值，减少排队误差。
        enqueueSend(() -> {
            JsonObject d = new JsonObject();
            double t0 = time.nowMs();
            d.addProperty("t0", t0);
            return Protocol.envelope(Protocol.TIME_PING, null, (long) t0, d).toString();
        });
    }

    // ======================= 接收 =======================

    private void onFrame(int g, String text, double recvMs) {
        if (g != gen) return;
        JsonObject env;
        try {
            JsonElement e = JsonParser.parseString(text);
            if (!e.isJsonObject()) return;
            env = e.getAsJsonObject();
        } catch (RuntimeException e) {
            LOG.log(Level.FINE, "无法解析同步帧", e);
            return;
        }
        String op = Protocol.str(env, "op");
        String reqId = Protocol.str(env, "reqId");
        JsonObject d = env.has("d") && env.get("d").isJsonObject() ? env.getAsJsonObject("d") : new JsonObject();
        if (op == null) return;
        if (Protocol.TIME_PONG.equals(op)) {
            if (d.has("t0") && d.has("t1") && d.has("t2")) {
                clock.addSample(d.get("t0").getAsDouble(), d.get("t1").getAsDouble(), d.get("t2").getAsDouble(), recvMs);
            }
            return;
        }
        if (reqId != null) {
            Pending<?> p = pending.remove(reqId);
            if (p != null) {
                if (Protocol.ERROR.equals(op)) {
                    p.future().completeExceptionally(SyncException.fromError(d));
                } else {
                    p.complete(new Frame(op, d));
                }
                return;
            }
        }
        listeners.forEach(l -> safe(() -> l.onEvent(op, d)));
    }

    private void submit(CompletableFuture<?> f, Runnable r) {
        try {
            loop.execute(() -> {
                try {
                    r.run();
                } catch (RuntimeException e) {
                    LOG.log(Level.WARNING, "同步线程任务异常", e);
                    if (f != null) f.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            if (f != null) f.completeExceptionally(new SyncException("CLOSED", "连接已关闭"));
        }
    }

    private static void safe(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "同步监听器异常", e);
        }
    }

    private final class WsListener implements WebSocket.Listener {
        private final int g;
        private final StringBuilder buf = new StringBuilder();

        WsListener(int g) {
            this.g = g;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                // t3 在网络线程收到完整帧时立即取值，不受 loop 排队影响。
                double recv = time.nowMs();
                String s = buf.toString();
                buf.setLength(0);
                submit(null, () -> onFrame(g, s, recv));
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            submit(null, () -> onSocketClosed(g, statusCode, reason));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            submit(null, () -> onSocketClosed(g, -1, SyncException.describe(error)));
        }
    }
}
