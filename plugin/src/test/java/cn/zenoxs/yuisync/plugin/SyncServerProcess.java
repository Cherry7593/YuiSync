package cn.zenoxs.yuisync.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 测试 fixture：以独立 Node 进程启动真实 YuiSync 同步服（{@code server/dist/index.js}）。
 *
 * <p>定位规则：
 * <ul>
 *   <li>同步服目录：系统属性 {@code yuisync.server.dir}，否则依次尝试 {@code ./server}、{@code ../server}；</li>
 *   <li>Node 可执行文件：系统属性 {@code yuisync.node}，否则环境变量 {@code YUISYNC_NODE}，否则 PATH 上的 {@code node}（需 Node 24）。</li>
 * </ul>
 * {@code dist/} 需事先构建（由 Gradle 任务执行 {@code npm run build}）。
 */
final class SyncServerProcess implements AutoCloseable {

    static final String TOKEN = java.util.UUID.randomUUID().toString();

    private final Path serverDir;
    private final Path workDir;
    private final Path idlePlaylist;
    private final int port;
    private Process process;
    private int startCount;

    SyncServerProcess(Path workDir) throws IOException {
        this.serverDir = locateServerDir();
        this.workDir = workDir;
        this.idlePlaylist = workDir.resolve("idle-playlist.json");
        try (InputStream in = SyncServerProcess.class.getResourceAsStream("/fixtures/bridge-idle-playlist.json")) {
            if (in == null) throw new IllegalStateException("缺少测试资源 fixtures/bridge-idle-playlist.json");
            Files.copy(in, idlePlaylist, StandardCopyOption.REPLACE_EXISTING);
        }
        this.port = freePort();
    }

    URI baseUri() {
        return URI.create("http://127.0.0.1:" + port);
    }

    URI playerWsUri() {
        return URI.create("ws://127.0.0.1:" + port + "/ws?v=1");
    }

    /** 启动（或在同一端口上重启）同步服并等待 /healthz 就绪。 */
    void start() throws IOException, InterruptedException {
        if (process != null && process.isAlive()) throw new IllegalStateException("同步服已在运行");
        Path log = workDir.resolve("server-" + (++startCount) + ".log");
        ProcessBuilder pb = new ProcessBuilder(List.of(nodeBinary(), "dist/index.js"))
                .directory(serverDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        Map<String, String> env = pb.environment();
        env.put("HOST", "127.0.0.1");
        env.put("PORT", Integer.toString(port));
        env.put("LOG_LEVEL", "warn");
        env.put("YUISYNC_DB_PATH", ":memory:");
        env.put("YUISYNC_DEV_AUTH", "true");
        env.put("YUISYNC_BRIDGE_TOKEN", TOKEN);
        env.put("YUISYNC_CHANNEL_ENABLED", "true");
        env.put("YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH", idlePlaylist.toAbsolutePath().toString());
        env.put("YUISYNC_CHANNEL_IDLE_SHUFFLE", "false");
        env.put("YUISYNC_WS_HEARTBEAT_MS", "1000");
        env.put("YUISYNC_RL_AUTH_PER_MIN", "1000");
        env.put("YUISYNC_RL_ROOM_CREATE_PER_MIN", "1000");
        env.put("YUISYNC_RL_QUEUE_ADD_PER_MIN", "1000");
        process = pb.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException("同步服进程提前退出（exit=" + process.exitValue() + "）：\n" + tail(log));
            }
            if (healthy()) return;
            Thread.sleep(50);
        }
        stop();
        throw new IllegalStateException("同步服 20s 内未就绪：\n" + tail(log));
    }

    /** SIGTERM 优雅关停（会向桥接连接发 1001），超时则强杀。 */
    void stop() throws InterruptedException {
        Process p = process;
        process = null;
        if (p == null) return;
        p.destroy();
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            p.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Override
    public void close() throws InterruptedException {
        stop();
    }

    private boolean healthy() {
        try {
            HttpURLConnection c = (HttpURLConnection) baseUri().resolve("/healthz").toURL().openConnection();
            c.setConnectTimeout(500);
            c.setReadTimeout(1000);
            try {
                return c.getResponseCode() == 200;
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            return false;
        }
    }

    private static String tail(Path log) {
        try {
            String s = Files.readString(log, StandardCharsets.UTF_8);
            return s.length() > 4000 ? s.substring(s.length() - 4000) : s;
        } catch (IOException e) {
            return "(无法读取日志: " + e.getMessage() + ")";
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        }
    }

    private static String nodeBinary() {
        String prop = System.getProperty("yuisync.node");
        if (prop != null && !prop.isBlank()) return prop;
        String env = System.getenv("YUISYNC_NODE");
        if (env != null && !env.isBlank()) return env;
        return "node";
    }

    private static Path locateServerDir() {
        String prop = System.getProperty("yuisync.server.dir");
        Path cwd = Paths.get("").toAbsolutePath();
        List<Path> candidates = prop != null && !prop.isBlank()
                ? List.of(Paths.get(prop).toAbsolutePath())
                : List.of(cwd.resolve("server"), cwd.resolveSibling("server"));
        for (Path dir : candidates) {
            if (Files.isRegularFile(dir.resolve("dist/index.js"))) return dir.normalize();
        }
        throw new IllegalStateException("找不到已构建的同步服 dist/index.js（已尝试 " + candidates
                + "）。请先在 server/ 下执行 npm ci && npm run build，或设置 -Dyuisync.server.dir");
    }
}
