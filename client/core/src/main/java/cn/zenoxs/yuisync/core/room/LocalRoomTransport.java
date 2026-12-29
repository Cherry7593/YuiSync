package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.model.PlaybackHealth;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.sync.TimeSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 本地私人房间：与服务端 Room 相同的队列 / 时间轴语义，但完全在本机运行，同步服离线时照常可用。
 * 时间轴使用本机时钟作为「服务端时间」。线程安全。
 */
public final class LocalRoomTransport implements RoomTransport {
    public static final String LOCAL_ROOM_ID = "local";
    /** 待播队列上限（与同步服默认 maxQueueLength 一致）。 */
    public static final int MAX_QUEUE = 100;

    private static final int MAX_UNAVAILABLE_SKIPS = 10;
    /** 单曲循环两次重播的最短间隔，避免极短曲目空转（与同步服一致）。 */
    private static final long MIN_LOOP_INTERVAL_MS = 1000;
    private int unavailableSkips;
    private final TimeSource time;
    private final ScheduledExecutorService timers;
    private final String selfName;
    private final List<QueueItem> queue = new ArrayList<>();
    private long queueVersion;
    /** 本地时间轴版本单调递增，重置或降级时用首个版本作为新一代房间的下界。 */
    private long lifecycleStartVersion;
    private PlaybackTimeline timeline;
    private long itemSeq;
    private ScheduledFuture<?> advanceTimer;
    private volatile RoomSnapshot snapshot;
    private volatile Consumer<RoomSnapshot> sink = s -> {
    };

    public LocalRoomTransport(TimeSource time, ScheduledExecutorService timers, String selfName) {
        this.time = time;
        this.timers = timers;
        this.selfName = selfName;
        this.timeline = PlaybackTimeline.stopped(0, now());
        this.snapshot = build();
    }

    private long now() {
        return (long) time.nowMs();
    }

    @Override
    public boolean online() {
        return false;
    }

    @Override
    public double serverNowMs() {
        return time.nowMs();
    }

    @Override
    public RoomSnapshot snapshot() {
        return snapshot;
    }

    @Override
    public void setSink(Consumer<RoomSnapshot> sink) {
        this.sink = sink;
    }

    private RoomSnapshot build() {
        RoomMember self = new RoomMember("local", selfName, true, "READY", "ONLINE", 0);
        return new RoomSnapshot(LOCAL_ROOM_ID, "", "私人房间", true, "local", List.of(self), queue, queueVersion, timeline);
    }

    private void publish() {
        RoomSnapshot s = build();
        snapshot = s;
        sink.accept(s);
    }

    private QueueItem makeItem(TrackRef t) {
        itemSeq++;
        return new QueueItem("l_" + itemSeq, t, "local", selfName, now());
    }

    /** 单曲循环绑定当前队列项：同一项的播放 / 暂停 / Seek / 重播保留，换歌或停播自动关闭。 */
    private void setTimeline(PlaybackStatus status, QueueItem item, long pos) {
        QueueItem cur = timeline.currentItem();
        boolean loop = timeline.singleLoop() && item != null && cur != null && item.itemId().equals(cur.itemId());
        long p = item == null ? 0 : Math.max(0, Math.min(pos, item.track().durationMs()));
        timeline = new PlaybackTimeline(timeline.stateVersion() + 1, item == null ? PlaybackStatus.STOPPED : status,
                item, now(), p, loop);
        scheduleAdvance();
    }

    /** 锚点不变，只递增 stateVersion；没有当前曲目或状态未变时返回 false。 */
    private boolean applySingleLoop(boolean enabled) {
        PlaybackTimeline t = timeline;
        if (t.currentItem() == null || t.singleLoop() == enabled) return false;
        timeline = new PlaybackTimeline(t.stateVersion() + 1, t.status(), t.currentItem(), t.anchorServerTimeMs(),
                t.anchorPositionMs(), enabled);
        scheduleAdvance();
        return true;
    }

    private void scheduleAdvance() {
        if (advanceTimer != null) advanceTimer.cancel(false);
        advanceTimer = null;
        if (!timeline.playing()) return;
        long remaining = (long) Math.ceil(timeline.currentItem().track().durationMs() - timeline.positionAt(time.nowMs()));
        if (timeline.singleLoop()) {
            remaining += Math.max(0, MIN_LOOP_INTERVAL_MS - timeline.currentItem().track().durationMs());
        }
        long version = timeline.stateVersion();
        advanceTimer = timers.schedule(() -> {
            synchronized (this) {
                if (timeline.stateVersion() != version) return;
                if (timeline.singleLoop()) setTimeline(PlaybackStatus.PLAYING, timeline.currentItem(), 0);
                else advance();
                publish();
            }
        }, Math.max(0, remaining), TimeUnit.MILLISECONDS);
    }

