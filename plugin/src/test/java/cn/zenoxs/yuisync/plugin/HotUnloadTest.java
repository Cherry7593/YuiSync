package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonObject;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class HotUnloadTest {
    @Test
    void closedBridgeLoaderCanBeCollectedWhileServerIsRunning(@TempDir Path tmp) throws Exception {
        try (var server = new SyncServerProcess(tmp)) {
            server.start();
            var loader = connectAndUnload(server.baseUri());
            for (int i = 0; i < 50 && !loader.refersTo(null); i++) {
                System.gc();
                Thread.sleep(50);
            }
            assertTrue(loader.refersTo(null), "桥接关闭后仍持有旧加载器");
        }
    }

    // 单独栈帧，避免反射句柄和实例本身影响 GC。
    private static WeakReference<ClassLoader> connectAndUnload(URI uri) throws Exception {
        URL[] urls = {SyncBridgeClient.class.getProtectionDomain().getCodeSource().getLocation(),
                JsonObject.class.getProtectionDomain().getCodeSource().getLocation()};
        Thread caller = Thread.currentThread();
        ClassLoader previous = caller.getContextClassLoader();
        try (var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
            caller.setContextClassLoader(loader);
            var type = loader.loadClass(SyncBridgeClient.class.getName());
            assertSame(loader, type.getClassLoader());
            try (var client = (AutoCloseable) type.getConstructor(URI.class, String.class, Consumer.class)
                    .newInstance(uri, SyncServerProcess.TOKEN, (Consumer<Object>) ignored -> {})) {
                type.getMethod("start").invoke(client);
                var connected = type.getMethod("connected");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!(boolean) connected.invoke(client)) {
                    if (System.nanoTime() > deadline) fail("未收到桥接快照");
                    Thread.sleep(20);
                }
                // 异步 HTTP 及摘要反序列化也使用旧加载器，关闭后仍须能回收。
                var idle = type.getDeclaredMethod("idlePlaylist");
                idle.setAccessible(true);
                Object result = ((CompletableFuture<?>) idle.invoke(client)).get(5, TimeUnit.SECONDS);
                assertSame(loader, result.getClass().getClassLoader());
                var workers = Thread.getAllStackTraces().keySet().stream()
                        .filter(t -> t.getName().startsWith(SyncBridgeClient.THREAD_NAME_PREFIX)).toList();
                assertTrue(!workers.isEmpty() && workers.stream().noneMatch(t -> t.getContextClassLoader() == loader),
                        "桥接线程不应继承插件加载器");
            }
            return new WeakReference<>(loader);
        } finally {
            caller.setContextClassLoader(previous);
        }
    }
}
