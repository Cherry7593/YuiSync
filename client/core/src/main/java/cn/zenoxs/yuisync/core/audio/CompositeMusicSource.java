package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 按 {@link MusicSourceProvider#supports} 路由到具体来源；来源可按槽位在运行时注册 / 替换（如切换同步服）。线程安全。 */
public final class CompositeMusicSource implements MusicSourceProvider {
    private final Map<String, MusicSourceProvider> providers = new LinkedHashMap<>();

    public CompositeMusicSource() {
    }

    public CompositeMusicSource(List<MusicSourceProvider> initial) {
        for (int i = 0; i < initial.size(); i++) providers.put("p" + i, initial.get(i));
    }

    /** 注册或替换一个来源；返回被替换的旧来源。 */
    public synchronized MusicSourceProvider register(String slot, MusicSourceProvider p) {
        return p == null ? providers.remove(slot) : providers.put(slot, p);
    }

    private synchronized MusicSourceProvider find(TrackRef t) {
        for (MusicSourceProvider p : providers.values()) if (p.supports(t)) return p;
        return null;
    }

    @Override
    public boolean supports(TrackRef track) {
        return find(track) != null;
    }

    @Override
    public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
        MusicSourceProvider p = find(track);
        if (p == null) throw new TrackUnavailableException("本机暂不支持该音乐来源：" + track.source());
        return p.open(track, startMs);
    }

    @Override
    public void prefetch(TrackRef track) {
        MusicSourceProvider p = find(track);
        if (p != null) p.prefetch(track);
    }

    @Override
    public ShareableStream shareable(TrackRef track, boolean refresh) throws IOException, InterruptedException {
        MusicSourceProvider p = find(track);
        return p == null ? null : p.shareable(track, refresh);
    }
}
