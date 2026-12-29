package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.audio.AudioCache;
import cn.zenoxs.yuisync.core.audio.AudioStreamDecoder;
import cn.zenoxs.yuisync.core.audio.HttpAudioSource;
import cn.zenoxs.yuisync.core.audio.Mp3Container;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.model.TrackRef;

import java.io.IOException;
import java.net.http.HttpClient;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网易云音乐来源（{@code source = "netease"}）：每次打开先用本机登录态解析合法完整音频地址（不可播即
 * {@link TrackUnavailableException}，绝不回退到试听片段），再经 {@link HttpAudioSource} 流式 MP3 解码与缓存。
 * 音频直链与凭据只在本类内部使用。
 */
public final class NeteaseMusicSource implements MusicSourceProvider {
    /** 解析结果短期复用（Seek / 重定位不重复请求接口；网易云直链约 20 分钟过期）。 */
    private static final long RESOLVE_TTL_MS = 10 * 60_000;

    private record CachedUrl(PlayableUrl url, long atMs) {
    }

    private final NeteaseClient client;
    private final HttpAudioSource stream;
    /** 当前登录态的取流结论；登录态变化时整组替换，在途的旧请求只会写进被丢弃的旧对象。 */
    private volatile Resolutions current = new Resolutions();

    private static final class Resolutions {
        final Map<Long, CachedUrl> urls = new ConcurrentHashMap<>();
        /** 最近一次取流判定为不可播的歌曲。 */
        final Set<Long> unavailable = ConcurrentHashMap.newKeySet();
    }

    public NeteaseMusicSource(NeteaseClient client, HttpClient http, AudioCache cache) {
        this.client = client;
        this.stream = new HttpAudioSource(http, cache, this::supports, t -> {
            PlayableUrl u = resolve(Long.parseLong(t.trackId()));
            return new HttpAudioSource.Resolved(u.uri(), Mp3Container.INSTANCE,
                    AudioCache.keyFor("netease:" + u.id() + ":" + u.bitrate()));
        });
    }

    public NeteaseClient client() {
        return client;
    }

    public HttpAudioSource stream() {
        return stream;
    }

    private PlayableUrl resolve(long id) throws IOException, InterruptedException {
        Resolutions res = current;
        CachedUrl c = res.urls.get(id);
        long now = System.currentTimeMillis();
        if (c != null && now - c.atMs() < RESOLVE_TTL_MS) return c.url();
        PlayableUrl u;
        try {
            u = client.resolvePlayable(id);
        } catch (TrackUnavailableException e) {
            res.unavailable.add(id);
            throw e;
        }
        res.unavailable.remove(id);
        res.urls.put(id, new CachedUrl(u, now));
        return u;
    }

    /** 登录状态变化后清除解析缓存（VIP 权益随账号变化）。 */
    public void invalidate() {
        current = new Resolutions();
    }

    /** 本机已确认这首歌暂时不可播（仅用于提示，不主动请求接口；重新取流成功或登录态变化后恢复）。 */
    public boolean knownUnavailable(long id) {
        return current.unavailable.contains(id);
    }

    @Override
    public boolean supports(TrackRef track) {
        return NeteaseTrack.SOURCE.equals(track.source()) && NeteaseTrack.digits(track.trackId(), 20);
    }

    @Override
    public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
        return stream.open(track, startMs);
    }

    @Override
    public void prefetch(TrackRef track) {
        stream.prefetch(track);
    }

    public void shutdown() {
        stream.shutdown();
    }
}
