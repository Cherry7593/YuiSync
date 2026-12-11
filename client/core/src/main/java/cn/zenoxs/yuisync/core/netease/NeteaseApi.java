package cn.zenoxs.yuisync.core.netease;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * 网易云底层 HTTP 调用（weapi / eapi）。baseUrl 与 HttpClient 可注入，测试用本地 Mock 服务器。
 * Cookie 只在本类与 {@link CredentialStore} 之间流转；日志只记录接口路径与业务码。
 */
public final class NeteaseApi {
    private static final Logger LOG = Logger.getLogger("YuiSync/Netease");
    static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/124.0.0.0 Safari/537.36";
    private static final String MUSIC_A = "MUSIC_A";
    private static final String ANON_XOR_KEY = "3go8&$8*3*3h0k(2)2";
    private static final List<String> TRACKED_COOKIES = List.of(NeteaseCredentials.MUSIC_U, NeteaseCredentials.CSRF, "NMTID");
    private static final List<String> GUEST_COOKIES = List.of(MUSIC_A, NeteaseCredentials.CSRF, "NMTID");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final HttpClient http;
    private final URI base;
    private final CredentialStore credentials;
    private final Supplier<String> secretKeys;
    /** 游客匿名 Cookie 仅存内存，绝不落盘、绝不视为已登录。 */
    private volatile Map<String, String> guestCookies = Map.of();
    private final Object guestLock = new Object();

    public NeteaseApi(HttpClient http, URI base, CredentialStore credentials, Supplier<String> secretKeys) {
        this.http = http;
        String s = base.toString();
        this.base = URI.create(s.endsWith("/") ? s.substring(0, s.length() - 1) : s);
        this.credentials = credentials;
        this.secretKeys = secretKeys;
    }

    public NeteaseApi(HttpClient http, URI base, CredentialStore credentials) {
        this(http, base, credentials, NeteaseCrypto::randomSecretKey);
    }

    public CredentialStore credentials() {
        return credentials;
    }

    public HttpClient http() {
        return http;
    }

    private Map<String, String> cookies() {
        return credentials.current()
                .filter(NeteaseCredentials::loggedIn)
                .map(NeteaseCredentials::cookies)
                .orElse(guestCookies);
    }

    /** 未登录时按需向网易云申请内存级游客匿名令牌（MUSIC_A），失败不抛异常以免阻塞降级流程。 */
    public void ensureGuestCookies() throws InterruptedException {
        if (credentials.current().map(NeteaseCredentials::loggedIn).orElse(false)) return;
        if (guestCookies.containsKey(MUSIC_A)) return;
        synchronized (guestLock) {
            if (credentials.current().map(NeteaseCredentials::loggedIn).orElse(false)) return;
            if (guestCookies.containsKey(MUSIC_A)) return;
            String deviceId = randomHex(32);
            String encoded = Base64.getEncoder().encodeToString(
                    (deviceId + " " + encodeAnonymousId(deviceId)).getBytes(StandardCharsets.UTF_8));
            JsonObject d = new JsonObject();
            d.addProperty("username", encoded);
            try {
                weapi("/weapi/register/anonimous", d);
            } catch (IOException e) {
                LOG.fine("申请网易云游客令牌失败：" + e.getClass().getSimpleName());
            }
        }
    }

    public void clearGuestCookies() {
        synchronized (guestLock) {
            guestCookies = Map.of();
        }
    }

