package cn.zenoxs.yuisync.core.audio;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongConsumer;

/** PCM WAV 容器（阶段三测试音频）：文件 / Range 均可 O(1) 精确定位。 */
public final class WavContainer implements AudioContainer {
    public static final WavContainer INSTANCE = new WavContainer();

    private WavContainer() {
    }

    @Override
    public String name() {
        return "wav";
    }

    @Override
    public AudioStreamDecoder openSequential(InputStream in, long startMs, LongConsumer expectedLength) throws IOException {
        WavHeader h = WavHeader.parse(in);
        expectedLength.accept(h.riffBytes());
        PcmStreamDecoder dec = new PcmStreamDecoder(in, h.format(), 0, h.totalFrames());
        dec.skipFrames(h.format().msToFrames(startMs));
        return dec;
    }

    @Override
    public AudioStreamDecoder openRange(RangeFetcher fetcher, ProbeCache cache, long startMs) throws IOException, InterruptedException {
        WavHeader h = cache.get() instanceof WavHeader c ? c : null;
        if (h == null) {
            h = WavHeader.parse(new java.io.ByteArrayInputStream(fetcher.bytes(0, 4096)));
            cache.put(h);
        }
        long frame = Math.min(h.format().msToFrames(startMs), h.totalFrames());
        if (frame >= h.totalFrames()) return new PcmStreamDecoder(InputStream.nullInputStream(), h.format(), frame, h.totalFrames());
        InputStream in = fetcher.streamFrom(h.dataOffset() + frame * h.format().frameBytes());
        if (in == null) return null;
        return new PcmStreamDecoder(in, h.format(), frame, h.totalFrames());
    }

    @Override
    public AudioStreamDecoder openFile(Path file, long startMs) throws IOException {
        InputStream in = Files.newInputStream(file);
        try {
            WavHeader h = WavHeader.parse(in);
            if (Files.size(file) < h.dataOffset() + h.dataBytes()) throw new IOException("缓存文件长度不足");
            PcmStreamDecoder dec = new PcmStreamDecoder(in, h.format(), 0, h.totalFrames());
            dec.skipFrames(h.format().msToFrames(startMs));
            return dec;
        } catch (IOException | RuntimeException e) {
            in.close();
            throw e;
        }
    }

    @Override
    public long probeLength(InputStream in) throws IOException {
        return WavHeader.parse(in).riffBytes();
    }
}
