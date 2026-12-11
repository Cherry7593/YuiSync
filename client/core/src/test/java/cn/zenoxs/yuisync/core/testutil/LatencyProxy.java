package cn.zenoxs.yuisync.core.testutil;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 测试用 TCP 延迟代理：每个方向的数据块按「基础单向延迟 + 随机抖动」延后转发（保持顺序），
 * 用于模拟客户端与同步服之间的真实网络（WebSocket 与 HTTP 音频流都经过它）。
 */
public final class LatencyProxy implements AutoCloseable {
    private final ServerSocket server;
    private final String upstreamHost;
    private final int upstreamPort;
    private final double baseMs;
    private final double jitterMs;
    private final Random rnd = new Random(7);
    private volatile boolean closed;
    private boolean holdConnections;

    /** 只拦新连接的握手，让断线窗口由测试事件而非重试延迟决定。 */
    public synchronized void holdNewConnections(boolean hold) {
        holdConnections = hold;
        if (!hold) notifyAll();
    }

    private synchronized boolean awaitAdmission() throws InterruptedException {
        while (holdConnections && !closed) wait();
        return !closed;
    }

    private record Chunk(long releaseNanos, byte[] data) {
    }

    public LatencyProxy(String upstreamHost, int upstreamPort, double baseMs, double jitterMs) throws IOException {
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.upstreamHost = upstreamHost;
        this.upstreamPort = upstreamPort;
        this.baseMs = baseMs;
        this.jitterMs = jitterMs;
        Thread t = new Thread(this::acceptLoop, "latency-proxy");
        t.setDaemon(true);
        t.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket client = server.accept();
                try {
                    if (!awaitAdmission()) {
                        client.close();
                        return;
                    }
                } catch (InterruptedException e) {
                    client.close();
                    Thread.currentThread().interrupt();
                    return;
                }
                Socket upstream = new Socket();
                upstream.connect(new InetSocketAddress(upstreamHost, upstreamPort), 5000);
                client.setTcpNoDelay(true);
                upstream.setTcpNoDelay(true);
                pipe(client, upstream);
                pipe(upstream, client);
            } catch (IOException e) {
                if (closed) return;
            }
        }
    }

    private synchronized double delayMs() {
        return Math.max(0, baseMs + (rnd.nextDouble() * 2 - 1) * jitterMs);
    }

    private void pipe(Socket from, Socket to) {
        LinkedBlockingQueue<Chunk> q = new LinkedBlockingQueue<>();
        Thread reader = new Thread(() -> {
            long last = 0;
            try (InputStream in = from.getInputStream()) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    long release = Math.max(last, System.nanoTime() + (long) (delayMs() * 1e6));
                    last = release;
                    byte[] copy = new byte[n];
                    System.arraycopy(buf, 0, copy, 0, n);
                    q.add(new Chunk(release, copy));
                }
            } catch (IOException ignored) {
                // 连接结束
            }
            q.add(new Chunk(Math.max(last, System.nanoTime()), null));
        }, "latency-proxy-read");
        Thread writer = new Thread(() -> {
            try (OutputStream out = to.getOutputStream()) {
                while (true) {
                    Chunk c = q.take();
                    long wait = c.releaseNanos() - System.nanoTime();
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                    if (c.data() == null) break;
                    out.write(c.data());
                    out.flush();
                }
            } catch (IOException | InterruptedException ignored) {
                // 连接结束
            } finally {
                try {
                    to.shutdownOutput();
                } catch (IOException ignored) {
                    // 已关闭
                }
            }
        }, "latency-proxy-write");
        reader.setDaemon(true);
        writer.setDaemon(true);
        reader.start();
        writer.start();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        holdNewConnections(false);
        server.close();
    }
}
