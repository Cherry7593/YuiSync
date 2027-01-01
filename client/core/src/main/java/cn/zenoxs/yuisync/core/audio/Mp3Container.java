package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.audio.mp3.Mp3Probe;
import cn.zenoxs.yuisync.core.audio.mp3.Mp3StreamDecoder;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.LongConsumer;

/**
 * MP3 容器：顺序流式解码（边下边播）；CBR 文件支持 Range 精确 Seek，VBR 文件回退为顺序跳帧（仍然帧精确）。
 */
public final class Mp3Container implements AudioContainer {
    public static final Mp3Container INSTANCE = new Mp3Container();
    /** 首个音频帧 + VBR 头一般远小于 4KB。 */
    private static final int PROBE_BYTES = 4096;

    private Mp3Container() {
    }

    @Override
    public String name() {
        return "mp3";
    }

    @Override
    public AudioStreamDecoder openSequential(InputStream in, long startMs, LongConsumer expectedLength) throws IOException {
        return Mp3StreamDecoder.fromStart(new BufferedInputStream(in, 32 * 1024), startMs);
    }

    @Override
    public AudioStreamDecoder openRange(RangeFetcher fetcher, ProbeCache cache, long startMs) throws IOException, InterruptedException {
        Mp3Probe p = cache.get() instanceof Mp3Probe c ? c : null;
        if (p == null) {
            long audioStart = Mp3Probe.id3v2Length(fetcher.bytes(0, 10));
            p = Mp3Probe.fromFrameBytes(audioStart, fetcher.bytes(audioStart, PROBE_BYTES));
            cache.put(p);
        }
        if (p.vbr()) return null;
        long targetFrame = p.sampleRate() * Math.max(0, startMs) / 1000 / 1152;
        // 多退若干帧：覆盖低码率下的位库回溯与 IMDCT 重叠，且字节估算误差不会越过目标帧。
        long from = p.offsetOfFrame(Math.max(0, targetFrame - 14));
        InputStream in = fetcher.streamFrom(from);
        if (in == null) return null;
        try {
            return Mp3StreamDecoder.fromOffset(new BufferedInputStream(in, 32 * 1024), from, p, startMs);
        } catch (IOException | RuntimeException e) {
            in.close();
            throw e;
        }
    }
}
