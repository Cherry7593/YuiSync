package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.ShareableStream;
import cn.zenoxs.yuisync.core.audio.SharedStreamException;
import cn.zenoxs.yuisync.core.audio.SharedStreamSource;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.NeteaseTrack;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 同房限时共享音源的客户端状态机（接收与提供两侧，docs/PROTOCOL.md §4.8），状态严格绑定当前 {@code roomId + itemId}。
 * 只在房间事件线程上调用；自己不操作引擎，由 {@link PlaybackCoordinator} 按返回值重新加载。
 */
final class StreamShareController implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("YuiSync/Share");
    /** 直链接连失效时最多重取的次数。 */
    static final int MAX_RETRIES = 2;
    /** 用该直链实际播放（不含暂停与缓冲）这么久才失效视为正常过期，重新计数。 */
    private static final long HEALTHY_NANOS = 60_000_000_000L;
    /** 正在询问成员：服务端每人最多等 5 秒。超时先提示，之后到达的直链仍会采用。 */
    private static final long ASKING_NANOS = 6_000_000_000L;
    /** 暂时无人可提供：起播时有权限的成员往往还在缓冲，稍等再提示。 */
    private static final long NOBODY_NANOS = 2_000_000_000L;

    enum Next {
        /** 共享流程不适用，沿用原有提示。 */
        NOTIFY,
        /** 共享流程接管，稍后由本类提示。 */
        WAIT,
        /** 已有尚未试过的直链，重新加载当前曲目。 */
        RELOAD
    }

    private final SharedStreamSource source;
    private final AudioEngine engine;
    private final Supplier<RoomTransport> transport;
    private final Consumer<String> notices;
    /** 提示原有的「需要 VIP」文案（与协调器共用每首一次的去重）。 */
    private final Runnable vipNotice;
    private final Executor loop;
    /** 解析可分享地址要访问网易云接口，不能占用房间线程。 */
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yuisync-share");
        t.setDaemon(true);
        return t;
    });

    /** 单调时钟（纳秒），测试可替换。 */
    LongSupplier clock = System::nanoTime;
    private RoomSnapshot room;
    /** 重连后没能恢复房间，在拿到完整快照前停用。 */
    private boolean suspended;
    /** {@code roomId/itemId}；当前房间或曲目不适用共享时为 null。 */
    private String current;
    private int failures;
    private boolean granted;
    /** 当前直链累计实际播放时长；{@code audibleSince} 为本段起点，null 表示此刻没有在播。 */
    private long playedNanos;
    private Long audibleSince;
    /** 有未兑现的请求：一次请求只采用一条直链，本机可播或确认无版权后即失效；仅等待超时仍允许迟到。 */
    private boolean requested;
    /** 切歌、离房、可见性变化或断线后递增，作废在途的提供者解析。 */
    private long epoch;
    /** 在途请求；对象身份区分新旧。 */
    private Object pending;
    private long deadline;
    private final Set<String> noticed = new HashSet<>();
    private volatile StreamShareStatus status = StreamShareStatus.NONE;

    StreamShareController(SharedStreamSource source, AudioEngine engine, Supplier<RoomTransport> transport,
                          Consumer<String> notices, Runnable vipNotice, Executor loop) {
        this.source = source;
        this.engine = engine;
        this.transport = transport;
        this.notices = notices;
        this.vipNotice = vipNotice;
        this.loop = loop;
    }

    StreamShareStatus status() {
        return status;
    }

    /** 当前适用共享的 {@code roomId/itemId}，不适用为 null。 */
    String scope() {
        return current;
    }

    private String scopeOf(RoomSnapshot s) {
        if (suspended || s == null || !s.streamShare() || s.currentItem() == null || s.timeline().status() == PlaybackStatus.STOPPED
                || !NeteaseTrack.SOURCE.equals(s.currentItem().track().source())) return null;
        return s.roomId() + "/" + s.currentItem().itemId();
    }

    /** 切歌、停播、离房、转公开房时立即清空直链。返回 true 表示引擎可能仍在播放它，必须重新加载。 */
    boolean onSnapshot(RoomSnapshot s) {
        room = s;
        String next = scopeOf(s);
        if (Objects.equals(current, next)) return false;
        current = next;
        granted = false;
        endEpoch();
        retry();
        resetPlayed();
        return source.clear();
    }

    private void resetPlayed() {
        playedNanos = 0;
        audibleSince = null;
    }

    private void stopPlayedClock() {
        if (audibleSince != null) playedNanos += clock.getAsLong() - audibleSince;
        audibleSince = null;
    }

    /** 本机权益变化后重新开始计数与提示。 */
    void retry() {
        failures = 0;
        status = StreamShareStatus.NONE;
        noticed.clear();
    }

    private void endEpoch() {
        epoch++;
        requested = false;
        pending = null;
    }

    /** 断线：未完成的请求与应答全部作废；已拿到的直链在宽限期内继续有效。 */
    void onDisconnected() {
        endEpoch();
    }

    /**
     * 重连后没能恢复房间：无法确认直链是否已被撤销，收发两侧都停用，直到 {@link #onRoomConfirmed()}。
     * 返回 true 表示必须重新加载。
     */
    boolean onResumeFailed() {
        suspended = true;
        return onSnapshot(room);
    }

    /** 收到服务端完整房间快照（随后即 {@link #onSnapshot}），可以重新启用。 */
    void onRoomConfirmed() {
        suspended = false;
    }

    /** 上报缓冲后服务端不再保留等待记录，仍缺 VIP 时须重新请求。 */
    void onBuffering() {
        pending = null;
        stopPlayedClock();
    }

    /** 本机失败原因与 VIP 无关（无版权、格式或网络错误）：共享不适用，退回原有提示。 */
    void onOtherFailure() {
        pending = null;
        requested = false;
        status = StreamShareStatus.NONE;
        stopPlayedClock();
    }

    /** 本机已能播放该曲目（{@code audible} 为 false 表示暂停中）；返回是否正通过共享音源。 */
    boolean onPlayable(TrackRef track, boolean audible) {
        boolean shared = current != null && source.playing(track);
        status = shared ? StreamShareStatus.PLAYING : StreamShareStatus.NONE;
        pending = null;
        requested = false;
        if (!shared || !audible) stopPlayedClock();
        else if (audibleSince == null) audibleSince = clock.getAsLong();
        if (shared) noticeOnce(Messages.STREAM_SHARED);
        return shared;
    }

    /** 本机缺 VIP（或共享直链刚失效）；健康状态须已先行上报，服务端据此判断资格。 */
    Next onVipUnavailable(Throwable error) {
        stopPlayedClock();
        if (current == null) return Next.NOTIFY;
        String failed = error instanceof SharedStreamException x ? x.shareId() : null;
        String held = source.shareId();
        if (held != null && !held.equals(failed)) return Next.RELOAD;
        if (held != null) {
            source.clear();
            failures = playedNanos > HEALTHY_NANOS ? 1 : failures + 1;
            resetPlayed();
        }
        if (failures > MAX_RETRIES) settle();
        else if (pending == null) request(held);
        return Next.WAIT;
    }

    private void request(String staleShareId) {
        Object mine = new Object();
        pending = mine;
        requested = true;
        deadline = clock.getAsLong() + ASKING_NANOS;
        transport.get().requestStreamShare(room.roomId(), room.currentItem().itemId(), staleShareId)
                .whenCompleteAsync((asking, e) -> {
                    if (pending != mine) return;
                    // 旧服务端、限流等拒绝：安静退回静音同步。
                    if (e != null) settle();
                    else if (!asking) deadline = clock.getAsLong() + NOBODY_NANOS;
                }, loop);
    }

    /** 周期检查：久等不到直链时补上提示。 */
    void tick() {
        if (pending != null && clock.getAsLong() - deadline >= 0) settle();
    }

    private void settle() {
        pending = null;
        if (granted) {
            status = StreamShareStatus.FAILED;
            noticeOnce(Messages.STREAM_SHARE_LOST);
        } else {
            vipNotice.run();
        }
    }

    private void noticeOnce(String message) {
        if (noticed.add(message)) notices.accept(message);
    }

    /** 收到共享直链。返回 true 表示应立即重新加载当前曲目。 */
    boolean onGranted(String itemId, String shareId, String url, long expiresInMs) {
        if (!isCurrent(itemId) || !requested) return false;
        PlaybackState st = engine.state();
        // 本机已经能播（例如刚登录 VIP）时不用别人的直链。
        if (st == PlaybackState.PLAYING || st == PlaybackState.PAUSED) return false;
        if (!source.grant(room.currentItem().track(), shareId, url, expiresInMs)) return false;
        granted = true;
        requested = false;
        pending = null;
        resetPlayed();
        // 缓冲中：本机解析若因缺 VIP 失败会直接采用它，不打断本机尝试。
        return st != PlaybackState.BUFFERING;
    }

    /** 直链被撤销。返回 true 表示引擎正在播放它，必须重新加载。 */
    boolean onRevoked(String shareId) {
        return shareId != null && shareId.equals(source.shareId()) && source.clear();
    }

    /** 服务端询问本机能否提供当前曲目的直链：只有以本机权限播放时才应答，失败静默。 */
    void onNeeded(String itemId, boolean refresh) {
        if (!canProvide(itemId)) return;
        TrackRef track = room.currentItem().track();
        long origin = epoch;
        try {
            io.execute(() -> {
                ShareableStream stream;
                try {
                    stream = source.shareable(track, refresh);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    // 只记类型：异常信息可能带地址。
                    LOG.log(Level.FINE, "解析可共享音源失败：{0}", e.getClass().getSimpleName());
                    return;
                }
                if (stream == null) return;
                loop.execute(() -> {
                    // 解析或排队期间可能已切歌 / 离房 / 转公开 / 断线 / 换账号。
                    if (origin != epoch || !canProvide(itemId) || !stream.valid().getAsBoolean()) return;
                    transport.get().offerStreamShare(room.roomId(), itemId, stream);
                });
            });
        } catch (RejectedExecutionException ignored) {
            // 已关闭
        }
    }

    private boolean isCurrent(String itemId) {
        return current != null && room.currentItem().itemId().equals(itemId);
    }

    private boolean canProvide(String itemId) {
        if (!isCurrent(itemId)) return false;
        TrackRef track = room.currentItem().track();
        TrackRef loaded = engine.track();
        PlaybackState st = engine.state();
        return (st == PlaybackState.PLAYING || st == PlaybackState.PAUSED || st == PlaybackState.BUFFERING)
                && loaded != null && loaded.key().equals(track.key()) && !source.playing(track);
    }

    @Override
    public void close() {
        source.close();
        io.shutdownNow();
    }
}
