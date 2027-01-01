package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.AudioCache;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.ShareableStream;
import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.CredentialStore;
import cn.zenoxs.yuisync.core.netease.NeteaseApi;
import cn.zenoxs.yuisync.core.netease.NeteaseClient;
import cn.zenoxs.yuisync.core.netease.NeteaseMusicSource;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.room.StreamShareStatus;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.CdnHttpClient;
import cn.zenoxs.yuisync.core.testutil.MockNeteaseServer;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import cn.zenoxs.yuisync.core.ui.RoomView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 同房共享音源联调：真实同步服 + 网易云 Mock。Alice 是 VIP，Bob 是游客；直链形如真实 CDN，由测试客户端改投本地。 */
@Timeout(120)
class StreamShareSyncTest {
    private static final Map<String, String> ENABLED = Map.of("YUISYNC_ALLOW_STREAM_SHARE", "true", "LOG_LEVEL", "info");

    @TempDir
    Path tmp;

    private record Peer(YuiSyncClient client, NeteaseMusicSource source, NeteaseClient netease, CdnHttpClient shared,
                        List<String> notices) implements AutoCloseable {
        @Override
        public void close() {
            client.close();
            source.shutdown();
        }

        boolean playing() {
            return client.engine().state() == PlaybackState.PLAYING;
        }

        boolean sharing() {
            return playing() && client.rooms().streamShareStatus() == StreamShareStatus.PLAYING;
        }
    }

    /** 日志名用 “/” 分隔，JUL 不视为层级，必须逐个监听。 */
    private static final List<Logger> LOGGERS = Stream.of("Audio", "HttpSource", "Cache", "Share", "Sync", "Room", "Client",
            "Netease", "Config", "Favorites", "PersonalFm").map(n -> Logger.getLogger("YuiSync/" + n)).toList();
    private final Map<Logger, Level> levels = new java.util.HashMap<>();
    private final List<String> logs = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            StringBuilder b = new StringBuilder(String.valueOf(r.getMessage()));
            if (r.getParameters() != null) b.append(List.of(r.getParameters()));
            for (Throwable t = r.getThrown(); t != null; t = t.getCause()) b.append(t);
            logs.add(b.toString());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private HttpClient http;
    private MockNeteaseServer mock;

    @BeforeEach
    void setUp() throws IOException {
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        mock = new MockNeteaseServer();
        mock.cdnPrefix = "http://m701.music.126.net/20270101120000/";
        capture.setLevel(Level.ALL);
        for (Logger l : LOGGERS) {
            levels.put(l, l.getLevel());
            l.setLevel(Level.ALL);
            l.addHandler(capture);
            l.fine("probe " + l.getName());
        }
        assertEquals(LOGGERS.size(), logs.size(), "日志确实被捕获");
    }

    @AfterEach
    void tearDown() {
        for (Logger l : LOGGERS) {
            l.removeHandler(capture);
            l.setLevel(levels.get(l));
        }
        mock.close();
        http.shutdownNow();
    }

    private Peer peer(ServerProcess server, String name, boolean vip) throws Exception {
        CredentialStore store = new CredentialStore(tmp.resolve(name + "/yuisync-netease.secret"));
        if (vip) store.update(Map.of("MUSIC_U", MockNeteaseServer.VIP_MUSIC_U, "__csrf", MockNeteaseServer.CSRF));
        NeteaseClient nc = new NeteaseClient(new NeteaseApi(http, mock.baseUrl(), store, () -> MockNeteaseServer.SECRET));
        NeteaseMusicSource src = new NeteaseMusicSource(nc, new CdnHttpClient(mock.audio),
                new AudioCache(tmp.resolve(name + "/ncm"), AudioCache.DEFAULT_MAX_BYTES));
        CdnHttpClient shared = new CdnHttpClient(mock.audio);
        List<String> notices = new CopyOnWriteArrayList<>();
        YuiSyncClient c = YuiSyncClient.builder().httpUrl(server.httpUrl()).username(name).joinHook(MojangJoinHook.DEV_SKIP)
                .audioOutput(MockAudioOutput::new).cacheDir(tmp.resolve(name + "/audio")).musicSource("netease", src)
                .driftCheckIntervalMs(300).shareHttp(shared::fork).notices(notices::add).build();
        c.connect().get(15, TimeUnit.SECONDS);
        return new Peer(c, src, nc, shared, notices);
    }

