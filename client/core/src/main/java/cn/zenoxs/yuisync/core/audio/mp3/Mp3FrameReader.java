package cn.zenoxs.yuisync.core.audio.mp3;

import java.io.IOException;
import java.io.InputStream;

/**
 * MPEG-1 Layer III 帧级读取器：跳过 ID3v2、识别并剥离 Xing/Info/VBRI 头帧、Range 中途切入时重新同步，
 * 并为每一帧给出确定的帧序号（用于把播放位置精确换算成采样）。文件尾的 ID3v1 / APE 等标签会被读完丢弃。
 */
final class Mp3FrameReader {
    /** 中途切入或遇到垃圾数据时最多向前搜索的字节数。 */
    private static final int RESYNC_LIMIT = 64 * 1024;

    record Frame(Mp3Header header, byte[] bytes, long index) {
    }

    private final ByteReader r;
    private long nextIndex;
    private Mp3Header first;
    private Mp3Probe probe;
    private boolean ended;

    private Mp3FrameReader(ByteReader r) {
        this.r = r;
    }

    Mp3Probe probe() {
        return probe;
    }

    long nextIndex() {
        return nextIndex;
    }

    /** 从文件开头读取：解析 ID3v2 与首帧（含 VBR 头），之后的第一帧为序号 0。 */
    static Mp3FrameReader fromStart(InputStream in) throws IOException {
        Mp3FrameReader fr = new Mp3FrameReader(new ByteReader(in, 0));
        fr.probe = Mp3Probe.read(fr.r);
        fr.first = fr.probe.firstHeader();
        if (fr.r.position() != fr.probe.dataStart()) throw new IllegalStateException("probe 未停在音频数据起点");
        return fr;
    }

    /**
     * 从文件中间某字节偏移开始读取（Range 响应），按 CBR 平均帧长把首个同步帧换算成帧序号。
     */
    static Mp3FrameReader fromOffset(InputStream in, long byteOffset, Mp3Probe probe) throws IOException {
        Mp3FrameReader fr = new Mp3FrameReader(new ByteReader(in, byteOffset));
        fr.probe = probe;
        fr.first = probe.firstHeader();
        if (!fr.resync()) {
            fr.ended = true;
            fr.nextIndex = probe.estimateIndex(byteOffset);
            return fr;
        }
        fr.nextIndex = probe.estimateIndex(fr.r.position());
        return fr;
    }

    PcmShape shape() {
        return new PcmShape(first.sampleRate(), first.channels());
    }

    record PcmShape(int sampleRate, int channels) {
    }

    private Mp3Header headerAt(int off) throws IOException {
        int b0 = r.peek(off);
        int b1 = r.peek(off + 1);
        int b2 = r.peek(off + 2);
        int b3 = r.peek(off + 3);
        if (b3 < 0) return null;
        Mp3Header h = Mp3Header.parse(b0, b1, b2, b3);
        return h != null && h.compatible(first) ? h : null;
    }

    /** 在当前位置寻找「连续两帧帧头都合法」的同步点；找不到返回 false。 */
    private boolean resync() throws IOException {
        for (int skipped = 0; skipped < RESYNC_LIMIT; skipped++) {
            Mp3Header h = headerAt(0);
            if (h != null) {
                int avail = r.ensure(h.frameBytes() + 4);
                if (avail < h.frameBytes() + 4) {
                    // 接近流尾：只有一帧可验证。
                    if (avail >= h.frameBytes()) return true;
                } else if (headerAt(h.frameBytes()) != null) {
                    return true;
                }
            }
            if (r.peek(0) < 0) return false;
            r.skip(1);
        }
        return false;
    }

    /** 读取下一帧；真 EOF 返回 null。帧数据不完整抛出 EOFException。 */
    Frame next() throws IOException {
        if (ended) return null;
        Mp3Header h = headerAt(0);
        if (h == null) {
            // 帧边界上不是合法帧头：可能是尾部标签（ID3v1 / APE）或损坏数据，尝试重新同步。
            if (r.peek(0) < 0 || !resync()) {
                ended = true;
                r.drainToEof();
                return null;
            }
            h = headerAt(0);
        }
        byte[] bytes = r.take(h.frameBytes());
        return new Frame(h, bytes, nextIndex++);
    }

    void close() {
        r.close();
    }

}
