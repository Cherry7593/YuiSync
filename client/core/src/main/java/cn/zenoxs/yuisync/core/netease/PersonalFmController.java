package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.BatchAddException;
import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.RoomController;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.ui.RoomView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 私人漫游：绑定开启时所在的房间，待播队列见底（≤ 1 首）时自动拉取网易云私人 FM 推荐并批量补队，
 * 界面关闭后照常续歌。切房 / 退房静默停机，失去点歌权限或连续拉取失败自动停机。
 * <p>
 * 纯 Java、依赖全部可注入（拉歌 / 垃圾桶、房间操作、后台执行器、时钟），方便单元测试。线程安全：
 * 状态在本对象锁内修改，网络调用在后台执行器上运行，提示在锁外发出。
 */
public final class PersonalFmController {
    private static final Logger LOG = Logger.getLogger("YuiSync/PersonalFm");
    /** 单次补队最多加入的曲目数。 */
    public static final int REFILL_BATCH = 3;
    /** 近期已入队曲目的去重窗口。 */
    public static final int SEEN_WINDOW = 64;
    /** 连续失败达到该次数自动停机。 */
    public static final int MAX_FAILURES = 3;
    /** 两次自动补队之间的最小间隔（防抖）。 */
    public static final long REFILL_DEBOUNCE_MS = 1500;

    /** 推荐来源（生产实现见 {@link #of(NeteaseClient)}）；均为阻塞调用，只在后台执行器上调用。 */
    public interface FmSource {
        List<NeteaseTrack> fetch() throws Exception;

        void trash(long songId) throws Exception;
    }

    /** 房间操作（生产实现转发给当前房间控制器）。 */
    public interface RoomOps {
        /** 只往发起拉取时的房间补歌；切房或私人房间已重置时以 STALE_STATE 失败。 */
        CompletableFuture<BatchAddResult> addTracks(RoomSnapshot origin, List<TrackRef> tracks);

        /** 乐观并发切歌：已不在该房间或时间轴版本已变化须以 STALE_STATE 失败。 */
        CompletableFuture<Void> skip(String roomId, long expectedStateVersion);

        static RoomOps forRooms(RoomController rooms) {
            return new RoomOps() {
                @Override
                public CompletableFuture<BatchAddResult> addTracks(RoomSnapshot origin, List<TrackRef> tracks) {
                    return rooms.refillQueue(tracks, origin);
                }

                @Override
                public CompletableFuture<Void> skip(String roomId, long expectedStateVersion) {
                    return rooms.skip(roomId, expectedStateVersion);
                }
            };
        }
    }

    public static FmSource of(NeteaseClient client) {
        return new FmSource() {
            @Override
            public List<NeteaseTrack> fetch() throws Exception {
                return client.personalFm();
            }

            @Override
            public void trash(long songId) throws Exception {
                client.fmTrash(songId);
            }
        };
    }

    private final FmSource source;
    private final RoomOps room;
    private final Executor background;
    private final Consumer<String> notices;
    private final LongSupplier clock;

    private boolean active;
    private String boundRoomId;
    private boolean loading;
    private boolean refreshing;
    private List<NeteaseTrack> candidates = List.of();
    private final LinkedHashSet<String> seenTrackIds = new LinkedHashSet<>();
    private int consecutiveFailures;
    private long generation;
    private long lastFillMs = Long.MIN_VALUE / 2;
    private RoomSnapshot lastSnap;

    public PersonalFmController(FmSource source, RoomOps room, Executor background, Consumer<String> notices,
                                LongSupplier clock) {
        this.source = source;
        this.room = room;
        this.background = background;
        this.notices = notices;
        this.clock = clock;
    }

    // ======================= 查询 =======================

    public synchronized boolean active() {
        return active;
    }

    public synchronized String boundRoomId() {
        return boundRoomId;
    }

    /** 正在拉取推荐（自动补队或「换一批」）。 */
    public synchronized boolean loading() {
        return loading || refreshing;
    }

    /** 最近拉到的推荐曲目（界面展示用）。 */
    public synchronized List<NeteaseTrack> candidates() {
        return candidates;
    }

    public synchronized int consecutiveFailures() {
        return consecutiveFailures;
    }

    synchronized Set<String> seenTrackIds() {
        return Set.copyOf(seenTrackIds);
    }

    // ======================= 开关 =======================

