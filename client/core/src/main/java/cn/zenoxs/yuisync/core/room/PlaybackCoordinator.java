package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.AudioEngine;
import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.audio.DriftController;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.SharedStreamException;
import cn.zenoxs.yuisync.core.audio.SharedStreamSource;
import cn.zenoxs.yuisync.core.model.PlaybackHealth;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.TrackRef;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * 把房间权威时间轴映射到本机 {@link AudioEngine}：切歌 / Seek / 暂停恢复时立即对齐，周期性用 {@link DriftController}
 * 做分级漂移校准，并把本机播放状态以 {@code MEMBER_HEALTH_REPORT} 上报（仅变化时）。
 * 只在房间事件线程（{@code yuisync-room}）上调用。
 */
final class PlaybackCoordinator {
    /** 曲尾这段时间内不再校准，交给真 EOF / 服务端自然推进。 */
    private static final double TAIL_GUARD_MS = 500;
    private static final long ERROR_RETRY_NANOS = 5_000_000_000L;
    /** 暂停态重定位不可闻且代价低：偏离暂停锚点超过该值就精确对齐（播放态沿用 80ms 容差）。 */
    private static final double PAUSED_ALIGN_MS = 20;

    private final AudioEngine engine;
    private final MusicSourceProvider source;
    private final Supplier<RoomTransport> transport;
    private final Consumer<String> notices;
    /** 同房共享音源；来源不支持时为 null。 */
    private final StreamShareController share;
    private final DriftController drift = new DriftController();
    /** 已提示过不可播 / 加载失败的曲目（每首只提示一次）。 */
    private String notifiedItem;
    /** 房间线程写、渲染线程（期望进度）读。 */
    private volatile RoomSnapshot applied;
    private long lastRetryNanos;
    private volatile double lastDeltaMs = Double.NaN;
    private volatile long softResyncs;
    private volatile long hardResyncs;

    PlaybackCoordinator(AudioEngine engine, MusicSourceProvider source, Supplier<RoomTransport> transport,
                        Consumer<String> notices) {
        this(engine, source, transport, notices, Runnable::run);
    }

    /** @param loop 房间事件线程，共享音源的异步结果回到这里处理 */
    PlaybackCoordinator(AudioEngine engine, MusicSourceProvider source, Supplier<RoomTransport> transport,
                        Consumer<String> notices, Executor loop) {
        this.engine = engine;
        this.source = source;
        this.transport = transport;
        this.notices = notices;
        this.share = source instanceof SharedStreamSource s
                ? new StreamShareController(s, engine, transport, notices, () -> noticeItem(Messages.UNAVAILABLE_VIP), loop)
                : null;
    }

    /** 仅测试用：替换共享流程的时钟。 */
    StreamShareController share() {
        return share;
    }

    StreamShareStatus shareStatus() {
        return share == null ? StreamShareStatus.NONE : share.status();
    }

    long softResyncs() {
        return softResyncs;
    }

    long hardResyncs() {
        return hardResyncs;
    }

    double lastDeltaMs() {
        return lastDeltaMs;
    }

    private DoubleSupplier expectedOf(PlaybackTimeline tl) {
        RoomTransport t = transport.get();
        return () -> tl.positionAt(t.serverNowMs());
    }

    /** 当前房间时间轴下的期望进度（毫秒），无曲目时 NaN。 */
    double expectedMs() {
        RoomSnapshot s = applied;
        if (s == null || s.timeline().currentItem() == null || s.timeline().status() == PlaybackStatus.STOPPED) return Double.NaN;
        return s.timeline().positionAt(transport.get().serverNowMs());
    }

