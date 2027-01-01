package cn.zenoxs.yuisync.core.testutil;

import cn.zenoxs.yuisync.core.netease.NeteaseCrypto;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地网易云 Mock：真实解密客户端发来的 weapi / eapi 加密负载（weapi 需要测试注入的固定随机密钥），
 * 按 Cookie 中的 {@code MUSIC_U} 区分游客 / 普通用户 / VIP，模拟扫码状态机、搜索、详情、歌词、歌单与取流接口。
 * 音频文件由内嵌的 {@link TestAudioHttpServer} 提供（支持 Range 与限速）。
 */
public final class MockNeteaseServer implements AutoCloseable {
    /** 测试注入给客户端的固定 weapi 随机密钥。 */
    public static final String SECRET = "YuiSyncTestKey16";
    public static final String VIP_MUSIC_U = "SECRET-MUSIC-U-vip-7f3a9c";
    public static final String CSRF = "csrf-token-55aa";

    public record Request(String path, JsonObject data, Map<String, String> cookies) {
    }

    private final HttpServer server;
    public final TestAudioHttpServer audio;
    public final List<Request> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger keySeq = new AtomicInteger();
    private final Map<String, AtomicInteger> pollCounts = new ConcurrentHashMap<>();
    private final Set<String> loggedOut = ConcurrentHashMap.newKeySet();
    /** 扫码成功时下发的 MUSIC_U。 */
    public volatile String issueMusicU = VIP_MUSIC_U;
    /** 第几个 unikey 之后的二维码直接过期（模拟过期）。 */
    public volatile int expireFromKey = 2;
    /** 为 true 时模拟网易云拒绝无 MUSIC_U 且无 MUSIC_A 的裸游客搜索（返回 50000005）。 */
    public volatile boolean requireGuestTokenForSearch = true;
    /** 为 true 时模拟即使带 MUSIC_A 仍拒绝游客搜索（触发登录引导）。 */
    public volatile boolean rejectAllGuestSearch = false;
    /** 私人 FM：接下来对游客（无 MUSIC_U）拒绝几次（返回 50000005），用于验证刷新游客令牌重试。 */
    public volatile int fmGuestRejects = 0;
    /** 非 null 时，取流请求等它放行后才返回（模拟在途请求）。 */
    public volatile CountDownLatch holdPlayerUrl;
    /** 非 null 时完整音频地址改用这个前缀并带上递增签名（模拟真实 CDN 直链，配合 {@link CdnHttpClient}）。 */
    public volatile String cdnPrefix;
    /** 非 null 时取流响应带上该有效期（秒）。 */
    public volatile Integer expi;
    private final AtomicInteger signSeq = new AtomicInteger();
    private final AtomicInteger fmSeq = new AtomicInteger();

