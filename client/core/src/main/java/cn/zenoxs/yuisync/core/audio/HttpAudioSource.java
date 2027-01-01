package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 通用 HTTP 流式音频来源：边下边播 + {@code Range} 精确 Seek + LRU 缓存复用，容器格式由 {@link AudioContainer} 决定。
 * <ul>
 *   <li>每次打开都先经 {@link Resolver} 解析（网易云在此做 VIP / 版权合规检查，不可播直接抛 {@link TrackUnavailableException}）；</li>
 *   <li>缓存命中：直接从本地文件定位播放；</li>
 *   <li>起点靠前：整段 GET，播放读取同时写入缓存（只有读到真 EOF 且长度完整才原子提交）；</li>
 *   <li>起点靠后：容器支持时用 Range 从目标处拉流，并在后台低优先级预缓存整首；</li>
 *   <li>所有网络读取都有卡死看门狗（默认 15 秒）。</li>
 * </ul>
 * 本类不外传、不记录音频直链（ADR-002）。{@code cache} 为 null 时只在内存中流式播放，不落盘也不预缓存。
 */
public class HttpAudioSource implements MusicSourceProvider {
    private static final Logger LOG = Logger.getLogger("YuiSync/HttpSource");
    /** 起点在此之前直接整段拉流并跳过（顺便写缓存），之后走 Range。 */
    static final long RANGE_THRESHOLD_MS = 5_000;

    /** 解析结果：实际拉流地址、容器格式与缓存键。 */
    public record Resolved(URI uri, AudioContainer container, String cacheKey) {
        @Override
        public String toString() {
            // 直链可能带鉴权参数，不打印。
            return "Resolved[container=" + container.name() + ", cacheKey=" + cacheKey + "]";
        }
    }

    @FunctionalInterface
    public interface Resolver {
        Resolved resolve(TrackRef track) throws IOException, InterruptedException;
    }

    private final HttpClient http;
    private final AudioCache cache;
    private final Predicate<TrackRef> supports;
    private final Resolver resolver;
    private final Map<String, Object> probes = new ConcurrentHashMap<>();
    private final Set<String> prefetching = ConcurrentHashMap.newKeySet();
    private final ExecutorService prefetchPool;
    private volatile long readTimeoutMs = 15_000;