    /** 在当前房间开启私人漫游并立即补一批；无点歌权限时提示并返回 false。 */
    public boolean start(RoomSnapshot snap, String selfUuid) {
        long gen;
        synchronized (this) {
            if (snap == null || snap.isOfficial() || !RoomView.canQueue(snap, selfUuid)) {
                deactivate();
                gen = -1;
            } else {
                deactivate();
                active = true;
                boundRoomId = snap.roomId();
                consecutiveFailures = 0;
                lastSnap = snap;
                gen = generation;
            }
        }
        if (gen < 0) {
            notices.accept(snap != null && snap.isOfficial() ? Messages.FM_DISABLED_OFFICIAL : Messages.FM_STOPPED_NO_PERM);
            return false;
        }
        notices.accept(Messages.FM_STARTED);
        refill(gen);
        return true;
    }

    /** 停止漫游（不清空房间已有队列）。 */
    public void stop() {
        synchronized (this) {
            deactivate();
        }
        notices.accept(Messages.FM_STOPPED);
    }

    private void deactivate() {
        active = false;
        boundRoomId = null;
        loading = false;
        lastSnap = null;
        generation++;
    }

    // ======================= 房间跟随 =======================

    /** 每次房间快照更新时调用（任意线程，不阻塞）：切房 / 退房静默停机、失权停机、队列见底自动补歌。 */
    public void onRoomSnapshot(RoomSnapshot snap, String selfUuid) {
        String stopMessage = null;
        long gen = -1;
        synchronized (this) {
            if (!active) return;
            if (snap != null && snap.isOfficial()) {
                deactivate();
                stopMessage = Messages.FM_DISABLED_OFFICIAL;
            } else if (snap == null || !boundRoomId.equals(snap.roomId())) {
                deactivate();
                return;
            } else if (!RoomView.canQueue(snap, selfUuid)) {
                deactivate();
                stopMessage = Messages.FM_STOPPED_NO_PERM;
            } else {
                lastSnap = snap;
                if (!loading && snap.queue().size() <= 1 && clock.getAsLong() - lastFillMs >= REFILL_DEBOUNCE_MS) {
                    gen = generation;
                }
            }
        }
        if (stopMessage != null) notices.accept(stopMessage);
        else if (gen >= 0) refill(gen);
    }

    private void refill(long gen) {
        RoomSnapshot origin;
        synchronized (this) {
            if (gen != generation || !active || loading) return;
            loading = true;
            lastFillMs = clock.getAsLong();
            origin = lastSnap;
        }
        background.execute(() -> {
            List<NeteaseTrack> got;
            try {
                got = source.fetch();
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                LOG.log(Level.FINE, "拉取私人漫游推荐失败", e);
                onFailure(gen);
                return;
            }
            List<TrackRef> picks;
            synchronized (this) {
                if (gen != generation) return;
                if (!got.isEmpty()) candidates = List.copyOf(got);
                picks = pick(got, lastSnap);
                if (picks.isEmpty()) {
                    // 推荐都是近期播过的：本轮正常结束，不算失败。
                    consecutiveFailures = 0;
                    loading = false;
                    lastFillMs = clock.getAsLong();
                    return;
                }
            }
            CompletableFuture<BatchAddResult> f;
            try {
                f = room.addTracks(origin, picks);
            } catch (RuntimeException e) {
                f = CompletableFuture.failedFuture(e);
            }
            f.whenComplete((r, e) -> {
                if (e != null) {
                    // 中途失败前已确认加入的前缀同样记入去重窗口，避免播完后被重复补入。
                    BatchAddResult partial = partialOf(e);
                    if (partial != null) {
                        synchronized (this) {
                            for (int i = 0; i < Math.min(partial.addedCount(), picks.size()); i++) remember(picks.get(i).trackId());
                        }
                    }
                }
                boolean full = SyncException.hasCode(e, "QUEUE_FULL") || SyncException.hasCode(e, BatchAddResult.MEMBER_QUEUE_LIMIT);
                boolean moved = e != null && SyncException.hasCode(e, "STALE_STATE");
                if (e == null || full || moved) {
                    synchronized (this) {
                        if (gen != generation) return;
                        loading = false;
                        lastFillMs = clock.getAsLong();
                        if (e == null) {
                            // 只把真正入队的前缀记入去重窗口；队列已满 / 切房时不记，容量恢复后仍可补。
                            consecutiveFailures = 0;
                            for (int i = 0; i < Math.min(r.addedCount(), picks.size()); i++) remember(picks.get(i).trackId());
                        }
                    }
                    // 队列已满不算失败（等队列消耗后再补）；房间已变化由快照跟随停机。
                    return;
                }
                LOG.log(Level.FINE, "私人漫游补队失败", e);
                onFailure(gen);
            });
        });
    }

