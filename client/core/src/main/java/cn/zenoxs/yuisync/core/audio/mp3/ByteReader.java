package cn.zenoxs.yuisync.core.audio.mp3;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** 带前瞻能力的顺序字节读取器（MP3 帧同步需要先看后读）。记录已消费的绝对字节偏移。 */
final class ByteReader {
    private final InputStream in;
    private byte[] buf = new byte[16 * 1024];
    private int start;
    private int end;
    private boolean eof;
    private long position;

    ByteReader(InputStream in, long initialPosition) {
        this.in = in;
        this.position = initialPosition;
    }

    long position() {
        return position;
    }

    /** 确保至少有 n 个字节可前瞻；返回实际可用数（EOF 时可能更少）。 */
    int ensure(int n) throws IOException {
        while (end - start < n && !eof) {
            if (start > 0 && buf.length - end < n) {
                System.arraycopy(buf, start, buf, 0, end - start);
                end -= start;
                start = 0;
            }
            if (buf.length < n) buf = Arrays.copyOf(buf, Math.max(n, buf.length * 2));
            int r = in.read(buf, end, buf.length - end);
            if (r < 0) eof = true;
            else end += r;
        }
        return Math.min(n, end - start);
    }

    /** 前瞻第 i 个字节，越过 EOF 返回 -1。 */
    int peek(int i) throws IOException {
        if (ensure(i + 1) <= i) return -1;
        return buf[start + i] & 0xFF;
    }

    void skip(long n) throws IOException {
        while (n > 0) {
            int avail = ensure((int) Math.min(n, 64 * 1024));
            if (avail == 0) throw new EOFException("音频流被截断");
            start += avail;
            position += avail;
            n -= avail;
        }
    }

    byte[] take(int n) throws IOException {
        if (ensure(n) < n) throw new EOFException("音频流被截断");
        byte[] out = Arrays.copyOfRange(buf, start, start + n);
        start += n;
        position += n;
        return out;
    }

    /** 读到真正的流结尾（让缓存写入层确认下载完整）。 */
    void drainToEof() throws IOException {
        position += end - start;
        start = 0;
        end = 0;
        while (!eof) {
            int r = in.read(buf, 0, buf.length);
            if (r < 0) eof = true;
            else position += r;
        }
    }

    void close() {
        try {
            in.close();
        } catch (IOException ignored) {
            // 尽力关闭
        }
    }
}