    /** 好友房入房要好友关系，这里先公开进房再由房主转为好友房。 */
    private static RoomSnapshot friendsRoom(Peer host, Peer... guests) throws Exception {
        RoomSnapshot room = host.client().createRoom("共享房", "PUBLIC").get(5, TimeUnit.SECONDS);
        for (Peer g : guests) g.client().joinRoom(room.roomCode()).get(5, TimeUnit.SECONDS);
        host.client().updateRoomSettings(null, "FRIENDS", null).get(5, TimeUnit.SECONDS);
        for (Peer g : guests) {
            Await.until("转为好友房", 5000, () -> g.client().rooms().snapshot().visibility().equals("FRIENDS"));
        }
        return room;
    }

    private TrackRef vipTrack(Peer p) throws Exception {
        return p.netease().songDetail(1002).orElseThrow().ref();
    }

    private static RoomMember member(Peer viewer, String name) {
        return viewer.client().rooms().snapshot().members().stream().filter(m -> m.username().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void guestHearsVipTrackThroughRoommateWithoutCookieOrDiskTrace() throws Exception {
        try (ServerProcess server = ServerProcess.start(ENABLED); Peer a = peer(server, "Alice", true);
             Peer b = peer(server, "Bob", false)) {
            RoomSnapshot room = friendsRoom(a, b);
            assertTrue(b.client().rooms().snapshot().streamShare());
            TrackRef vip = vipTrack(a);
            a.client().addTrack(vip).get(5, TimeUnit.SECONDS);
            a.client().setSingleLoop(true, room.roomId(), a.client().rooms().snapshot().currentItem().itemId()).get(5, TimeUnit.SECONDS);
            Await.until("Bob 通过共享音源播放", 10_000, b::sharing);
            Await.until("Alice 看到共享标签", 5000, () -> "共享音源".equals(RoomView.memberStatus(member(a, "Bob"))));
            assertFalse(RoomView.memberDegraded(member(a, "Bob")));
            assertEquals("同步中", RoomView.memberStatus(member(b, "Alice")));
            assertEquals(List.of(Messages.STREAM_SHARED), b.notices().stream().filter(n -> n.contains("共享音源") || n.contains("VIP")).toList());
            double start = b.client().engine().positionMs();
            Await.until("持续播出", 3000, () -> b.client().engine().positionMs() - start > 300);
            assertTrue(Math.abs(a.client().engine().positionMs() - b.client().engine().positionMs()) < 150, "两端对齐");

            assertFalse(b.shared().requests.isEmpty());
            for (var r : b.shared().requests) {
                assertEquals("https", r.uri().getScheme());
                assertTrue(r.headers().firstValue("Cookie").isEmpty());
            }
            assertTrue(a.shared().requests.isEmpty(), "本机能播的一方不使用共享音源");

            // 撤销：提供者离房后 Bob 静音，用定稿文案提示。
            a.client().leaveRoom().get(5, TimeUnit.SECONDS);
            Await.until("Bob 失去共享音源", 5000, () -> b.client().engine().state() == PlaybackState.UNAVAILABLE);
            Await.until("失效提示", 6000, () -> b.notices().contains(Messages.STREAM_SHARE_LOST));
            assertFalse(b.notices().contains(Messages.LOAD_FAILED));
        }
        assertNoTrace("Bob");
    }

    /** 共享收听者的任何文件（缓存目录、凭据、配置）与全部客户端日志都不含直链；音频字节也没有落盘。 */
    private void assertNoTrace(String name) throws IOException {
        try (Stream<Path> files = Files.walk(tmp.resolve(name))) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                assertFalse(p.toString().endsWith(".audio") || p.toString().endsWith(".part"), "共享音频不落盘：" + p);
                String text = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                assertFalse(text.contains("126.net/2027") || text.contains("SIGNATURE"), p.toString());
            }
        }
        assertTrue(logs.stream().noneMatch(l -> l.contains("126.net") || l.contains("SIGNATURE")), logs::toString);
    }