    private void advance() {
        if (queue.isEmpty()) {
            setTimeline(PlaybackStatus.STOPPED, null, 0);
            return;
        }
        QueueItem next = queue.remove(0);
        queueVersion++;
        setTimeline(PlaybackStatus.PLAYING, next, 0);
    }

    /** 用已有状态初始化（在线房间失联时降级保留当前曲目、进度与队列）。 */
    public synchronized void seed(InitialState init) {
        unavailableSkips = 0;
        queue.clear();
        for (TrackRef t : init.queue()) queue.add(makeItem(t));
        queueVersion++;
        if (init.currentTrack() != null) {
            setTimeline(init.status() == PlaybackStatus.PAUSED ? PlaybackStatus.PAUSED : PlaybackStatus.PLAYING,
                    makeItem(init.currentTrack()), init.positionMs());
            applySingleLoop(init.singleLoop());
        } else {
            setTimeline(PlaybackStatus.STOPPED, null, 0);
        }
        lifecycleStartVersion = timeline.stateVersion();
        publish();
    }

    /** 导出当前状态，供升级为在线房间。没有曲目时返回 null。 */
    public synchronized InitialState exportInitial() {
        return InitialState.from(snapshot, serverNowMs());
    }

    /** 清空为闲置私人房间（不推送）。 */
    public synchronized void reset() {
        unavailableSkips = 0;
        queue.clear();
        queueVersion++;
        setTimeline(PlaybackStatus.STOPPED, null, 0);
        lifecycleStartVersion = timeline.stateVersion();
        snapshot = build();
    }

    private static <T> CompletableFuture<T> done(T v) {
        return CompletableFuture.completedFuture(v);
    }

    @Override
    public CompletableFuture<RoomSnapshot> create(String name, String visibility, InitialState initial) {
        return CompletableFuture.failedFuture(new SyncException("OFFLINE", "未连接同步服，无法创建在线房间"));
    }

    @Override
    public CompletableFuture<RoomSnapshot> join(String roomCode) {
        return CompletableFuture.failedFuture(new SyncException("OFFLINE", "未连接同步服，无法加入房间"));
    }

    @Override
    public CompletableFuture<RoomSnapshot> joinById(String roomId) {
        return join(roomId);
    }

    @Override
    public synchronized CompletableFuture<Void> leave() {
        reset();
        // roomId 始终是 local，先用离房信号使旧的私人漫游绑定失效。
        sink.accept(null);
        sink.accept(snapshot);
        return done(null);
    }

    @Override
    public synchronized CompletableFuture<Void> queueAdd(TrackRef track) {
        if (queue.size() >= MAX_QUEUE) return CompletableFuture.failedFuture(new SyncException("QUEUE_FULL", "队列已满"));
        unavailableSkips = 0;
        queue.add(makeItem(track));
        queueVersion++;
        if (timeline.currentItem() == null) advance();
        publish();
        return done(null);
    }

