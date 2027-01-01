package cn.zenoxs.yuisync.core.testutil;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Predicate;

/**
 * 把 {@code *.music.126.net/…/<文件名>} 的请求改投本地 {@link TestAudioHttpServer}，并记录改写前的原始请求，
 * 用来验证真实 CDN 地址与请求头。不跟随重定向、不带 Cookie。
 */
public final class CdnHttpClient extends HttpClient {
    private final HttpClient real = HttpClient.newBuilder().version(Version.HTTP_1_1).followRedirects(Redirect.NEVER).build();
    private final TestAudioHttpServer audio;
    private final CdnHttpClient root;
    public final List<HttpRequest> requests;
    /** 命中的地址返回 404（模拟直链过期）。 */
    public volatile Predicate<URI> broken = u -> false;

    public CdnHttpClient(TestAudioHttpServer audio) {
        this.audio = audio;
        this.root = this;
        this.requests = new CopyOnWriteArrayList<>();
    }

    private CdnHttpClient(CdnHttpClient root) {
        this.audio = root.audio;
        this.root = root;
        this.requests = root.requests;
    }

    /** 可单独关闭的新客户端，共用请求记录与 {@link #broken}。 */
    public HttpClient fork() {
        return new CdnHttpClient(root);
    }

    private HttpRequest rewrite(HttpRequest r) {
        requests.add(r);
        URI u = r.uri();
        if (!u.getHost().endsWith(".music.126.net")) throw new IllegalStateException("非 CDN 主机：" + u.getHost());
        String path = u.getPath();
        String file = root.broken.test(u) ? "gone" : path.substring(path.lastIndexOf('/') + 1);
        return HttpRequest.newBuilder(r, (k, v) -> true).uri(audio.url(file)).build();
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest r, HttpResponse.BodyHandler<T> h) throws IOException, InterruptedException {
        return real.send(rewrite(r), h);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h) {
        return real.sendAsync(rewrite(r), h);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h,
                                                            HttpResponse.PushPromiseHandler<T> p) {
        return real.sendAsync(rewrite(r), h, p);
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return real.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return real.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
        return real.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return real.proxy();
    }

    @Override
    public SSLContext sslContext() {
        return real.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
        return real.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return real.authenticator();
    }

    @Override
    public Version version() {
        return real.version();
    }

    @Override
    public Optional<Executor> executor() {
        return real.executor();
    }

    @Override
    public void shutdownNow() {
        real.shutdownNow();
    }
}
