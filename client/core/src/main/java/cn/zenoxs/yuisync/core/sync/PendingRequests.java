package cn.zenoxs.yuisync.core.sync;

import com.google.gson.JsonObject;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** 只在同步事件线程读写。超时任务属于请求表，而非可被调用方取消的结果 future。 */
final class PendingRequests {
    private final Map<String, Pending<?>> entries = new HashMap<>();
    private final ScheduledExecutorService loop;
    private final long timeoutMs;

    PendingRequests(ScheduledExecutorService loop, Duration timeout) {
        this.loop = loop;
        timeoutMs = timeout.toMillis();
    }

    <T> void register(String id, CompletableFuture<T> result, Function<SyncConnection.Frame, T> apply) {
        ScheduledFuture<?> timeout = loop.schedule(() -> {
            if (entries.remove(id) != null) {
                result.completeExceptionally(new SyncException("TIMEOUT", "同步服响应超时"));
            }
        }, timeoutMs, TimeUnit.MILLISECONDS);
        entries.put(id, new Pending<>(result, apply, timeout));
    }

    void receive(String id, String op, JsonObject data) {
        Pending<?> p = entries.remove(id);
        if (p != null) p.complete(op, data);
    }

    void failAll(SyncException error) {
        var pending = List.copyOf(entries.values());
        entries.clear();
        for (Pending<?> p : pending) {
            p.timeout.cancel(false);
            p.result.completeExceptionally(error);
        }
    }

    private record Pending<T>(CompletableFuture<T> result, Function<SyncConnection.Frame, T> apply,
                              ScheduledFuture<?> timeout) {
        void complete(String op, JsonObject data) {
            timeout.cancel(false);
            try {
                if (Protocol.ERROR.equals(op)) throw SyncException.fromError(data);
                // 先应用权威快照再完成 future，不能与后续广播乱序。
                result.complete(apply.apply(new SyncConnection.Frame(op, data)));
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        }
    }
}