    private static String randomHex(int chars) {
        byte[] buf = new byte[(chars + 1) / 2];
        RANDOM.nextBytes(buf);
        StringBuilder sb = new StringBuilder(chars);
        for (byte b : buf) {
            sb.append(Character.forDigit((b >>> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.substring(0, chars);
    }

    private static String encodeAnonymousId(String deviceId) {
        StringBuilder xored = new StringBuilder(deviceId.length());
        for (int i = 0; i < deviceId.length(); i++) {
            xored.append((char) (deviceId.charAt(i) ^ ANON_XOR_KEY.charAt(i % ANON_XOR_KEY.length())));
        }
        try {
            byte[] md5 = MessageDigest.getInstance("MD5").digest(xored.toString().getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(md5);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String cookieHeader(Map<String, String> cookies) {
        return cookies.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("; "));
    }

    /** weapi 请求；{@code path} 形如 {@code /weapi/cloudsearch/get/web}。 */
    public JsonObject weapi(String path, JsonObject data) throws IOException, InterruptedException {
        Map<String, String> cookies = new LinkedHashMap<>(cookies());
        JsonObject d = data.deepCopy();
        d.addProperty("csrf_token", cookies.getOrDefault(NeteaseCredentials.CSRF, ""));
        NeteaseCrypto.Weapi enc = NeteaseCrypto.weapi(d.toString(), secretKeys.get());
        String form = "params=" + URLEncoder.encode(enc.params(), StandardCharsets.UTF_8)
                + "&encSecKey=" + URLEncoder.encode(enc.encSecKey(), StandardCharsets.UTF_8);
        cookies.putIfAbsent("os", "pc");
        cookies.putIfAbsent("appver", "3.1.17.204416");
        HttpRequest req = HttpRequest.newBuilder(base.resolve(path + "?csrf_token=" + URLEncoder.encode(
                        cookies.getOrDefault(NeteaseCredentials.CSRF, ""), StandardCharsets.UTF_8)))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Referer", "https://music.163.com")
                .header("User-Agent", USER_AGENT)
                .header("Cookie", cookieHeader(cookies))
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        return send(path, req);
    }

    /** eapi 请求；{@code apiPath} 形如 {@code /api/song/enhance/player/url/v1}（实际请求发往 {@code /eapi/...}）。 */
    public JsonObject eapi(String apiPath, JsonObject data) throws IOException, InterruptedException {
        Map<String, String> header = new LinkedHashMap<>();
        header.put("os", "pc");
        header.put("appver", "3.1.17.204416");
        header.put("osver", "Microsoft-Windows-10");
        header.put("requestId", System.currentTimeMillis() + "_" + (int) (Math.random() * 1000));
        Map<String, String> cookies = cookies();
        header.put(NeteaseCredentials.CSRF, cookies.getOrDefault(NeteaseCredentials.CSRF, ""));
        if (cookies.containsKey(NeteaseCredentials.MUSIC_U)) header.put(NeteaseCredentials.MUSIC_U, cookies.get(NeteaseCredentials.MUSIC_U));
        JsonObject d = data.deepCopy();
        JsonObject h = new JsonObject();
        header.forEach(h::addProperty);
        d.addProperty("header", h.toString());
        String params = NeteaseCrypto.eapi(apiPath, d.toString());
        Map<String, String> cookieAll = new LinkedHashMap<>(cookies);
        cookieAll.putAll(header);
        HttpRequest req = HttpRequest.newBuilder(base.resolve(apiPath.replaceFirst("^/api/", "/eapi/")))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Referer", "https://music.163.com")
                .header("User-Agent", USER_AGENT)
                .header("Cookie", cookieHeader(cookieAll))
                .POST(HttpRequest.BodyPublishers.ofString("params=" + params))
                .build();
        return send(apiPath, req);
    }

    private JsonObject send(String path, HttpRequest req) throws IOException, InterruptedException {
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        captureCookies(res);
        if (res.statusCode() != 200) {
            LOG.fine(() -> "网易云接口 " + path + " HTTP " + res.statusCode());
            throw new NeteaseException(-res.statusCode(), "网易云接口暂时不可用（HTTP " + res.statusCode() + "）");
        }
        JsonObject o;
        try {
            JsonElement e = JsonParser.parseString(res.body());
            if (!e.isJsonObject()) throw new NeteaseException(-1, "网易云返回了无法识别的数据");
            o = e.getAsJsonObject();
        } catch (RuntimeException e) {
            throw new NeteaseException(-1, "网易云返回了无法识别的数据");
        }
        int code = o.has("code") ? o.get("code").getAsInt() : 200;
        LOG.fine(() -> "网易云接口 " + path + " code=" + code);
        if (code == -460 || code == -462) throw new NeteaseException(code, "网易云风控拦截，请稍后再试");
        return o;
    }

    /** 只保存登录相关 Cookie；游客匿名 Cookie 仅存内存；值绝不写日志。 */
    private void captureCookies(HttpResponse<?> res) {
        Map<String, String> authFound = new LinkedHashMap<>();
        Map<String, String> guestFound = new LinkedHashMap<>();
        for (String raw : res.headers().allValues("set-cookie")) {
            List<HttpCookie> parsed;
            try {
                parsed = HttpCookie.parse(raw);
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (HttpCookie c : parsed) {
                if (c.getValue() == null || c.getValue().isBlank() || c.getMaxAge() == 0) continue;
                if (TRACKED_COOKIES.contains(c.getName())) authFound.put(c.getName(), c.getValue());
                if (GUEST_COOKIES.contains(c.getName())) guestFound.put(c.getName(), c.getValue());
            }
        }
        boolean loggedInNow = authFound.containsKey(NeteaseCredentials.MUSIC_U);
        boolean hadLogin = credentials.current().map(NeteaseCredentials::loggedIn).orElse(false);
        if (loggedInNow || hadLogin) {
            if (loggedInNow) clearGuestCookies();
            if (authFound.isEmpty()) return;
            try {
                credentials.update(authFound);
            } catch (IOException e) {
                LOG.warning("保存网易云凭据失败：" + e.getClass().getSimpleName());
            }
            return;
        }
        if (guestFound.isEmpty()) return;
        synchronized (guestLock) {
            Map<String, String> merged = new LinkedHashMap<>(guestCookies);
            merged.putAll(guestFound);
            guestCookies = Map.copyOf(merged);
        }
    }
}
