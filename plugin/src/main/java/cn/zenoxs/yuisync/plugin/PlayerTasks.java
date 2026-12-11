package cn.zenoxs.yuisync.plugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Folia 的实体调度器没有按插件批量取消接口；显式跟踪待运行的消息和握手任务。 */
final class PlayerTasks implements AutoCloseable {
    private static final class Ticket {
        ScheduledTask handle;
        final boolean hello;
        Ticket(boolean hello) { this.hello = hello; }
    }

    private final Plugin owner;
    private final Map<UUID, Set<Ticket>> pending = new HashMap<>();
    private boolean closed;
    PlayerTasks(Plugin owner) { this.owner = owner; }

    synchronized void schedule(Player player, long delay, boolean hello, Runnable work) {
        if (closed || !owner.isEnabled()) return;
        UUID id = player.getUniqueId();
        Set<Ticket> tasks = pending.computeIfAbsent(id, ignored -> new HashSet<>());
        if (hello) tasks.removeIf(t -> {
            if (t.hello && t.handle != null) { t.handle.cancel(); return true; }
            return false;
        });
        Ticket ticket = new Ticket(hello);
        tasks.add(ticket);
        try {
            ticket.handle = player.getScheduler().runDelayed(owner, ignored -> {
                if (finish(id, ticket) && owner.isEnabled() && player.isOnline()) work.run();
            }, () -> finish(id, ticket), delay);
        } finally {
            if (ticket.handle == null) finish(id, ticket);
        }
    }

    private synchronized boolean finish(UUID id, Ticket ticket) {
        Set<Ticket> tasks = pending.get(id);
        if (tasks == null || !tasks.remove(ticket)) return false;
        if (tasks.isEmpty()) pending.remove(id);
        return !closed;
    }

    synchronized void forget(UUID id) {
        Set<Ticket> tasks = pending.remove(id);
        if (tasks != null) for (Ticket t : tasks) if (t.handle != null) t.handle.cancel();
    }

    public synchronized void close() {
        closed = true;
        for (UUID id : Set.copyOf(pending.keySet())) forget(id);
    }
}
