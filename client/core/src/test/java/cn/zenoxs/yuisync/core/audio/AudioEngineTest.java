package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.Await;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioEngineTest {
    private static final PcmFormat FMT = new PcmFormat(22_050, 1);
    private AudioEngine engine;

    @AfterEach
    void tearDown() {
        if (engine != null) engine.close();
    }

    private static TrackRef track(long durationMs) {
        return new TrackRef("test", "mem", "内存曲目", List.of("YuiSync"), durationMs);
    }

    @Test
    void positionFollowsWallClockAndPauseFreezes() throws Exception {
        MemoryPcmSource src = new MemoryPcmSource(FMT, FMT.msToFrames(20_000), 0);
        engine = new AudioEngine(src, new MockAudioOutput());
        long t0 = System.nanoTime();
        engine.load(track(20_000), () -> 1000 + (System.nanoTime() - t0) / 1e6, true);
        Await.until("起播", 2000, () -> engine.state() == PlaybackState.PLAYING);
        Await.until("播过设备缓冲", 2000, () -> engine.positionMs() > 1200);
        double expected = 1000 + (System.nanoTime() - t0) / 1e6;
        double err = engine.positionMs() - expected;
        System.out.printf("引擎计时误差 %.2fms%n", err);
        assertTrue(Math.abs(err) < 15, "播放游标应跟随挂钟，误差 " + err);

        engine.pause();
        Await.until("暂停", 1000, () -> engine.state() == PlaybackState.PAUSED);
        double paused = engine.positionMs();
        long pauseStart = System.nanoTime();
        Await.until("连续 300ms 游标冻结", 1000, () -> {
            assertEquals(paused, engine.positionMs(), 0.01);
            return System.nanoTime() - pauseStart >= 300_000_000L;
        });
    }

    @Test
    void bufferingCatchUpCompensatesSlowOpen() throws Exception {
        // 打开耗时 400ms：起播位置必须追上这段时间内前进的房间时间轴。
        MemoryPcmSource src = new MemoryPcmSource(FMT, FMT.msToFrames(20_000), 400);
        engine = new AudioEngine(src, new MockAudioOutput());
        long t0 = System.nanoTime();
        engine.load(track(20_000), () -> 5000 + (System.nanoTime() - t0) / 1e6, true);
        Await.until("起播", 3000, () -> engine.state() == PlaybackState.PLAYING);
        Await.until("追赶后开始消耗设备缓冲", 2000, () -> engine.positionMs() > 5600);
        double expected = 5000 + (System.nanoTime() - t0) / 1e6;
        double err = engine.positionMs() - expected;
        System.out.printf("缓冲追赶补偿后误差 %.2fms（打开耗时 %.0fms）%n", err, engine.lastOpenLatencyMs());
        assertTrue(engine.lastOpenLatencyMs() >= 400);
        assertTrue(Math.abs(err) < 15, "追赶补偿后误差应很小，实际 " + err);
    }

    @Test
    void bufferedLoadAndSeekBurstsKeepFinalTargetAndPause() throws Exception {
        var source = MemoryPcmSource.playable();
        engine = new AudioEngine(source, new MockAudioOutput());
        var backlog = new AtomicInteger();
        TrackRef first = track(10_000);
        TrackRef last = new TrackRef("test", "last", "末曲", List.of(), 10_000);
        engine.setListener(new AudioEngine.Listener() {
            @Override public void onStateChanged(PlaybackState state, TrackRef t) {
                if (state != PlaybackState.BUFFERING || t != first) return;
                // 回调返回前音频线程不会消费新指令，稳定制造积压。
                for (int i = 0; i < 500; i++) engine.load(first, () -> 0, true);
                engine.load(last, () -> 0, true);
                engine.pause();
                for (int i = 0; i <= 500; i++) {
                    int target = i * 10;
                    engine.seek(() -> target);
                }
                backlog.set(engine.pendingCommandCount());
            }
        });
        engine.load(first, () -> 0, true);
        Await.until("末曲暂停", 2000, () -> engine.track() == last && engine.state() == PlaybackState.PAUSED);
        assertEquals(3, backlog.get(), "只应积压末次 Load、Pause 和末次 Seek");
        assertEquals(5000, engine.positionMs(), 0.1);
        assertEquals(2, source.opens.get());
    }

    @Test
    void nudgeSkipsForwardOrInsertsSilence() throws Exception {
        MemoryPcmSource src = new MemoryPcmSource(FMT, FMT.msToFrames(20_000), 0);
        engine = new AudioEngine(src, new MockAudioOutput());
        long t0 = System.nanoTime();
        engine.load(track(20_000), () -> (System.nanoTime() - t0) / 1e6, true);
        Await.until("起播", 2000, () -> engine.state() == PlaybackState.PLAYING);
        Await.until("设备持续出帧", 2000, () -> engine.positionMs() > 150);
        double beforeSkip = engine.positionMs();
        engine.nudge(250); // 本机落后 250ms → 向前跳读
        Await.until("已播过跳读点", 2000, () -> engine.positionMs() > beforeSkip + 250 + 150);
        double afterSkip = engine.positionMs() - (System.nanoTime() - t0) / 1e6;
        assertEquals(250, afterSkip, 15, "向前跳读后应超前挂钟约 250ms");

        engine.nudge(-400); // 本机超前 400ms → 插入静音等待
        Await.until("静音已在设备生效", 2000, () -> engine.positionMs() - (System.nanoTime() - t0) / 1e6 < 0);
        double silencePosition = engine.positionMs();
        Await.until("播完静音且游标恢复前进", 2000, () -> engine.positionMs() > silencePosition + 50);
        double afterSilence = engine.positionMs() - (System.nanoTime() - t0) / 1e6;
        assertEquals(-150, afterSilence, 15, "插入 400ms 静音后应落后挂钟约 150ms");
        assertEquals(1, src.opens.get(), "平滑重定位不应重新打开音频流");
    }

    @Test
    void naturalEndWaitsForRealEofAndDeviceDrain() throws Exception {
        int durationMs = 500; // 跨过多个 100ms 设备缓冲区
        MemoryPcmSource src = new MemoryPcmSource(FMT, FMT.msToFrames(durationMs), 0);
        engine = new AudioEngine(src, new MockAudioOutput());
        CopyOnWriteArrayList<PlaybackState> states = new CopyOnWriteArrayList<>();
        AtomicBoolean ended = new AtomicBoolean();
        long[] endedAt = new long[1];
        engine.setListener(new AudioEngine.Listener() {
            @Override
            public void onStateChanged(PlaybackState state, TrackRef t) {
                states.add(state);
            }

            @Override
            public void onTrackEnded(TrackRef t) {
                endedAt[0] = System.nanoTime();
                ended.set(true);
            }
        });
        long t0 = System.nanoTime();
        engine.load(track(durationMs), () -> 0, true);
        Await.until("自然结束", 4000, ended::get);
        double elapsed = (endedAt[0] - t0) / 1e6;
        System.out.printf("%dms 曲目从加载到自然结束耗时 %.1fms，结束位置 %.1fms%n", durationMs, elapsed, engine.positionMs());
        assertTrue(elapsed >= durationMs - 5, "不得提前截断曲尾：" + elapsed);
        assertEquals(durationMs, engine.positionMs(), 2);
        assertEquals(List.of(PlaybackState.BUFFERING, PlaybackState.PLAYING, PlaybackState.IDLE), states);
        assertTrue(engine.ended());
    }

    @Test
    void unavailableSourceDegradesGracefully() throws Exception {
        MusicSourceProvider none = new CompositeMusicSource(List.of());
        engine = new AudioEngine(none, new MockAudioOutput());
        engine.load(new TrackRef("netease", "186016", "VIP 曲目", List.of("?"), 200_000), () -> 0, true);
        Await.until("UNAVAILABLE", 2000, () -> engine.state() == PlaybackState.UNAVAILABLE);
    }

    @Test
    void volumeScalesSamples() throws Exception {
        MemoryPcmSource src = new MemoryPcmSource(FMT, FMT.msToFrames(2000), 0);
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        MockAudioOutput mock = new MockAudioOutput();
        AudioOutput capturing = new AudioOutput() {
            @Override
            public void open(PcmFormat format) {
                mock.open(format);
            }

            @Override
            public synchronized int write(byte[] buf, int off, int len) {
                int n = mock.write(buf, off, len);
                captured.write(buf, off, n);
                return n;
            }

            @Override
            public long playedFrames() {
                return mock.playedFrames();
            }

            @Override
            public void pause() {
                mock.pause();
            }

            @Override
            public void resume() {
                mock.resume();
            }

            @Override
            public void flush() {
                mock.flush();
            }

            @Override
            public void close() {
                mock.close();
            }
        };
        engine = new AudioEngine(src, capturing);
        engine.setVolume(0.5f);
        engine.load(track(2000), () -> 0, true);
        Await.until("写入数据", 2000, () -> captured.size() >= 2000);
        byte[] out;
        synchronized (capturing) {
            out = captured.toByteArray();
        }
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 1000; i++) {
            short original = cn.zenoxs.yuisync.core.testutil.TestWav.sample(i, 0);
            assertEquals(Math.round(original * 0.5f), b.getShort(), 1, "样本 " + i);
        }
    }
}
