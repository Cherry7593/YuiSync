package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.testutil.TestWav;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/** 内存 WAV 来源（可模拟打开延迟），用于不依赖网络的引擎测试。 */
public final class MemoryPcmSource implements MusicSourceProvider {
    /** 队列、投票联调用的自定义曲目 ID 不在服务端测试音库中，提供可播放的音频以免触发全员不可播。 */
    public static MemoryPcmSource playable() {
        return new MemoryPcmSource(new PcmFormat(22_050, 1), 220_500, 0);
    }

    final PcmFormat format;
    final byte[] wav;
    final long openDelayMs;
    final AtomicInteger opens = new AtomicInteger();

    MemoryPcmSource(PcmFormat format, long frames, long openDelayMs) {
        this.format = format;
        this.wav = TestWav.build(format.sampleRate(), format.channels(), frames);
        this.openDelayMs = openDelayMs;
    }

    @Override
    public boolean supports(TrackRef track) {
        return true;
    }

    @Override
    public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
        opens.incrementAndGet();
        if (openDelayMs > 0) Thread.sleep(openDelayMs);
        ByteArrayInputStream in = new ByteArrayInputStream(wav);
        WavHeader h = WavHeader.parse(in);
        PcmStreamDecoder d = new PcmStreamDecoder(in, h.format(), 0, h.totalFrames());
        d.skipFrames(h.format().msToFrames(startMs));
        return d;
    }
}
