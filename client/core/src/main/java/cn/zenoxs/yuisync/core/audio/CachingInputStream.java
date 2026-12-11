package cn.zenoxs.yuisync.core.audio;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 边读边写缓存：播放读取与写缓存复用同一条 HTTP 流。只有读到真正 EOF 且总长度与预期一致时才原子提交，
 * 提前关闭、读错误或长度不符一律丢弃临时文件。
 */
final class CachingInputStream extends FilterInputStream {
    private final AudioCache cache;
    private final String key;
    private final Path temp;
    private final OutputStream out;
    private volatile long expectedBytes;
    private long total;
    private boolean eof;
    private boolean caching = true;
    private boolean committed;

    CachingInputStream(InputStream in, AudioCache cache, String key, long expectedBytes) throws IOException {
        super(in);
        this.cache = cache;
        this.key = key;
        this.expectedBytes = expectedBytes;
        this.temp = cache.createTemp(key);
        this.out = Files.newOutputStream(temp);
    }

    /** 服务端未给出 Content-Length 时，由容器头（如 WAV RIFF 长度）补充预期长度。 */
    void setExpectedBytesIfUnknown(long bytes) {
        if (expectedBytes <= 0) expectedBytes = bytes;
    }

    boolean committed() {
        return committed;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (eof) return -1;
        int n;
        try {
            n = super.read(b, off, len);
        } catch (IOException e) {
            stopCaching();
            throw e;
        }
        if (n < 0) {
            eof = true;
            complete();
            return -1;
        }
        if (caching) {
            try {
                out.write(b, off, n);
            } catch (IOException e) {
                // 缓存写失败不影响播放：放弃缓存继续读。
                stopCaching();
            }
        }
        total += n;
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        // 跳过的字节也必须写入缓存，因此通过 read 实现。
        byte[] tmp = new byte[(int) Math.min(8192, Math.max(1, n))];
        long left = n;
        while (left > 0) {
            int r = read(tmp, 0, (int) Math.min(tmp.length, left));
            if (r < 0) break;
            left -= r;
        }
        return n - left;
    }

    @Override
    public int available() throws IOException {
        return eof ? 0 : super.available();
    }

    private void complete() {
        if (!caching) return;
        caching = false;
        try {
            out.close();
        } catch (IOException e) {
            cache.discard(temp);
            return;
        }
        committed = cache.commit(temp, key, expectedBytes);
    }

    private void stopCaching() {
        if (!caching) return;
        caching = false;
        try {
            out.close();
        } catch (IOException ignored) {
            // 忽略
        }
        cache.discard(temp);
    }

    @Override
    public void close() throws IOException {
        stopCaching();
        super.close();
    }
}
