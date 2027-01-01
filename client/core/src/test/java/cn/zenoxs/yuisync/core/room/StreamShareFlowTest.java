package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.AudioStreamDecoder;
import cn.zenoxs.yuisync.core.audio.MemoryPcmSource;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.ShareableStream;
import cn.zenoxs.yuisync.core.audio.SharedStreamSource;
import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.model.PlaybackHealth;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.CdnHttpClient;
import cn.zenoxs.yuisync.core.testutil.TestAudioHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 共享音源状态机：真协调器 + 真音频线程，只有同步服响应由测试逐步给出。 */
class StreamShareFlowTest {
    private static final String CDN = "https://m701.music.126.net/20270101/steps-cbr128.mp3?vuutv=";
    private static final TrackRef VIP = new TrackRef("netease", "1002", "VIP", List.of("YuiSync"), 12_000);

    private record Report(String itemId, PlaybackHealth health, boolean shared) {
    }

    private final List<String> notices = new CopyOnWriteArrayList<>();
    private final List<Report> reports = new CopyOnWriteArrayList<>();
    /** 每次 STREAM_SHARE_REQUEST 的 staleShareId（首次为 "-"）。 */
    private final List<String> asks = new CopyOnWriteArrayList<>();
    private final List<ShareableStream> offers = new CopyOnWriteArrayList<>();
    private final List<Boolean> resolves = new CopyOnWriteArrayList<>();
    private volatile Supplier<CompletableFuture<Boolean>> answer = () -> CompletableFuture.completedFuture(true);
    private volatile boolean localVip;
    private volatile IOException localError;
    private volatile Callable<ShareableStream> resolver = () -> stream("mine", true);
    private volatile long clockOffsetNanos;

    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor();
    private TestAudioHttpServer audio;
    private CdnHttpClient cdn;
    private SharedStreamSource source;
    private AudioEngine engine;
    private PlaybackCoordinator coordinator;
    private long version;

    private static ShareableStream stream(String id, boolean valid) {
        return new ShareableStream(CDN + id, 600_000, () -> valid);
    }

    private final MusicSourceProvider local = new MusicSourceProvider() {
        private final MemoryPcmSource pcm = MemoryPcmSource.playable();

        @Override
        public boolean supports(TrackRef track) {
            return true;
        }

        @Override
        public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
            if (localError != null) throw localError;
            if (track.equals(VIP) && !localVip) throw new TrackUnavailableException(TrackUnavailableException.Reason.VIP, "vip");
            return pcm.open(track, 0);
        }

