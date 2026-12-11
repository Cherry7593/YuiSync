package cn.zenoxs.yuisync.plugin;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 按玩家原子占用冷却时间，使用单调时钟避免系统校时改变冷却。 */
final class Cooldowns {
    private final ConcurrentHashMap<UUID, Long> starts = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    Cooldowns(LongSupplier clock) { this.clock = clock; }

    long remainingOrAcquire(UUID key, long seconds) {
        if (seconds <= 0) return 0;
        long window = TimeUnit.SECONDS.toNanos(seconds);
        long[] wait = {0};
        starts.compute(key, (id, previous) -> {
            long now = clock.getAsLong();
            if (previous == null || now - previous >= window) return now;
            wait[0] = Math.ceilDiv(window - (now - previous), 1_000_000_000L);
            return previous;
        });
        return wait[0];
    }
    void forget(UUID id) { starts.remove(id); }
    void clear() { starts.clear(); }
}