    @Test
    void expiredLinkIsRefreshedByProvider() throws Exception {
        try (ServerProcess server = ServerProcess.start(ENABLED); Peer a = peer(server, "Alice", true);
             Peer b = peer(server, "Bob", false)) {
            friendsRoom(a, b);
            a.client().addTrack(vipTrack(a)).get(5, TimeUnit.SECONDS);
            Await.until("共享播放", 10_000, b::sharing);
            String first = b.shared().requests.get(0).uri().toString();
            b.shared().broken = u -> u.toString().equals(first);
            a.client().seek(6_000).get(5, TimeUnit.SECONDS);
            Await.until("换用新直链", 10_000, () -> b.sharing()
                    && !b.shared().requests.get(b.shared().requests.size() - 1).uri().toString().equals(first));
            assertFalse(b.notices().contains(Messages.STREAM_SHARE_LOST));

            // 直链全部失效：受限重取后静音，异常路径的日志同样不含地址。
            b.shared().broken = u -> true;
            a.client().seek(1_000).get(5, TimeUnit.SECONDS);
            Await.until("最终降级", 10_000, () -> b.notices().contains(Messages.STREAM_SHARE_LOST));
            assertEquals(PlaybackState.UNAVAILABLE, b.client().engine().state());
        }
        assertNoTrace("Bob");
    }

    @Test
    void goingPublicStopsSharingAndReconnectRestoresIt() throws Exception {
        try (ServerProcess server = ServerProcess.start(ENABLED); Peer a = peer(server, "Alice", true);
             Peer b = peer(server, "Bob", false)) {
            RoomSnapshot room = friendsRoom(a, b);
            a.client().addTrack(vipTrack(a)).get(5, TimeUnit.SECONDS);
            a.client().setSingleLoop(true, room.roomId(), a.client().rooms().snapshot().currentItem().itemId()).get(5, TimeUnit.SECONDS);
            Await.until("共享播放", 10_000, b::sharing);

            b.client().simulateNetworkDrop();
            Await.until("断线", 5000, () -> !"ONLINE".equals(member(a, "Bob").presence()));
            Await.until("重连后仍在共享播放并重新上报", 15_000, () -> b.sharing() && member(a, "Bob").sharedStream());

            a.client().updateRoomSettings(null, "PUBLIC", null).get(5, TimeUnit.SECONDS);
            Await.until("公开房停用", 5000, () -> b.client().engine().state() == PlaybackState.UNAVAILABLE);
            assertFalse(b.client().rooms().snapshot().streamShare());
            Await.until("原有文案", 5000, () -> b.notices().contains(Messages.UNAVAILABLE_VIP));
            a.client().updateRoomSettings(null, "FRIENDS", null).get(5, TimeUnit.SECONDS);
            Await.until("转回后重新领取", 10_000, b::sharing);

            b.client().leaveRoom().get(5, TimeUnit.SECONDS);
            Await.until("离房停用", 5000, () -> b.client().rooms().streamShareStatus() == StreamShareStatus.NONE && !b.playing());
            assertTrue(a.playing());
        }
    }