        @Override
        public ShareableStream shareable(TrackRef track, boolean refresh) throws IOException {
            resolves.add(refresh);
            try {
                return resolver.call();
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        audio = new TestAudioHttpServer();
        try (InputStream in = getClass().getResourceAsStream("/mp3/steps-cbr128.mp3")) {
            audio.put("steps-cbr128.mp3", in.readAllBytes());
        }
        cdn = new CdnHttpClient(audio);
        source = new SharedStreamSource(local, cdn::fork);
        engine = new AudioEngine(source, new MockAudioOutput());
        RoomTransport transport = (RoomTransport) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{RoomTransport.class}, (p, m, a) -> switch (m.getName()) {
                    case "serverNowMs" -> (double) System.currentTimeMillis();
                    case "reportHealth" -> {
                        reports.add(new Report(((RoomSnapshot) a[0]).currentItem().itemId(), (PlaybackHealth) a[1], (boolean) a[2]));
                        yield RoomTransport.HealthAction.NONE;
                    }
                    case "requestStreamShare" -> {
                        asks.add(a[2] == null ? "-" : (String) a[2]);
                        yield answer.get();
                    }
                    case "offerStreamShare" -> {
                        offers.add((ShareableStream) a[2]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        coordinator = new PlaybackCoordinator(engine, source, () -> transport, notices::add, loop);
        coordinator.share().clock = () -> System.nanoTime() + clockOffsetNanos;
        engine.setListener(new AudioEngine.Listener() {
            @Override
            public void onStateChanged(PlaybackState state, TrackRef track) {
                loop.execute(() -> coordinator.onEngineState(state, track));
            }
        });
    }

    @AfterEach
    void tearDown() {
        loop.shutdownNow();
        coordinator.close();
        engine.close();
        cdn.shutdownNow();
        audio.close();
    }

    private void on(Runnable r) throws Exception {
        loop.submit(r).get(5, TimeUnit.SECONDS);
    }

    private RoomSnapshot room(String itemId, TrackRef track, String visibility, boolean share) {
        return room(itemId, track, visibility, share, 0);
    }

    private RoomSnapshot room(String itemId, TrackRef track, String visibility, boolean share, long positionMs) {
        QueueItem item = new QueueItem(itemId, track, "host", "Host", 0);
        return new RoomSnapshot("rm_1", "ABCDEF", "房间", false, "host", List.of(), List.of(), 0,
                new PlaybackTimeline(++version, PlaybackStatus.PLAYING, item, System.currentTimeMillis(), positionMs),
                visibility, null, false, 0, null, share);
    }

    private void play(RoomSnapshot s) throws Exception {
        on(() -> coordinator.apply(s));
    }

    private void grant(String itemId, String id) throws Exception {
        on(() -> coordinator.onShareGranted(itemId, id, CDN + id, 600_000));
    }

    private void awaitAsks(int n) throws Exception {
        Await.until("第 " + n + " 次请求", 3000, () -> asks.size() == n);
    }

    private void awaitShared() throws Exception {
        Await.until("通过共享音源播放", 3000, () -> coordinator.shareStatus() == StreamShareStatus.PLAYING
                && engine.state() == PlaybackState.PLAYING);
    }

    @Test
    void grantPlaysCurrentItemAndReportsSharedReady() throws Exception {
        play(room("q_1", VIP, "FRIENDS", true));
        awaitAsks(1);
        assertEquals("-", asks.get(0));
        assertEquals(new Report("q_1", PlaybackHealth.UNAVAILABLE_VIP, false), reports.get(reports.size() - 1), "先上报再请求");
        grant("q_0", "sh_old");
        assertEquals(PlaybackState.UNAVAILABLE, engine.state(), "其他曲目的直链不采用");
        grant("q_1", "sh_1");
        awaitShared();
        Await.until("上报共享播放", 3000, () -> reports.contains(new Report("q_1", PlaybackHealth.READY, true)));
        assertEquals(List.of(Messages.STREAM_SHARED), notices);
        // 防自问：靠共享音源播放时绝不应答提供请求。
        on(() -> coordinator.onShareNeeded("q_1", false));
        Thread.sleep(100);
        assertTrue(resolves.isEmpty() && offers.isEmpty());
    }

    @Test
    void retriesAreBoundedThenFallsBackToFinalNotice() throws Exception {
        cdn.broken = u -> true;
        play(room("q_1", VIP, "FRIENDS", true));
        for (int i = 1; i <= StreamShareController.MAX_RETRIES + 1; i++) {
            awaitAsks(i);
            grant("q_1", "sh_" + i);
        }
        Await.until("最终降级", 3000, () -> notices.contains(Messages.STREAM_SHARE_LOST));
        assertEquals(List.of("-", "sh_1", "sh_2"), asks);
        assertEquals(StreamShareStatus.FAILED, coordinator.shareStatus());
        on(coordinator::checkDrift);
        play(room("q_1", VIP, "FRIENDS", true));
        Thread.sleep(150);
        assertEquals(3, asks.size(), "不再重试");
        assertEquals(List.of(Messages.STREAM_SHARE_LOST), notices);
        // 切到下一首重新计数。
        cdn.broken = u -> false;
        play(room("q_2", VIP, "FRIENDS", true));
        awaitAsks(4);
        grant("q_2", "sh_9");
        awaitShared();
    }

    @Test
    void midStreamFailureIsRefetchedWithStaleId() throws Exception {
        audio.setMode(TestAudioHttpServer.Mode.ABORT_AFTER_HALF);
        play(room("q_1", VIP, "FRIENDS", true, 4_500)); // 文件约 12 秒，播到一半时断开
        awaitAsks(1);
        grant("q_1", "sh_1");
        awaitShared();
        Await.until("中途断流", 5000, () -> engine.state() == PlaybackState.ERROR);
        awaitAsks(2);
        assertEquals("sh_1", asks.get(1));
        assertEquals(new Report("q_1", PlaybackHealth.UNAVAILABLE_VIP, false), reports.get(reports.size() - 1),
                "按缺 VIP 上报，服务端才会重新下发");
        on(coordinator::checkDrift);
        assertEquals(PlaybackState.ERROR, engine.state(), "不走通用定时重试");
        audio.setMode(TestAudioHttpServer.Mode.NORMAL);
        grant("q_1", "sh_2");
        awaitShared();
        assertFalse(notices.contains(Messages.LOAD_FAILED));
    }

    @Test
    void revokeSkipStopAndPublicAllDropTheLinkImmediately() throws Exception {
        play(room("q_1", VIP, "FRIENDS", true));
        awaitAsks(1);
        grant("q_1", "sh_1");
        awaitShared();
        on(() -> coordinator.onShareRevoked("sh_other"));
        assertEquals("sh_1", source.shareId());
        on(() -> coordinator.onShareRevoked("sh_1"));
        assertEquals(null, source.shareId());
        Await.until("撤销后静音并重新请求", 3000, () -> engine.state() == PlaybackState.UNAVAILABLE && asks.size() == 2);

        grant("q_1", "sh_2");
        awaitShared();
        RoomSnapshot next = room("q_2", VIP, "FRIENDS", true);
        play(next);
        assertEquals(null, source.shareId(), "同一首歌的新队列项也不沿用");
        awaitAsks(3);

        grant("q_2", "sh_3");
        awaitShared();
        play(next.withSettings(null, "PUBLIC", null, null, true));
        assertEquals(null, source.shareId(), "公开房即便误报 streamShare 也停用");
        Await.until("转公开后静音", 3000, () -> engine.state() == PlaybackState.UNAVAILABLE);
        Await.until("沿用原有文案", 3000, () -> notices.contains(Messages.UNAVAILABLE_VIP));
        grant("q_2", "sh_4");
        assertEquals(null, source.shareId());
        assertEquals(3, asks.size());

        play(next.withSettings(null, "FRIENDS", null, null, true));
        awaitAsks(4);
        grant("q_2", "sh_5");
        awaitShared();
        play(next.withTimeline(new PlaybackTimeline(++version, PlaybackStatus.STOPPED, null, 0, 0)));
        assertEquals(null, source.shareId(), "停播");
        Await.until("引擎停止", 3000, () -> engine.state() == PlaybackState.IDLE);
    }

    @Test
    void unsupportedRoomOrRejectedRequestKeepsOriginalNotice() throws Exception {
        play(room("q_1", VIP, "FRIENDS", false));
        Await.until("原有文案", 3000, () -> notices.equals(List.of(Messages.UNAVAILABLE_VIP)));
        assertTrue(asks.isEmpty(), "未开启时不发新请求");
        answer = () -> CompletableFuture.failedFuture(new SyncException("UNKNOWN_OP", "未知操作"));
        play(room("q_2", VIP, "FRIENDS", true));
        Await.until("被拒后原有文案", 3000, () -> Collections.frequency(notices, Messages.UNAVAILABLE_VIP) == 2);
        assertEquals(1, asks.size());
        assertEquals(StreamShareStatus.NONE, coordinator.shareStatus());
    }

    @Test
    void nobodyToShareNoticesOnceAndLateGrantStillWorks() throws Exception {
        answer = () -> CompletableFuture.completedFuture(false);
        play(room("q_1", VIP, "FRIENDS", true));
        awaitAsks(1);
        on(coordinator::checkDrift);
        assertTrue(notices.isEmpty(), "有权限的成员可能还在缓冲，稍等再提示");
        clockOffsetNanos = 2_100_000_000L;
        on(coordinator::checkDrift);
        on(coordinator::checkDrift);
        assertEquals(List.of(Messages.UNAVAILABLE_VIP), notices);
        grant("q_1", "sh_1");
        awaitShared();
    }

    @Test
    void unrequestedGrantIsIgnoredAndFailedResumeStopsSharing() throws Exception {
        play(room("q_1", VIP, "FRIENDS", false));
        Await.until("原有降级", 3000, () -> notices.size() == 1);
        answer = () -> new CompletableFuture<>();
        play(room("q_2", VIP, "FRIENDS", true));
        awaitAsks(1);
        on(coordinator::onDisconnected);
        grant("q_2", "sh_0");
        assertEquals(null, source.shareId(), "断线前的请求已作废");
        play(room("q_2", VIP, "FRIENDS", true));
        awaitAsks(2);
        grant("q_2", "sh_1");
        awaitShared();
        on(coordinator::onDisconnected);
        assertEquals("sh_1", source.shareId(), "宽限期内继续播放");
        on(coordinator::onResumeFailed);
        assertEquals(null, source.shareId());
        Await.until("恢复失败后静音并用原有文案", 3000, () -> engine.state() == PlaybackState.UNAVAILABLE
                && notices.contains(Messages.UNAVAILABLE_VIP));
        // 停用期间：普通增量更新不解除，不再请求，也不采用迟到的直链。
        play(room("q_2", VIP, "FRIENDS", true));
        grant("q_2", "sh_2");
        on(coordinator::checkDrift);
        assertEquals(null, source.shareId());
        assertEquals(2, asks.size());
        // 拿到完整快照后恢复。
        on(coordinator::onRoomConfirmed);
        play(room("q_2", VIP, "FRIENDS", true));
        awaitAsks(3);
        grant("q_2", "sh_3");
        awaitShared();
    }

    @Test
    void failedResumeAlsoStopsProviding() throws Exception {
        localVip = true;
        play(room("q_1", VIP, "FRIENDS", true));
        Await.until("本机播放", 3000, () -> engine.state() == PlaybackState.PLAYING);
        on(coordinator::onResumeFailed);
        on(() -> coordinator.onShareNeeded("q_1", false));
        on(coordinator::onRoomConfirmed);
        play(room("q_1", VIP, "FRIENDS", true));
        on(() -> coordinator.onShareNeeded("q_1", true));
        Await.until("恢复后应答", 3000, () -> offers.size() == 1);
        assertEquals(List.of(true), resolves, "停用期间的询问没有触发解析");
        assertEquals(PlaybackState.PLAYING, engine.state(), "本机播放不受影响");
    }

    @Test
    void onlyAudiblePlaybackResetsTheRetryBudget() throws Exception {
        RoomSnapshot playing = room("q_1", VIP, "FRIENDS", true);
        PlaybackTimeline t = playing.timeline();
        play(playing.withTimeline(new PlaybackTimeline(++version, PlaybackStatus.PAUSED, t.currentItem(), 0, 1_000)));
        for (int i = 1; i <= StreamShareController.MAX_RETRIES + 1; i++) {
            awaitAsks(i);
            cdn.broken = u -> false;
            grant("q_1", "sh_" + i);
            Await.until("暂停中加载成功", 3000, () -> engine.state() == PlaybackState.PAUSED);
            on(() -> { });
            clockOffsetNanos += 120_000_000_000L; // 暂停两分钟
            cdn.broken = u -> true;
            long position = 1_000 + i * 1_000;
            play(playing.withTimeline(new PlaybackTimeline(++version, PlaybackStatus.PAUSED, t.currentItem(), 0, position)));
        }
        Await.until("暂停不计入健康播放，照常到达上限", 3000, () -> notices.contains(Messages.STREAM_SHARE_LOST));
        assertEquals(3, asks.size());
    }

    @Test
    void localCopyrightFailureEndsSharingAndShowsItsOwnNotice() throws Exception {
        cdn.broken = u -> true;
        play(room("q_1", VIP, "FRIENDS", true));
        for (int i = 1; i <= 3; i++) {
            awaitAsks(i);
            grant("q_1", "sh_" + i);
        }
        Await.until("已失效", 3000, () -> coordinator.shareStatus() == StreamShareStatus.FAILED);
        localError = new TrackUnavailableException("无版权");
        on(coordinator::retryCurrent);
        Await.until("无版权提示", 3000, () -> notices.contains(Messages.UNAVAILABLE_COPYRIGHT));
        assertEquals(StreamShareStatus.NONE, coordinator.shareStatus());
        cdn.broken = u -> false;
        grant("q_1", "sh_9");
        assertEquals(null, source.shareId(), "无版权后不采用迟到的直链");
        assertEquals(3, asks.size());
    }

    @Test
    void closeDuringGrantReleasesTheNewClient() throws Exception {
        var creating = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        var created = new java.util.concurrent.atomic.AtomicReference<java.net.http.HttpClient>();
        SharedStreamSource racing = new SharedStreamSource(local, () -> {
            creating.countDown();
            try {
                proceed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            created.set(java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NEVER).build());
            return created.get();
        });
        var granting = CompletableFuture.supplyAsync(() -> racing.grant(VIP, "sh_1", CDN + "x", 60_000));
        assertTrue(creating.await(3, TimeUnit.SECONDS));
        var closing = CompletableFuture.runAsync(racing::close);
        proceed.countDown();
        granting.get(3, TimeUnit.SECONDS);
        closing.get(3, TimeUnit.SECONDS);
        assertEquals(null, racing.shareId());
        assertTrue(created.get().awaitTermination(java.time.Duration.ofSeconds(3)), "新客户端已关闭");
        assertFalse(racing.grant(VIP, "sh_2", CDN + "x", 60_000), "关闭后不再接受");
    }

    @Test
    void sharedLabelDoesNotSurviveTrackChangeOrDisable() {
        var bob = new cn.zenoxs.yuisync.core.model.RoomMember("b", "Bob", false, "READY", "ONLINE", 0, false, true);
        RoomSnapshot s = room("q_1", VIP, "FRIENDS", true).withMembers(List.of(bob), "host");
        assertTrue(s.members().get(0).sharedStream());
        assertTrue(s.withTimeline(s.timeline()).members().get(0).sharedStream(), "同一首保留");
        assertFalse(s.withTimeline(room("q_2", VIP, "FRIENDS", true).timeline()).members().get(0).sharedStream());
        assertFalse(s.withSettings(null, "PUBLIC", null, null, true).members().get(0).sharedStream());
    }

    @Test
    void requestIsReissuedAfterDisconnect() throws Exception {
        RoomSnapshot s = room("q_1", VIP, "FRIENDS", true);
        play(s);
        awaitAsks(1);
        on(coordinator::onDisconnected);
        PlaybackTimeline t = s.timeline();
        play(s.withTimeline(new PlaybackTimeline(t.stateVersion(), t.status(), t.currentItem(), t.anchorServerTimeMs(), t.anchorPositionMs())));
        awaitAsks(2);
    }

    @Test
    void localPlaybackIgnoresGrantsAndAnswersNeededQuietly() throws Exception {
        localVip = true;
        play(room("q_1", VIP, "FRIENDS", true));
        Await.until("本机播放", 3000, () -> reports.contains(new Report("q_1", PlaybackHealth.READY, false)));
        grant("q_1", "sh_1");
        assertEquals(null, source.shareId(), "本机能播时不采用");

        on(() -> coordinator.onShareNeeded("q_1", false));
        on(() -> coordinator.onShareNeeded("q_1", true));
        on(() -> coordinator.onShareNeeded("q_9", false));
        Await.until("应答两次", 3000, () -> offers.size() == 2);
        assertEquals(List.of(false, true), resolves, "refresh 原样传给本机来源");

        resolver = () -> null;
        on(() -> coordinator.onShareNeeded("q_1", false));
        resolver = () -> {
            throw new IOException("失败");
        };
        on(() -> coordinator.onShareNeeded("q_1", false));
        Await.until("失败的解析都已执行", 3000, () -> resolves.size() == 4);
        resolver = () -> stream("old-account", false);
        on(() -> coordinator.onShareNeeded("q_1", false));
        Await.until("换账号前的解析已执行", 3000, () -> resolves.size() == 5);
        awaitNextOffer(3);
        assertTrue(notices.isEmpty() && asks.isEmpty() && cdn.requests.isEmpty());
        assertEquals(PlaybackState.PLAYING, engine.state());
    }

    /** 解析与发送都是单线程按序执行：再发一次有效询问，它到达时之前的必已处理完。 */
    private void awaitNextOffer(int expectedTotal) throws Exception {
        String id = "marker-" + expectedTotal;
        resolver = () -> stream(id, true);
        String item = coordinator.share().scope().substring("rm_1/".length());
        on(() -> coordinator.onShareNeeded(item, false));
        Await.until("标记应答", 3000, () -> offers.stream().anyMatch(o -> o.url().endsWith(id)));
        assertEquals(expectedTotal, offers.size());
    }

    @Test
    void offerIsDroppedWhenItemChangesWhileResolving() throws Exception {
        localVip = true;
        play(room("q_1", VIP, "FRIENDS", true));
        Await.until("本机播放", 3000, () -> engine.state() == PlaybackState.PLAYING);
        CompletableFuture<ShareableStream> slow = new CompletableFuture<>();
        resolver = slow::get;
        on(() -> coordinator.onShareNeeded("q_1", false));
        Await.until("开始解析", 3000, () -> resolves.size() == 1);
        play(room("q_2", VIP, "FRIENDS", true));
        slow.complete(stream("mine", true));
        awaitNextOffer(1);

        // 同一首转公开再转回：房间与曲目都没变，旧解析结果同样作废。
        CompletableFuture<ShareableStream> again = new CompletableFuture<>();
        resolver = again::get;
        on(() -> coordinator.onShareNeeded("q_2", false));
        Await.until("再次解析", 3000, () -> resolves.size() == 3);
        play(room("q_2", VIP, "PUBLIC", true));
        play(room("q_2", VIP, "FRIENDS", true));
        again.complete(stream("mine", true));
        awaitNextOffer(2);
    }
}