    void apply(RoomSnapshot s) {
        RoomSnapshot prev = applied;
        applied = s;
        // 直链只属于原房间的原曲目：先清空再对齐，可能仍在用它播放时强制重新加载。
        String scope = share == null ? null : share.scope();
        boolean revoked = share != null && share.onSnapshot(s);
        boolean rescoped = share != null && !Objects.equals(scope, share.scope());
        PlaybackTimeline tl = s == null ? null : s.timeline();
        if (tl == null || tl.currentItem() == null || tl.status() == PlaybackStatus.STOPPED) {
            drift.reset();
            if (engine.track() != null) engine.stop();
            return;
        }
        // 按播放内容而非 stateVersion 判断：开关单曲循环会推进版本但播放未变，重新对齐会打断正在缓冲的音频。
        boolean changed = prev == null || !tl.samePlayback(prev.timeline())
                || !Objects.equals(prev.roomId(), s.roomId()) || prev.local() != s.local();
        if (!s.queue().isEmpty()) source.prefetch(s.queue().get(0).track());
        if (revoked) {
            drift.reset();
            reload();
        } else if (changed) {
            drift.reset();
            align(tl);
        } else if (!s.local() && (prev.timeline() != tl || rescoped)) {
            // 重连恢复完整快照时即使时间轴没变，也要重新确认当前曲目的健康状态；共享是否可用发生变化时同理。
            onEngineState(engine.state(), engine.track());
        }
    }

    /** 立即把本机播放对齐到时间轴（切歌 / Seek / 播放暂停 / 房间切换）。 */
    private void align(PlaybackTimeline tl) {
        TrackRef track = tl.currentItem().track();
        DoubleSupplier expected = expectedOf(tl);
        boolean playing = tl.status() == PlaybackStatus.PLAYING;
        TrackRef loaded = engine.track();
        PlaybackState st = engine.state();
        boolean sameTrack = loaded != null && loaded.key().equals(track.key());
        if (sameTrack && st == PlaybackState.UNAVAILABLE) {
            // 连续点到同一首时引擎不会再回调；复用不可播结果，但按新 itemId 处理。
            onEngineState(st, loaded);
            return;
        }
        boolean needLoad = !sameTrack
                || st == PlaybackState.IDLE || st == PlaybackState.ERROR || st == PlaybackState.BUFFERING;
        if (needLoad) {
            engine.load(track, expected, playing);
            return;
        }
        double delta = expected.getAsDouble() - engine.positionMs();
        double tolerance = playing ? DriftController.IGNORE_MS : PAUSED_ALIGN_MS;
        if (Math.abs(delta) > tolerance) {
            hardResyncs++;
            engine.load(track, expected, playing);
        } else {
            if (playing) engine.play(expected);
            else engine.pause();
            // 无缝切房 / 同曲续播可能不触发状态回调。
            onEngineState(st, loaded);
        }
    }

    /** 周期漂移校准（默认每 3 秒）。 */
    void checkDrift() {
        if (share != null) share.tick();
        RoomSnapshot s = applied;
        if (s == null) return;
        PlaybackTimeline tl = s.timeline();
        if (!tl.playing()) return;
        TrackRef track = tl.currentItem().track();
        DoubleSupplier expected = expectedOf(tl);
        double exp = expected.getAsDouble();
        PlaybackState st = engine.state();
        // 共享音源中途失效由共享流程受限重取，不走通用的定时重试。
        boolean failed = st == PlaybackState.ERROR && !(engine.lastError() instanceof SharedStreamException);
        if (failed || (st == PlaybackState.IDLE && engine.ended() && exp < track.durationMs() - 1500)) {
            long now = System.nanoTime();
            if (now - lastRetryNanos > ERROR_RETRY_NANOS) {
                lastRetryNanos = now;
                engine.load(track, expected, true);
            }
            return;
        }
        if (st != PlaybackState.PLAYING || engine.track() == null || !engine.track().key().equals(track.key())) return;
        if (exp > track.durationMs() - TAIL_GUARD_MS) return;
        DriftController.Decision d = drift.evaluate(exp, engine.positionMs());
        lastDeltaMs = d.deltaMs();
        switch (d.action()) {
            case SOFT_RESYNC -> {
                softResyncs++;
                engine.nudge(d.deltaMs());
            }
            case HARD_RESYNC -> {
                hardResyncs++;
                if (d.deltaMs() > -2000 && d.deltaMs() < 10_000) engine.nudge(d.deltaMs());
                else engine.load(track, expected, true);
            }
            default -> {
            }
        }
    }