    /** 校验与入队共用 leave/reset 的锁；同一代内的正常切歌、暂停不会使补歌失效。 */
    synchronized CompletableFuture<BatchAddResult> refillQueue(List<TrackRef> tracks, RoomSnapshot origin) {
        if (origin.timeline().stateVersion() < lifecycleStartVersion) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "私人房间已变化，未加入歌曲"));
        }
        return queueAddBatch(tracks, origin.roomId(), true);
    }

    @Override
    public synchronized CompletableFuture<BatchAddResult> queueAddBatch(List<TrackRef> tracks, String expectedRoomId,
                                                                       boolean autoRefill) {
        if (expectedRoomId != null && !LOCAL_ROOM_ID.equals(expectedRoomId)) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "房间已变化，未加入歌曲"));
        }
        if (tracks == null || tracks.isEmpty() || tracks.size() > MAX_QUEUE) {
            return CompletableFuture.failedFuture(new SyncException("INVALID_PAYLOAD", "批量点歌需要 1.." + MAX_QUEUE + " 首"));
        }
        int available = MAX_QUEUE - queue.size();
        if (available <= 0) return CompletableFuture.failedFuture(new SyncException("QUEUE_FULL", "队列已满"));
        if (!autoRefill) unavailableSkips = 0;
        int take = Math.min(tracks.size(), available);
        for (int i = 0; i < take; i++) queue.add(makeItem(tracks.get(i)));
        // 整批（含空闲起播）只递增一次 queueVersion，与服务端 Room.enqueueAll 一致。
        queueVersion++;
        if (timeline.currentItem() == null && unavailableSkips < MAX_UNAVAILABLE_SKIPS) {
            setTimeline(PlaybackStatus.PLAYING, queue.remove(0), 0);
        }
        publish();
        return done(new BatchAddResult(take, tracks.size() - take));
    }

    @Override
    public synchronized CompletableFuture<Void> queueRemove(String itemId) {
        QueueItem cur = timeline.currentItem();
        if (cur != null && cur.itemId().equals(itemId)) return skip();
        if (!queue.removeIf(q -> q.itemId().equals(itemId))) {
            return CompletableFuture.failedFuture(new SyncException("ITEM_NOT_FOUND", "队列中没有该歌曲"));
        }
        queueVersion++;
        publish();
        return done(null);
    }

    @Override
    public synchronized CompletableFuture<Void> queuePin(String itemId, String expectedRoomId) {
        if (!LOCAL_ROOM_ID.equals(expectedRoomId)) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "房间已变化"));
        }
        for (int i = 0; i < queue.size(); i++) {
            if (!queue.get(i).itemId().equals(itemId)) continue;
            if (i > 0) {
                queue.add(0, queue.remove(i));
                queueVersion++;
                publish();
            }
            return done(null);
        }
        return CompletableFuture.failedFuture(new SyncException("ITEM_NOT_FOUND", "队列中没有该歌曲"));
    }

    @Override
    public synchronized CompletableFuture<Void> setSingleLoop(boolean enabled, String expectedRoomId, String expectedItemId) {
        if (!LOCAL_ROOM_ID.equals(expectedRoomId)) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "房间已变化"));
        }
        if (enabled) {
            QueueItem cur = timeline.currentItem();
            if (cur == null) return CompletableFuture.failedFuture(new SyncException("NOTHING_TO_PLAY", "当前没有歌曲"));
            if (expectedItemId != null && !expectedItemId.equals(cur.itemId())) {
                return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "当前曲目已变化"));
            }
        }
        if (applySingleLoop(enabled)) publish();
        return done(null);
    }

    @Override
    public synchronized CompletableFuture<Void> play() {
        if (timeline.status() == PlaybackStatus.PLAYING) return done(null);
        if (timeline.status() == PlaybackStatus.PAUSED && timeline.currentItem() != null) {
            setTimeline(PlaybackStatus.PLAYING, timeline.currentItem(), timeline.anchorPositionMs());
        } else if (!queue.isEmpty()) {
            advance();
        } else {
            return CompletableFuture.failedFuture(new SyncException("NOTHING_TO_PLAY", "没有可播放的歌曲"));
        }
        publish();
        return done(null);
    }

    @Override
    public synchronized CompletableFuture<Void> pause() {
        if (timeline.playing()) {
            setTimeline(PlaybackStatus.PAUSED, timeline.currentItem(), (long) timeline.positionAt(time.nowMs()));
            publish();
        }
        return done(null);
    }

    @Override
    public synchronized CompletableFuture<Void> seek(long positionMs) {
        QueueItem cur = timeline.currentItem();
        if (cur == null) return CompletableFuture.failedFuture(new SyncException("NOTHING_TO_PLAY", "当前没有歌曲"));
        if (positionMs < 0 || positionMs > cur.track().durationMs()) {
            return CompletableFuture.failedFuture(new SyncException("INVALID_PAYLOAD", "进度超出曲目范围"));
        }
        setTimeline(timeline.status(), cur, positionMs);
        publish();
        return done(null);
    }

    @Override
    public synchronized CompletableFuture<Void> skip() {
        if (timeline.currentItem() == null && queue.isEmpty()) return done(null);
        unavailableSkips = 0;
        advance();
        publish();
        return done(null);
    }

    @Override
    public synchronized CompletableFuture<Void> skip(String expectedRoomId, long expectedStateVersion) {
        if (!LOCAL_ROOM_ID.equals(expectedRoomId) || timeline.stateVersion() != expectedStateVersion) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "状态已变化"));
        }
        return skip();
    }

    @Override
    public synchronized HealthAction reportHealth(RoomSnapshot s, PlaybackHealth health) {
        // 检查和推进在同一把锁下，避免晚到的音频回调跳过用户刚切到的歌。
        if (!s.local() || !timeline.playing() || !timeline.currentItem().equals(s.currentItem())) return HealthAction.NONE;
        if (health == PlaybackHealth.READY) unavailableSkips = 0;
        if (health != PlaybackHealth.UNAVAILABLE_VIP && health != PlaybackHealth.UNAVAILABLE_COPYRIGHT) {
            return HealthAction.NONE;
        }
        boolean skip = !queue.isEmpty() && unavailableSkips < MAX_UNAVAILABLE_SKIPS;
        if (skip) {
            unavailableSkips++;
            advance();
        } else {
            // 空队列也锁住自动起播，避免漫游每次只补一首时反复从 STOPPED 重启。
            unavailableSkips = MAX_UNAVAILABLE_SKIPS;
            setTimeline(PlaybackStatus.STOPPED, null, 0);
        }
        publish();
        return skip ? HealthAction.SKIPPED : HealthAction.STOPPED;
    }
}