    public MockNeteaseServer() throws IOException {
        audio = new TestAudioHttpServer();
        for (String f : List.of("steps-cbr128.mp3", "steps-vbr.mp3", "steps-mono64-noxing.mp3")) {
            try (InputStream in = MockNeteaseServer.class.getResourceAsStream("/mp3/" + f)) {
                audio.put(f, in.readAllBytes());
            }
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mock-netease");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::handle);
        server.start();
    }

    public URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public List<Request> requestsTo(String path) {
        return requests.stream().filter(r -> r.path().equals(path)).toList();
    }

    // ---------------------------------------------------------------- 曲库

    private static JsonObject song(long id, String name, String artist, long dt, int fee, String pic) {
        JsonObject s = new JsonObject();
        s.addProperty("id", id);
        s.addProperty("name", name);
        JsonArray ar = new JsonArray();
        JsonObject a = new JsonObject();
        a.addProperty("id", 7);
        a.addProperty("name", artist);
        ar.add(a);
        s.add("ar", ar);
        JsonObject al = new JsonObject();
        al.addProperty("id", 8);
        al.addProperty("name", "合成音专辑");
        al.addProperty("picUrl", pic);
        s.add("al", al);
        s.addProperty("dt", dt);
        s.addProperty("fee", fee);
        return s;
    }

    static final Map<Long, JsonObject> SONGS = new LinkedHashMap<>();

    static {
        SONGS.put(1001L, song(1001, "免费合成音", "YuiSync", 12_000, 8, "http://p1.music.126.net/abc/1001.jpg"));
        SONGS.put(1002L, song(1002, "VIP 合成音", "YuiSync", 12_000, 1, "https://p2.music.126.net/abc/1002.jpg"));
        SONGS.put(1003L, song(1003, "VIP 无地址", "YuiSync", 12_000, 1, "https://p2.music.126.net/abc/1003.jpg"));
        SONGS.put(1004L, song(1004, "无版权歌曲", "YuiSync", 12_000, 0, "https://p2.music.126.net/abc/1004.jpg"));
        SONGS.put(1005L, song(1005, "无损歌曲", "YuiSync", 12_000, 0, "https://p2.music.126.net/abc/1005.jpg"));
        SONGS.put(1006L, song(1006, "VBR 合成音 https://evil.example/x.mp3", "YuiSync", 12_000, 0, "https://p2.music.126.net/abc/1006.webp?x=1"));
    }

    /** 歌单补全 / 私人 FM 用的扩展曲库（不参与搜索结果）。 */
    static final Map<Long, JsonObject> MORE = new LinkedHashMap<>();
    /** 大歌单：trackIds 120 首，detail 只直接返回前 10 首（模拟网易云截断）。 */
    public static final long BIG_PLAYLIST = 9100;
    public static final long PUBLIC_PLAYLIST = 9001;
    /** tracks 齐全但返回顺序与 trackIds 不一致的歌单。 */
    public static final long SHUFFLED_PLAYLIST = 9200;

    static {
        for (long id = 2001; id <= 2120; id++) MORE.put(id, song(id, "歌单曲目 " + id, "YuiSync", 60_000, 0, "https://p2.music.126.net/pl/" + id + ".jpg"));
        for (long id = 3001; id <= 3030; id++) MORE.put(id, song(id, "漫游推荐 " + id, "YuiSync", 60_000, 8, "https://p2.music.126.net/fm/" + id + ".jpg"));
    }

    private static JsonObject anySong(long id) {
        JsonObject s = SONGS.get(id);
        return s != null ? s : MORE.get(id);
    }

    // ---------------------------------------------------------------- 处理

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            Map<String, String> cookies = parseCookies(ex.getRequestHeaders().getFirst("Cookie"));
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> form = parseForm(body);
            JsonObject data;
            String logical;
            if (path.startsWith("/weapi/")) {
                String expectedKey = NeteaseCrypto.weapi("{}", SECRET).encSecKey();
                if (!expectedKey.equals(form.get("encSecKey"))) {
                    reply(ex, 400, "{\"code\":400,\"message\":\"bad encSecKey\"}", List.of());
                    return;
                }
                data = JsonParser.parseString(NeteaseCrypto.weapiDecrypt(form.get("params"), SECRET)).getAsJsonObject();
                logical = path;
            } else if (path.startsWith("/eapi/")) {
                String[] dec = NeteaseCrypto.eapiDecrypt(form.get("params"));
                logical = dec[0];
                if (!("/eapi/" + logical.substring("/api/".length())).equals(path)) {
                    reply(ex, 400, "{\"code\":400}", List.of());
                    return;
                }
                data = JsonParser.parseString(dec[1]).getAsJsonObject();
            } else {
                reply(ex, 404, "{}", List.of());
                return;
            }
            requests.add(new Request(logical, data, cookies));
            route(ex, logical, data, cookies);
        } catch (RuntimeException e) {
            reply(ex, 500, "{\"code\":500,\"message\":\"" + e.getClass().getSimpleName() + "\"}", List.of());
        }
    }

    private boolean vip(Map<String, String> cookies) {
        String u = cookies.get("MUSIC_U");
        return VIP_MUSIC_U.equals(u) && !loggedOut.contains(u);
    }

    private void route(HttpExchange ex, String path, JsonObject d, Map<String, String> cookies) throws IOException {
        JsonObject r = new JsonObject();
        r.addProperty("code", 200);
        List<String> setCookies = List.of();
        switch (path) {
            case "/weapi/login/qrcode/unikey" -> r.addProperty("unikey", "uk-" + keySeq.incrementAndGet());
            case "/weapi/login/qrcode/client/login" -> {
                String key = d.get("key").getAsString();
                int seq = Integer.parseInt(key.substring(3));
                int n = pollCounts.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
                int code = seq >= expireFromKey ? 800 : n <= 2 ? 801 : n == 3 ? 802 : 803;
                r.addProperty("code", code);
                r.addProperty("message", code == 803 ? "授权登陆成功" : "");
                if (code == 803) {
                    setCookies = List.of("MUSIC_U=" + issueMusicU + "; Max-Age=1296000; Path=/; HttpOnly",
                            "__csrf=" + CSRF + "; Max-Age=1296010; Path=/");
                }
            }
            case "/weapi/w/nuser/account/get" -> {
                if (cookies.containsKey("MUSIC_U") && !loggedOut.contains(cookies.get("MUSIC_U"))) {
                    JsonObject acc = new JsonObject();
                    acc.addProperty("id", 42);
                    acc.addProperty("vipType", vip(cookies) ? 11 : 0);
                    r.add("account", acc);
                    JsonObject p = new JsonObject();
                    p.addProperty("userId", 42);
                    p.addProperty("nickname", "云村村民");
                    r.add("profile", p);
                } else {
                    r.add("account", null);
                    r.add("profile", null);
                }
            }
            case "/weapi/logout" -> {
                if (cookies.containsKey("MUSIC_U")) loggedOut.add(cookies.get("MUSIC_U"));
            }
            case "/weapi/register/anonimous" -> {
                r.addProperty("userId", 990001);
                setCookies = List.of("MUSIC_A=GUEST-ANON-TOKEN-1; Max-Age=1296000; Path=/; HttpOnly",
                        "__csrf=" + CSRF + "; Max-Age=1296010; Path=/");
            }
            case "/api/cloudsearch/pc", "/weapi/cloudsearch/get/web" -> {
                boolean hasLogin = cookies.containsKey("MUSIC_U") && !loggedOut.contains(cookies.get("MUSIC_U"));
                boolean hasGuest = cookies.containsKey("MUSIC_A");
                if (!hasLogin && (rejectAllGuestSearch || (requireGuestTokenForSearch && !hasGuest))) {
                    r.addProperty("code", 50000005);
                    r.addProperty("message", "风控限制");
                    break;
                }
                JsonObject result = new JsonObject();
                JsonArray songs = new JsonArray();
                if (!d.get("s").getAsString().contains("没有")) SONGS.values().forEach(songs::add);
                result.add("songs", songs);
                result.addProperty("songCount", songs.size());
                r.add("result", result);
            }
            case "/weapi/v3/song/detail" -> {
                JsonArray ids = JsonParser.parseString(d.get("ids").getAsString()).getAsJsonArray();
                JsonArray songs = new JsonArray();
                // 故意倒序返回，验证客户端按歌单原顺序重排。
                for (int i = ids.size() - 1; i >= 0; i--) {
                    JsonObject s = anySong(ids.get(i).getAsLong());
                    if (s != null) songs.add(s);
                }
                r.add("songs", songs);
            }
            case "/weapi/song/lyric" -> {
                JsonObject lrc = new JsonObject();
                lrc.addProperty("lyric", "[ar:YuiSync]\n[00:00.00]作词 : 合成器\n[00:01.50][00:07.50]第一句\n[00:03.123]第二句\n[00:05.5]第三句\n");
                r.add("lrc", lrc);
                JsonObject t = new JsonObject();
                t.addProperty("lyric", "[00:01.51]First line\n[00:03.12]Second line\n");
                r.add("tlyric", t);
            }
            case "/weapi/user/playlist" -> {
                JsonArray pls = new JsonArray();
                JsonObject p = new JsonObject();
                p.addProperty("id", 9001);
                p.addProperty("name", "我喜欢的音乐");
                p.addProperty("trackCount", 2);
                p.addProperty("coverImgUrl", "http://p1.music.126.net/pl/9001.jpg");
                JsonObject c = new JsonObject();
                c.addProperty("nickname", "云村村民");
                p.add("creator", c);
                p.addProperty("subscribed", false);
                pls.add(p);
                r.add("playlist", pls);
            }
            case "/weapi/v6/playlist/detail" -> {
                long pid = d.get("id").getAsLong();
                List<Long> order;
                int direct;
                if (pid == PUBLIC_PLAYLIST) {
                    order = List.of(1001L, 1002L);
                    direct = 2;
                } else if (pid == SHUFFLED_PLAYLIST) {
                    order = List.of(1002L, 1001L);
                    direct = 2;
                } else if (pid == BIG_PLAYLIST) {
                    order = new java.util.ArrayList<>();
                    for (long id = 2001; id <= 2120; id++) order.add(id);
                    direct = 10;
                } else {
                    r.addProperty("code", 404);
                    r.addProperty("message", "歌单不存在");
                    break;
                }
                JsonObject pl = new JsonObject();
                pl.addProperty("id", pid);
                pl.addProperty("name", pid == BIG_PLAYLIST ? "大歌单" : "我喜欢的音乐");
                pl.addProperty("trackCount", order.size());
                pl.addProperty("coverImgUrl", "http://p1.music.126.net/pl/" + pid + ".jpg");
                JsonArray tracks = new JsonArray();
                JsonArray trackIds = new JsonArray();
                for (int i = 0; i < order.size(); i++) {
                    if (i < direct) tracks.add(anySong(pid == SHUFFLED_PLAYLIST ? order.get(order.size() - 1 - i) : order.get(i)));
                    JsonObject tid = new JsonObject();
                    tid.addProperty("id", order.get(i));
                    trackIds.add(tid);
                }
                pl.add("tracks", tracks);
                pl.add("trackIds", trackIds);
                r.add("playlist", pl);
            }
            case "/weapi/v1/radio/get" -> {
                boolean hasLogin = cookies.containsKey("MUSIC_U") && !loggedOut.contains(cookies.get("MUSIC_U"));
                if (!hasLogin && (!cookies.containsKey("MUSIC_A") || fmGuestRejects > 0)) {
                    if (fmGuestRejects > 0) fmGuestRejects--;
                    r.addProperty("code", 50000005);
                    r.addProperty("message", "风控限制");
                    break;
                }
                JsonArray data = new JsonArray();
                int base = fmSeq.getAndIncrement() * 3 % 30;
                for (int i = 0; i < 3; i++) data.add(MORE.get(3001L + (base + i) % 30));
                r.add("data", data);
            }
            case "/weapi/radio/trash/add" -> {
                if (!cookies.containsKey("MUSIC_U")) {
                    r.addProperty("code", 301);
                    r.addProperty("message", "需要登录");
                }
            }
            case "/api/song/enhance/player/url/v1" -> {
                CountDownLatch hold = holdPlayerUrl;
                if (hold != null) {
                    try {
                        hold.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                long id = JsonParser.parseString(d.get("ids").getAsString()).getAsJsonArray().get(0).getAsLong();
                JsonObject header = JsonParser.parseString(d.get("header").getAsString()).getAsJsonObject();
                boolean isVip = vip(cookies) && header.has("MUSIC_U") && VIP_MUSIC_U.equals(header.get("MUSIC_U").getAsString());
                JsonArray arr = new JsonArray();
                arr.add(urlItem(id, isVip));
                r.add("data", arr);
            }
            default -> {
                r.addProperty("code", 404);
                r.addProperty("message", "unknown api " + path);
            }
        }
        reply(ex, 200, r.toString(), setCookies);
    }

    private JsonObject urlItem(long id, boolean isVip) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("code", 200);
        o.addProperty("type", "mp3");
        o.addProperty("br", 128000);
        o.add("freeTrialInfo", null);
        String full = cdnPrefix == null ? audio.url("steps-cbr128.mp3").toString()
                : cdnPrefix + "steps-cbr128.mp3?vuutv=SIGNATURE" + signSeq.incrementAndGet();
        if (expi != null) o.addProperty("expi", expi);
        switch ((int) id) {
            case 1001 -> {
                o.addProperty("fee", 8);
                o.addProperty("url", full);
            }
            case 1002 -> {
                o.addProperty("fee", 1);
                if (isVip) {
                    o.addProperty("url", full);
                } else {
                    // 非 VIP 只给 30 秒试听片段——客户端必须拒绝播放。
                    o.addProperty("url", audio.url("steps-mono64-noxing.mp3").toString());
                    JsonObject trial = new JsonObject();
                    trial.addProperty("start", 0);
                    trial.addProperty("end", 30_000);
                    o.add("freeTrialInfo", trial);
                }
            }
            case 1003 -> {
                o.addProperty("fee", 1);
                o.add("url", null);
            }
            case 1004 -> {
                o.addProperty("fee", 0);
                o.addProperty("code", 404);
                o.add("url", null);
            }
            case 1005 -> {
                o.addProperty("fee", 0);
                o.addProperty("type", "flac");
                o.addProperty("url", audio.url("steps-cbr128.mp3").toString() + ".flac");
            }
            case 1006 -> {
                o.addProperty("fee", 0);
                o.addProperty("br", 160000);
                o.addProperty("url", audio.url("steps-vbr.mp3").toString());
            }
            default -> {
                o.addProperty("code", 404);
                o.add("url", null);
            }
        }
        return o;
    }

    private static void reply(HttpExchange ex, int status, String body, List<String> setCookies) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        for (String c : setCookies) ex.getResponseHeaders().add("Set-Cookie", c);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream o = ex.getResponseBody()) {
            o.write(b);
        }
    }

    private static Map<String, String> parseCookies(String header) {
        Map<String, String> m = new HashMap<>();
        if (header == null) return m;
        for (String part : header.split(";")) {
            int i = part.indexOf('=');
            if (i <= 0) continue;
            m.put(part.substring(0, i).trim(), URLDecoder.decode(part.substring(i + 1).trim(), StandardCharsets.UTF_8));
        }
        return m;
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> m = new HashMap<>();
        for (String part : body.split("&")) {
            int i = part.indexOf('=');
            if (i <= 0) continue;
            m.put(part.substring(0, i), URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    @Override
    public void close() {
        server.stop(0);
        audio.close();
    }
}
