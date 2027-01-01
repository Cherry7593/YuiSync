package cn.zenoxs.yuisync.core.testutil;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本地限速 HTTP 音频源：支持单段 Range（206）、按字节率限速、以及两种截断模式，用于验证边下边播与缓存完整性。
 */
public final class TestAudioHttpServer implements AutoCloseable {
    public enum Mode {
        NORMAL,
        /** 声明完整 Content-Length，只发一半后不再发送也不关闭连接（卡死）。 */
        STALL_AFTER_HALF,
        /** 声明完整 Content-Length，发一半后直接断开连接。 */
        ABORT_AFTER_HALF,
        /** 收到请求后不回响应头（卡死）。 */
        STALL_HEADERS,
        /** 不声明长度（chunked），只发一半就「正常」结束。 */
        TRUNCATE_CHUNKED
    }

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");
    private final HttpServer server;
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    public final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile int bytesPerSecond = Integer.MAX_VALUE;
    private volatile Mode mode = Mode.NORMAL;

    public TestAudioHttpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "test-audio-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/audio/", this::handle);
        server.start();
    }

    public void put(String id, byte[] wav) {
        files.put(id, wav);
    }

    public void setRate(int bytesPerSecond) {
        this.bytesPerSecond = bytesPerSecond;
    }

    public void setMode(Mode m) {
        this.mode = m;
    }

    public URI url(String id) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/audio/" + id);
    }

    private void handle(HttpExchange ex) throws IOException {
        String id = ex.getRequestURI().getPath().substring("/audio/".length());
        String range = ex.getRequestHeaders().getFirst("Range");
        requests.add(id + " " + (range == null ? "FULL" : range));
        if (mode == Mode.STALL_HEADERS) {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] data = files.get(id);
        if (data == null) {
            ex.sendResponseHeaders(404, -1);
            ex.close();
            return;
        }
        int start = 0;
        int end = data.length - 1;
        int status = 200;
        if (range != null) {
            Matcher m = RANGE.matcher(range);
            if (m.matches()) {
                start = Integer.parseInt(m.group(1));
                if (!m.group(2).isEmpty()) end = Math.min(end, Integer.parseInt(m.group(2)));
                status = 206;
                ex.getResponseHeaders().add("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
            }
        }
        ex.getResponseHeaders().add("Accept-Ranges", "bytes");
        ex.getResponseHeaders().add("Content-Type", "audio/wav");
        int len = end - start + 1;
        Mode md = mode;
        int sendLen = md == Mode.NORMAL ? len : len / 2;
        ex.sendResponseHeaders(status, md == Mode.TRUNCATE_CHUNKED ? 0 : len);
        if (md == Mode.ABORT_AFTER_HALF) {
            ex.getResponseBody().write(data, start, sendLen);
            ex.getResponseBody().flush();
            throw new IOException("模拟断流"); // 未关闭响应就抛错，HttpServer 会直接断开连接
        }
        try (OutputStream out = ex.getResponseBody()) {
            int pos = start;
            int limit = start + sendLen;
            long t0 = System.nanoTime();
            int sent = 0;
            while (pos < limit) {
                int n = Math.min(4096, limit - pos);
                out.write(data, pos, n);
                out.flush();
                pos += n;
                sent += n;
                int rate = bytesPerSecond;
                if (rate != Integer.MAX_VALUE) {
                    long due = t0 + (long) (sent * 1e9 / rate);
                    long wait = due - System.nanoTime();
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                }
            }
            if (md == Mode.STALL_AFTER_HALF) {
                Thread.sleep(60_000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // 客户端提前关闭或模拟截断
        } finally {
            ex.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
