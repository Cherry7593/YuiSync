package cn.zenoxs.yuisync.core.sync;

import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SyncConnectionTest {
    @Test
    void cancelledFutureStillExpiresAndDisconnectClearsTimeouts() throws Exception {
        try (var loop = new ScheduledThreadPoolExecutor(1)) {
            loop.setRemoveOnCancelPolicy(true);
            PendingRequests pending = new PendingRequests(loop, Duration.ofMillis(25));
            AtomicInteger applied = new AtomicInteger();
            var cancelled = new CompletableFuture<Integer>();
            var timeout = new CompletableFuture<Integer>();
            loop.submit(() -> {
                pending.register("cancel", cancelled, f -> applied.incrementAndGet());
                cancelled.cancel(false);
                pending.register("timeout", timeout, f -> applied.incrementAndGet());
            }).get(1, TimeUnit.SECONDS);
            assertEquals("TIMEOUT", timeout.handle((value, e) -> SyncException.find(e).code()).get(2, TimeUnit.SECONDS));
            loop.submit(() -> {
                pending.receive("cancel", Protocol.ACK, new JsonObject());
                pending.receive("timeout", Protocol.ACK, new JsonObject());
                assertEquals(0, applied.get());
                var open = new CompletableFuture<Integer>();
                pending.register("open", open, f -> 1);
                pending.failAll(new SyncException("CLOSED", "closed"));
                assertTrue(open.isCompletedExceptionally());
                assertTrue(loop.getQueue().isEmpty());
            }).get(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void duplicateResponseIsNotAnEventAndCallbackCanCloseOnLoop(@TempDir Path tmp) throws Exception {
        Path patch = tmp.resolve("duplicate.mjs");
        Files.writeString(patch, """
                import { SocketGroup } from '%s';
                const send = SocketGroup.prototype.send;
                SocketGroup.prototype.send = function (peer, frame) {
                  send.call(this, peer, frame);
                  if (JSON.parse(frame).op === 'LOBBY_SNAPSHOT') send.call(this, peer, frame);
                };
                """.formatted(ServerProcess.distDir().resolve("ws/transport.js").toUri()));
        try (var server = ServerProcess.start(Map.of(), List.of("--import", patch.toUri().toString()));
             var conn = new SyncConnection(URI.create(server.httpUrl()), "Client", MojangJoinHook.DEV_SKIP,
                     TimeSource.monotonic(), SyncConnection.Options.defaults())) {
            AtomicInteger events = new AtomicInteger();
            conn.addListener(new SyncConnection.Listener() {
                @Override public void onEvent(String op, JsonObject d) {
                    events.incrementAndGet();
                }
            });
            conn.connect().get(10, TimeUnit.SECONDS);
            assertEquals(Protocol.LOBBY_SNAPSHOT, conn.request(Protocol.LOBBY_SNAPSHOT, new JsonObject())
                    .get(3, TimeUnit.SECONDS).op());
            // 下一次响应是有序屏障，重复帧此时必已处理。
            Runnable disconnect = conn::close;
            var closed = conn.request(Protocol.FRIEND_LIST, new JsonObject(), frame -> {
                disconnect.run();
                return conn.state();
            });
            assertEquals(SyncConnection.State.CLOSED, closed.get(2, TimeUnit.SECONDS));
            assertEquals(0, events.get());
        }
    }
}
