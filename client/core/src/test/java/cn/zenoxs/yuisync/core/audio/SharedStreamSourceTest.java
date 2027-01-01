package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.CdnHttpClient;
import cn.zenoxs.yuisync.core.testutil.TestAudioHttpServer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 共享直链白名单，以及「本机优先、仅缺 VIP 才用、无 Cookie、不跳转、不泄露地址」的拉流边界。 */
class SharedStreamSourceTest {
    private static final String URL = "https://m701.music.126.net/20270101120000/abc/steps-cbr128.mp3?vuutv=SIGNATURE";
    private static final TrackRef TRACK = new TrackRef("netease", "1002", "VIP", List.of("YuiSync"), 12_000);
    private static final TrackRef OTHER = new TrackRef("netease", "1003", "其他", List.of("YuiSync"), 12_000);

    private TestAudioHttpServer audio;
    private CdnHttpClient cdn;
    private final AtomicInteger localOpens = new AtomicInteger();
    /** null 表示本机可播。 */
    private volatile TrackUnavailableException localError = new TrackUnavailableException(TrackUnavailableException.Reason.VIP, "vip");
    private SharedStreamSource source;

    private final MusicSourceProvider local = new MusicSourceProvider() {
        private final MemoryPcmSource pcm = MemoryPcmSource.playable();

        @Override
        public boolean supports(TrackRef track) {
            return true;
        }

        @Override
        public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
            localOpens.incrementAndGet();
            if (localError != null) throw localError;
            return pcm.open(track, startMs);
        }
    };

    @BeforeEach
    void setUp() throws IOException {
        audio = new TestAudioHttpServer();
        try (InputStream in = getClass().getResourceAsStream("/mp3/steps-cbr128.mp3")) {
            audio.put("steps-cbr128.mp3", in.readAllBytes());
        }
        cdn = new CdnHttpClient(audio);
        source = new SharedStreamSource(local, cdn::fork);
    }

    @AfterEach
    void tearDown() {
        source.clear();
        cdn.shutdownNow();
        audio.close();
    }

    /** 在后台执行一段会卡住的拉流，卡住后撤销，要求它很快以异常结束且不再发请求。 */
    private void assertClearAborts(String what, Callable<Object> blocked, BooleanSupplier stuck) throws Exception {
        FutureTask<Object> task = new FutureTask<>(blocked);
        Thread.ofPlatform().daemon().start(task);
        Await.until(what, 3000, stuck);
        Thread.sleep(200);
        assertFalse(task.isDone(), what + "：应处于阻塞中");
        int before = audio.requests.size();
        source.clear();
        ExecutionException e = assertThrows(ExecutionException.class, () -> task.get(2, TimeUnit.SECONDS), what);
        assertTrue(e.getCause() instanceof TrackUnavailableException, what + "：" + e.getCause());
        Thread.sleep(100);
        assertEquals(before, audio.requests.size(), what + "：撤销后不再请求");
    }

    @Test
    void clearAbortsInFlightRequestsAndReads() throws Exception {
        audio.setMode(TestAudioHttpServer.Mode.STALL_HEADERS);
        source.grant(TRACK, "sh_1", URL, 60_000);
        assertClearAborts("首次请求", () -> source.open(TRACK, 0), () -> audio.requests.size() == 1);
        source.grant(TRACK, "sh_2", URL, 60_000);
        assertClearAborts("Range 探测", () -> source.open(TRACK, 8_000), () -> audio.requests.size() == 2);

        audio.setMode(TestAudioHttpServer.Mode.STALL_AFTER_HALF);
        source.grant(TRACK, "sh_3", URL, 60_000);
        AudioStreamDecoder d = source.open(TRACK, 0);
        AtomicInteger chunks = new AtomicInteger();
        assertClearAborts("播放中读取", () -> {
            byte[] buf = new byte[4096];
            while (d.read(buf, 0, buf.length) >= 0) chunks.incrementAndGet();
            return null;
        }, () -> chunks.get() > 50);

        audio.setMode(TestAudioHttpServer.Mode.NORMAL);
        source.grant(TRACK, "sh_4", URL, 60_000);
        AudioStreamDecoder ready = source.open(TRACK, 0);
        source.clear();
        assertThrows(SharedStreamException.class, () -> ready.read(new byte[4096], 0, 4096), "已解码的数据也不再输出");
    }

    @Test
    void truncatedStreamCountsAsLostInsteadOfTrackEnd() throws Exception {
        audio.setMode(TestAudioHttpServer.Mode.TRUNCATE_CHUNKED);
        source.grant(TRACK, "sh_1", URL, 60_000);
        try (AudioStreamDecoder d = source.open(TRACK, 0)) {
            assertThrows(SharedStreamException.class, () -> drain(d));
        }
        audio.setMode(TestAudioHttpServer.Mode.NORMAL);
        try (AudioStreamDecoder d = source.open(TRACK, 0)) {
            drain(d); // 完整曲尾照常结束
        }
    }

    @Test
    void failedRangeInitialisationClosesTheStream() throws Exception {
        byte[] file;
        try (InputStream in = getClass().getResourceAsStream("/mp3/steps-cbr128.mp3")) {
            file = in.readAllBytes();
        }
        AtomicInteger closed = new AtomicInteger();
        AudioContainer.RangeFetcher fetcher = new AudioContainer.RangeFetcher() {
            @Override
            public byte[] bytes(long from, int len) {
                return java.util.Arrays.copyOfRange(file, (int) from, (int) Math.min(file.length, from + len));
            }

            @Override
            public InputStream streamFrom(long from) {
                return new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("断流");
                    }

                    @Override
                    public void close() {
                        closed.incrementAndGet();
                    }
                };
            }
        };
        AudioContainer.ProbeCache none = new AudioContainer.ProbeCache() {
            @Override
            public Object get() {
                return null;
            }

            @Override
            public void put(Object probe) {
            }
        };
        assertThrows(IOException.class, () -> Mp3Container.INSTANCE.openRange(fetcher, none, 8_000));
        assertTrue(closed.get() > 0);
    }

    private static void drain(AudioStreamDecoder d) throws IOException {
        byte[] buf = new byte[4096];
        while (d.read(buf, 0, buf.length) >= 0) {
            // 读到结尾
        }
    }

    @Test
    void whitelistAcceptsOnlyNeteaseAudioCdnOverHttps() {
        for (String ok : List.of(URL, "https://m7.music.126.net/a/b.mp3", "https://m801c.music.126.net/a/b.mp3?vuutv=a%2Bb/c==+d")) {
            assertTrue(SharedStreamUrls.allowed(ok), ok);
        }
        for (String bad : List.of("", "not a url",
                "http://m701.music.126.net/a/b.mp3",
                "https://p1.music.126.net/a/b.mp3",
                "https://music.163.com/a/b.mp3",
                "https://m701.music.126.net.evil.com/a/b.mp3",
                "https://evil.com/m701.music.126.net/b.mp3",
                "https://m701.music.126.net@evil.com/b.mp3",
                "https://user:pw@m701.music.126.net/b.mp3",
                "https://m701.music.126.net:8443/b.mp3",
                "https://m701.music.126.net:443/b.mp3",
                "https://59.111.1.1/b.mp3",
                "https://[::1]/b.mp3",
                "https://m701.music.126.net/b.flac",
                "https://m701.music.126.net/b.mp3#x",
                "https://m701.music.126.net/b.mp3\n",
                "https://m701.music.126.net/a\u0000b.mp3",
                "https://m701.music.126.net\\@evil.com/b.mp3",
                "https://m701.music.126.net/b.mp3?MUSIC_U=x",
                "https://m701.music.126.net/b.mp3?MUSIC_A=x",
                "https://m701.music.126.net/b.mp3?%4dUSIC_U=x",
                "https://m701.music.126.net/b.mp3?%254dUSIC_U=x",
                "https://m701.music.126.net/b.mp3?__csrf=x",
                "https://m701.music.126.net/b.mp3?Cookie=x",
                "https://m701.music.126.net/b.mp3?x=%zz",
                "https://m701.music.126.net/b.mp3?x=%ff",
                "https://m701.music.126.net/" + "a".repeat(2048) + ".mp3")) {
            assertFalse(SharedStreamUrls.allowed(bad), bad);
            assertFalse(source.grant(TRACK, "sh_1", bad, 60_000), bad);
        }
        assertFalse(SharedStreamUrls.allowed(null));
        assertFalse(source.grant(TRACK, "sh_1", URL, 0), "已过期");
        assertNull(source.shareId());
    }

    @Test
    void providerUpgradesHttpAndRejectsEverythingElse() {
        assertEquals(URL, SharedStreamUrls.normalize(URI.create(URL.replace("https://", "http://"))));
        assertEquals(URL, SharedStreamUrls.normalize(URI.create(URL)));
        assertNull(SharedStreamUrls.normalize(URI.create("http://127.0.0.1:8080/a.mp3")));
        assertNull(SharedStreamUrls.normalize(URI.create("http://m701.music.126.net:80/a.mp3")));
        assertNull(SharedStreamUrls.normalize(URI.create("ftp://m701.music.126.net/a.mp3")));
    }

    @Test
    void usesGrantOnlyWhenLocalNeedsVipAndSendsNoCookie() throws Exception {
        assertSame(localError, assertThrows(TrackUnavailableException.class, () -> source.open(TRACK, 0)), "没有直链时原样降级");
        assertTrue(source.grant(TRACK, "sh_1", URL, 60_000));

        localError = null;
        source.open(TRACK, 0).close();
        assertFalse(source.playing(TRACK), "本机能播时优先本机");
        localError = new TrackUnavailableException("无版权");
        assertSame(localError, assertThrows(TrackUnavailableException.class, () -> source.open(TRACK, 0)), "不绕过版权限制");
        localError = new TrackUnavailableException(TrackUnavailableException.Reason.VIP, "vip");
        assertSame(localError, assertThrows(TrackUnavailableException.class, () -> source.open(OTHER, 0)), "只用于对应曲目");
        assertTrue(cdn.requests.isEmpty());

        try (AudioStreamDecoder d = source.open(TRACK, 0)) {
            assertTrue(d.read(new byte[4096], 0, 4096) > 0);
        }
        try (AudioStreamDecoder d = source.open(TRACK, 8_000)) {
            assertTrue(d.read(new byte[4096], 0, 4096) > 0, "Range 定位");
        }
        assertTrue(source.playing(TRACK));
        source.prefetch(TRACK);
        assertTrue(cdn.requests.size() >= 2);
        for (var r : cdn.requests) {
            assertEquals(URL, r.uri().toString());
            assertTrue(r.headers().map().keySet().stream().allMatch("range"::equalsIgnoreCase), "除 Range 外不带任何自定义请求头");
        }
        assertTrue(source.clear(), "正在使用时要求重新加载");
        assertFalse(source.clear());
        assertThrows(TrackUnavailableException.class, () -> source.open(TRACK, 0));
        assertNull(source.shareable(TRACK, false), "共享收听者没有可转手的直链");
    }

    @Test
    void failuresNeverExposeTheAddress() throws Exception {
        source.grant(TRACK, "sh_1", URL, 60_000);
        cdn.broken = u -> true;
        assertClean(assertThrows(SharedStreamException.class, () -> source.open(TRACK, 0)));

        cdn.broken = u -> false;
        audio.setMode(TestAudioHttpServer.Mode.ABORT_AFTER_HALF);
        AtomicInteger chunks = new AtomicInteger();
        try (AudioStreamDecoder d = source.open(TRACK, 0)) {
            assertClean(assertThrows(SharedStreamException.class, () -> {
                byte[] buf = new byte[4096];
                while (d.read(buf, 0, buf.length) >= 0) chunks.incrementAndGet();
            }));
        }
        assertTrue(chunks.get() > 0, "先正常播出再断流");
    }

    private static void assertClean(SharedStreamException e) {
        assertEquals("sh_1", e.shareId());
        StringWriter w = new StringWriter();
        e.printStackTrace(new PrintWriter(w));
        assertFalse(w.toString().contains("126.net") || w.toString().contains("SIGNATURE"), w.toString());
    }

    @Test
    void expiredGrantIsNotRequested() throws Exception {
        source.grant(TRACK, "sh_1", URL, 1);
        Thread.sleep(5);
        assertThrows(SharedStreamException.class, () -> source.open(TRACK, 0));
        assertTrue(cdn.requests.isEmpty());
    }

    @Test
    void redirectsAreNeverFollowed() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer evil = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        evil.createContext("/", ex -> {
            hits.incrementAndGet();
            ex.getResponseHeaders().add("Location", "/elsewhere.mp3");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        evil.start();
        try (HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            URI uri = URI.create("http://127.0.0.1:" + evil.getAddress().getPort() + "/a.mp3");
            HttpAudioSource stream = new HttpAudioSource(http, null, t -> true,
                    t -> new HttpAudioSource.Resolved(uri, Mp3Container.INSTANCE, "shared"));
            assertThrows(IOException.class, () -> stream.open(TRACK, 0));
            assertThrows(IOException.class, () -> stream.open(TRACK, 8_000));
            assertEquals(2, hits.get(), "没有请求跳转目标");
        } finally {
            evil.stop(0);
        }
        try (HttpClient follows = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
             HttpClient cookies = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            for (HttpClient bad : List.of(follows, cookies)) {
                SharedStreamSource s = new SharedStreamSource(local, () -> bad);
                assertThrows(IllegalStateException.class, () -> s.grant(TRACK, "sh_1", URL, 60_000));
                assertNull(s.shareId());
            }
        }
    }
}
