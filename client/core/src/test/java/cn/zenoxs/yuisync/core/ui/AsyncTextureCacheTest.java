package cn.zenoxs.yuisync.core.ui;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 封面纹理：异步加载 → 渲染线程上传；LRU 上限 32 张，淘汰 / 关闭时释放显存；失败不风暴重试。 */
class AsyncTextureCacheTest {
    private static ArgbImage img() {
        return new ArgbImage(1, 1, new int[]{0xFFFFFFFF});
    }

    /** 记录上传 / 释放的假显存；渲染线程用手动队列模拟。 */
    private static final class Gpu implements AsyncTextureCache.Uploader<Integer> {
        final AtomicInteger seq = new AtomicInteger();
        final Map<Integer, String> live = new HashMap<>();
        final List<String> released = new ArrayList<>();

        @Override
        public Integer upload(String key, ArgbImage image) {
            int h = seq.incrementAndGet();
            live.put(h, key);
            return h;
        }

        @Override
        public void release(String key, Integer handle) {
            live.remove(handle);
            released.add(key);
        }
    }

    @Test
    void lruKeepsAtMost32TexturesAndReleasesEvicted() {
        Gpu gpu = new Gpu();
        Queue<Runnable> render = new ArrayDeque<>();
        AsyncTextureCache<Integer> c = new AsyncTextureCache<>(32, 64, 5000,
                k -> CompletableFuture.completedFuture(img()), render::add, gpu, () -> 0);
        for (int i = 0; i < 40; i++) {
            assertNull(c.get("cover-" + i), "首次请求返回 null（画默认封面），不阻塞渲染线程");
        }
        assertEquals(0, gpu.live.size(), "上传必须在渲染线程任务里执行");
        while (!render.isEmpty()) render.poll().run();
        assertEquals(32, c.size());
        assertEquals(32, gpu.live.size(), "显存中最多 32 张");
        assertEquals(8, gpu.released.size());
        assertEquals("cover-0", gpu.released.get(0), "最久未用的先淘汰");
        assertNotNull(c.get("cover-39"));
        c.close();
        assertEquals(0, gpu.live.size(), "关闭时全部释放");
        assertNull(c.get("cover-39"));
    }

    @Test
    void recentlyUsedSurvivesEviction() {
        Gpu gpu = new Gpu();
        AsyncTextureCache<Integer> c = new AsyncTextureCache<>(2, 8, 5000,
                k -> CompletableFuture.completedFuture(img()), Runnable::run, gpu, () -> 0);
        c.get("a");
        c.get("b");
        assertNotNull(c.get("a")); // 刷新 a
        c.get("c");
        assertNotNull(c.get("a"));
        assertNull(c.get("b"), "b 被淘汰后重新请求");
        assertTrue(gpu.released.contains("b"));
    }

    @Test
    void failuresBackOffAndInFlightRequestsAreDeduplicated() {
        Gpu gpu = new Gpu();
        AtomicInteger calls = new AtomicInteger();
        AtomicLong now = new AtomicLong();
        List<CompletableFuture<ArgbImage>> inflight = new ArrayList<>();
        AsyncTextureCache<Integer> c = new AsyncTextureCache<>(4, 8, 5000, k -> {
            calls.incrementAndGet();
            CompletableFuture<ArgbImage> f = new CompletableFuture<>();
            inflight.add(f);
            return f;
        }, Runnable::run, gpu, now::get);
        c.get("x");
        c.get("x");
        c.get("x");
        assertEquals(1, calls.get(), "加载中不重复请求");
        inflight.get(0).completeExceptionally(new java.io.IOException("404"));
        c.get("x");
        assertEquals(1, calls.get(), "失败后冷却期内不重试");
        now.set(6000);
        c.get("x");
        assertEquals(2, calls.get());
        inflight.get(1).complete(img());
        assertNotNull(c.get("x"));
    }

    @Test
    void resultsArrivingAfterCloseAreDropped() {
        Gpu gpu = new Gpu();
        CompletableFuture<ArgbImage> f = new CompletableFuture<>();
        AsyncTextureCache<Integer> c = new AsyncTextureCache<>(4, 8, 5000, k -> f, Runnable::run, gpu, () -> 0);
        c.get("late");
        c.close();
        f.complete(img());
        assertEquals(0, gpu.seq.get(), "关闭后不得再上传显存（防泄漏）");
    }

    @Test
    void textureLruReplacingSameKeyReleasesOldHandle() {
        List<Integer> released = new ArrayList<>();
        TextureLru<Integer> lru = new TextureLru<>(2, (k, h) -> released.add(h));
        lru.put("a", 1);
        lru.put("a", 2);
        assertEquals(List.of(1), released);
        lru.put("b", 3);
        lru.put("c", 4);
        assertEquals(List.of(1, 2), released);
        lru.clear();
        assertEquals(List.of(1, 2, 3, 4), released);
    }
}
