package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.Await;
import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaSoundDevicesTest {
    private static final PcmFormat PCM = new PcmFormat(44_100, 2);
    private static final Mixer.Info INPUT = mixer("BlackHole 2ch");
    private static final Mixer.Info EXACT = mixer("BlackHole 2ch");
    private static final Mixer.Info SPACED = mixer("Black Hole\t2CH");
    private static final Mixer.Info PARTIAL = mixer("CoreAudio: BLACKHOLE 2ch (USB)");

    private static Mixer.Info mixer(String name) {
        return new Mixer.Info(name, "test", "test", "1") {};
    }

    @Test
    void ranksAllOutputsByExactThenWhitespaceThenSubstring() {
        List<Mixer.Info> outputs = List.of(PARTIAL, SPACED, EXACT);
        assertSame(EXACT, JavaSoundDevices.match("BlackHole 2ch", outputs));
        assertSame(EXACT, JavaSoundDevices.match(" blackHOLE 2CH ", outputs));
        assertSame(SPACED, JavaSoundDevices.match("BlackHole2ch", outputs));
        assertSame(PARTIAL, JavaSoundDevices.match("BlackHole 2ch", List.of(PARTIAL)));
        assertNull(JavaSoundDevices.match(null, outputs));
        assertNull(JavaSoundDevices.match("", outputs));
        assertNull(JavaSoundDevices.match("  ", outputs));
        assertNull(JavaSoundDevices.match("Speakers", outputs));
    }

    @Test
    void excludesSameNameInputAndAcceptsFormatOrGenericOutput() {
        FakeDevices devices = new FakeDevices();
        List<Mixer.Info> available = devices.outputs(new AudioFormat(44_100, 16, 2, true, false));
        assertEquals(List.of(PARTIAL, EXACT), available);
        assertSame(EXACT, JavaSoundDevices.match("BlackHole 2ch", available));
        assertEquals(List.of(EXACT), devices.outputs(null));
    }

    @Test
    void defaultSkipsEnumerationAndMissingOrBusyDeviceFallsBack() throws Exception {
        FakeDevices devices = new FakeDevices();
        try (JavaSoundOutput out = new JavaSoundOutput(200, "", devices)) {
            out.open(PCM);
            assertEquals(0, devices.enumerations);
            assertNull(devices.opened.getFirst());
            assertTrue(out.device("missing", 0).fallback());
            assertEquals(1, devices.opened.size(), "已经在默认设备上，不应拆线");
        }
        devices.busy = true;
        try (JavaSoundOutput out = new JavaSoundOutput(200, "BlackHole 2ch", devices)) {
            out.open(PCM);
            assertSame(EXACT, devices.opened.get(1));
            assertNull(devices.opened.get(2));
            assertEquals(2, devices.closes, "失败的候选线需要释放");
            assertTrue(out.device(null, 0).fallback(), "设备存在但打开失败，不能误报命中");
            devices.busy = false;
            assertFalse(out.device("BlackHole 2ch", 100).fallback());
            assertEquals(100, out.playedFrames());
            assertTrue(out.device("missing", 120).fallback());
            assertEquals("missing", out.device(null, 120).configured(), "正常回退应保留指定的设备名");
            assertNull(devices.opened.getLast());
            assertEquals(120, out.playedFrames());
        }
    }

    @Test
    void failureOfBothNewLinesKeepsPreviousLineRunning() throws Exception {
        FakeDevices devices = new FakeDevices();
        try (JavaSoundOutput out = new JavaSoundOutput(200, "BlackHole 2ch", devices)) {
            out.open(PCM);
            out.resume();
            devices.busy = devices.defaultBusy = true;
            assertThrows(AudioOutput.AudioOutputException.class, () -> out.device("USB", 500));
            assertEquals(2, devices.closes, "只释放两个失败的候选，不关闭正在播放的线");
            assertEquals(0, out.playedFrames());
            var status = out.device(null, 500);
            assertEquals("BlackHole 2ch", status.configured());
            assertFalse(status.fallback(), "两条候选线都不可用时，仍是原设备而非系统默认");
            assertThrows(AudioOutput.AudioOutputException.class, () -> out.device("", 500));
            assertEquals(status, out.device(null, 500), "恢复系统默认失败也不应改写状态");
        }
        assertEquals(4, devices.closes);
    }

    @Test
    void rebindingRunsOnAudioThreadAndKeepsDecoderAndPlaybackState() throws Exception {
        FakeDevices devices = new FakeDevices();
        MemoryPcmSource source = new MemoryPcmSource(PCM, PCM.msToFrames(10_000), 0);
        try (AudioEngine engine = new AudioEngine(source, new JavaSoundOutput(200, "", devices))) {
            engine.load(new TrackRef("test", "mem", "test", List.of(), 10_000), () -> 2000, true);
            Await.until("播放", 2000, () -> engine.state() == PlaybackState.PLAYING);
            assertFalse(engine.audioDevice("BlackHole 2ch").get(2, TimeUnit.SECONDS).fallback());
            assertEquals("yuisync-audio", devices.thread);
            assertSame(EXACT, devices.opened.getLast());
            assertEquals(2, devices.starts);
            engine.pause();
            assertEquals("", engine.audioDevice("").get(2, TimeUnit.SECONDS).configured());
            assertNull(devices.opened.getLast());
            assertEquals(PlaybackState.PAUSED, engine.state());
            assertEquals(2, devices.starts);
            assertEquals(2000, engine.positionMs(), 0.1);
            assertEquals(1, source.opens.get());
        }
    }

    @Test
    void seekCoalescingDoesNotCrossDeviceSwitch() throws Exception {
        var devices = new FakeDevices();
        try (var engine = new AudioEngine(MemoryPcmSource.playable(), new JavaSoundOutput(200, "", devices))) {
            var queued = new java.util.concurrent.CompletableFuture<Integer>();
            engine.setListener(new AudioEngine.Listener() {
                @Override public void onStateChanged(PlaybackState state, TrackRef track) {
                    if (state != PlaybackState.BUFFERING || queued.isDone()) return;
                    engine.seek(() -> 1000);
                    engine.audioDevice("BlackHole 2ch");
                    engine.seek(() -> 2000);
                    engine.seek(() -> 3000);
                    queued.complete(engine.pendingCommandCount());
                }
            });
            engine.load(new TrackRef("test", "mem", "test", List.of(), 10_000), () -> 0, false);
            assertEquals(3, queued.get(2, TimeUnit.SECONDS), "应保留 Seek、Device、Seek");
            assertEquals("BlackHole 2ch", engine.audioDevice(null).get(2, TimeUnit.SECONDS).configured());
            Await.until("定位完成", 2000, () -> engine.state() == PlaybackState.PAUSED
                    && Math.abs(engine.positionMs() - 3000) < 0.1);
        }
    }

    @Test
    void closingFromAudioThreadRejectsLaterQueriesWithoutWaitingForItself() throws Exception {
        AudioEngine engine = new AudioEngine(MemoryPcmSource.playable(),
                new JavaSoundOutput(200, "", new FakeDevices()));
        var closed = new java.util.concurrent.CompletableFuture<Void>();
        engine.setListener(new AudioEngine.Listener() {
            @Override public void onStateChanged(PlaybackState state, TrackRef track) {
                if (state == PlaybackState.PLAYING) {
                    engine.close();
                    closed.complete(null);
                }
            }
        });
        try {
            engine.load(new TrackRef("test", "mem", "test", List.of(), 10_000), () -> 0, true);
            closed.get(1, TimeUnit.SECONDS);
            assertTrue(engine.audioDevice(null).isCompletedExceptionally());
            assertTrue(engine.audioDevice("USB").isCompletedExceptionally());
        } finally {
            engine.close();
        }
    }

    private static final class FakeDevices extends JavaSoundDevices {
        final List<Mixer.Info> opened = new ArrayList<>();
        int enumerations, starts, closes;
        boolean busy, defaultBusy;
        String thread;

        @Override Mixer.Info[] mixers() {
            enumerations++;
            return new Mixer.Info[]{INPUT, PARTIAL, EXACT};
        }

        @Override boolean supports(Mixer.Info info, Line.Info line) {
            assertEquals(SourceDataLine.class, line.getLineClass());
            return line instanceof DataLine.Info ? info == PARTIAL : info == EXACT;
        }

        @Override SourceDataLine line(AudioFormat format, Mixer.Info info) {
            thread = Thread.currentThread().getName();
            opened.add(info);
            return (SourceDataLine) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SourceDataLine.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "open" -> {
                                if (info == null ? defaultBusy : busy) throw new LineUnavailableException("busy");
                            }
                            case "close" -> closes++;
                            case "start" -> starts++;
                            case "stop", "flush" -> { }
                            case "available" -> { return 0; }
                            case "getLongFramePosition" -> { return 0L; }
                            default -> throw new AssertionError(method);
                        }
                        return null;
                    });
        }
    }
}
