package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.ShareableStream;
import cn.zenoxs.yuisync.core.model.PlaybackHealth;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.sync.SyncException;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * 统一房间契约：私人房间（{@link LocalRoomTransport}）与在线房间（{@link OnlineRoomTransport}）共用同一套操作与快照模型，
 * 只有同步适配层不同。快照通过 sink 推送，{@code null} 表示已不在任何房间。
 */
public interface RoomTransport {
    boolean online();

    /** 该房间时间轴所用的「服务端时间」估计（本地房间即本机时间）。 */
    double serverNowMs();

    RoomSnapshot snapshot();

    void setSink(Consumer<RoomSnapshot> sink);

    /** @param visibility {@code FRIENDS}（默认，仅好友 / 受邀可入）或 {@code PUBLIC}；null 用服务端默认 */
    CompletableFuture<RoomSnapshot> create(String name, String visibility, InitialState initial);

    CompletableFuture<RoomSnapshot> join(String roomCode);

    /** 按 roomId 加入（接受邀请时使用）。 */
    CompletableFuture<RoomSnapshot> joinById(String roomId);

    CompletableFuture<Void> leave();

    CompletableFuture<Void> queueAdd(TrackRef track);

    /**
     * 原子批量入队（按顺序）：队列剩余容量不足时只加入前若干首，其余计入 {@link BatchAddResult#skippedCount()}；
     * 队列已满以 {@code SyncException("QUEUE_FULL")} 失败。受每人待播上限截断时结果带
     * {@link BatchAddResult#limitReason()}；个人额度为 0 以 {@code SyncException("MEMBER_QUEUE_LIMIT")} 失败。房间空闲时自动起播第一首。
     */
    default CompletableFuture<BatchAddResult> queueAddBatch(List<TrackRef> tracks) {
        return queueAddBatch(tracks, null);
    }

    /**
     * @param expectedRoomId 非 null 时只往该房间加：房间已变化（切房 / 退房）则以 {@code SyncException("STALE_STATE")} 失败，
     *                       绝不把歌投进别的房间
     */
    default CompletableFuture<BatchAddResult> queueAddBatch(List<TrackRef> tracks, String expectedRoomId) {
        return queueAddBatch(tracks, expectedRoomId, false);
    }

    /** 私人漫游的自动补队不能当作手动点歌重置跳过上限。 */
    CompletableFuture<BatchAddResult> queueAddBatch(List<TrackRef> tracks, String expectedRoomId, boolean autoRefill);

    CompletableFuture<Void> queueRemove(String itemId);

    /**
     * 把待播歌曲移到队首（下一首播放），不打断当前曲目；已在队首时空操作，不在待播队列中以 ITEM_NOT_FOUND 失败。
     * 房间已变化以 STALE_STATE 失败（各房间的 itemId 可能重复）。
     */
    CompletableFuture<Void> queuePin(String itemId, String expectedRoomId);

    CompletableFuture<Void> play();

    CompletableFuture<Void> pause();

    CompletableFuture<Void> seek(long positionMs);

    CompletableFuture<Void> skip();

    /**
     * 乐观并发切歌：已不在 {@code expectedRoomId} 房间，或时间轴 {@code stateVersion} 已变化（别人先切了歌 / 暂停了）时
     * 以 STALE_STATE 失败，不会多跳一首。
     */
    CompletableFuture<Void> skip(String expectedRoomId, long expectedStateVersion);

    /**
     * 开关当前曲目的单曲循环：自然播完重播本曲，换歌或停播自动关闭。
     * 开启时当前曲目已不是 {@code expectedItemId} 则以 STALE_STATE 失败；没有当前曲目以 NOTHING_TO_PLAY 失败。
     */
    CompletableFuture<Void> setSingleLoop(boolean enabled, String expectedRoomId, String expectedItemId);

    /** 投票切当前曲目（{@code PLAYBACK_VOTE_SKIP}，payload 为 {}）。仅在线房间支持，其余一律失败。 */
    default CompletableFuture<VoteSkipResult> voteSkip() {
        return CompletableFuture.failedFuture(new SyncException("NOT_IN_ROOM", Messages.NOT_IN_ONLINE_ROOM));
    }

    enum HealthAction { NONE, SKIPPED, STOPPED }

    /** 仅针对给定快照的当前曲目上报；私人房间返回本机实际执行的动作。 */
    HealthAction reportHealth(RoomSnapshot snapshot, PlaybackHealth health);

    /** @param sharedStream 正通过同房成员共享音源播放（只对在线房间有意义） */
    default HealthAction reportHealth(RoomSnapshot snapshot, PlaybackHealth health, boolean sharedStream) {
        return reportHealth(snapshot, health);
    }

    /**
     * 请求当前曲目的同房共享音源；直链随后经推送到达。
     *
     * @param staleShareId 已失效的直链编号，首次请求为 null
     * @return true 表示已有直链或正在询问同房成员，false 表示暂时无人可提供
     */
    default CompletableFuture<Boolean> requestStreamShare(String roomId, String itemId, String staleShareId) {
        return CompletableFuture.completedFuture(false);
    }

    /** 应同步服询问提供当前曲目的限时直链；失败静默（服务端会改问其他成员）。 */
    default void offerStreamShare(String roomId, String itemId, ShareableStream stream) {
    }

    /** 本地与在线房间双向迁移时携带的当前曲目 / 进度 / 队列 / 单曲循环。 */
    record InitialState(TrackRef currentTrack, long positionMs, PlaybackStatus status, List<TrackRef> queue,
                        boolean singleLoop) {
        static InitialState from(RoomSnapshot snapshot, double serverNowMs) {
            if (snapshot == null || (snapshot.currentItem() == null && snapshot.queue().isEmpty())) return null;
            var timeline = snapshot.timeline();
            TrackRef track = snapshot.currentItem() == null ? null : snapshot.currentItem().track();
            return new InitialState(track, (long) timeline.positionAt(serverNowMs), timeline.status(),
                    snapshot.queue().stream().map(QueueItem::track).toList(), timeline.singleLoop());
        }

        public InitialState {
            queue = queue == null ? List.of() : List.copyOf(queue);
        }

        public InitialState(TrackRef currentTrack, long positionMs, PlaybackStatus status, List<TrackRef> queue) {
            this(currentTrack, positionMs, status, queue, false);
        }
    }
}