    void onEngineState(PlaybackState st, TrackRef track) {
        RoomSnapshot s = applied;
        if (s == null || s.currentItem() == null || track == null || !track.key().equals(s.currentItem().track().key())) return;
        if (st != engine.state() || (s.local() && st == PlaybackState.PAUSED)) return;
        Throwable error = engine.lastError();
        boolean vip = error instanceof TrackUnavailableException t && t.reason() == TrackUnavailableException.Reason.VIP;
        // 共享音源播放中途断流：本机仍是缺 VIP，按此上报才能重新领取。
        boolean shareLost = st == PlaybackState.ERROR && error instanceof SharedStreamException;
        boolean shared = share != null && (st == PlaybackState.PLAYING || st == PlaybackState.PAUSED)
                && share.onPlayable(track, st == PlaybackState.PLAYING);
        if (share != null && st == PlaybackState.BUFFERING) share.onBuffering();
        if (share != null && !vip && (st == PlaybackState.UNAVAILABLE || st == PlaybackState.ERROR)) share.onOtherFailure();
        PlaybackHealth h = switch (st) {
            case BUFFERING -> PlaybackHealth.BUFFERING;
            case PLAYING, PAUSED -> PlaybackHealth.READY;
            case UNAVAILABLE -> vip ? PlaybackHealth.UNAVAILABLE_VIP : PlaybackHealth.UNAVAILABLE_COPYRIGHT;
            case ERROR -> shareLost ? PlaybackHealth.UNAVAILABLE_VIP : PlaybackHealth.ERROR;
            case IDLE -> null;
        };
        if (h == null) return;
        RoomTransport.HealthAction action = transport.get().reportHealth(s, h, shared);
        if (s.local() && st == PlaybackState.UNAVAILABLE) {
            switch (action) {
                case SKIPPED -> notices.accept(vip ? Messages.SKIPPED_VIP : Messages.SKIPPED_COPYRIGHT);
                case STOPPED -> notices.accept(vip ? Messages.NO_PLAYABLE_VIP : Messages.NO_PLAYABLE_COPYRIGHT);
                case NONE -> { } // 已切歌或暂停
            }
            return;
        }
        if (share != null && (shareLost || (st == PlaybackState.UNAVAILABLE && vip))) {
            StreamShareController.Next next = share.onVipUnavailable(error);
            if (next == StreamShareController.Next.RELOAD) reload();
            if (next != StreamShareController.Next.NOTIFY) return;
        }
        String msg = switch (st) {
            case UNAVAILABLE -> vip ? Messages.UNAVAILABLE_VIP : Messages.UNAVAILABLE_COPYRIGHT;
            case ERROR -> shareLost ? Messages.UNAVAILABLE_VIP : Messages.LOAD_FAILED;
            default -> null;
        };
        if (msg != null) noticeItem(msg);
    }

    /** 当前曲目的降级提示，每首只提示一次。 */
    private void noticeItem(String msg) {
        RoomSnapshot s = applied;
        String item = s.roomId() + "/" + s.timeline().currentItem().itemId();
        if (item.equals(notifiedItem)) return;
        notifiedItem = item;
        notices.accept(msg);
    }

    /** 本机权益变化（如刚登录网易云）后重试当前曲目。 */
    void retryCurrent() {
        RoomSnapshot s = applied;
        if (s == null || s.timeline().currentItem() == null || s.timeline().status() == PlaybackStatus.STOPPED) return;
        notifiedItem = null;
        if (share != null) share.retry();
        reload();
    }

    private void reload() {
        PlaybackTimeline tl = applied.timeline();
        engine.load(tl.currentItem().track(), expectedOf(tl), tl.playing());
    }

    // ======================= 同房共享音源事件 =======================

    void onDisconnected() {
        if (share != null) share.onDisconnected();
    }

    void onResumeFailed() {
        if (share != null && share.onResumeFailed()) reload();
    }

    void onRoomConfirmed() {
        if (share != null) share.onRoomConfirmed();
    }

    void onShareNeeded(String itemId, boolean refresh) {
        if (share != null) share.onNeeded(itemId, refresh);
    }

    void onShareGranted(String itemId, String shareId, String url, long expiresInMs) {
        if (share != null && share.onGranted(itemId, shareId, url, expiresInMs)) reload();
    }

    void onShareRevoked(String shareId) {
        if (share != null && share.onRevoked(shareId)) reload();
    }

    void close() {
        if (share != null) share.close();
    }
}
