package cn.zenoxs.yuisync.core.sync;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * HTTPS 身份认证（docs/PROTOCOL.md §1）：challenge → Mojang joinServer → verify。
 * 只发送用户名与 challengeId，绝不上传 accessToken。方法均为阻塞调用，只能在网络线程执行。
 */
public final class AuthApi {
    private final HttpClient http;
    private final URI base;
    private final Duration timeout;

    public AuthApi(HttpClient http, URI base, Duration timeout) {
        this.http = http;
        this.base = base;
        this.timeout = timeout;
    }

    public AuthSession login(String username, MojangJoinHook hook) throws IOException, InterruptedException {
        JsonObject req = new JsonObject();
        req.addProperty("username", username);
        JsonObject challenge = post("/api/v1/auth/challenge", req);
        String challengeId = Protocol.str(challenge, "challengeId");
        String serverId = Protocol.str(challenge, "serverId");
        if (challengeId == null || serverId == null) throw new SyncException("BAD_RESPONSE", "同步服挑战响应不完整");
        try {
            hook.joinServer(serverId);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new SyncException("MOJANG_JOIN_FAILED", "Mojang 会话握手失败：" + SyncException.describe(e), e);
        }
        JsonObject verifyReq = new JsonObject();
        verifyReq.addProperty("challengeId", challengeId);
        verifyReq.addProperty("username", username);
        JsonObject res = post("/api/v1/auth/verify", verifyReq);
        JsonObject user = res.getAsJsonObject("user");
        return new AuthSession(Protocol.str(res, "token"), Protocol.num(res, "expiresAtMs"),
                Protocol.str(user, "uuid"), Protocol.str(user, "username"));
    }

    private JsonObject post(String path, JsonObject body) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(base.resolve(path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonObject json = parse(res.body());
        if (res.statusCode() != 200) {
            String code = json == null ? "HTTP_" + res.statusCode() : Protocol.str(json, "error");
            String msg = json == null ? "HTTP " + res.statusCode() : Protocol.str(json, "message");
            throw new SyncException(code == null ? "HTTP_" + res.statusCode() : code,
                    "登录同步服失败：" + (msg == null ? "HTTP " + res.statusCode() : msg));
        }
        if (json == null) throw new SyncException("BAD_RESPONSE", "同步服响应不是 JSON");
        return json;
    }

    private static JsonObject parse(String s) {
        try {
            JsonElement e = JsonParser.parseString(s);
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
