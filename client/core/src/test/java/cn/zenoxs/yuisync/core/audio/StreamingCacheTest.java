package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.TestAudioHttpServer;
import cn.zenoxs.yuisync.core.testutil.TestWav;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class StreamingCacheTest {
    private static final int RATE = 22_050;
    private static final PcmFormat FMT = new PcmFormat(RATE, 1);

    @TempDir
    Path tmp;
    private TestAudioHttpServer server;
    private HttpClient http;
    private AudioCache cache;
    private HttpWavSource source;
    private AudioEngine engine;

    @BeforeEach
    void setUp() throws IOException {
        server = new TestAudioHttpServer();
        http = HttpClient.newHttpClient();
        cache = new AudioCache(tmp.resolve("cache"), AudioCache.DEFAULT_MAX_BYTES);
        source = new HttpWavSource(http, cache, t -> true, t -> server.url(t.trackId()));
    }

    @AfterEach
    void tearDown() {
        if (engine != null) engine.close();
        source.shutdown();
        server.close();
        http.shutdownNow();
    }

    private TrackRef put(String id, long durationMs) {
        server.put(id, TestWav.build(RATE, 1, FMT.msToFrames(durationMs)));
        return new TrackRef("test", id, id, List.of("YuiSync"), durationMs);
    }

    private static void assertSamples(byte[] pcm, long firstFrame) {
        ByteBuffer b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < pcm.length / 2; i++) {
            assertEquals(TestWav.sample(firstFrame + i, 0), b.getShort(), "帧 " + (firstFrame + i));
        }
    }

    private static byte[] readN(AudioStreamDecoder d, int bytes) throws IOException {
        byte[] out = new byte[bytes];
        int off = 0;
        while (off < bytes) {
            int n = d.read(out, off, bytes - off);
            if (n < 0) break;
            off += n;
        }
        assertEquals(bytes, off, "Seek 后应读满请求的 PCM 字节数");
        return out;
    }

    private static void drain(AudioStreamDecoder d) throws IOException {
        byte[] buf = new byte[8192];
        while (d.read(buf, 0, buf.length) >= 0) {
            // 读到底
        }
    }

    private long partFiles() throws IOException {
        try (Stream<Path> s = Files.list(cache.dir())) {
            return s.filter(p -> p.toString().endsWith(".part")).count();
        }
    }

    @Test
    void playsWhileDownloadingThenCachesOnlyAfterTrueEof() throws Exception {
        int durationMs = 2000; // 约 88KB；限速 64KiB/s，即使计入首块突发也不可能在 1s 起播门槛内发完
        TrackRef t = put("slow", durationMs);
        server.setRate(64 * 1024); // 约 1.5 倍实时码率（44.1KB/s）
        engine = new AudioEngine(source, new MockAudioOutput());
        AtomicBoolean ended = new AtomicBoolean();
        AtomicLong endedAt = new AtomicLong();
        engine.setListener(new AudioEngine.Listener() {
            @Override
            public void onTrackEnded(TrackRef track) {
                endedAt.set(System.nanoTime());
                ended.set(true);
            }
        });
        long t0 = System.nanoTime();
        engine.load(t, () -> 0, true);
        Await.until("起播", 3000, () -> engine.state() == PlaybackState.PLAYING && engine.positionMs() > 0);
        double startup = (System.nanoTime() - t0) / 1e6;
        boolean cachedAtStart = cache.contains(HttpWavSource.cacheKey(t));
        System.out.printf("限速 64KB/s 边下边播：首次起播延迟 %.0fms（下载尚未完成：%s）%n", startup, !cachedAtStart);
        assertTrue(startup < 1000, "边下边播起播应 < 1000ms，实际 " + startup);
        assertFalse(cachedAtStart, "起播时下载尚未完成，不应已有缓存");

        Await.until("持续播出多个网络分块", 1000, () -> engine.positionMs() > 350);
        double pos = engine.positionMs();
        double wall = (System.nanoTime() - t0) / 1e6 - startup;
        assertEquals(wall, pos, 120, "播放游标应随时间推进");

        Await.until("自然结束", 8000, ended::get);
        double total = (endedAt.get() - t0) / 1e6;
        assertTrue(total >= durationMs, "不能提前截断曲尾：" + total);
        assertEquals(durationMs, engine.positionMs(), 2);
        Path cached = cache.lookup(HttpWavSource.cacheKey(t)).orElseThrow(() -> new AssertionError("完整下载后应写入缓存"));
        byte[] expected = TestWav.build(RATE, 1, FMT.msToFrames(durationMs));
        assertArrayEquals(expected, Files.readAllBytes(cached), "缓存内容必须与源文件逐字节一致");
        assertEquals(0, partFiles());
    }

    @Test
    void rangeSeekStartsExactlyAtTargetFrameAndPrefetchesWholeTrack() throws Exception {
        TrackRef t = put("long", 30_000);
        try (AudioStreamDecoder d = source.open(t, 20_000)) {
            long frame = FMT.msToFrames(20_000);
            assertEquals(frame, d.positionFrames());
            assertSamples(readN(d, 4000), frame);
        }
        long byteStart = TestWav.HEADER + FMT.msToFrames(20_000) * 2;
        assertTrue(server.requests.contains("long bytes=0-4095"), "应先取文件头：" + server.requests);
        assertTrue(server.requests.contains("long bytes=" + byteStart + "-"), "应使用 Range 从目标帧拉流：" + server.requests);

        String key = HttpWavSource.cacheKey(t);
        Await.until("后台预缓存整首", 10_000, () -> cache.contains(key));
        int before = server.requests.size();
        try (AudioStreamDecoder d = source.open(t, 25_500)) {
            long frame = FMT.msToFrames(25_500);
            assertSamples(readN(d, 2000), frame);
        }
        assertEquals(before, server.requests.size(), "缓存命中后不应再请求网络");
    }

    @Test
    void shortSeekUsesSingleFullStreamAndSkips() throws Exception {
        TrackRef t = put("short", 10_000);
        try (AudioStreamDecoder d = source.open(t, 1234)) {
            assertSamples(readN(d, 1000), FMT.msToFrames(1234));
        }
        assertEquals(List.of("short FULL"), server.requests);
    }

    @Test
    void connectionClosedBeforeContentLengthIsNeverCached() throws Exception {
        byte[] wav = TestWav.build(RATE, 1, FMT.msToFrames(3000));
        // 原始 socket：声明完整 Content-Length，只发一半就关闭连接。
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try (java.net.Socket sock = ss.accept()) {
                    java.io.InputStream in = sock.getInputStream();
                    int state = 0;
                    while (state < 4) {
                        int c = in.read();
                        if (c < 0) return;
                        state = (c == '\r' && (state == 0 || state == 2)) || (c == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
                    }
                    OutputStream out = sock.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: " + wav.length
                            + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    out.write(wav, 0, wav.length / 2);
                    out.flush();
                } catch (IOException ignored) {
                    // 结束
                }
            }, "raw-truncating-server");
            t.setDaemon(true);
            t.start();
            HttpWavSource raw = new HttpWavSource(http, cache, x -> true,
                    x -> java.net.URI.create("http://127.0.0.1:" + ss.getLocalPort() + "/cut"));
            TrackRef track = new TrackRef("test", "cut1", "cut1", List.of("YuiSync"), 3000);
            IOException e = assertThrows(IOException.class, () -> {
                try (AudioStreamDecoder d = raw.open(track, 0)) {
                    drain(d);
                }
            });
            System.out.println("截断（声明长度后断开）读取异常：" + e);
            raw.shutdown();
            assertFalse(cache.contains(HttpWavSource.cacheKey(track)));
            assertEquals(0, partFiles());
        }
    }

    @Test
    void stalledStreamTimesOutInsteadOfBlockingForever() throws Exception {
        TrackRef t = put("stall", 3000);
        server.setMode(TestAudioHttpServer.Mode.STALL_AFTER_HALF);
        source.setReadTimeoutMs(800);
        long t0 = System.nanoTime();
        IOException e = assertThrows(IOException.class, () -> {
            try (AudioStreamDecoder d = source.open(t, 0)) {
                drain(d);
            }
        });
        double waited = (System.nanoTime() - t0) / 1e6;
        System.out.printf("网络卡死 → %.0fms 后超时：%s%n", waited, e);
        assertTrue(e instanceof java.io.InterruptedIOException, "应为读取超时：" + e);
        assertFalse(Thread.currentThread().isInterrupted(), "看门狗中断不得外泄给调用线程");
        assertFalse(cache.contains(HttpWavSource.cacheKey(t)));
        assertEquals(0, partFiles());
    }

    @Test
    void truncatedChunkedResponseIsDetectedAndNeverCached() throws Exception {
        TrackRef t = put("cut2", 3000);
        server.setMode(TestAudioHttpServer.Mode.TRUNCATE_CHUNKED);
        IOException e = assertThrows(IOException.class, () -> {
            try (AudioStreamDecoder d = source.open(t, 0)) {
                drain(d);
            }
        });
        System.out.println("截断（chunked）读取异常：" + e);
        assertFalse(cache.contains(HttpWavSource.cacheKey(t)));
        assertEquals(0, partFiles());
    }

    @Test
    void abandonedStreamIsNotCached() throws Exception {
        TrackRef t = put("abandon", 3000);
        try (AudioStreamDecoder d = source.open(t, 0)) {
            readN(d, 10_000);
        }
        assertFalse(cache.contains(HttpWavSource.cacheKey(t)));
        assertEquals(0, partFiles());
    }

    @Test
    void corruptCachedFileIsEvictedAndRefetched() throws Exception {
        TrackRef t = put("corrupt", 2000);
        try (AudioStreamDecoder d = source.open(t, 0)) {
            while (d.read(new byte[8192], 0, 8192) >= 0) {
                // 读完 → 提交缓存
            }
        }
        Path cached = cache.lookup(HttpWavSource.cacheKey(t)).orElseThrow();
        byte[] all = Files.readAllBytes(cached);
        Files.write(cached, Arrays.copyOf(all, all.length / 2)); // 人为破坏
        int before = server.requests.size();
        try (AudioStreamDecoder d = source.open(t, 500)) {
            assertSamples(readN(d, 1000), FMT.msToFrames(500));
        }
        assertEquals(before + 1, server.requests.size(), "损坏的缓存应被剔除并重新拉取");
    }

    @Test
    void lruEvictsLeastRecentlyUsedBeyondLimit() throws Exception {
        long mb = 1024 * 1024;
        AudioCache c = new AudioCache(tmp.resolve("lru"), (long) (3.5 * mb));
        long oldMs = System.currentTimeMillis() - 60_000;
        for (String k : List.of("a", "b", "c")) {
            commitBytes(c, k, (int) mb);
            Files.setLastModifiedTime(c.lookup(k).orElseThrow(), java.nio.file.attribute.FileTime.fromMillis(oldMs));
            oldMs += 1000;
        }
        assertTrue(c.lookup("a").isPresent()); // a 最近使用
        commitBytes(c, "d", (int) mb); // 4MB > 3.5MB：淘汰最久未使用的 b
        assertTrue(c.contains("a"));
        assertFalse(c.contains("b"));
        assertTrue(c.contains("c"));
        assertTrue(c.contains("d"));
        commitBytes(c, "e", (int) mb); // 再淘汰 c（a 刚被使用过，仍保留）
        assertTrue(c.contains("a"));
        assertFalse(c.contains("c"));
        assertTrue(c.contains("d") && c.contains("e"));
        assertTrue(c.totalBytes() <= 3.5 * mb);

        Path tmpFile = c.createTemp("f");
        Files.write(tmpFile, new byte[100]);
        assertFalse(c.commit(tmpFile, "f", 200), "长度不符必须拒绝");
        assertFalse(c.contains("f"));
        assertFalse(Files.exists(tmpFile));
    }

    private static void commitBytes(AudioCache c, String key, int size) throws IOException {
        Path p = c.createTemp(key);
        try (OutputStream o = Files.newOutputStream(p)) {
            o.write(new byte[size]);
        }
        assertTrue(c.commit(p, key, size));
    }
}
