package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.Await;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VolumeDuckTest {
    private static final PcmFormat FMT = new PcmFormat(44_100, 2);

    @Test
    void masterVolumeAndDuckFactorRampSmoothly() throws Exception {
        MemoryPcmSource src = new MemoryPcmSource(FMT, FMT.msToFrames(20_000), 0);
        AudioEngine engine = new AudioEngine(src, new MockAudioOutput());
        try {
            engine.setVolume(0.8f);
            engine.load(new TrackRef("test", "m", "m", List.of(), 20_000), () -> 0, true);
            Await.until("起播", 2000, () -> engine.state() == PlaybackState.PLAYING);
            Thread.sleep(200);
            assertEquals(0.8f, engine.currentGain(), 1e-6, "起播即为目标音量，不从 0 渐入");

            engine.setDuckFactor(0.3f);
            assertEquals(0.24f, engine.targetGain(), 1e-6);
            Thread.sleep(60);
            float mid = engine.currentGain();
            assertTrue(mid < 0.8f && mid > 0.24f, "渐变中间值 " + mid);
            Await.until("降到失焦音量", 2000, () -> Math.abs(engine.currentGain() - 0.24f) < 1e-4);

            engine.setDuckFactor(1f);
            engine.setVolume(1f);
            Await.until("恢复焦点后回到主音量", 2000, () -> Math.abs(engine.currentGain() - 1f) < 1e-4);
        } finally {
            engine.close();
        }
    }
}
