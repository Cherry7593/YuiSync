package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.audio.AudioCache;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 专辑封面下载与独立 LRU 磁盘缓存（与音频缓存分开计算容量）。只有完整下载的图片才会提交。
 */
public final class CoverCache implements AutoCloseable {
    public static final long DEFAULT_MAX_BYTES = 64L * 1024 * 1024;
    private static final long MAX_IMAGE_BYTES = 8L * 1024 * 1024;

    private final HttpClient http;
    private final AudioCache cache;
    private final ExecutorService pool;

    public CoverCache(HttpClient http, Path dir, long maxBytes) throws IOException {
        this.http = http;
        this.cache = new AudioCache(dir, maxBytes);
        this.pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "yuisync-cover");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
    }

    public AudioCache cache() {
        return cache;
    }

    /** 网易云图片 CDN 支持 {@code ?param=WxH} 缩放，按显示尺寸取图节省带宽。 */
    static URI sized(String url, int px) {
        if (px <= 0) return URI.create(url);
        return URI.create(url + (url.contains("?") ? "&" : "?") + "param=" + px + "y" + px);
    }

    /** 阻塞获取封面文件（命中缓存不走网络）。 */
    public Path fetch(String coverUrl, int px) throws IOException, InterruptedException {
        String key = AudioCache.keyFor("cover:" + coverUrl + ":" + px);
        Optional<Path> hit = cache.lookup(key);
        if (hit.isPresent()) return hit.get();
        HttpRequest req = HttpRequest.newBuilder(sized(coverUrl, px)).timeout(Duration.ofSeconds(15))
                .header("User-Agent", NeteaseApi.USER_AGENT).GET().build();
        HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = res.body()) {
            if (res.statusCode() != 200) throw new IOException("封面下载失败（HTTP " + res.statusCode() + "）");
            long len = res.headers().firstValueAsLong("content-length").orElse(-1);
            Path tmp = cache.createTemp(key);
            long total = 0;
            try (OutputStream out = Files.newOutputStream(tmp)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > MAX_IMAGE_BYTES) throw new IOException("封面图片过大");
                    out.write(buf, 0, n);
                }
            } catch (IOException e) {
                cache.discard(tmp);
                throw e;
            }
            if (!cache.commit(tmp, key, len > 0 ? len : total)) throw new IOException("封面下载不完整");
        }
        return cache.lookup(key).orElseThrow(() -> new IOException("封面缓存已被淘汰"));
    }

    public CompletableFuture<Path> fetchAsync(String coverUrl, int px) {
        CompletableFuture<Path> f = new CompletableFuture<>();
        pool.execute(() -> {
            try {
                f.complete(fetch(coverUrl, px));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                f.completeExceptionally(e);
            } catch (Exception e) {
                f.completeExceptionally(e);
            }
        });
        return f;
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