    private static BatchAddResult partialOf(Throwable e) {
        Throwable c = e;
        while (c != null) {
            if (c instanceof BatchAddException be) return be.partial();
            if (c.getCause() == c) break;
            c = c.getCause();
        }
        return null;
    }

    private void onFailure(long gen) {
        boolean stopped = false;
        synchronized (this) {
            if (gen != generation) return;
            loading = false;
            lastFillMs = clock.getAsLong();
            if (++consecutiveFailures >= MAX_FAILURES) {
                deactivate();
                stopped = true;
            }
        }
        if (stopped) notices.accept(Messages.FM_STOPPED_ERROR);
    }

    /** 过滤掉当前在播、已在队列与近期已入队的曲目，最多取 {@value #REFILL_BATCH} 首。 */
    private List<TrackRef> pick(List<NeteaseTrack> got, RoomSnapshot snap) {
        Set<String> exclude = new HashSet<>(seenTrackIds);
        if (snap != null) {
            QueueItem cur = snap.currentItem();
            if (cur != null && NeteaseTrack.SOURCE.equals(cur.track().source())) exclude.add(cur.track().trackId());
            for (QueueItem q : snap.queue()) {
                if (NeteaseTrack.SOURCE.equals(q.track().source())) exclude.add(q.track().trackId());
            }
        }
        List<TrackRef> out = new ArrayList<>();
        for (NeteaseTrack t : got) {
            if (out.size() >= REFILL_BATCH) break;
            if (exclude.add(t.ref().trackId())) out.add(t.ref());
        }
        return out;
    }

    private void remember(String trackId) {
        seenTrackIds.remove(trackId);
        seenTrackIds.add(trackId);
        Iterator<String> it = seenTrackIds.iterator();
        while (seenTrackIds.size() > SEEN_WINDOW && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    // ======================= 换一批 / 不喜欢 =======================

    /**
     * 「换一批」：后台拉取新的推荐替换候选列表（不自动入队）。
     *
     * @return 新拉到的推荐（拉空 / 失败为空列表，已提示玩家）
     */
    public CompletableFuture<List<NeteaseTrack>> refreshCandidates() {
        CompletableFuture<List<NeteaseTrack>> out = new CompletableFuture<>();
        synchronized (this) {
            if (refreshing) {
                out.complete(List.of());
                return out;
            }
            refreshing = true;
        }
        background.execute(() -> {
            List<NeteaseTrack> got;
            try {
                got = source.fetch();
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                synchronized (this) {
                    refreshing = false;
                }
                notices.accept(SyncException.describe(e));
                out.complete(List.of());
                return;
            }
            synchronized (this) {
                refreshing = false;
                if (!got.isEmpty()) candidates = List.copyOf(got);
            }
            if (got.isEmpty()) notices.accept(Messages.FM_EMPTY);
            out.complete(List.copyOf(got));
        });
        return out;
    }

    /**
     * 「不喜欢」：当前在播的网易云曲目先切到下一首（遵循房间控播权限，无权限时按房间原有错误提示返回，不上报），
     * 切歌成功后在后台上报垃圾桶。切歌核对所传快照（应是玩家点击时界面显示的那份）的房间与时间轴版本：
     * 若已切房或别人已先切歌 / 暂停，则静默放弃，绝不多跳一首、也不误报。
     * 当前没有网易云曲目时返回 false。
     */
    public boolean trashCurrent(RoomSnapshot snap) {
        QueueItem cur = snap == null ? null : snap.currentItem();
        if (cur == null || !NeteaseTrack.SOURCE.equals(cur.track().source())) return false;
        long songId;
        try {
            songId = Long.parseLong(cur.track().trackId());
        } catch (NumberFormatException e) {
            return false;
        }
        CompletableFuture<Void> f;
        try {
            f = room.skip(snap.roomId(), snap.timeline().stateVersion());
        } catch (RuntimeException e) {
            f = CompletableFuture.failedFuture(e);
        }
        f.whenComplete((v, e) -> {
            if (e != null) {
                if (!SyncException.hasCode(e, "STALE_STATE")) notices.accept(SyncException.describe(e));
                return;
            }
            synchronized (this) {
                remember(cur.track().trackId());
            }
            background.execute(() -> {
                try {
                    source.trash(songId);
                } catch (Exception ex) {
                    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                    LOG.log(Level.FINE, "上报不喜欢失败", ex);
                }
            });
            notices.accept(Messages.FM_TRASHED);
        });
        return true;
    }
}
