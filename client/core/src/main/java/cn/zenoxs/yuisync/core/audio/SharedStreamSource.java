package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * 在本机来源之上叠加「同房成员共享音源」（自建同步服显式开启时才会收到，ADR-002 例外）。
 * <ul>
 *   <li>每次打开都先走本机来源，只有本机明确缺 VIP 时才用共享直链；无版权 / 地区限制不绕过；</li>
 *   <li>每条直链使用独立的 HTTP 客户端：没有 Cookie、不跟随任何重定向；作废时整个关闭，在途请求与读取立即中止；</li>
 *   <li>直链与音频字节都只在内存里，不进磁盘缓存，不打日志。</li>
 * </ul>
 */
public final class SharedStreamSource implements MusicSourceProvider {
    /** 与服务端一致：直链最多用 20 分钟。 */
    private static final long MAX_EXPIRES_MS = 20 * 60_000;

    /** 比曲目时长早这么多就结束视为直链被截断，而不是正常曲尾。 */
    private static final long EARLY_END_MS = 3_000;

    private record Active(String track, String shareId, HttpClient http, HttpAudioSource stream, long deadlineNanos) {
    }

    private final MusicSourceProvider local;
    private final Supplier<HttpClient> clients;
    private volatile Active active;
    /** 引擎最近一次打开所用的直链；本机来源打开或未打开时为 null。 */
    private volatile Active playing;
    /** 与 {@link #grant}、{@link #clear} 同锁：关闭后不会再发布新客户端。 */
    private boolean closed;

    public SharedStreamSource(MusicSourceProvider local) {
        this(local, () -> HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build());
    }

    /** @param clients 为每条直链新建客户端（由本类关闭），不得配置 CookieHandler 或自动重定向 */
    public SharedStreamSource(MusicSourceProvider local, Supplier<HttpClient> clients) {
        this.local = local;
        this.clients = clients;
    }

    /** 启用一条共享直链；地址不在白名单或已过期返回 false。 */
    public synchronized boolean grant(TrackRef track, String shareId, String url, long expiresInMs) {
        if (closed || shareId == null || expiresInMs <= 0 || !SharedStreamUrls.allowed(url)) return false;
        URI uri;
        try {
            uri = new URI(url);
        } catch (java.net.URISyntaxException e) {
            return false; // 异常信息带原地址，不向外抛
        }
        HttpClient http = clients.get();
        if (http.followRedirects() != HttpClient.Redirect.NEVER || http.cookieHandler().isPresent()) {
            http.shutdownNow();
            throw new IllegalStateException("共享音源的 HTTP 客户端不得带 Cookie 或跟随重定向");
        }
        HttpAudioSource stream = new HttpAudioSource(http, null, t -> true,
                t -> new HttpAudioSource.Resolved(uri, Mp3Container.INSTANCE, "shared"));
        Active old = active;
        active = new Active(track.key(), shareId, http, stream,
                System.nanoTime() + Math.min(expiresInMs, MAX_EXPIRES_MS) * 1_000_000);
        if (old != null) old.http().shutdownNow();
        return true;
    }

    /** 立即丢弃直链并中止它的所有请求与读取（不阻塞）。返回 true 表示引擎可能仍在用它播放，调用方须重新加载。 */
    public synchronized boolean clear() {
        Active a = active;
        active = null;
        boolean was = playing != null;
        playing = null;
        if (a != null) a.http().shutdownNow();
        return was;
    }

    /** 清空并拒绝之后的任何直链。 */
    public synchronized void close() {
        closed = true;
        clear();
    }

    /** 当前持有的直链编号，没有则为 null。 */
    public String shareId() {
        Active a = active;
        return a == null ? null : a.shareId();
    }

    /** 引擎最近一次打开该曲目用的是共享直链。 */
    public boolean playing(TrackRef track) {
        Active p = playing;
        return p != null && track != null && p.track().equals(track.key());
    }

    @Override
    public boolean supports(TrackRef track) {
        return local.supports(track);
    }

    @Override
    public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
        playing = null;
        try {
            return local.open(track, startMs);
        } catch (TrackUnavailableException e) {
            Active a = active;
            if (e.reason() != TrackUnavailableException.Reason.VIP || a == null || !a.track().equals(track.key())) throw e;
            if (System.nanoTime() - a.deadlineNanos() >= 0) throw new SharedStreamException(a.shareId());
            AudioStreamDecoder d;
            try {
                d = a.stream().open(track, startMs);
            } catch (IOException | RuntimeException x) {
                if (active != a) throw e; // 打开期间被作废：按本机缺 VIP 处理
                throw new SharedStreamException(a.shareId());
            }
            // 先登记再复核：clear() 先清 active 再看 playing，两边至少有一方会发现对方。
            playing = a;
            if (active != a) {
                playing = null;
                d.close();
                throw e;
            }
            return new SharedDecoder(d, a, d.format().msToFrames(track.durationMs() - EARLY_END_MS));
        }
    }

    @Override
    public void prefetch(TrackRef track) {
        local.prefetch(track);
    }

    /** 只分享本机来源自己解析出的地址，绝不转手别人的共享直链。 */
    @Override
    public ShareableStream shareable(TrackRef track, boolean refresh) throws IOException, InterruptedException {
        return local.shareable(track, refresh);
    }

    /** 播放中途断流、被截断或被作废都归为「共享音源失效」，且不让底层异常进入日志。 */
    private final class SharedDecoder implements AudioStreamDecoder {
        private final AudioStreamDecoder inner;
        private final Active owner;
        private final long earliestEnd;

        SharedDecoder(AudioStreamDecoder inner, Active owner, long earliestEnd) {
            this.inner = inner;
            this.owner = owner;
            this.earliestEnd = earliestEnd;
        }

        private void requireActive() throws SharedStreamException {
            if (active != owner) throw new SharedStreamException(owner.shareId());
        }

        @Override
        public PcmFormat format() {
            return inner.format();
        }

        @Override
        public long positionFrames() {
            return inner.positionFrames();
        }

        @Override
        public long totalFrames() {
            return inner.totalFrames();
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            requireActive();
            int n;
            try {
                n = inner.read(buf, off, len);
            } catch (IOException e) {
                throw new SharedStreamException(owner.shareId());
            }
            requireActive();
            if (n < 0 && inner.positionFrames() < earliestEnd) throw new SharedStreamException(owner.shareId());
            return n;
        }

        @Override
        public long skipFrames(long frames) throws IOException {
            requireActive();
            try {
                return inner.skipFrames(frames);
            } catch (IOException e) {
                throw new SharedStreamException(owner.shareId());
            }
        }

        @Override
        public void close() {
            inner.close();
        }
    }
}
