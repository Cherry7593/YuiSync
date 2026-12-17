package cn.zenoxs.yuisync.plugin;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.bukkit.configuration.InvalidConfigurationException;

/**
 * 每代桥接串行执行比较、更新、写盘，防止重连时的旧配置覆盖管理员刚设置的歌单。
 * 网络等待不占用单写线程；整服配置重载排在已受理操作之后，避免读到更新前的配置。
 */
final class IdlePlaylistManager implements AutoCloseable {
    static final String THREAD_NAME = "YuiSync-IdlePlaylist";
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name(THREAD_NAME).daemon(true).inheritInheritableThreadLocals(false).factory());
    private final Path file;
    private final Logger log;
    private volatile Session current;
    private volatile boolean closed;

    private static final class Session {
        final SyncBridgeClient client;
        IdlePlaylistConfig config; // 只有 worker 读写
        boolean draining; // 重载时停止接收新操作
        CompletableFuture<Void> tail = CompletableFuture.completedFuture(null); // manager 锁保护

        Session(SyncBridgeClient client, IdlePlaylistConfig config) {
            this.client = client;
            this.config = config;
        }
    }

    IdlePlaylistManager(Path file, Logger log) {
        this.file = file;
        this.log = log;
    }

    synchronized void bind(SyncBridgeClient client, IdlePlaylistConfig config) {
        if (!closed) current = client == null ? null : new Session(client, config);
    }

    void connected(SyncBridgeClient client) {
        submit(client, new IdleCommand("sync", null, null), (result, error) -> {
            if (error != null) log.warning("更新空闲歌单失败：" + error);
        });
    }

    synchronized boolean submit(SyncBridgeClient client, IdleCommand command, BiConsumer<IdlePlaylist, String> done) {
        Session session = current;
        if (session == null || session.draining || session.client != client) return false;
        session.tail = session.tail.thenComposeAsync(ignored -> {
            if (current != session) return CompletableFuture.<IdlePlaylist>completedFuture(null);
            return run(session, command);
        }, worker).handleAsync((result, error) -> {
            if (current != session) return null;
            String failure = error == null ? null : reason(error);
            if (error == null && (command.url() != null || command.shuffle() != null)) {
                // 远端已生效；即使磁盘失败，也不能在本次会话重连时把远端改回旧值。
                session.config = session.config.updated(command.url(), command.shuffle());
                try {
                    IdlePlaylistConfig.save(file, command.url(), command.shuffle());
                } catch (IOException | InvalidConfigurationException | RuntimeException e) {
                    failure = "同步服已更新，但无法保存 config.yml";
                    log.warning(failure); // YAML 异常可能包含带令牌的原文
                }
            }
            try {
                if (current == session) done.accept(result, failure);
            } catch (RuntimeException e) {
                log.warning("无法投递空闲歌单操作结果"); // 反馈失败不能阻塞后续操作
            }
            return null;
        }, worker);
        return true;
    }

    private CompletableFuture<IdlePlaylist> run(Session session, IdleCommand command) {
        SyncBridgeClient client = session.client;
        IdlePlaylistConfig cfg = session.config;
        return switch (command.action()) {
            case "status" -> client.idlePlaylist();
            case "set" -> client.setIdlePlaylist(command.url(), cfg.shuffle());
            case "shuffle" -> client.shuffleIdlePlaylist(command.shuffle());
            case "reload" -> refreshConfigured(session);
            case "sync" -> {
                if (!cfg.shouldSync()) yield CompletableFuture.completedFuture(null);
                yield client.idlePlaylist().thenComposeAsync(remote -> {
                    if (current != session) return CompletableFuture.completedFuture(null);
                    if (!cfg.url().equals(remote.url())) return client.setIdlePlaylist(cfg.url(), cfg.shuffle());
                    if (cfg.shuffle() != remote.shuffle()) return client.shuffleIdlePlaylist(cfg.shuffle());
                    return CompletableFuture.completedFuture(remote);
                }, worker);
            }
            default -> throw new IllegalArgumentException("未知空闲歌单操作");
        };
    }

    private CompletableFuture<IdlePlaylist> refreshConfigured(Session session) {
        IdlePlaylistConfig cfg;
        try {
            cfg = IdlePlaylistConfig.parse(IdlePlaylistConfig.load(file), new ArrayList<>());
        } catch (IOException | InvalidConfigurationException | RuntimeException e) {
            return CompletableFuture.failedFuture(new InvalidConfigurationException("无法读取 config.yml"));
        }
        if (cfg.url() == null) return CompletableFuture.failedFuture(new IllegalArgumentException(IdlePlaylistConfig.INVALID_SOURCE));
        if (current != session) return CompletableFuture.completedFuture(null);
        var update = cfg.url().isEmpty() ? session.client.refreshIdlePlaylist(cfg.shuffle())
                : session.client.setIdlePlaylist(cfg.url(), cfg.shuffle());
        return update.thenApplyAsync(playlist -> {
            session.config = cfg;
            return playlist;
        }, worker);
    }

    private static String reason(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        if (error instanceof SyncBridgeClient.BridgeHttpException e) return e.getMessage();
        if (error instanceof HttpTimeoutException) return "同步服请求超时";
        if (error instanceof InvalidConfigurationException) return "无法读取 config.yml";
        if (error instanceof IllegalArgumentException && IdlePlaylistConfig.INVALID_SOURCE.equals(error.getMessage())) {
            return IdlePlaylistConfig.INVALID_SOURCE;
        }
        return "音乐同步服务暂时离线，请稍后再试";
    }

    /** 与写盘共用工作线程。无效 YAML 保留旧会话；成功后拒绝旧桥接迟到的结果。 */
    synchronized void reload(Runnable initialize, Consumer<BridgeConfig> loaded) {
        if (closed) return;
        Session session = current;
        if (session != null) session.draining = true;
        var pending = session == null ? CompletableFuture.completedFuture(null) : session.tail;
        pending.whenCompleteAsync((ignored, error) -> {
            if (closed) return;
            BridgeConfig config = null;
            try {
                if (initialize != null) initialize.run();
                config = BridgeConfig.parse(IdlePlaylistConfig.load(file));
                current = null;
            } catch (IOException | InvalidConfigurationException | RuntimeException e) {
                synchronized (this) { if (session != null) session.draining = false; }
                log.warning("无法重载 config.yml，保留现有配置");
            }
            if (!closed) loaded.accept(config);
        }, worker);
    }

    @Override public void close() {
        synchronized (this) {
            closed = true;
            current = null;
            worker.shutdown();
        }
        worker.close(); // 等正在写入的临时文件替换完成，不等在途网络请求
    }
}
