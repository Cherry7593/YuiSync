package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.lyrics.LyricTimeline;
import cn.zenoxs.yuisync.core.model.TrackRef;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

/**
 * 歌词内存缓存：渲染线程 {@link #get(TrackRef)} 只查表，未命中时在后台线程加载（失败视为无歌词），线程安全。
 */
public final class LyricsCache {
    private final Function<TrackRef, LyricTimeline> loader;
    private final Executor background;
    private final int capacity;
    private final Map<String, LyricTimeline> map;
    private final Set<String> pending = new HashSet<>();

    /**
     * @param loader 阻塞加载（返回 null 或抛异常均视为无歌词）；不支持的曲目应直接返回 {@link LyricTimeline#EMPTY}
     */
    public LyricsCache(Function<TrackRef, LyricTimeline> loader, Executor background, int capacity) {
        this.loader = loader;
        this.background = background;
        this.capacity = capacity;
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, LyricTimeline> eldest) {
                return size() > LyricsCache.this.capacity;
            }
        };
    }

    /** 已加载返回时间轴；加载中 / 未知返回 {@link LyricTimeline#EMPTY}。 */
    public LyricTimeline get(TrackRef track) {
        if (track == null) return LyricTimeline.EMPTY;
        String key = track.key();
        synchronized (this) {
            LyricTimeline t = map.get(key);
            if (t != null) return t;
            if (!pending.add(key)) return LyricTimeline.EMPTY;
        }
        try {
            background.execute(() -> {
                LyricTimeline t;
                try {
                    t = loader.apply(track);
                } catch (RuntimeException e) {
                    t = null;
                }
                synchronized (this) {
                    pending.remove(key);
                    map.put(key, t == null ? LyricTimeline.EMPTY : t);
                }
            });
        } catch (RejectedExecutionException e) {
            synchronized (this) {
                pending.remove(key);
            }
        }
        return LyricTimeline.EMPTY;
    }

    public synchronized int size() {
        return map.size();
    }
}
