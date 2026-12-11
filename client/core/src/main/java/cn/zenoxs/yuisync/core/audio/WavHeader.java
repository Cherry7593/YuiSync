package cn.zenoxs.yuisync.core.audio;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 最小 RIFF/WAVE 头解析：只支持 PCM 16-bit。读取到 data 块起点为止，不多读一个字节。
 *
 * @param dataOffset 文件中 PCM 数据起点
 * @param dataBytes  PCM 数据字节数
 * @param riffBytes  RIFF 声明的完整文件长度（RIFF size + 8），用于校验下载是否完整
 */
public record WavHeader(PcmFormat format, long dataOffset, long dataBytes, long riffBytes) {

    public long totalFrames() {
        return dataBytes / format.frameBytes();
    }

    public static WavHeader parse(InputStream in) throws IOException {
        byte[] h = readN(in, 12);
        if (!"RIFF".equals(ascii(h, 0)) || !"WAVE".equals(ascii(h, 8))) throw new IOException("不是 WAV 文件");
        long riffBytes = u32(h, 4) + 8;
        long offset = 12;
        PcmFormat fmt = null;
        while (true) {
            byte[] ch = readN(in, 8);
            offset += 8;
            String id = ascii(ch, 0);
            long size = u32(ch, 4);
            if ("fmt ".equals(id)) {
                if (size < 16 || size > 1024) throw new IOException("WAV fmt 块非法");
                byte[] f = readN(in, (int) size);
                offset += size;
                int audioFormat = u16(f, 0);
                int channels = u16(f, 2);
                int rate = (int) u32(f, 4);
                int bits = u16(f, 14);
                if (audioFormat != 1 || bits != 16) throw new IOException("仅支持 16-bit PCM WAV");
                fmt = new PcmFormat(rate, channels);
                if ((size & 1) == 1) {
                    readN(in, 1);
                    offset++;
                }
            } else if ("data".equals(id)) {
                if (fmt == null) throw new IOException("WAV 缺少 fmt 块");
                return new WavHeader(fmt, offset, size, riffBytes);
            } else {
                if (size > 16 * 1024 * 1024) throw new IOException("WAV 块过大");
                long skip = size + (size & 1);
                in.skipNBytes(skip);
                offset += skip;
            }
            if (offset > 1 << 20) throw new IOException("WAV 头过长");
        }
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] b = in.readNBytes(n);
        if (b.length != n) throw new EOFException("WAV 头被截断");
        return b;
    }

    private static String ascii(byte[] b, int off) {
        return new String(b, off, 4, StandardCharsets.US_ASCII);
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | (b[off + 1] & 0xff) << 8;
    }

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xffL) | (b[off + 1] & 0xffL) << 8 | (b[off + 2] & 0xffL) << 16 | (b[off + 3] & 0xffL) << 24;
    }
}
