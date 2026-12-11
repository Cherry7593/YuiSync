package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.function.Function;
import java.util.function.Predicate;

/** WAV 测试音频来源（阶段三 {@code server/} 的 {@code /api/v1/test-audio/:trackId}）。 */
public final class HttpWavSource extends HttpAudioSource {

    public HttpWavSource(HttpClient http, AudioCache cache, Predicate<TrackRef> supports, Function<TrackRef, URI> urlResolver) {
        super(http, cache, supports, t -> new Resolved(urlResolver.apply(t), WavContainer.INSTANCE, cacheKey(t)));
    }

    /** 同步服测试音频（{@code source = "test"}）。 */
    public static HttpWavSource testTones(HttpClient http, AudioCache cache, URI httpBase) {
        return new HttpWavSource(http, cache, t -> "test".equals(t.source()),
                t -> httpBase.resolve("api/v1/test-audio/" + t.trackId() + "?durationSec=" + Math.max(1, t.durationMs() / 1000)));
    }

    public static String cacheKey(TrackRef t) {
        return AudioCache.keyFor(t.key());
    }
}