    @Test
    void disabledServerKeepsOriginalBehaviour() throws Exception {
        try (ServerProcess server = ServerProcess.start(); Peer a = peer(server, "Alice", true); Peer b = peer(server, "Bob", false)) {
            friendsRoom(a, b);
            assertFalse(b.client().rooms().snapshot().streamShare());
            a.client().addTrack(vipTrack(a)).get(5, TimeUnit.SECONDS);
            Await.until("Alice 播放", 10_000, a::playing);
            Await.until("原有降级", 5000, () -> b.notices().contains(Messages.UNAVAILABLE_VIP)
                    && b.client().engine().state() == PlaybackState.UNAVAILABLE);
            Thread.sleep(800);
            assertTrue(b.shared().requests.isEmpty());
            assertEquals("无VIP", RoomView.memberStatus(member(a, "Bob")));
        }
    }

    @Test
    void providerSharesOnlyCompleteOwnStreamsAndHonoursRefreshAndExpiry() throws Exception {
        try (ServerProcess server = ServerProcess.start(ENABLED); Peer a = peer(server, "Alice", true);
             Peer b = peer(server, "Bob", false)) {
            TrackRef vip = vipTrack(a);
            ShareableStream first = a.source().shareable(vip, false);
            assertEquals("https://m701.music.126.net/20270101120000/steps-cbr128.mp3?vuutv=SIGNATURE1", first.url());
            assertTrue(first.expiresInMs() > 1_190_000 && first.expiresInMs() <= 1_200_000, "缺省按 20 分钟");
            assertFalse(first.toString().contains("126.net"));
            assertEquals(first.url(), a.source().shareable(vip, false).url(), "复用本机缓存");
            assertFalse(first.url().equals(a.source().shareable(vip, true).url()), "refresh 重新解析");
            mock.expi = 60;
            assertTrue(a.source().shareable(vip, true).expiresInMs() <= 60_000, "以接口有效期为准");
            // 试听片段：本机缺 VIP 时解析即失败，不会产生可分享的地址。
            assertThrows(TrackUnavailableException.class, () -> b.source().shareable(vip, false));
            mock.expi = 9;
            assertNull(a.source().shareable(vip, true), "快过期的不分享");
            // 共享刷新得到的短效地址过期后，本机播放必须重新解析而不是继续复用。
            mock.expi = 1;
            assertNull(a.source().shareable(vip, true));
            Thread.sleep(1_100);
            mock.expi = null;
            int resolved = mock.requestsTo("/api/song/enhance/player/url/v1").size();
            a.source().open(vip, 0).close();
            assertEquals(resolved + 1, mock.requestsTo("/api/song/enhance/player/url/v1").size());
            assertFalse(a.source().knownUnavailable(1002));
            ShareableStream held = a.source().shareable(vip, false);
            assertTrue(held.valid().getAsBoolean());
            a.source().invalidate();
            assertFalse(held.valid().getAsBoolean(), "解析完成后、发送前换账号也作废");
            mock.cdnPrefix = "http://p1.music.126.net/";
            assertNull(a.source().shareable(vip, true), "不在白名单的地址不分享");
            mock.cdnPrefix = "http://m701.music.126.net/20270101120000/";

            // 解析期间换账号：旧结果不外发。
            var hold = new java.util.concurrent.CountDownLatch(1);
            mock.holdPlayerUrl = hold;
            int seen = mock.requestsTo("/api/song/enhance/player/url/v1").size();
            var inFlight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return java.util.Optional.ofNullable(a.source().shareable(vip, true));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            Await.until("解析在途", 3000, () -> mock.requestsTo("/api/song/enhance/player/url/v1").size() > seen);
            a.source().invalidate();
            hold.countDown();
            assertTrue(inFlight.get(5, TimeUnit.SECONDS).isEmpty());
            mock.holdPlayerUrl = null;

            // 权益失效：刷新确认不可播后，旧地址不再复用。
            assertTrue(a.source().shareable(vip, false) != null);
            a.netease().logout();
            assertThrows(TrackUnavailableException.class, () -> a.source().shareable(vip, true));
            assertThrows(TrackUnavailableException.class, () -> a.source().shareable(vip, false));
        }
    }
}
