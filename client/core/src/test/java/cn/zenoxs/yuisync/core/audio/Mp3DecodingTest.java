package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.audio.mp3.Mp3Probe;
import cn.zenoxs.yuisync.core.audio.mp3.Mp3StreamDecoder;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.TestAudioHttpServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 夹具由 tools/gen-mp3-fixtures.sh 程序合成：第 k 秒是 300 + 100k Hz 的正弦波。 */
@Timeout(60)
class Mp3DecodingTest {
    @TempDir
    Path tmp;

    static byte[] fixture(String name) throws IOException {
        try (InputStream in = Mp3DecodingTest.class.getResourceAsStream("/mp3/" + name)) {
            return in.readAllBytes();
        }
    }

    static byte[] readAll(AudioStreamDecoder d, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (out.size() < maxBytes) {
            int n = d.read(buf, 0, Math.min(buf.length, maxBytes - out.size()));
            if (n < 0) break;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** 左声道 Goertzel 能量。 */
    static double power(byte[] pcm, int channels, int sampleRate, double hz, int fromFrame, int frames) {
        ByteBuffer b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        double w = 2 * Math.PI * hz / sampleRate;
        double coeff = 2 * Math.cos(w);
        double s1 = 0;
        double s2 = 0;
        for (int i = 0; i < frames; i++) {
            double x = b.getShort((fromFrame + i) * channels * 2) / 32768.0;
            double s0 = x + coeff * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        return s1 * s1 + s2 * s2 - coeff * s1 * s2;
    }

    /** 在 [300, 1400] 的候选音高中找能量最大的。 */
    static int dominantHz(byte[] pcm, int channels, int sampleRate, int fromFrame, int frames) {
        int best = -1;
        double bestP = -1;
        for (int hz = 300; hz <= 1400; hz += 100) {
            double p = power(pcm, channels, sampleRate, hz, fromFrame, frames);
            if (p > bestP) {
                bestP = p;
                best = hz;
            }
        }
        return best;
    }

    // 两个断言共用一次真实的从头到 EOF 解码，不把 Seek 自身的输出当参照。
    private static byte[] fullCbr;

    @BeforeAll
    static void decodeCbrReference() throws IOException {
        try (AudioStreamDecoder d = Mp3StreamDecoder.fromStart(new ByteArrayInputStream(fixture("steps-cbr128.mp3")), 0)) {
            assertEquals(new PcmFormat(44_100, 2), d.format());
            assertTrue(d.totalFrames() > 0, "Info 头应提供总帧数");
            fullCbr = readAll(d, Integer.MAX_VALUE);
            assertEquals(-1, d.read(new byte[4096], 0, 4096), "读到真 EOF");
        }
    }

    @Test
    void decodesCbrWithId3AndInfoTagAtCorrectPitchEverySecond() {
        assertEquals(12.0, fullCbr.length / 4 / 44_100.0, 0.1);
        for (int k = 0; k < 12; k++) {
            int from = k * 44_100 + 11_025;
            assertEquals(300 + 100 * k, dominantHz(fullCbr, 2, 44_100, from, 22_050), "第 " + k + " 秒音高");
        }
    }

    @Test
    void sequentialSeekLandsOnExactSample() throws Exception {
        byte[] mp3 = fixture("steps-cbr128.mp3");
        long startMs = 5_437;
        try (AudioStreamDecoder d = Mp3StreamDecoder.fromStart(new ByteArrayInputStream(mp3), startMs)) {
            long target = 44_100L * startMs / 1000;
            assertEquals(target, d.positionFrames());
            byte[] got = readAll(d, 44_100 * 4);
            assertEquals(44_100 * 4, got.length);
            byte[] expected = java.util.Arrays.copyOfRange(fullCbr, (int) target * 4, (int) target * 4 + got.length);
            assertTrue(maxDiff(expected, got) <= 1, "顺序 Seek 与整段解码应逐样本一致，最大差 " + maxDiff(expected, got));
            assertEquals(800, dominantHz(got, 2, 44_100, 0, 4410));
        }
    }

    @Test
    void cbrRangeSeekMatchesSequentialDecodeSampleForSample() throws Exception {
        byte[] mp3 = fixture("steps-cbr128.mp3");
        Mp3Probe probe = Mp3Probe.probe(new ByteArrayInputStream(mp3));
        assertFalse(probe.vbr(), "Info 标签表示 CBR");
        long startMs = 8_250;
        byte[] seq;
        try (AudioStreamDecoder d = Mp3StreamDecoder.fromStart(new ByteArrayInputStream(mp3), startMs)) {
            seq = readAll(d, 44_100 * 4);
            assertEquals(44_100 * 4, seq.length);
        }
        long targetFrame = 44_100L * startMs / 1000 / 1152;
        long from = probe.offsetOfFrame(targetFrame - 14);
        try (AudioStreamDecoder d = Mp3StreamDecoder.fromOffset(
                new ByteArrayInputStream(mp3, (int) from, mp3.length - (int) from), from, probe, startMs)) {
            assertEquals(44_100L * startMs / 1000, d.positionFrames());
            byte[] got = readAll(d, seq.length);
            System.out.printf("CBR Range Seek 与顺序解码最大样本差 %d%n", maxDiff(seq, got));
            assertEquals(seq.length, got.length);
            assertTrue(maxDiff(seq, got) <= 1, "预滚重建 bit reservoir 后应逐样本一致");
        }
    }

    @Test
    void vbrUsesSequentialFallbackAndMonoWithoutXingWorks() throws Exception {
        Mp3Probe vbr = Mp3Probe.probe(new ByteArrayInputStream(fixture("steps-vbr.mp3")));
        assertTrue(vbr.vbr());
        assertNull(Mp3Container.INSTANCE.openRange(new AudioContainer.RangeFetcher() {
            @Override
            public byte[] bytes(long from, int len) {
                throw new AssertionError("已有探测结果，不应再请求");
            }

            @Override
            public InputStream streamFrom(long from) {
                throw new AssertionError("VBR 不应走 Range");
            }
        }, new AudioContainer.ProbeCache() {
            @Override
            public Object get() {
                return vbr;
            }

            @Override
            public void put(Object probe) {
            }
        }, 6000));
        byte[] vbrFull;
        try (AudioStreamDecoder d = Mp3StreamDecoder.fromStart(new ByteArrayInputStream(fixture("steps-vbr.mp3")), 0)) {
            vbrFull = readAll(d, Integer.MAX_VALUE);
        }
        for (long ms : new long[]{1_000, 3_333, 6_200}) {
            try (AudioStreamDecoder d = Mp3StreamDecoder.fromStart(new ByteArrayInputStream(fixture("steps-vbr.mp3")), ms)) {
                long target = 44_100L * ms / 1000;
                byte[] pcm = readAll(d, 44_100 * 4);
                assertEquals(44_100 * 4, pcm.length);
                byte[] expected = java.util.Arrays.copyOfRange(vbrFull, (int) target * 4, (int) target * 4 + pcm.length);
                assertTrue(maxDiff(expected, pcm) <= 1, ms + "ms：VBR 顺序 Seek 预滚后应与整段解码一致，最大差 " + maxDiff(expected, pcm));
                // 避开音高切换点（编码器固有延迟约 25ms），取目标后 200ms 处检测。
                assertEquals(300 + 100 * (int) ((ms + 200) / 1000), dominantHz(pcm, 2, 44_100, 8820, 2205));
            }
        }
        try (AudioStreamDecoder d = Mp3StreamDecoder.fromStart(new ByteArrayInputStream(fixture("steps-mono64-noxing.mp3")), 2_300)) {
            assertEquals(new PcmFormat(44_100, 1), d.format());
            assertEquals(-1, d.totalFrames());
            byte[] pcm = readAll(d, Integer.MAX_VALUE);
            assertEquals(500, dominantHz(pcm, 1, 44_100, 0, 8820));
            assertEquals(6.03 - 2.3, pcm.length / 2 / 44_100.0, 0.1);
        }
    }

    @Test
    void rejectsNonMp3AndTruncatedStreamIsAnError() throws Exception {
        assertThrows(IOException.class, () -> Mp3StreamDecoder.fromStart(new ByteArrayInputStream(new byte[5000]), 0));
        byte[] mp3 = fixture("steps-mono64-noxing.mp3");
        // MPEG-2 帧头（22.05kHz）明确报「不支持」
        byte[] mpeg2 = mp3.clone();
        mpeg2[1] = (byte) 0xF3;
        assertThrows(UnsupportedAudioFormatException.class, () -> Mp3StreamDecoder.fromStart(new ByteArrayInputStream(mpeg2), 0));
        // 中途截断在帧中间：必须报错，不能伪装成 EOF
        byte[] cut = java.util.Arrays.copyOf(mp3, mp3.length / 2 + 77);
        try (AudioStreamDecoder d = Mp3StreamDecoder.fromStart(new ByteArrayInputStream(cut), 0)) {
            assertThrows(IOException.class, () -> readAll(d, Integer.MAX_VALUE));
        }
    }

    @Test
    void httpMp3StreamsWhileDownloadingRangeSeeksAndCachesCompleteFile() throws Exception {
        byte[] mp3 = fixture("steps-cbr128.mp3");
        try (TestAudioHttpServer server = new TestAudioHttpServer()) {
            server.put("song", mp3);
            server.setRate(24 * 1024); // 约 1.5 倍 128kbps 实时码率
            HttpClient http = HttpClient.newHttpClient();
            AudioCache cache = new AudioCache(tmp.resolve("cache"), AudioCache.DEFAULT_MAX_BYTES);
            HttpAudioSource src = new HttpAudioSource(http, cache, t -> true,
                    t -> new HttpAudioSource.Resolved(server.url("song"), Mp3Container.INSTANCE, "song-key"));
            TrackRef track = new TrackRef("netease", "1", "song", List.of("YuiSync"), 12_000);
            AudioEngine engine = new AudioEngine(src, new MockAudioOutput());
            AtomicBoolean ended = new AtomicBoolean();
            engine.setListener(new AudioEngine.Listener() {
                @Override
                public void onTrackEnded(TrackRef t) {
                    ended.set(true);
                }
            });
            try {
                long t0 = System.nanoTime();
                engine.load(track, () -> 0, true);
                Await.until("MP3 起播", 3000, () -> engine.state() == PlaybackState.PLAYING && engine.positionMs() > 0);
                double startup = (System.nanoTime() - t0) / 1e6;
                System.out.printf("限速 24KB/s MP3 边下边播：首次起播延迟 %.0fms%n", startup);
                assertTrue(startup < 1000, "起播 " + startup);
                assertFalse(cache.contains("song-key"));
                Await.until("限速流持续播放", 1200, () -> engine.positionMs() > 900);
                double pos = engine.positionMs();
                assertTrue(pos > 900 && pos < 1600, "位置 " + pos);
                assertEquals((System.nanoTime() - t0) / 1e6 - startup, pos, 300, "限速期间游标应跟随挂钟");

                server.setRate(Integer.MAX_VALUE);
                int targetMs = 11_000; // 仍经 Range 预滚，再播完最后一秒直到真 EOF
                long seekAt = System.nanoTime();
                engine.seek(() -> targetMs + (System.nanoTime() - seekAt) / 1e6);
                Await.until("Range Seek 生效", 3000, () -> engine.state() == PlaybackState.PLAYING && engine.positionMs() > targetMs);
                double err = engine.positionMs() - (targetMs + (System.nanoTime() - seekAt) / 1e6);
                System.out.printf("MP3 Range Seek 后与期望误差 %.1fms，请求：%s%n", err, server.requests);
                assertTrue(Math.abs(err) < 30, "Seek 误差 " + err);
                assertTrue(server.requests.stream().anyMatch(r -> r.equals("song bytes=0-9")), "先探测 ID3 头");
                assertTrue(server.requests.stream().anyMatch(r -> r.matches("song bytes=\\d+-") && !r.equals("song bytes=0-")),
                        "应使用 Range 从中途拉流");
                Await.until("自然结束（真 EOF）", 8000, ended::get);
                assertEquals(12_000, engine.positionMs(), 60);
                Await.until("后台预缓存整首", 10_000, () -> cache.contains("song-key"));
                assertArrayEquals(mp3, Files.readAllBytes(cache.lookup("song-key").orElseThrow()));

                int before = server.requests.size();
                try (AudioStreamDecoder d = src.open(track, 10_500)) {
                    byte[] pcm = readAll(d, 44_100 * 4 / 4);
                    assertEquals(1300, dominantHz(pcm, 2, 44_100, 0, 8820));
                }
                assertEquals(before, server.requests.size(), "缓存命中不再请求网络");
            } finally {
                engine.close();
                src.shutdown();
                http.shutdownNow();
            }
        }
    }

    static int maxDiff(byte[] a, byte[] b) {
        ByteBuffer x = ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer y = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        int n = Math.min(a.length, b.length) / 2;
        int m = 0;
        for (int i = 0; i < n; i++) m = Math.max(m, Math.abs(x.getShort(i * 2) - y.getShort(i * 2)));
        return m;
    }
}
