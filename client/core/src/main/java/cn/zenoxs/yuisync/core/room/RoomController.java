package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.QueueItem;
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
    /** ROOM_JOIN 已发送、尚未切换快照时，离开也必须排在同一连接的入房请求之后。 */
    private final AtomicReference<CompletableFuture<RoomSnapshot>> joiningById = new AtomicReference<>();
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
        this.local = new LocalRoomTransport(time, loop, selfName);
        this.active = local;
        this.coordinator = new PlaybackCoordinator(engine, source, () -> active, notices);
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
    public void detachOnline(boolean notify) {
        OnlineRoomTransport t = online;
        online = null;
        joiningById.set(null);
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
            if (active == t) fallbackToLocal(t.snapshot(), notify ? Messages.LEFT_ROOM : null);
        });
    }

    /** 本机权益变化（如刚登录网易云）后重试当前曲目。 */
    public void retryCurrentTrack() {
        post(coordinator::retryCurrent);
    }

    /** 绑定在线适配层（连接同步服后调用一次）。 */
    public void attachOnline(OnlineRoomTransport t) {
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
                    fallbackToLocal(last, Messages.OFFLINE_FALLBACK);
                });
            }

            @Override
            public void connectionChanged(boolean isConnected) {
                post(() -> onConnectionChanged(t, isConnected));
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
            if (s != null && from == online && active == local && from instanceof OnlineRoomTransport t) switchToOnline(t);
            return;
        }
        RoomSnapshot effective = s != null ? s : (from == local ? local.snapshot() : null);
        if (effective == null) {
            // 主动离开在线房间：回到闲置私人房间。
            active = local;
            local.reset();
            effective = local.snapshot();
        }
        setSnapshot(effective);
        coordinator.apply(effective);
    }

    private void onConnectionChanged(OnlineRoomTransport t, boolean isConnected) {
        connected = isConnected;
        if (fallbackTimer != null) {
            fallbackTimer.cancel(false);
            fallbackTimer = null;
        }
        if (!isConnected && active == t && t.snapshot() != null) {
            fallbackTimer = loop.schedule(() -> guard(() -> {
                if (active == t && !connected) {
                    fallbackToLocal(t.snapshot(), Messages.OFFLINE_FALLBACK);
                }
            }), OFFLINE_FALLBACK_MS, TimeUnit.MILLISECONDS);
        }
    }

    /** 降级到本地私人房间，保留当前曲目、进度、队列与单曲循环。 */
    private void fallbackToLocal(RoomSnapshot last, String message) {
        active = local;
        if (last != null && last.timeline().currentItem() != null && last.timeline().status() != PlaybackStatus.STOPPED) {
            double pos = last.timeline().positionAt(online != null ? online.serverNowMs() : 0);
            local.seed(new RoomTransport.InitialState(last.timeline().currentItem().track(), (long) pos,
                    last.timeline().status(), last.queue().stream().map(QueueItem::track).toList(),
                    last.timeline().singleLoop()));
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

    public long softResyncs() {
        return coordinator.softResyncs();
    }

    public long hardResyncs() {
        return coordinator.hardResyncs();
    }

    // ======================= 操作 =======================

    private OnlineRoomTransport requireOnline() {
        OnlineRoomTransport t = online;
        if (t == null) throw new SyncException("OFFLINE", "请先用 /yuisync connect 连接同步服");
        return t;
    }

    private <T> CompletableFuture<T> onLoop(CompletableFuture<T> f, Runnable afterSuccess) {
        CompletableFuture<T> out = new CompletableFuture<>();
        f.whenComplete((v, e) -> {
            if (e != null) {
                out.completeExceptionally(e);
                return;
            }
            post(() -> {
                afterSuccess.run();
                out.complete(v);
            });
        });
        return out;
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
        OnlineRoomTransport t;
        try {
            t = requireOnline();
        } catch (SyncException e) {
            return CompletableFuture.failedFuture(e);
        }
        RoomTransport.InitialState init = active == local ? local.exportInitial() : null;
        return onLoop(t.create(name, visibility, init), () -> switchToOnline(t));
    }

    public CompletableFuture<RoomSnapshot> joinRoom(String code) {
        OnlineRoomTransport t;
        try {
            t = requireOnline();
        } catch (SyncException e) {
            return CompletableFuture.failedFuture(e);
        }
        return onLoop(t.join(code), () -> switchToOnline(t));
    }

    /** 按 roomId 加入（接受房间邀请）。 */
    public CompletableFuture<RoomSnapshot> joinRoomById(String roomId) {
        OnlineRoomTransport t;
        try {
            t = requireOnline();
        } catch (SyncException e) {
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<RoomSnapshot> joining = onLoop(t.joinById(roomId), () -> switchToOnline(t));
        joiningById.set(joining);
        joining.whenComplete((s, e) -> joiningById.compareAndSet(joining, null));
        return joining;
    }

    private void switchToOnline(OnlineRoomTransport t) {
        if (online != t) return; // 已切服：忽略旧连接迟到的入房回调。
        if (fallbackTimer != null) {
            fallbackTimer.cancel(false);
            fallbackTimer = null;
        }
        active = t;
        local.reset();
        RoomSnapshot s = t.snapshot();
        if (s != null) {
            setSnapshot(s);
            coordinator.apply(s);
        }
    }

    public CompletableFuture<Void> leaveRoom() {
        OnlineRoomTransport target = online;
        RoomTransport t = target != null && joiningById.get() != null ? target : active;
        return onLoop(t.leave(), () -> {
            active = local;
            local.reset();
            // 主动离开：先通知监听方「已离开」（私人房间离开前后 roomId 都是 local，靠这个信号失效绑定）。
            for (Consumer<RoomSnapshot> l : snapshotListeners) guard(() -> l.accept(null));
            RoomSnapshot s = local.snapshot();
            setSnapshot(s);
            coordinator.apply(s);
        });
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
    public CompletableFuture<BatchAddResult> refillQueue(List<TrackRef> tracks, String expectedRoomId) {
        return active.queueAddBatch(tracks, expectedRoomId, true);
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
        loop.shutdownNow();
    }
}
