package cn.zenoxs.yuisync.core.audio;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 原始 PCM 16-bit LE 流解码（WAV data 块 / HTTP Range 片段 / 缓存文件共用）。
 * 读满声明的总帧数才算真 EOF；底层流提前结束抛 {@link EOFException}。
 */
public final class PcmStreamDecoder implements AudioStreamDecoder {
    private static final long TRAILER_DRAIN_LIMIT = 1 << 20;
    private final InputStream in;
    private final PcmFormat format;
    private final long totalFrames;
    private long position;
    private boolean drained;

    public PcmStreamDecoder(InputStream in, PcmFormat format, long startFrame, long totalFrames) {
        this.in = in;
        this.format = format;
        this.position = startFrame;
        this.totalFrames = totalFrames;
    }

    @Override
    public PcmFormat format() {
        return format;
    }

    @Override
    public long positionFrames() {
        return position;
    }

    @Override
    public long totalFrames() {
        return totalFrames;
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        int fb = format.frameBytes();
        long remainingFrames = totalFrames - position;
        if (remainingFrames <= 0) {
            drainTrailer();
            return -1;
        }
        int want = (int) Math.min(len / fb, remainingFrames) * fb;
        if (want <= 0) return 0;
        int n = in.read(buf, off, want);
        if (n < 0) throw new EOFException("音频流被截断");
        int partial = n % fb;
        if (partial != 0) {
            int rest = fb - partial;
            int got = in.readNBytes(buf, off + n, rest);
            if (got != rest) throw new EOFException("音频流被截断");
            n += rest;
        }
        position += n / fb;
        return n;
    }

    /** 曲目数据读完后把流读到真正结尾，让缓存写入层确认下载完整。 */
    private void drainTrailer() throws IOException {
        if (drained) return;
        drained = true;
        byte[] tmp = new byte[8192];
        long total = 0;
        int n;
        while (total < TRAILER_DRAIN_LIMIT && (n = in.read(tmp)) >= 0) total += n;
        if (total >= TRAILER_DRAIN_LIMIT) in.transferTo(OutputStream.nullOutputStream());
    }

    @Override
    public long skipFrames(long frames) throws IOException {
        long n = Math.max(0, Math.min(frames, totalFrames - position));
        if (n == 0) return 0;
        in.skipNBytes(n * format.frameBytes());
        position += n;
        return n;
    }

    @Override
    public void close() {
        try {
            in.close();
        } catch (IOException ignored) {
            // 尽力关闭
        }
    }
}
