package cn.zenoxs.yuisync.core.ui;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 异步纹理缓存：渲染线程调用 {@link #get(String)} 只做内存查表，未命中时把下载 + 解码交给后台 {@code loader}，
 * 完成后投递回渲染线程再 {@link Uploader#upload 上传显存}；已上传纹理由 {@link TextureLru} 控制上限并在淘汰 / 关闭时释放。
 * 渲染线程上绝不做网络或磁盘 I/O。失败的键在 {@code retryMs} 内不重复请求。
 * <p>
 * 除 loader 的后台部分外，所有方法都只能在渲染线程调用。
 *
 * @param <H> 纹理句柄
 */
public final class AsyncTextureCache<H> implements AutoCloseable {
    /** 渲染线程上的显存上传 / 释放。 */
    public interface Uploader<H> {
        H upload(String key, ArgbImage image);

        void release(String key, H handle);
    }

    private final Function<String, CompletableFuture<ArgbImage>> loader;
    private final Executor renderThread;
    private final Uploader<H> uploader;
    private final LongSupplier clockMs;
    private final long retryMs;
    private final int maxInFlight;
    private final TextureLru<H> lru;
    private final Set<String> pending = new HashSet<>();
    private final Map<String, Long> failedAt = new HashMap<>();
    private boolean closed;

    public AsyncTextureCache(int capacity, int maxInFlight, long retryMs, Function<String, CompletableFuture<ArgbImage>> loader,
                             Executor renderThread, Uploader<H> uploader, LongSupplier clockMs) {
        this.loader = loader;
        this.renderThread = renderThread;
        this.uploader = uploader;
        this.clockMs = clockMs;
        this.retryMs = retryMs;
        this.maxInFlight = maxInFlight;
        this.lru = new TextureLru<>(capacity, uploader::release);
    }

    /** 已就绪返回句柄；否则（首次）发起后台加载并返回 null，调用方先画默认封面。 */
    public H get(String key) {
        if (key == null || closed) return null;
        H h = lru.get(key);
        if (h != null) return h;
        if (pending.contains(key) || pending.size() >= maxInFlight) return null;
        Long failed = failedAt.get(key);
        if (failed != null && clockMs.getAsLong() - failed < retryMs) return null;
        pending.add(key);
        CompletableFuture<ArgbImage> f;
        try {
            f = loader.apply(key);
        } catch (RuntimeException e) {
            f = CompletableFuture.failedFuture(e);
        }
        f.whenComplete((img, err) -> renderThread.execute(() -> onLoaded(key, img, err)));
        return null;
    }

    private void onLoaded(String key, ArgbImage img, Throwable err) {
        pending.remove(key);
        if (closed) return;
        if (err != null || img == null) {
            failedAt.put(key, clockMs.getAsLong());
            return;
        }
        failedAt.remove(key);
        H h;
        try {
            h = uploader.upload(key, img);
        } catch (RuntimeException e) {
            failedAt.put(key, clockMs.getAsLong());
            return;
        }
        if (h != null) lru.put(key, h);
    }

    public int size() {
        return lru.size();
    }

    public int pendingCount() {
        return pending.size();
    }

    /** 释放全部显存纹理；之后到达的加载结果直接丢弃。 */
    @Override
    public void close() {
        closed = true;
        pending.clear();
        failedAt.clear();
        lru.clear();
    }
}
