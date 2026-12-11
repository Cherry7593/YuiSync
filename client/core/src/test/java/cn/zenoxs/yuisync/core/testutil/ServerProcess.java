package cn.zenoxs.yuisync.core.testutil;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 启动真实的 {@code server/}：dev-auth、随机端口、内存 SQLite。
 *
 * <p>为保证跑的一定是当前 {@code server/src}（而不是过期的 {@code server/dist}），也保证测试不向 {@code server/}
 * 写任何东西，这里每个 JVM 第一次启动前把 {@code server/src} 用 {@code server/node_modules} 里的 tsc
 * 编译到<b>临时目录</b>（{@code tsconfig.build.json} 的 outDir / tsBuildInfoFile 均被覆盖），
 * 临时目录里放一个 {@code package.json}（ESM）和指向 {@code server/node_modules} 的符号链接，JVM 退出时清理。
 * 缺少 {@code server/node_modules} 时直接失败（不会偷偷 {@code npm ci}，更不会跳过）。
 */
public final class ServerProcess implements AutoCloseable {
    private static final Object BUILD_LOCK = new Object();
    private static final Set<Process> children = ConcurrentHashMap.newKeySet();
    private static Path builtRoot;

    private static Process startChild(ProcessBuilder builder) throws IOException {
        Process child = builder.start();
        children.add(child);
        child.onExit().thenRun(() -> children.remove(child));
        return child;
    }

    private final Process process;
    private final String httpUrl;

    private ServerProcess(Process process, String httpUrl) {
        this.process = process;
        this.httpUrl = httpUrl;
    }

    public String httpUrl() {
        return httpUrl;
    }

    /** 与服务端 {@code devUuid()} 一致的 dev-auth UUID（离线模式 UUID v3，32 位无连字符小写）。 */
    public static String devUuid(String username) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "");
    }

    /** 服务端<b>源码</b>目录（只读使用）。 */
    public static Path serverDir() {
        return Path.of(System.getProperty("yuisync.serverDir", "../../server")).toAbsolutePath().normalize();
    }

    /** 本次 JVM 由 {@code server/src} 即时编译出的 dist 目录（在临时目录里，不是 {@code server/dist}）。 */
    public static Path distDir() throws IOException, InterruptedException {
        return builtRoot().resolve("dist");
    }

    public static ServerProcess start() throws Exception {
        return start(Map.of(), List.of());
    }

    public static ServerProcess start(Map<String, String> env) throws Exception {
        return start(env, List.of());
    }

    /**
     * @param env      额外环境变量（如 {@code YUISYNC_MAX_QUEUE}、{@code YUISYNC_CHANNEL_ENABLED}）
     * @param nodeArgs 额外 node 参数（如 {@code --import <补丁>} 模拟旧版服务端）
     */
    public static ServerProcess start(Map<String, String> env, List<String> nodeArgs) throws Exception {
        Path root = builtRoot();
        Path entry = root.resolve("dist/index.js");
        List<String> cmd = new ArrayList<>();
        cmd.add(System.getProperty("yuisync.node", "node"));
        cmd.addAll(nodeArgs);
        cmd.add(entry.toString());
        // 工作目录放在临时目录：服务端任何相对路径写入都不会落进 server/。
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(root.toFile())
                .redirectErrorStream(true);
        pb.environment().put("PORT", "0");
        pb.environment().put("HOST", "127.0.0.1");
        pb.environment().put("YUISYNC_DEV_AUTH", "true");
        pb.environment().put("YUISYNC_DB_PATH", ":memory:");
        pb.environment().put("LOG_LEVEL", "info");
        pb.environment().putAll(env);
        Process p = startChild(pb);
        CompletableFuture<String> url = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!url.isDone() && line.contains("\"httpUrl\"")) {
                        try {
                            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                            url.complete(o.get("httpUrl").getAsString());
                        } catch (RuntimeException ignored) {
                            // 非 JSON 行
                        }
                    }
                    if (line.contains("\"level\":40") || line.contains("\"level\":50") || !line.startsWith("{")) {
                        System.out.println("[server] " + line);
                    }
                }
            } catch (IOException ignored) {
                // 进程结束
            }
            url.completeExceptionally(new IllegalStateException("server 进程提前退出"));
        }, "server-log");
        reader.setDaemon(true);
        reader.start();
        try {
            String u = url.get(30, TimeUnit.SECONDS);
            System.out.println("[server] 已启动 " + u + "（dev-auth，内存数据库）");
            return new ServerProcess(p, u);
        } catch (Exception | Error e) {
            p.destroyForcibly();
            throw e;
        }
    }

    private static Path builtRoot() throws IOException, InterruptedException {
        synchronized (BUILD_LOCK) {
            if (builtRoot != null) return builtRoot;
            Path server = serverDir();
            Path modules = server.resolve("node_modules");
            Path tsc = modules.resolve("typescript/lib/tsc.js");
            if (!Files.isRegularFile(tsc)) {
                throw new IllegalStateException("缺少 " + tsc + "：请先在 server/ 里执行一次 npm ci（测试不会替你改 server/）");
            }
            Path root = Files.createTempDirectory("yuisync-server-it-");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (Process child : children) child.destroyForcibly();
                deleteQuietly(root);
            }, "server-it-cleanup"));
            Files.writeString(root.resolve("package.json"), "{\"type\":\"module\"}\n");
            Files.createSymbolicLink(root.resolve("node_modules"), modules);
            String node = System.getProperty("yuisync.node", "node");
            Path log = root.resolve("tsc.log");
            Process p = startChild(new ProcessBuilder(node, tsc.toString(),
                    "-p", server.resolve("tsconfig.build.json").toString(),
                    "--outDir", root.resolve("dist").toString(),
                    "--tsBuildInfoFile", root.resolve("tsbuildinfo").toString())
                    .directory(root.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile()));
            try {
                if (!p.waitFor(60, TimeUnit.SECONDS)) throw new IOException("编译 server/src 超时");
                if (p.exitValue() != 0 || !Files.isRegularFile(root.resolve("dist/index.js"))) {
                    throw new IOException("编译 server/src 到临时目录失败：\n" + Files.readString(log));
                }
            } finally {
                if (p.isAlive()) p.destroyForcibly();
            }
            System.out.println("[server] 已把 server/src 编译到临时目录 " + root.resolve("dist"));
            builtRoot = root;
            return root;
        }
    }

    private static void deleteQuietly(Path root) {
        try (Stream<Path> s = Files.walk(root)) {
            // 先删符号链接本身（walk 不跟随链接，不会误删 server/node_modules）。
            s.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException ignored) {
                    // 尽力清理
                }
            });
        } catch (IOException ignored) {
            // 尽力清理
        }
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
