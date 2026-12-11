package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试 fixture：走真实玩家协议的模拟玩家（dev-auth challenge → verify → {@code /ws} AUTH）。
 * 只关心带 reqId 的响应帧，广播帧直接丢弃。
 */
final class SimulatedPlayer implements AutoCloseable {

    private final WebSocket ws;
    private final String uuid;
    private final String username;
    private final Map<String, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();

    private SimulatedPlayer(WebSocket ws, String uuid, String username) {
        this.ws = ws;
        this.uuid = uuid;
        this.username = username;
    }

    static SimulatedPlayer login(HttpClient http, SyncServerProcess server, String username) throws Exception {
        JsonObject challengeBody = new JsonObject();
        challengeBody.addProperty("username", username);
        JsonObject challenge = postJson(http, server.baseUri().resolve("/api/v1/auth/challenge"), challengeBody);
        JsonObject verifyBody = new JsonObject();
        verifyBody.addProperty("challengeId", challenge.get("challengeId").getAsString());
        verifyBody.addProperty("username", username);
        JsonObject session = postJson(http, server.baseUri().resolve("/api/v1/auth/verify"), verifyBody);
        String token = session.get("token").getAsString();
        String uuid = session.getAsJsonObject("user").get("uuid").getAsString();

        Holder holder = new Holder();
        WebSocket ws = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(server.playerWsUri(), holder)
                .get(5, TimeUnit.SECONDS);
        SimulatedPlayer player = new SimulatedPlayer(ws, uuid, username);
        holder.player.complete(player);

        JsonObject auth = new JsonObject();
        auth.addProperty("token", token);
        JsonObject ok = player.request("AUTH", auth);
        if (!"AUTH_OK".equals(ok.get("op").getAsString())) {
            player.close();
            throw new IllegalStateException("玩家 AUTH 失败: " + ok);
        }
        return player;
    }

    String uuid32() {
        return uuid;
    }

    UUID uuid() {
        return UUID.fromString(uuid.replaceFirst(
                "(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{12})", "$1-$2-$3-$4-$5"));
    }

    String username() {
        return username;
    }

    /** 发送请求并等待同 reqId 的响应帧（ACK / ROOM_SNAPSHOT / AUTH_OK / ERROR）。 */
    JsonObject request(String op, JsonObject d) throws Exception {
        String reqId = "sim-" + seq.incrementAndGet();
        CompletableFuture<JsonObject> f = new CompletableFuture<>();
        pending.put(reqId, f);
        JsonObject frame = new JsonObject();
        frame.addProperty("v", 1);
        frame.addProperty("op", op);
        frame.addProperty("reqId", reqId);
        frame.addProperty("ts", System.currentTimeMillis());
        frame.add("d", d == null ? new JsonObject() : d);
        synchronized (ws) {
            ws.sendText(frame.toString(), true).get(5, TimeUnit.SECONDS);
        }
        try {
            return f.get(5, TimeUnit.SECONDS);
        } finally {
            pending.remove(reqId);
        }
    }

    /** 请求必须成功（非 ERROR），返回响应帧。 */
    JsonObject requestOk(String op, JsonObject d) throws Exception {
        JsonObject resp = request(op, d);
        if ("ERROR".equals(resp.get("op").getAsString())) {
            throw new IllegalStateException(op + " 失败: " + resp);
        }
        return resp;
    }

    static JsonObject track(String trackId, String title) {
        JsonObject t = new JsonObject();
        t.addProperty("source", "test");
        t.addProperty("trackId", trackId);
        t.addProperty("title", title);
        JsonArray artists = new JsonArray();
        artists.add("YuiSync");
        t.add("artists", artists);
        t.addProperty("durationMs", 600_000);
        return t;
    }

    static JsonObject obj(String key, JsonElement value) {
        JsonObject o = new JsonObject();
        o.add(key, value);
        return o;
    }

    static JsonObject obj(String key, String value) {
        JsonObject o = new JsonObject();
        o.addProperty(key, value);
        return o;
    }

    @Override
    public void close() {
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 服务端已关或连接已断。
        }
        ws.abort();
    }

    private void onFrame(String text) {
        JsonElement e = JsonParser.parseString(text);
        if (!e.isJsonObject()) return;
        JsonObject frame = e.getAsJsonObject();
        JsonElement reqId = frame.get("reqId");
        if (reqId == null || !reqId.isJsonPrimitive()) return;
        CompletableFuture<JsonObject> f = pending.get(reqId.getAsString());
        if (f != null) f.complete(frame);
    }

    private static JsonObject postJson(HttpClient http, URI uri, JsonObject body) throws Exception {
        HttpResponse<String> resp = http.send(HttpRequest.newBuilder(uri)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException(uri.getPath() + " 失败: " + resp.statusCode() + " " + resp.body());
        }
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    /** 监听器先于 SimulatedPlayer 实例创建，用 future 交接。 */
    private static final class Holder implements WebSocket.Listener {
        final CompletableFuture<SimulatedPlayer> player = new CompletableFuture<>();
        private final StringBuilder buf = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String text = buf.toString();
                buf.setLength(0);
                // AUTH 请求在 player 完成之后才发出，此前不会有带 reqId 的帧。
                SimulatedPlayer p = player.getNow(null);
                if (p != null) p.onFrame(text);
            }
            ws.request(1);
            return null;
        }
    }
}
