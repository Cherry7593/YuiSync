package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.sync.TimeSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 统一房间控制器：在本地私人房间与在线房间之间切换，向 UI / 指令层暴露不可变 {@link RoomSnapshot}，
 * 并驱动 {@link PlaybackCoordinator} 让本机音频跟随房间时间轴。
 * <p>
 * 房间状态只在单线程事件循环（{@code yuisync-room}）上更新；同步服不可用时自动降级为本地私人房间且不断播。
 */
public final class RoomController implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("YuiSync/Room");
    /** 断线超过服务端重连宽限期后降级为本地房间。 */
    static final long OFFLINE_FALLBACK_MS = 30_000;

    private final ScheduledThreadPoolExecutor loop;
    private final LocalRoomTransport local;
    private final PlaybackCoordinator coordinator;
    private final Consumer<String> notices;
    private final AtomicReference<RoomSnapshot> snapshot = new AtomicReference<>();
    private final List<Consumer<RoomSnapshot>> snapshotListeners = new CopyOnWriteArrayList<>();
    private volatile OnlineRoomTransport online;
    private volatile RoomTransport active;
    /** 以首次请求的引用标识整次入房意图（含兼容回退），直至房间线程应用快照。 */
    private final AtomicReference<CompletableFuture<RoomSnapshot>> joining = new AtomicReference<>();
    /** 私人房间发起入房后立即离开：本地已重置，只等同一连接撤销可能成功的入房。 */
    private CompletableFuture<Void> withdrawing;
    private volatile boolean connected;
    private ScheduledFuture<?> fallbackTimer;

    public RoomController(TimeSource time, AudioEngine engine, MusicSourceProvider source, String selfName,
                          long driftCheckIntervalMs, Consumer<String> notices) {
        this.notices = notices;
        this.loop = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "yuisync-room");
            t.setDaemon(true);
            return t;
        });
        this.loop.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        this.loop.setRemoveOnCancelPolicy(true);
        this.local = new LocalRoomTransport(time, loop, selfName);
        this.active = local;
        this.coordinator = new PlaybackCoordinator(engine, source, () -> active, notices, this::post);
        this.snapshot.set(local.snapshot());
        local.setSink(s -> post(() -> onTransportSnapshot(local, s)));
        engine.setListener(new AudioEngine.Listener() {
            @Override
            public void onStateChanged(PlaybackState state, TrackRef track) {
                post(() -> coordinator.onEngineState(state, track));
            }
        });
        loop.scheduleAtFixedRate(() -> guard(coordinator::checkDrift), driftCheckIntervalMs, driftCheckIntervalMs,
                TimeUnit.MILLISECONDS);
    }

    /** 解除在线适配层（切换 / 断开同步服）：若正在在线房间里，保留当前播放降级为本地私人房间。 */
    public void detachOnline() {
        detachOnline(true);
    }

    /** @param notify 是否提示「已离开房间」（客户端关闭时不提示） */
    public synchronized void detachOnline(boolean notify) {
        OnlineRoomTransport t = online;
        online = null;
        joining.set(null);
        withdrawing = null;
        if (t == null) return;
        t.setSink(s -> {
        });
        t.setEvents(new OnlineRoomTransport.Events() {
        });
        post(() -> {
            if (fallbackTimer != null) {
                fallbackTimer.cancel(false);
                fallbackTimer = null;
            }
            if (active == t) fallbackToLocal(t, t.snapshot(), notify ? Messages.LEFT_ROOM : null);
        });
    }

    /** 本机权益变化（如刚登录网易云）后重试当前曲目。 */
    public void retryCurrentTrack() {
        post(coordinator::retryCurrent);
    }

    /** 绑定在线适配层（连接同步服后调用一次）。 */
    public synchronized void attachOnline(OnlineRoomTransport t) {
        this.online = t;
        t.setSink(s -> post(() -> onTransportSnapshot(t, s)));
        t.setEvents(new OnlineRoomTransport.Events() {
            @Override
            public void notice(String message) {
                notices.accept(message);
            }

            @Override
            public void roomLost(RoomSnapshot last, String reason) {
                post(() -> {
                    if (active != t) return;
                    fallbackToLocal(t, last, Messages.OFFLINE_FALLBACK);
                });
            }

            @Override
            public void connectionChanged(boolean isConnected) {
                post(() -> onConnectionChanged(t, isConnected));
            }

            @Override
            public void resumeFailed() {
                postIfActive(coordinator::onResumeFailed);
            }

            @Override
            public void roomConfirmed() {
                // 不限当前活动房间：刚进房时仍在本地房间，快照紧随其后。
                post(coordinator::onRoomConfirmed);
            }

            @Override
            public void streamShareNeeded(String itemId, boolean refresh) {
                postIfActive(() -> coordinator.onShareNeeded(itemId, refresh));
            }

            @Override
            public void streamShareGranted(String itemId, String shareId, String url, long expiresInMs) {
                postIfActive(() -> coordinator.onShareGranted(itemId, shareId, url, expiresInMs));
            }

            @Override
            public void streamShareRevoked(String shareId) {
                postIfActive(() -> coordinator.onShareRevoked(shareId));
            }

            private void postIfActive(Runnable r) {
                post(() -> {
                    if (active == t) r.run();
                });
            }
        });
    }

    private void post(Runnable r) {
        try {
            loop.execute(() -> guard(r));
        } catch (RejectedExecutionException ignored) {
            // 已关闭
        }
    }

    private static void guard(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "房间事件处理异常", e);
        }
    }

    private void onTransportSnapshot(RoomTransport from, RoomSnapshot s) {
        if (from != active) {
            // 断线降级 / 切换同步服后，若服务端仍在宽限期内并成功 ROOM_RESUME，跟随回到该在线房间，
            // 避免出现「服务端在房、客户端却显示私人房间」的幽灵成员。
            if (s != null && from == online && active == local && from instanceof OnlineRoomTransport t) switchToOnline(t, s);
            return;
        }
        if (s == null) {
            if (from != local) {
                local.reset();
                active = local;
            }
            for (Consumer<RoomSnapshot> l : snapshotListeners) guard(() -> l.accept(null));
            if (from == local) return; // 私人房间已经重置，紧随其后的空闲快照按原顺序处理。
            s = local.snapshot();
        }
        setSnapshot(s);
        coordinator.apply(s);
    }

    private void onConnectionChanged(OnlineRoomTransport t, boolean isConnected) {
        if (online != t) return;
        connected = isConnected;
        if (!isConnected) coordinator.onDisconnected();
        if (fallbackTimer != null) {
            fallbackTimer.cancel(false);
            fallbackTimer = null;
        }
        if (!isConnected && active == t && t.snapshot() != null) {
            fallbackTimer = loop.schedule(() -> guard(() -> {
                if (active == t && !connected) {
                    fallbackToLocal(t, t.snapshot(), Messages.OFFLINE_FALLBACK);
                }
            }), OFFLINE_FALLBACK_MS, TimeUnit.MILLISECONDS);
        }
    }

    /** 降级到本地私人房间，保留当前曲目、进度、队列与单曲循环。 */
    private void fallbackToLocal(OnlineRoomTransport source, RoomSnapshot last, String message) {
        // 异步降级时 online 可能已清空或指向另一台同步服，必须使用快照所属连接的时钟。
        RoomTransport.InitialState initial = RoomTransport.InitialState.from(last, source.serverNowMs());
        active = local;
        if (initial != null) {
            local.seed(initial);
        } else {
            local.reset();
            RoomSnapshot s = local.snapshot();
            setSnapshot(s);
            coordinator.apply(s);
        }
        if (message != null) notices.accept(message);
    }

    private void setSnapshot(RoomSnapshot s) {
        snapshot.set(s);
        for (Consumer<RoomSnapshot> l : snapshotListeners) guard(() -> l.accept(s));
    }

    /**
     * 只读快照监听：每次房间快照更新后在房间事件线程（{@code yuisync-room}）上回调，不得阻塞；
     * 玩家主动离开房间时先回调一次 {@code null}。
     * 用于私人漫游等需要在界面关闭时仍跟随房间状态的后台逻辑。
     */
    public void addSnapshotListener(Consumer<RoomSnapshot> listener) {
        snapshotListeners.add(listener);
    }

    public void removeSnapshotListener(Consumer<RoomSnapshot> listener) {
        snapshotListeners.remove(listener);
    }

    // ======================= 查询 =======================

    public RoomSnapshot snapshot() {
        return snapshot.get();
    }

    public RoomTransport activeTransport() {
        return active;
    }

    public boolean inOnlineRoom() {
        return active != local;
    }

    /** 期望进度（房间时间轴 + 已校准时钟）。 */
    public double expectedPositionMs() {
        return coordinator.expectedMs();
    }

    /** 当前曲目在本机的共享音源状态。 */
    public StreamShareStatus streamShareStatus() {
        return coordinator.shareStatus();
    }

    public long softResyncs() {
        return coordinator.softResyncs();
    }

    public long hardResyncs() {
        return coordinator.hardResyncs();
    }

    // ======================= 操作 =======================

    private CompletableFuture<RoomSnapshot> enterOnline(
            Function<OnlineRoomTransport, CompletableFuture<RoomSnapshot>> request) {
        return enterOnline(request, null);
    }

    private synchronized CompletableFuture<RoomSnapshot> enterOnline(
            Function<OnlineRoomTransport, CompletableFuture<RoomSnapshot>> request,
            Function<OnlineRoomTransport, CompletableFuture<RoomSnapshot>> fallback) {
        OnlineRoomTransport t = online;
        if (t == null) return CompletableFuture.failedFuture(new SyncException("OFFLINE", "请先用 /yuisync connect 连接同步服"));
        var first = request.apply(t);
        joining.set(first);
        var entry = fallback == null ? first : first.exceptionallyCompose(e -> {
            if (!SyncException.hasCode(e, "ROOM_NOT_FOUND")) return CompletableFuture.failedFuture(e);
            // 与离房、切服和新入房共用入队锁；绝不拿新连接重试旧服务器的 ID 或房间码。
            synchronized (this) {
                if (online != t || joining.get() != first) {
                    return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "入房请求已失效"));
                }
                return fallback.apply(t);
            }
        });
        var result = entry.thenApplyAsync(room -> {
            if (online != t) throw new SyncException("STALE_STATE", "同步服已变化");
            // 完整快照已由 sink 排在此回调之前，不能在此重放已撤销的入房。
            return room;
        }, loop);
        result.whenComplete((s, e) -> joining.compareAndSet(first, null));
        return result;
    }

    /** 创建在线房间（服务端默认 FRIENDS 可见性）。 */
    public CompletableFuture<RoomSnapshot> createRoom(String name) {
        return createRoom(name, null);
    }

    /**
     * 创建在线房间；若本地私人房间正在播放，则携带当前曲目 / 进度 / 队列无缝升级。
     *
     * @param visibility {@code FRIENDS} / {@code PUBLIC}，null 用服务端默认（FRIENDS）
     */
    public CompletableFuture<RoomSnapshot> createRoom(String name, String visibility) {
        return enterOnline(t -> t.create(name, visibility, active == local ? local.exportInitial() : null));
    }

    public CompletableFuture<RoomSnapshot> joinRoom(String code) {
        return enterOnline(t -> t.join(code));
    }

    /** 按 roomId 加入（接受房间邀请）。 */
    public CompletableFuture<RoomSnapshot> joinRoomById(String roomId) {
        return enterOnline(t -> t.joinById(roomId));
    }

    public CompletableFuture<RoomSnapshot> joinRoomWithFallback(String roomId, String roomCode, boolean codeFirst) {
        return codeFirst ? enterOnline(t -> t.join(roomCode), t -> t.joinById(roomId))
                : enterOnline(t -> t.joinById(roomId), t -> t.join(roomCode));
    }

    private void switchToOnline(OnlineRoomTransport t, RoomSnapshot s) {
        synchronized (this) {
            if (online != t || withdrawing != null) return;
            active = t;
            local.reset();
        }
        if (fallbackTimer != null) {
            fallbackTimer.cancel(false);
            fallbackTimer = null;
        }
        setSnapshot(s);
        coordinator.apply(s);
    }

    public synchronized CompletableFuture<Void> leaveRoom() {
        var target = online;
        boolean pending = joining.getAndSet(null) != null;
        if (active == local && pending && target != null) {
            // 立即离开当前私人房间。即便入房失败、在线端仅回 NOT_IN_ROOM，也有且只有一次离房边界。
            local.leave();
            var sent = target.leave();
            withdrawing = sent;
            return sent.whenCompleteAsync((v, error) -> {
                synchronized (this) {
                    if (withdrawing != sent) return;
                    withdrawing = null;
                }
                // 离房本身失败时，若服务端实际已接纳入房，重新跟随权威状态。
                RoomSnapshot room = target.snapshot();
                if (error != null && room != null) switchToOnline(target, room);
            }, loop).copy();
        }
        // sink 在 leave 完成前入队；这里只等待事件循环追上，不能再次清空其后已经点入的歌。
        return active.leave().thenApplyAsync(v -> v, loop);
    }

    /** 房主修改在线房间设置（本地私人房间不支持）。null 项不改。 */
    public CompletableFuture<Void> updateSettings(String name, String visibility, RoomPermissions.Patch permissions) {
        RoomTransport t = active;
        if (!(t instanceof OnlineRoomTransport o)) {
            return CompletableFuture.failedFuture(new SyncException("NOT_IN_ROOM", "私人房间没有可修改的在线设置"));
        }
        return o.updateSettings(name, visibility, permissions);
    }

    public CompletableFuture<Void> queueAdd(TrackRef track) {
        return active.queueAdd(track);
    }

    public CompletableFuture<BatchAddResult> queueAddBatch(List<TrackRef> tracks) {
        return active.queueAddBatch(tracks);
    }

    /** 只往 {@code expectedRoomId} 房间批量点歌（房间已变化则 STALE_STATE 失败）。 */
    public CompletableFuture<BatchAddResult> queueAddBatch(List<TrackRef> tracks, String expectedRoomId) {
        return active.queueAddBatch(tracks, expectedRoomId);
    }

    /** 私人漫游自动续歌，不重置连续不可播护栏。 */
    public CompletableFuture<BatchAddResult> refillQueue(List<TrackRef> tracks, RoomSnapshot origin) {
        RoomTransport target = active;
        if (origin.local() != (target == local)) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "房间已变化，未加入歌曲"));
        }
        return target == local ? local.refillQueue(tracks, origin) : target.queueAddBatch(tracks, origin.roomId(), true);
    }

    public CompletableFuture<Void> queueRemove(String itemId) {
        return active.queueRemove(itemId);
    }

    /** 置顶待播歌曲（见 {@link RoomTransport#queuePin}）。 */
    public CompletableFuture<Void> queuePin(String itemId, String expectedRoomId) {
        return active.queuePin(itemId, expectedRoomId);
    }

    /** 开关单曲循环（见 {@link RoomTransport#setSingleLoop}）。 */
    public CompletableFuture<Void> setSingleLoop(boolean enabled, String expectedRoomId, String expectedItemId) {
        return active.setSingleLoop(enabled, expectedRoomId, expectedItemId);
    }

    public CompletableFuture<Void> play() {
        return active.play();
    }

    public CompletableFuture<Void> pause() {
        return active.pause();
    }

    public CompletableFuture<Void> seek(long positionMs) {
        return active.seek(positionMs);
    }

    public CompletableFuture<Void> skip() {
        return active.skip();
    }

    /** 乐观并发切歌（见 {@link RoomTransport#skip(String, long)}）。 */
    public CompletableFuture<Void> skip(String expectedRoomId, long expectedStateVersion) {
        return active.skip(expectedRoomId, expectedStateVersion);
    }

    /** 投票切当前曲目（见 {@link RoomTransport#voteSkip()}）。 */
    public CompletableFuture<VoteSkipResult> voteSkip() {
        return active.voteSkip();
    }

    @Override
    public void close() {
        loop.shutdown();
        coordinator.close();
    }
}
