package cn.zenoxs.yuisync.core.audio.mp3;

import cn.zenoxs.yuisync.core.audio.UnsupportedAudioFormatException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * MP3 文件头探测结果：ID3v2 长度、首个音频帧格式、VBR（Xing / VBRI）或 CBR（Info / 无标签）。
 *
 * @param dataStart   第一个真正音频帧的字节偏移（VBR / Info 头帧之后）
 * @param vbr         是否 VBR；VBR 文件无法按字节精确换算帧序号，Range Seek 改为顺序跳帧
 * @param totalFrames 头帧声明的音频帧总数（未知为 -1）
 */
public record Mp3Probe(long dataStart, Mp3Header firstHeader, boolean vbr, long totalFrames) {

    /** 平均帧长（字节），CBR 下用于偏移 ↔ 帧序号换算。 */
    double avgFrameBytes() {
        return 144_000.0 * firstHeader.bitrateKbps() / firstHeader.sampleRate();
    }

    public int sampleRate() {
        return firstHeader.sampleRate();
    }

    public int channels() {
        return firstHeader.channels();
    }

    /** 第 index 帧的大致字节偏移（CBR）。 */
    public long offsetOfFrame(long index) {
        return dataStart + (long) Math.floor(index * avgFrameBytes());
    }

    long estimateIndex(long byteOffset) {
        return Math.max(0, Math.round((byteOffset - dataStart) / avgFrameBytes()));
    }

    /** ID3v2 标签总长度（含头部，无标签为 0）。需要前 10 字节。 */
    public static long id3v2Length(byte[] head10) {
        if (head10.length < 10 || head10[0] != 'I' || head10[1] != 'D' || head10[2] != '3') return 0;
        long size = ((head10[6] & 0x7F) << 21) | ((head10[7] & 0x7F) << 14) | ((head10[8] & 0x7F) << 7) | (head10[9] & 0x7F);
        boolean footer = (head10[5] & 0x10) != 0;
        return 10 + size + (footer ? 10 : 0);
    }

    /** 从「首个音频帧起点」处的字节解析（Range 探测用）。 */
    public static Mp3Probe fromFrameBytes(long audioStart, byte[] bytes) throws IOException {
        ByteReader r = new ByteReader(new ByteArrayInputStream(bytes), audioStart);
        return readFrames(r);
    }

    static Mp3Probe read(ByteReader r) throws IOException {
        byte[] head = new byte[10];
        int n = r.ensure(10);
        for (int i = 0; i < n; i++) head[i] = (byte) r.peek(i);
        long id3 = id3v2Length(head);
        if (id3 > 0) r.skip(id3);
        return readFrames(r);
    }

    private static Mp3Probe readFrames(ByteReader r) throws IOException {
        // 允许首帧前有少量垃圾（部分编码器的填充）。
        for (int skipped = 0; ; skipped++) {
            int b0 = r.peek(0);
            int b1 = r.peek(1);
            int b2 = r.peek(2);
            int b3 = r.peek(3);
            if (b3 < 0 || skipped > 8 * 1024) throw new IOException("不是有效的 MP3 数据");
            Mp3Header h = Mp3Header.parse(b0, b1, b2, b3);
            if (h != null) return withHeader(r, h);
            if (Mp3Header.looksLikeAnyMpeg(b0, b1, b2)) {
                throw new UnsupportedAudioFormatException("暂不支持该 MP3 编码（仅支持 MPEG-1 Layer III）");
            }
            r.skip(1);
        }
    }

    private static Mp3Probe withHeader(ByteReader r, Mp3Header h) throws IOException {
        long frameStart = r.position();
        int need = Math.min(h.frameBytes(), 200);
        r.ensure(need);
        int tagOff = h.sideInfoOffset() + h.sideInfoBytes();
        String tag = ascii(r, tagOff);
        if ("Xing".equals(tag) || "Info".equals(tag)) {
            int flags = u32(r, tagOff + 4);
            long frames = (flags & 1) != 0 ? u32(r, tagOff + 8) & 0xFFFFFFFFL : -1;
            r.skip(h.frameBytes());
            return new Mp3Probe(frameStart + h.frameBytes(), h, "Xing".equals(tag), frames);
        }
        if ("VBRI".equals(ascii(r, 36))) {
            long frames = u32(r, 36 + 14) & 0xFFFFFFFFL;
            r.skip(h.frameBytes());
            return new Mp3Probe(frameStart + h.frameBytes(), h, true, frames);
        }
        return new Mp3Probe(frameStart, h, false, -1);
    }

    private static String ascii(ByteReader r, int off) throws IOException {
        byte[] b = new byte[4];
        for (int i = 0; i < 4; i++) {
            int v = r.peek(off + i);
            if (v < 0) return "";
            b[i] = (byte) v;
        }
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    private static int u32(ByteReader r, int off) throws IOException {
        int v = 0;
        for (int i = 0; i < 4; i++) v = (v << 8) | Math.max(0, r.peek(off + i));
        return v;
    }

    /** 便捷：从完整输入流开头探测（消费流）。 */
    public static Mp3Probe probe(InputStream in) throws IOException {
        return read(new ByteReader(in, 0));
    }
}