    public HttpAudioSource(HttpClient http, AudioCache cache, Predicate<TrackRef> supports, Resolver resolver) {
        this.http = http;
        this.cache = cache;
        this.supports = supports;
        this.resolver = resolver;
        this.prefetchPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "yuisync-prefetch");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
    }

    /** 单次网络读取的卡死超时（默认 15 秒）。 */
    public void setReadTimeoutMs(long ms) {
        this.readTimeoutMs = ms;
    }

    public AudioCache cache() {
        return cache;
    }

    @Override
    public boolean supports(TrackRef track) {
        return supports.test(track);
    }

    @Override
    public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
        Resolved r = resolver.resolve(track);
        AudioContainer c = r.container();
        Optional<Path> cached = cache == null ? Optional.empty() : cache.lookup(r.cacheKey());
        if (cached.isPresent()) {
            try {
                return c.openFile(cached.get(), startMs);
            } catch (IOException e) {
                LOG.log(Level.WARNING, "缓存文件损坏，已剔除并重新拉取", e);
                cache.remove(r.cacheKey());
            }
        }
        if (startMs > RANGE_THRESHOLD_MS) {
            AudioStreamDecoder ranged = c.openRange(new Fetcher(r.uri()), probeCache(r.cacheKey()), startMs);
            if (ranged != null) {
                prefetch(track);
                return ranged;
            }
        }
        return openFull(r, startMs);
    }

    private AudioContainer.ProbeCache probeCache(String key) {
        return new AudioContainer.ProbeCache() {
            @Override
            public Object get() {
                return probes.get(key);
            }

            @Override
            public void put(Object probe) {
                probes.put(key, probe);
            }
        };
    }

    private AudioStreamDecoder openFull(Resolved r, long startMs) throws IOException, InterruptedException {
        HttpResponse<InputStream> res = send(r.uri(), null);
        int code = res.statusCode();
        if (code != 200) {
            res.body().close();
            throw statusError(code);
        }
        if (cache == null) {
            InputStream in = guard(res);
            try {
                return r.container().openSequential(in, startMs, x -> {
                });
            } catch (IOException | RuntimeException e) {
                in.close();
                throw e;
            }
        }
        long len = res.headers().firstValueAsLong("content-length").orElse(-1);
        CachingInputStream tee = new CachingInputStream(guard(res), cache, r.cacheKey(), len);
        try {
            return r.container().openSequential(tee, startMs, tee::setExpectedBytesIfUnknown);
        } catch (IOException | RuntimeException e) {
            tee.close();
            throw e;
        }
    }

    private final class Fetcher implements AudioContainer.RangeFetcher {
        private final URI uri;

        Fetcher(URI uri) {
            this.uri = uri;
        }

        @Override
        public byte[] bytes(long from, int len) throws IOException, InterruptedException {
            HttpResponse<InputStream> res = send(uri, "bytes=" + from + "-" + (from + len - 1));
            try (InputStream body = guard(res)) {
                if (res.statusCode() == 206) return body.readNBytes(len);
                if (res.statusCode() == 200) {
                    body.skipNBytes(from);
                    return body.readNBytes(len);
                }
                if (res.statusCode() == 416) return new byte[0];
                throw statusError(res.statusCode());
            }
        }

        @Override
        public InputStream streamFrom(long from) throws IOException, InterruptedException {
            HttpResponse<InputStream> res = send(uri, "bytes=" + from + "-");
            if (res.statusCode() == 206) {
                String cr = res.headers().firstValue("content-range").orElse("");
                if (!cr.startsWith("bytes " + from + "-")) {
                    res.body().close();
                    throw new IOException("服务端 Content-Range 不匹配：" + cr);
                }
                return guard(res);
            }
            res.body().close();
            if (res.statusCode() == 200) return null; // 服务端不支持 Range：回退整段拉流
            if (res.statusCode() == 416) return InputStream.nullInputStream();
            throw statusError(res.statusCode());
        }
    }

    @Override
    public void prefetch(TrackRef track) {
        if (cache == null || !supports(track)) return;
        String marker = track.key();
        if (!prefetching.add(marker)) return;
        try {
            prefetchPool.execute(() -> {
                try {
                    Resolved r = resolver.resolve(track);
                    if (cache.contains(r.cacheKey())) return;
                    HttpResponse<InputStream> res = send(r.uri(), null);
                    if (res.statusCode() != 200) {
                        res.body().close();
                        return;
                    }
                    long len = res.headers().firstValueAsLong("content-length").orElse(-1);
                    try (CachingInputStream tee = new CachingInputStream(guard(res), cache, r.cacheKey(), len)) {
                        if (len <= 0) tee.setExpectedBytesIfUnknown(r.container().probeLength(tee));
                        byte[] buf = new byte[16 * 1024];
                        while (tee.read(buf, 0, buf.length) >= 0) {
                            if (Thread.currentThread().isInterrupted()) return;
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException | RuntimeException e) {
                    LOG.log(Level.FINE, "预缓存失败：" + e.getMessage());
                } finally {
                    prefetching.remove(marker);
                }
            });
        } catch (RejectedExecutionException e) {
            prefetching.remove(marker);
        }
    }

    private InputStream guard(HttpResponse<InputStream> res) {
        return new StallGuardInputStream(res.body(), readTimeoutMs);
    }

    private HttpResponse<InputStream> send(URI url, String range) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(15)).GET();
        if (range != null) b.header("Range", range);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private static IOException statusError(int code) {
        if (code == 404 || code == 403 || code == 451) {
            return new TrackUnavailableException(TrackUnavailableException.Reason.COPYRIGHT, "曲目不可用（HTTP " + code + "）");
        }
        return new IOException("拉取音频失败（HTTP " + code + "）");
    }

    public void shutdown() {
        prefetchPool.shutdownNow();
    }
}
