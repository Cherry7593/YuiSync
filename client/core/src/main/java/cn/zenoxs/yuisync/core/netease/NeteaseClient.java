package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.audio.UnsupportedAudioFormatException;
import cn.zenoxs.yuisync.core.lyrics.LrcParser;
import cn.zenoxs.yuisync.core.lyrics.LyricTimeline;
import cn.zenoxs.yuisync.core.model.TrackRef;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网易云高层接口（社区 Web/EAPI 方案）：扫码登录、账号、搜索、详情、歌词、歌单与合法音频地址解析。
 * 全部方法阻塞，只能在后台线程调用。
 * <p>
 * 合规红线：{@link #resolvePlayable} 遇到试听片段（{@code freeTrialInfo != null}）、空地址或无版权时抛出
 * {@link TrackUnavailableException}，绝不用试听片段冒充完整曲目，也绝不尝试绕过 VIP / 版权 / 地区限制。
 */
public final class NeteaseClient {
    /** 默认请求音质（MP3 320k，网易云主力格式）。 */
    public static final String DEFAULT_LEVEL = "exhigh";
    private static final Pattern CONTROL = Pattern.compile("[\\u0000-\\u001f\\u007f]");
    private static final Pattern LINK = Pattern.compile("(?i)[a-z][a-z0-9+.-]*://\\S*|www\\.\\S*");
    private static final Pattern IMAGE_URL = Pattern.compile("(?i)^https://[^\\s]+\\.(jpe?g|png|webp|gif)$");

    private final NeteaseApi api;
    private final String level;

    public NeteaseClient(NeteaseApi api) {
        this(api, DEFAULT_LEVEL);
    }

    public NeteaseClient(NeteaseApi api, String level) {
        this.api = api;
        this.level = level;
    }

    public NeteaseApi api() {
        return api;
    }

    public boolean hasCredentials() {
        return api.credentials().current().map(NeteaseCredentials::loggedIn).orElse(false);
    }

    // ======================= 扫码登录 =======================

    public QrLogin createQrLogin() throws IOException, InterruptedException {
        JsonObject d = new JsonObject();
        d.addProperty("type", 1);
        JsonObject res = api.weapi("/weapi/login/qrcode/unikey", d);
        requireOk(res);
        String key = str(res, "unikey");
        if (key == null || key.isBlank()) throw new NeteaseException(-1, "获取二维码失败");
        String url = "https://music.163.com/login?codekey=" + key;
        return new QrLogin(key, url, QrMatrix.encode(url));
    }

    /** 查询扫码状态；803 时登录 Cookie 已由 {@link NeteaseApi} 落盘。 */
    public QrStatus checkQrLogin(String unikey) throws IOException, InterruptedException {
        JsonObject d = new JsonObject();
        d.addProperty("key", unikey);
        d.addProperty("type", 1);
        JsonObject res = api.weapi("/weapi/login/qrcode/client/login", d);
        int code = res.has("code") ? res.get("code").getAsInt() : -1;
        QrStatus s = QrStatus.of(code);
        if (s == QrStatus.SUCCESS && !hasCredentials()) {
            throw new NeteaseException(code, "登录成功但未取得登录凭据");
        }
        return s;
    }

    /** 校验登录态：凭据有效时返回账号，否则空（不会清除凭据）。 */
    public Optional<NeteaseAccount> account() throws IOException, InterruptedException {
        if (!hasCredentials()) return Optional.empty();
        JsonObject res = api.weapi("/weapi/w/nuser/account/get", new JsonObject());
        requireOk(res);
        JsonElement p = res.get("profile");
        if (p == null || p.isJsonNull()) return Optional.empty();
        JsonObject profile = p.getAsJsonObject();
        JsonObject account = res.has("account") && res.get("account").isJsonObject() ? res.getAsJsonObject("account") : null;
        int vip = account != null && account.has("vipType") ? account.get("vipType").getAsInt()
                : profile.has("vipType") ? profile.get("vipType").getAsInt() : 0;
        return Optional.of(new NeteaseAccount(profile.get("userId").getAsLong(), str(profile, "nickname"), vip));
    }

    /** 退出登录：尽力通知网易云，然后无条件删除本机凭据。 */
    public void logout() throws IOException {
        try {
            if (hasCredentials()) api.weapi("/weapi/logout", new JsonObject());
        } catch (IOException e) {
            // 网络失败也要清除本机凭据
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            api.credentials().clear();
            api.clearGuestCookies();
        }
    }

    // ======================= 搜索 / 详情 =======================

    public List<NeteaseTrack> search(String keyword, int limit, int offset) throws IOException, InterruptedException {
        JsonObject d = new JsonObject();
        d.addProperty("s", keyword);
        d.addProperty("type", 1);
        d.addProperty("limit", limit);
        d.addProperty("offset", offset);
        d.addProperty("total", true);
        boolean guest = !hasCredentials();
        if (guest) api.ensureGuestCookies();
        JsonObject res = api.eapi("/api/cloudsearch/pc", d);
        int code = res.has("code") ? res.get("code").getAsInt() : 200;
        if (guest && (code == 50000005 || code == 301)) {
            api.clearGuestCookies();
            api.ensureGuestCookies();
            res = api.eapi("/api/cloudsearch/pc", d);
            code = res.has("code") ? res.get("code").getAsInt() : 200;
            if (code == 50000005 || code == 301) {
                throw new NeteaseException(code, "未登录网易云暂无法搜索，请先点击右上角「登录网易云」扫码");
            }
        }
        requireOk(res);
        JsonObject result = res.has("result") && res.get("result").isJsonObject() ? res.getAsJsonObject("result") : null;
        return parseSongs(result == null ? null : result.getAsJsonArray("songs"));
    }

    public Optional<NeteaseTrack> songDetail(long id) throws IOException, InterruptedException {
        JsonObject d = new JsonObject();
        d.addProperty("c", "[{\"id\":" + id + "}]");
        d.addProperty("ids", "[" + id + "]");
        JsonObject res = api.weapi("/weapi/v3/song/detail", d);
        requireOk(res);
        List<NeteaseTrack> songs = parseSongs(res.getAsJsonArray("songs"));
        return songs.isEmpty() ? Optional.empty() : Optional.of(songs.get(0));
    }

    public LyricTimeline lyrics(long id) throws IOException, InterruptedException {
        JsonObject d = new JsonObject();
        d.addProperty("id", id);
        d.addProperty("lv", -1);
        d.addProperty("tv", -1);
        d.addProperty("kv", -1);
        JsonObject res = api.weapi("/weapi/song/lyric", d);
        requireOk(res);
        return LrcParser.merge(lyricText(res, "lrc"), lyricText(res, "tlyric"));
    }

    private static String lyricText(JsonObject res, String key) {
        if (!res.has(key) || !res.get(key).isJsonObject()) return "";
        String s = str(res.getAsJsonObject(key), "lyric");
        return s == null ? "" : s;
    }

    // ======================= 歌单 =======================

    public List<NeteasePlaylist> userPlaylists(int limit, int offset) throws IOException, InterruptedException {
        NeteaseAccount acc = account().orElseThrow(() -> new NeteaseException(301, "请先登录网易云"));
        JsonObject d = new JsonObject();
        d.addProperty("uid", acc.userId());
        d.addProperty("limit", limit);
        d.addProperty("offset", offset);
        d.addProperty("includeVideo", true);
        JsonObject res = api.weapi("/weapi/user/playlist", d);
        requireOk(res);
        List<NeteasePlaylist> out = new ArrayList<>();
        JsonArray arr = res.has("playlist") ? res.getAsJsonArray("playlist") : new JsonArray();
        for (JsonElement e : arr) {
            JsonObject p = e.getAsJsonObject();
            JsonObject creator = p.has("creator") && p.get("creator").isJsonObject() ? p.getAsJsonObject("creator") : null;
            out.add(new NeteasePlaylist(p.get("id").getAsLong(), str(p, "name"),
                    p.has("trackCount") ? p.get("trackCount").getAsInt() : 0, httpsImage(str(p, "coverImgUrl")),
                    creator == null ? null : str(creator, "nickname"),
                    p.has("subscribed") && !p.get("subscribed").isJsonNull() && p.get("subscribed").getAsBoolean()));
        }
        return out;
    }

    /** 歌单链接补全时最多取前多少首（与房间队列上限一致）。 */
    public static final int PLAYLIST_FILL_LIMIT = 100;
    /** {@code /weapi/v3/song/detail} 单次最多查询的曲目数。 */
    static final int SONG_DETAIL_BATCH = 50;

    private static final Pattern PLAYLIST_PREFIX = Pattern.compile("(?i)^playlist\\s*:\\s*(\\d{1,18})$");
    private static final Pattern PLAYLIST_URL = Pattern.compile(
            "(?i)(?:https?://|(?<![^\\s(（:：《\"']))(?:y\\.|www\\.)?music\\.163\\.com/[^?\\s]*playlist\\?(?:[^\\s#]*?&)?id=(\\d{1,18})(?![\\d])");

    /**
     * 识别歌单输入：{@code playlist:12345}、{@code https://music.163.com/#/playlist?id=12345}、
     * {@code http(s)://music.163.com/playlist?id=12345}、{@code https://y.music.163.com/m/playlist?id=12345}
     * （大小写不敏感，允许附带其他 query 参数或夹在分享文案里）。
     */
    public static OptionalLong parsePlaylistId(String input) {
        if (input == null) return OptionalLong.empty();
        String s = input.trim();
        if (s.isEmpty()) return OptionalLong.empty();
        Matcher m = PLAYLIST_PREFIX.matcher(s);
        if (!m.matches()) {
            m = PLAYLIST_URL.matcher(s);
            if (!m.find()) return OptionalLong.empty();
        }
        long id = Long.parseLong(m.group(1));
        return id > 0 ? OptionalLong.of(id) : OptionalLong.empty();
    }

    /**
     * 歌单详情（公开歌单未登录也可打开）。若接口只返回了部分曲目，按 {@code trackIds} 原顺序把前
     * {@value #PLAYLIST_FILL_LIMIT} 首缺失的曲目分批补齐。
     */
    public NeteasePlaylistDetail playlistDetail(long playlistId) throws IOException, InterruptedException {
        if (!hasCredentials()) api.ensureGuestCookies();
        JsonObject d = new JsonObject();
        d.addProperty("id", playlistId);
        d.addProperty("n", 1000);
        d.addProperty("s", 0);
        JsonObject res = api.weapi("/weapi/v6/playlist/detail", d);
        requireOk(res);
        JsonObject p = res.has("playlist") && res.get("playlist").isJsonObject() ? res.getAsJsonObject("playlist") : null;
        if (p == null) throw new NeteaseException(404, "歌单不存在");
        List<NeteaseTrack> loaded = parseSongs(p.has("tracks") && p.get("tracks").isJsonArray() ? p.getAsJsonArray("tracks") : null);
        JsonArray trackIds = p.has("trackIds") && p.get("trackIds").isJsonArray() ? p.getAsJsonArray("trackIds") : null;
        List<NeteaseTrack> tracks = loaded;
        // 以 trackIds 前 100 个 ID 为准逐项比对：返回的 tracks 只要缺了其中任何一首，就按原顺序补齐重组。
        List<Long> order = new ArrayList<>();
        if (trackIds != null) {
            for (JsonElement e : trackIds) {
                if (order.size() >= PLAYLIST_FILL_LIMIT) break;
                JsonElement id = e.isJsonObject() ? e.getAsJsonObject().get("id") : e;
                if (id != null && !id.isJsonNull()) order.add(id.getAsLong());
            }
        }
        Map<Long, NeteaseTrack> byId = new HashMap<>();
        for (NeteaseTrack t : loaded) byId.put(t.id(), t);
        List<Long> missing = order.stream().filter(id -> !byId.containsKey(id)).distinct().toList();
        for (int i = 0; i < missing.size(); i += SONG_DETAIL_BATCH) {
            for (NeteaseTrack t : songDetails(missing.subList(i, Math.min(missing.size(), i + SONG_DETAIL_BATCH)))) {
                byId.put(t.id(), t);
            }
        }
        // 有 trackIds 时前 100 首始终严格按其原顺序组装；接口额外返回的其余曲目按返回顺序接在后面。
        if (!order.isEmpty()) {
            Set<Long> head = new HashSet<>(order);
            List<NeteaseTrack> all = new ArrayList<>(order.stream().map(byId::get).filter(Objects::nonNull).toList());
            for (NeteaseTrack t : loaded) if (!head.contains(t.id())) all.add(t);
            tracks = all;
        }
        JsonObject creator = p.has("creator") && p.get("creator").isJsonObject() ? p.getAsJsonObject("creator") : null;
        int count = p.has("trackCount") && !p.get("trackCount").isJsonNull() ? p.get("trackCount").getAsInt()
                : trackIds != null ? trackIds.size() : tracks.size();
        NeteasePlaylist info = new NeteasePlaylist(playlistId, Optional.ofNullable(str(p, "name")).orElse("歌单 " + playlistId),
                count, httpsImage(str(p, "coverImgUrl")), creator == null ? null : str(creator, "nickname"),
                p.has("subscribed") && !p.get("subscribed").isJsonNull() && p.get("subscribed").getAsBoolean());
        return new NeteasePlaylistDetail(info, tracks);
    }

    /** 歌单曲目（按歌单原顺序；缺失曲目按 trackIds 补齐，见 {@link #playlistDetail}）。 */
    public List<NeteaseTrack> playlistTracks(long playlistId) throws IOException, InterruptedException {
        return playlistDetail(playlistId).tracks();
    }

    /** 批量查询曲目详情（单次不超过 {@value #SONG_DETAIL_BATCH} 首），返回顺序以接口为准。 */
    List<NeteaseTrack> songDetails(List<Long> ids) throws IOException, InterruptedException {
        if (ids.isEmpty()) return List.of();
        StringBuilder c = new StringBuilder("[");
        StringBuilder arr = new StringBuilder("[");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                c.append(',');
                arr.append(',');
            }
            c.append("{\"id\":").append(ids.get(i)).append('}');
            arr.append(ids.get(i));
        }
        JsonObject d = new JsonObject();
        d.addProperty("c", c.append(']').toString());
        d.addProperty("ids", arr.append(']').toString());
        JsonObject res = api.weapi("/weapi/v3/song/detail", d);
        requireOk(res);
        return parseSongs(res.has("songs") && res.get("songs").isJsonArray() ? res.getAsJsonArray("songs") : null);
    }

    // ======================= 私人漫游 =======================

    /** 私人 FM 推荐一批（通常 3 首）。未登录走游客令牌，游客被拦截（301 / 50000005）时刷新令牌重试一次。 */
    public List<NeteaseTrack> personalFm() throws IOException, InterruptedException {
        boolean guest = !hasCredentials();
        if (guest) api.ensureGuestCookies();
        JsonObject res = api.weapi("/weapi/v1/radio/get", new JsonObject());
        int code = res.has("code") ? res.get("code").getAsInt() : 200;
        if (guest && (code == 301 || code == 50000005)) {
            api.clearGuestCookies();
            api.ensureGuestCookies();
            res = api.weapi("/weapi/v1/radio/get", new JsonObject());
        }
        requireOk(res);
        return parseSongs(res.has("data") && res.get("data").isJsonArray() ? res.getAsJsonArray("data") : null);
    }

    /** 私人 FM「不喜欢」（垃圾桶）。仅登录后上报；未登录静默跳过。 */
    public void fmTrash(long songId) throws IOException, InterruptedException {
        if (!hasCredentials()) return;
        JsonObject d = new JsonObject();
        d.addProperty("songId", songId);
        d.addProperty("alg", "RT");
        d.addProperty("time", 0);
        requireOk(api.weapi("/weapi/radio/trash/add", d));
    }

    // ======================= 合法音频地址 =======================

    /** 接口未给出 {@code expi} 时的直链有效期。 */
    private static final long DEFAULT_EXPIRES_SEC = 1200;

    /**
     * 用本机登录态（未登录为游客）请求完整音频地址。试听片段 / 空地址 / 无版权一律抛 {@link TrackUnavailableException}。
     */
    public PlayableUrl resolvePlayable(long id) throws IOException, InterruptedException {
        JsonObject d = new JsonObject();
        d.addProperty("ids", "[" + id + "]");
        d.addProperty("level", level);
        d.addProperty("encodeType", "mp3");
        JsonObject res = api.eapi("/api/song/enhance/player/url/v1", d);
        requireOk(res);
        JsonArray data = res.has("data") && res.get("data").isJsonArray() ? res.getAsJsonArray("data") : new JsonArray();
        if (data.isEmpty()) throw new TrackUnavailableException(TrackUnavailableException.Reason.COPYRIGHT, "网易云未返回音频");
        JsonObject item = data.get(0).getAsJsonObject();
        int fee = item.has("fee") && !item.get("fee").isJsonNull() ? item.get("fee").getAsInt() : 0;
        int code = item.has("code") && !item.get("code").isJsonNull() ? item.get("code").getAsInt() : 200;
        boolean trial = item.has("freeTrialInfo") && !item.get("freeTrialInfo").isJsonNull();
        String url = str(item, "url");
        if (trial) {
            // 只给试听片段：绝不播放片段冒充完整曲目。
            throw new TrackUnavailableException(TrackUnavailableException.Reason.VIP, "需要网易云 VIP");
        }
        if (url == null || url.isBlank()) {
            boolean vip = fee == 1 || fee == 4;
            throw new TrackUnavailableException(vip ? TrackUnavailableException.Reason.VIP : TrackUnavailableException.Reason.COPYRIGHT,
                    vip ? "需要网易云 VIP" : "暂无版权（code " + code + "）");
        }
        String type = str(item, "type");
        if (type != null && !type.isBlank() && !"mp3".equalsIgnoreCase(type)) {
            throw new UnsupportedAudioFormatException("暂不支持的音频格式：" + type.toLowerCase(Locale.ROOT));
        }
        int br = item.has("br") && !item.get("br").isJsonNull() ? item.get("br").getAsInt() : 0;
        long size = item.has("size") && !item.get("size").isJsonNull() ? item.get("size").getAsLong() : -1;
        long expi = item.has("expi") && !item.get("expi").isJsonNull() ? item.get("expi").getAsLong() : 0;
        return new PlayableUrl(id, URI.create(url), br, "mp3", size, (expi > 0 ? expi : DEFAULT_EXPIRES_SEC) * 1000);
    }

    // ======================= 解析 =======================

    static List<NeteaseTrack> parseSongs(JsonArray songs) {
        List<NeteaseTrack> out = new ArrayList<>();
        if (songs == null) return out;
        for (JsonElement e : songs) {
            JsonObject s = e.getAsJsonObject();
            long id = s.get("id").getAsLong();
            List<String> artists = new ArrayList<>();
            JsonArray ar = s.has("ar") ? s.getAsJsonArray("ar") : s.has("artists") ? s.getAsJsonArray("artists") : new JsonArray();
            for (JsonElement a : ar) {
                String n = str(a.getAsJsonObject(), "name");
                if (n == null || n.isBlank()) continue;
                String artist = clean(n);
                if (!artist.isEmpty()) artists.add(truncate(artist, 100));
                if (artists.size() == 10) break;
            }
            JsonObject al = s.has("al") && s.get("al").isJsonObject() ? s.getAsJsonObject("al")
                    : s.has("album") && s.get("album").isJsonObject() ? s.getAsJsonObject("album") : null;
            long dt = s.has("dt") ? s.get("dt").getAsLong() : s.has("duration") ? s.get("duration").getAsLong() : 0;
            if (dt <= 0) continue;
            int fee = s.has("fee") && !s.get("fee").isJsonNull() ? s.get("fee").getAsInt() : 0;
            String name = clean(str(s, "name"));
            if (name.isEmpty()) name = "未知歌曲";
            TrackRef ref = new TrackRef(NeteaseTrack.SOURCE, Long.toString(id), truncate(name, 200), artists, dt,
                    httpsImage(al == null ? null : str(al, "picUrl")));
            out.add(new NeteaseTrack(id, ref, al == null ? null : str(al, "name"), fee == 1 || fee == 4));
        }
        return out;
    }

    /** 展示文本去控制字符；同步服不接受含链接的歌名 / 歌手名，含链接的部分直接去除。 */
    static String clean(String s) {
        if (s == null) return "";
        String t = CONTROL.matcher(s).replaceAll("").trim();
        // 普通歌名不需要启动链接匹配，尤其是很长的连续字母串。
        if (t.indexOf('.') < 0 && !t.contains("://")) return t;
        return LINK.matcher(t).replaceAll("").trim();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 封面只保留 https 图片地址（同步服白名单要求）；http 自动升级为 https。 */
    static String httpsImage(String url) {
        if (url == null || url.isBlank()) return null;
        String u = url.startsWith("http://") ? "https://" + url.substring(7) : url;
        return u.length() <= 512 && IMAGE_URL.matcher(u).matches() ? u : null;
    }

    private static void requireOk(JsonObject res) throws NeteaseException {
        int code = res.has("code") ? res.get("code").getAsInt() : 200;
        if (code != 200) {
            String msg = str(res, "message");
            if (msg == null) msg = str(res, "msg");
            throw new NeteaseException(code, msg == null ? "网易云接口返回错误（" + code + "）" : msg);
        }
    }

    static String str(JsonObject o, String k) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }
}
