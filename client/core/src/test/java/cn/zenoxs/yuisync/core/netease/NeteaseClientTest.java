package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.audio.AudioCache;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.audio.UnsupportedAudioFormatException;
import cn.zenoxs.yuisync.core.lyrics.LyricTimeline;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.sync.Protocol;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.MockNeteaseServer;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class NeteaseClientTest {
    @TempDir
    Path tmp;
    private MockNeteaseServer mock;
    private HttpClient http;
    private CredentialStore store;
    private NeteaseClient client;
    private final List<String> logs = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            String msg = r.getMessage() == null ? "" : r.getMessage();
            if (r.getParameters() != null) for (Object p : r.getParameters()) msg += " " + p;
            if (r.getThrown() != null) msg += " " + r.getThrown();
            logs.add(r.getLoggerName() + ": " + msg);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        mock = new MockNeteaseServer();
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        store = new CredentialStore(tmp.resolve("config/yuisync-netease.secret"));
        client = new NeteaseClient(new NeteaseApi(http, mock.baseUrl(), store, () -> MockNeteaseServer.SECRET));
        Logger root = Logger.getLogger("");
        root.addHandler(capture);
        Logger.getLogger("YuiSync").setLevel(Level.ALL);
        capture.setLevel(Level.ALL);
    }

    @AfterEach
    void tearDown() {
        Logger.getLogger("").removeHandler(capture);
        mock.close();
        http.shutdownNow();
    }

    private void login() throws Exception {
        QrLogin q = client.createQrLogin();
        for (int i = 0; i < 4; i++) client.checkQrLogin(q.unikey());
        assertTrue(client.hasCredentials());
    }

    // ---------------------------------------------------------------- 加密

    @Test
    void weapiAndEapiMatchIndependentNodeImplementation() throws Exception {
        String json = "{\"s\":\"晴天\",\"type\":1,\"csrf_token\":\"\"}";
        NeteaseCrypto.Weapi w = NeteaseCrypto.weapi(json, MockNeteaseServer.SECRET);
        String e = NeteaseCrypto.eapi("/api/song/enhance/player/url/v1", json);
        String script = String.join("\n",
                "const c=require('crypto');",
                "const aes=(t,k,iv,mode)=>{const x=c.createCipheriv(mode,Buffer.from(k),iv?Buffer.from(iv):null);return Buffer.concat([x.update(t),x.final()]);};",
                "const j=process.argv[1], sk=process.argv[2];",
                "const p1=aes(Buffer.from(j),'0CoJUm6Qyw8W8jud','0102030405060708','aes-128-cbc').toString('base64');",
                "const params=aes(Buffer.from(p1),sk,'0102030405060708','aes-128-cbc').toString('base64');",
                "const n=BigInt('0x00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7');",
                "let m=BigInt('0x'+Buffer.from(sk.split('').reverse().join('')).toString('hex')),e=65537n,r=1n;m%=n;while(e>0n){if(e&1n)r=r*m%n;m=m*m%n;e>>=1n;}",
                "const enc=r.toString(16).padStart(256,'0');",
                "const url='/api/song/enhance/player/url/v1';",
                "const md5=c.createHash('md5').update('nobody'+url+'use'+j+'md5forencrypt').digest('hex');",
                "const eapi=aes(Buffer.from(url+'-36cd479b6b5-'+j+'-36cd479b6b5-'+md5),'e82ckenh8dichen8',null,'aes-128-ecb').toString('hex').toUpperCase();",
                "console.log(params);console.log(enc);console.log(eapi);");
        Process p = new ProcessBuilder(System.getProperty("yuisync.node", "node"), "-e", script, json, MockNeteaseServer.SECRET)
                .redirectErrorStream(true).start();
        List<String> out;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            out = r.lines().toList();
        }
        assertTrue(p.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), String.join("\n", out));
        assertEquals(w.params(), out.get(0), "weapi params 与 Node 独立实现一致");
        assertEquals(w.encSecKey(), out.get(1), "weapi encSecKey 与 Node 独立实现一致");
        assertEquals(e, out.get(2), "eapi 与 Node 独立实现一致");
        assertEquals(json, NeteaseCrypto.weapiDecrypt(w.params(), MockNeteaseServer.SECRET));
        assertEquals(json, NeteaseCrypto.eapiDecrypt(e)[1]);
        assertEquals(16, NeteaseCrypto.randomSecretKey().length());
    }

    // ---------------------------------------------------------------- 扫码登录

    @Test
    void qrLoginStateMachinePersistsOwnerOnlyCredentialsAndNeverLeaksThem() throws Exception {
        ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor();
        try {
            List<QrStatus> seen = new CopyOnWriteArrayList<>();
            NeteaseAccount[] acc = new NeteaseAccount[1];
            QrLoginFlow flow = new QrLoginFlow(client, ex, 50, (s, q, a, err) -> {
                seen.add(s);
                if (a != null) acc[0] = a;
            });
            QrLogin q = flow.start().get(10, TimeUnit.SECONDS);
            assertTrue(q.url().contains("codekey=" + q.unikey()));
            assertTrue(q.matrix().size() >= 21, "二维码矩阵尺寸 " + q.matrix().size());
            Await.until("扫码成功", 10_000, () -> seen.contains(QrStatus.SUCCESS));
            assertEquals(List.of(QrStatus.WAITING_SCAN, QrStatus.WAITING_CONFIRM, QrStatus.SUCCESS), seen, "只在状态变化时回调");
            assertEquals("云村村民", acc[0].nickname());
            assertTrue(acc[0].vip());

            Path f = store.file();
            assertTrue(Files.isRegularFile(f));
            if (!System.getProperty("os.name").toLowerCase().contains("win")) {
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)), "凭据文件权限必须为 0600");
            }
            String content = Files.readString(f);
            assertTrue(content.contains(MockNeteaseServer.VIP_MUSIC_U));
            assertFalse(store.current().orElseThrow().toString().contains(MockNeteaseServer.VIP_MUSIC_U), "toString 不得包含凭据");

            // 之后的请求携带登录 Cookie
            client.search("任意", 10, 0);
            assertEquals(MockNeteaseServer.VIP_MUSIC_U, mock.requestsTo("/api/cloudsearch/pc").get(0).cookies().get("MUSIC_U"));
            assertEquals(MockNeteaseServer.CSRF, mock.requestsTo("/api/cloudsearch/pc").get(0).cookies().get("__csrf"));

            // 第二个二维码：过期
            List<QrStatus> second = new CopyOnWriteArrayList<>();
            QrLoginFlow expired = new QrLoginFlow(client, ex, 50, (s, qq, a, err) -> second.add(s));
            expired.start().get(10, TimeUnit.SECONDS);
            Await.until("二维码过期", 10_000, () -> second.contains(QrStatus.EXPIRED));
            assertEquals(List.of(QrStatus.WAITING_SCAN, QrStatus.EXPIRED), second);
        } finally {
            ex.shutdownNow();
        }
        for (String l : logs) assertFalse(l.contains(MockNeteaseServer.VIP_MUSIC_U), "日志泄露了 MUSIC_U：" + l);
    }

    @Test
    void credentialsSurviveRestartAndLogoutClearsThem() throws Exception {
        login();
        CredentialStore reopened = new CredentialStore(store.file());
        NeteaseClient again = new NeteaseClient(new NeteaseApi(http, mock.baseUrl(), reopened, () -> MockNeteaseServer.SECRET));
        assertEquals("云村村民", again.account().orElseThrow().nickname(), "重启后凭据仍有效");
        again.logout();
        assertFalse(Files.exists(store.file()), "退出登录必须删除凭据文件");
        assertFalse(again.hasCredentials());
        assertTrue(again.account().isEmpty());
        assertEquals(1, mock.requestsTo("/weapi/logout").size());
    }

    @Test
    void guestHasNoAccount() throws Exception {
        assertTrue(client.account().isEmpty());
        assertTrue(mock.requestsTo("/weapi/w/nuser/account/get").isEmpty(), "无凭据时不需要请求账号接口");
    }

    // ---------------------------------------------------------------- 搜索 / 详情 / 歌词 / 歌单

    @Test
    void artistLimitAppliesAfterSanitization() {
        JsonObject song = new JsonObject();
        song.addProperty("id", 1);
        song.addProperty("duration", 1000);
        song.addProperty("name", "歌\t WWW.example.invalid 曲");
        JsonArray artists = new JsonArray();
        for (int i = 0; i < 12; i++) {
            JsonObject artist = new JsonObject();
            artist.addProperty("name", i == 0 ? "https://example.invalid" : i + "a".repeat(110));
            artists.add(artist);
        }
        song.add("artists", artists);
        JsonArray songs = new JsonArray();
        songs.add(song);
        TrackRef ref = NeteaseClient.parseSongs(songs).getFirst().ref();
        assertEquals("歌  曲", ref.title());
        assertEquals(10, ref.artists().size());
        assertEquals("10" + "a".repeat(98), ref.artists().getLast());
    }

    @Test
    void searchProducesSafeTrackRefs() throws Exception {
        List<NeteaseTrack> r = client.search("合成音", 30, 0);
        assertEquals(6, r.size());
        NeteaseTrack free = r.get(0);
        assertEquals("netease", free.ref().source());
        assertEquals("1001", free.ref().trackId());
        assertEquals(12_000, free.ref().durationMs());
        assertEquals(List.of("YuiSync"), free.ref().artists());
        assertEquals("https://p1.music.126.net/abc/1001.jpg", free.ref().coverUrl(), "http 封面升级为 https");
        assertFalse(free.vipOnly());
        assertTrue(r.get(1).vipOnly());
        NeteaseTrack linky = r.get(5);
        assertEquals("VBR 合成音", linky.ref().title(), "歌名中的链接必须剔除（同步服拒收）");
        assertNull(linky.ref().coverUrl(), "非图片后缀的封面地址不外发");
        for (NeteaseTrack t : r) {
            String json = Protocol.trackToJson(t.ref()).toString();
            assertFalse(json.contains("MUSIC_U") || json.contains("\"url\"") || json.contains(".mp3"), json);
        }
        assertTrue(client.search("没有结果", 30, 0).isEmpty());
    }

    @Test
    void detailLyricsAndPlaylists() throws Exception {
        assertEquals("VIP 合成音", client.songDetail(1002).orElseThrow().ref().title());
        assertTrue(client.songDetail(424242).isEmpty());

        LyricTimeline l = client.lyrics(1001);
        assertEquals(5, l.lines().size());
        assertEquals("第一句", l.lineAt(1500).current().text());
        assertEquals("First line", l.lineAt(1500).current().translation());
        assertEquals("Second line", l.lineAt(3200).current().translation());
        assertEquals("第三句", l.lineAt(5600).current().text());
        assertNull(l.lineAt(5600).current().translation());
        assertEquals("第一句", l.lineAt(7600).current().text(), "多时间戳行");

        assertThrows(NeteaseException.class, () -> client.userPlaylists(30, 0), "未登录不能读歌单");
        login();
        List<NeteasePlaylist> pls = client.userPlaylists(30, 0);
        assertEquals("我喜欢的音乐", pls.get(0).name());
        assertEquals("https://p1.music.126.net/pl/9001.jpg", pls.get(0).coverUrl());
        assertEquals(42, mock.requestsTo("/weapi/user/playlist").get(0).data().get("uid").getAsLong());
        List<NeteaseTrack> tracks = client.playlistTracks(9001);
        assertEquals(List.of("1001", "1002"), tracks.stream().map(t -> t.ref().trackId()).toList());
    }

    // ---------------------------------------------------------------- 取流与合规降级

    @Test
    void playableUrlRespectsVipAndCopyright() throws Exception {
        PlayableUrl free = client.resolvePlayable(1001);
        assertEquals("mp3", free.type());
        assertFalse(free.toString().contains("http"), "toString 不输出直链");

        TrackUnavailableException trial = assertThrows(TrackUnavailableException.class, () -> client.resolvePlayable(1002));
        assertEquals(TrackUnavailableException.Reason.VIP, trial.reason(), "试听片段必须判为 VIP 不可播");
        assertEquals(TrackUnavailableException.Reason.VIP,
                assertThrows(TrackUnavailableException.class, () -> client.resolvePlayable(1003)).reason());
        assertEquals(TrackUnavailableException.Reason.COPYRIGHT,
                assertThrows(TrackUnavailableException.class, () -> client.resolvePlayable(1004)).reason());
        assertThrows(UnsupportedAudioFormatException.class, () -> client.resolvePlayable(1005));

        login();
        assertEquals(1002, client.resolvePlayable(1002).id(), "VIP 账号可以拿到完整地址");
        // 请求音质与编码
        MockNeteaseServer.Request req = mock.requestsTo("/api/song/enhance/player/url/v1").get(0);
        assertEquals("exhigh", req.data().get("level").getAsString());
        assertEquals("mp3", req.data().get("encodeType").getAsString());
    }

    @Test
    void engineMutesVipTrialAndPlaysFreeTrack() throws Exception {
        NeteaseMusicSource src = new NeteaseMusicSource(client, http, new AudioCache(tmp.resolve("audio"), AudioCache.DEFAULT_MAX_BYTES));
        AudioEngine engine = new AudioEngine(src, new MockAudioOutput());
        try {
            TrackRef vip = client.songDetail(1002).orElseThrow().ref();
            engine.load(vip, () -> 0, true);
            Await.until("VIP 曲目降级", 5000, () -> engine.state() == PlaybackState.UNAVAILABLE);
            assertEquals(TrackUnavailableException.Reason.VIP, ((TrackUnavailableException) engine.lastError()).reason());
            assertTrue(mock.audio.requests.isEmpty(), "绝不能去拉试听片段：" + mock.audio.requests);

            TrackRef copyright = client.songDetail(1004).orElseThrow().ref();
            engine.load(copyright, () -> 0, true);
            Await.until("无版权降级", 5000, () -> engine.state() == PlaybackState.UNAVAILABLE
                    && ((TrackUnavailableException) engine.lastError()).reason() == TrackUnavailableException.Reason.COPYRIGHT);

            TrackRef free = client.songDetail(1001).orElseThrow().ref();
            engine.load(free, () -> 0, true);
            Await.until("免费曲目出声", 5000, () -> engine.state() == PlaybackState.PLAYING && engine.positionMs() > 200);
            assertTrue(src.knownUnavailable(1002) && src.knownUnavailable(1004));
            assertFalse(src.knownUnavailable(1001));
            src.invalidate();
            assertFalse(src.knownUnavailable(1002), "登录态变化后不再沿用旧的不可播结论");

            TrackRef flac = client.songDetail(1005).orElseThrow().ref();
            engine.load(flac, () -> 0, true);
            Await.until("不支持的容器清晰报错", 5000, () -> engine.state() == PlaybackState.ERROR);
            assertTrue(engine.lastError() instanceof UnsupportedAudioFormatException);
        } finally {
            engine.close();
            src.shutdown();
        }
        for (String l : logs) assertFalse(l.contains(mock.audio.url("steps-cbr128.mp3").toString()), "日志泄露了音频直链：" + l);
    }

    @Test
    void inFlightResultsFromPreviousLoginAreDiscarded() throws Exception {
        NeteaseMusicSource src = new NeteaseMusicSource(client, http, new AudioCache(tmp.resolve("audio"), AudioCache.DEFAULT_MAX_BYTES));
        String path = "/api/song/enhance/player/url/v1";
        try {
            for (long id : new long[]{1002, 1001}) {
                TrackRef track = client.songDetail(id).orElseThrow().ref();
                int before = mock.requestsTo(path).size();
                CountDownLatch hold = new CountDownLatch(1);
                mock.holdPlayerUrl = hold;
                CompletableFuture<Void> old = CompletableFuture.runAsync(() -> {
                    try {
                        src.open(track, 0).close();
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                });
                Await.until("取流请求在途", 5000, () -> mock.requestsTo(path).size() == before + 1);
                src.invalidate();
                mock.holdPlayerUrl = null;
                hold.countDown();
                if (id == 1002) {
                    assertTrue(assertThrows(CompletionException.class, old::join).getCause() instanceof TrackUnavailableException);
                    assertFalse(src.knownUnavailable(1002), "旧登录态的不可播结论不能带到新登录态");
                } else {
                    old.join();
                    src.open(track, 0).close();
                    assertEquals(before + 2, mock.requestsTo(path).size(), "旧登录态的地址不能复用，必须重新解析");
                }
            }
        } finally {
            src.shutdown();
        }
    }

    @Test
    void guestSearchRegistersAnonymousCookieInMemoryOnlyAndGuidesOn50000005() throws Exception {
        assertFalse(client.hasCredentials());
        List<NeteaseTrack> tracks = client.search("合成音", 10, 0);
        assertFalse(tracks.isEmpty(), "游客应通过匿名令牌与 eapi 正常搜出歌曲");
        assertEquals(1, mock.requestsTo("/weapi/register/anonimous").size());
        assertFalse(client.hasCredentials(), "游客匿名令牌绝不能视为已登录");
        assertFalse(Files.exists(tmp.resolve("config/yuisync-netease.secret")), "游客匿名令牌绝不能落盘到凭据文件");

        // 复用内存游客令牌，第二次搜索不再重复注册
        assertFalse(client.search("合成音", 10, 0).isEmpty());
        assertEquals(1, mock.requestsTo("/weapi/register/anonimous").size());

        // 若服务端仍拦截游客搜索（50000005），刷新重试一次后返回友好登录引导
        mock.rejectAllGuestSearch = true;
        NeteaseException ex = assertThrows(NeteaseException.class, () -> client.search("晴天", 10, 0));
        assertEquals(50000005, ex.code());
        assertTrue(ex.getMessage().contains("登录网易云"), "应引导玩家扫码登录：" + ex.getMessage());
        assertEquals(2, mock.requestsTo("/weapi/register/anonimous").size(), "应刷新游客令牌重试一次");
        for (String l : logs) assertFalse(l.contains("GUEST-ANON-TOKEN-1"), "日志不得泄露游客令牌：" + l);
    }

    // ---------------------------------------------------------------- 歌单链接 / 补全

    @Test
    void parsePlaylistIdRecognisesLinksAndPrefix() {
        OptionalLong id = OptionalLong.of(12345);
        for (String in : List.of(
                "https://music.163.com/#/playlist?id=12345",
                "http://music.163.com/playlist?id=12345",
                "https://music.163.com/playlist?id=12345&userid=678",
                "https://music.163.com/playlist?userid=678&id=12345",
                "https://y.music.163.com/m/playlist?id=12345&uct2=abc",
                "HTTPS://Music.163.COM/#/Playlist?ID=12345",
                "music.163.com/#/playlist?id=12345",
                "playlist:12345",
                "PlayList:12345",
                "  playlist: 12345  ",
                "分享歌单《夜》: https://y.music.163.com/m/playlist?id=12345&userid=1 (来自@网易云音乐)")) {
            assertEquals(id, NeteaseClient.parsePlaylistId(in), in);
        }
        for (String in : java.util.Arrays.asList(null, "", "晴天", "playlist:abc", "playlist:0",
                "https://music.163.com/#/song?id=12345",
                "https://music.163.com/playlist?userid=12345",
                "https://notmusic.163.com/playlist?id=12345",
                "https://evil.music.163.com/playlist?id=12345",
                "https://example.org/music.163.com/playlist?id=12345",
                "https://example.com/playlist?id=12345")) {
            assertTrue(NeteaseClient.parsePlaylistId(in).isEmpty(), String.valueOf(in));
        }
    }

    @Test
    void guestPlaylistDetailFillsMissingTracksFromTrackIdsInOrder() throws Exception {
        assertFalse(client.hasCredentials());
        NeteasePlaylistDetail d = client.playlistDetail(MockNeteaseServer.BIG_PLAYLIST);
        assertEquals("大歌单", d.info().name());
        assertEquals(120, d.info().trackCount());
        assertEquals(NeteaseClient.PLAYLIST_FILL_LIMIT, d.tracks().size(), "按 trackIds 补齐到前 100 首");
        for (int i = 0; i < d.tracks().size(); i++) assertEquals(2001 + i, d.tracks().get(i).id(), "严格按歌单原顺序");
        List<MockNeteaseServer.Request> details = mock.requestsTo("/weapi/v3/song/detail");
        assertEquals(2, details.size(), "缺失 90 首按每批 50 首补齐");
        assertEquals(50, com.google.gson.JsonParser.parseString(details.get(0).data().get("ids").getAsString()).getAsJsonArray().size());
        assertEquals(40, com.google.gson.JsonParser.parseString(details.get(1).data().get("ids").getAsString()).getAsJsonArray().size());
        assertEquals(1, mock.requestsTo("/weapi/register/anonimous").size(), "未登录先申请游客令牌以打开公开歌单");
        assertTrue(mock.requestsTo("/weapi/v6/playlist/detail").get(0).cookies().containsKey("MUSIC_A"));

        // 已完整返回的歌单不再补查
        assertEquals(List.of(1001L, 1002L), client.playlistTracks(MockNeteaseServer.PUBLIC_PLAYLIST).stream().map(NeteaseTrack::id).toList());
        assertEquals(List.of(1002L, 1001L), client.playlistTracks(MockNeteaseServer.SHUFFLED_PLAYLIST).stream().map(NeteaseTrack::id).toList(),
                "不缺歌时也严格按 trackIds 顺序");
        assertEquals(2, mock.requestsTo("/weapi/v3/song/detail").size());
        NeteaseException missing = assertThrows(NeteaseException.class, () -> client.playlistDetail(424242));
        assertEquals(404, missing.code());
    }

    // ---------------------------------------------------------------- 私人漫游

    @Test
    void personalFmParsesTracksAndRetriesGuestTokenOnce() throws Exception {
        mock.fmGuestRejects = 1;
        List<NeteaseTrack> fm = client.personalFm();
        assertEquals(List.of(3001L, 3002L, 3003L), fm.stream().map(NeteaseTrack::id).toList());
        assertEquals(NeteaseTrack.SOURCE, fm.get(0).ref().source());
        assertEquals(60_000, fm.get(0).ref().durationMs());
        assertEquals(2, mock.requestsTo("/weapi/v1/radio/get").size(), "游客被拦截后刷新令牌重试一次");
        assertEquals(2, mock.requestsTo("/weapi/register/anonimous").size());

        login();
        assertEquals(List.of(3004L, 3005L, 3006L), client.personalFm().stream().map(NeteaseTrack::id).toList());
        assertEquals(2, mock.requestsTo("/weapi/register/anonimous").size(), "登录后不再走游客令牌");
    }

    @Test
    void fmTrashReportsOnlyWhenLoggedIn() throws Exception {
        client.fmTrash(3001);
        assertTrue(mock.requestsTo("/weapi/radio/trash/add").isEmpty(), "未登录静默跳过");
        login();
        client.fmTrash(3001);
        List<MockNeteaseServer.Request> reqs = mock.requestsTo("/weapi/radio/trash/add");
        assertEquals(1, reqs.size());
        assertEquals(3001, reqs.get(0).data().get("songId").getAsLong());
        assertEquals("RT", reqs.get(0).data().get("alg").getAsString());
        assertEquals(0, reqs.get(0).data().get("time").getAsInt());
    }
}
