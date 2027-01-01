package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.audio.SharedStreamException;
import cn.zenoxs.yuisync.core.audio.TrackUnavailableException;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.model.VoteSkipState;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.room.StreamShareStatus;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RoomSummary;

import java.util.List;

/** 音乐房间 / HUD 的派生展示状态（权限、标签、状态文案），纯函数便于测试。 */
public final class RoomView {
    private RoomView() {
    }

    // 阶段 1B（官方频道 / 投票切歌 / 每人待播上限）的玩家文案全部来自 Messages 定稿，这里只做派生逻辑。

    /** 私人房间里自己就是房主；在线房间按同步服签发的 UUID 判断（官方频道没有房主）。 */
    public static boolean isHost(RoomSnapshot s, String selfUuid) {
        return s != null && s.isHost(selfUuid);
    }

    /** 常驻官方频道。 */
    public static boolean isOfficial(RoomSnapshot s) {
        return s != null && !s.local() && s.isOfficial();
    }

    /** 自己是官方频道管理员（成员列表里的 isAdmin 由同步服下发）。 */
    public static boolean isAdmin(RoomSnapshot s, String selfUuid) {
        return s != null && !s.local() && s.isAdmin(selfUuid);
    }

    /** 能改房间设置：普通在线房间的房主 / 官方频道管理员。 */
    public static boolean canManage(RoomSnapshot s, String selfUuid) {
        return s != null && !s.local() && s.canManage(selfUuid);
    }

    /** 控播权限以快照为准（房主 / 成员可控播 / 官方频道管理员）；私人房间自己说了算。 */
    public static boolean canControl(RoomSnapshot s, String selfUuid) {
        return s != null && s.canControl(selfUuid);
    }

    /** 单曲循环 / 置顶的无权限提示；自己可操作时 null。 */
    public static String loopPinDenied(RoomSnapshot s, String selfUuid) {
        if (s != null && s.canLoopAndPin(selfUuid)) return null;
        return isOfficial(s) ? Messages.Room.LOOP_PIN_ADMIN_ONLY : Messages.Room.LOOP_PIN_HOST_ONLY;
    }

    public static boolean singleLoop(RoomSnapshot s) {
        return s != null && s.timeline().singleLoop();
    }

    public static String loopLabel(RoomSnapshot s) {
        return singleLoop(s) ? Messages.Room.LOOP_ON : Messages.Room.LOOP_OFF;
    }

    public static boolean canQueue(RoomSnapshot s, String selfUuid) {
        return s != null && s.canAddQueue(selfUuid);
    }

    /** 队列项可移除：有控播权者或点歌人本人撤回（与服务端 QUEUE_REMOVE 校验一致）。 */
    public static boolean canRemove(RoomSnapshot s, QueueItem item, String selfUuid) {
        return s != null && s.canRemoveQueueItem(selfUuid, item);
    }

    public static boolean isIdle(QueueItem item) {
        return item != null && item.isIdle();
    }

    // ---------------- 每人待播上限 ----------------

    /** 对自己生效的每人待播上限，0 = 不限（私人房间、房主、官方频道管理员不受限）。 */
    public static int memberQueueLimit(RoomSnapshot s, String selfUuid) {
        return s == null ? 0 : s.queueLimitFor(selfUuid);
    }

    /**
     * 队列区的每人待播上限提示（{@link Messages.Room#QUEUE_LIMIT_HINT}）；对自己不生效时 null。
     * 只做提示，不在客户端拦截点歌：超限由服务端回 MEMBER_QUEUE_LIMIT，界面照常弹出错误提示。
     */
    public static String queueLimitHint(RoomSnapshot s, String selfUuid) {
        int limit = memberQueueLimit(s, selfUuid);
        return limit <= 0 ? null : Messages.Room.QUEUE_LIMIT_HINT.formatted(limit);
    }

    // ---------------- 投票切歌 ----------------

    /** 当前曲目有进行中的投票。 */
    public static boolean voteActive(RoomSnapshot s) {
        if (s == null || s.local()) return false;
        VoteSkipState vs = s.voteSkip();
        QueueItem cur = s.currentItem();
        return vs != null && cur != null && vs.isFor(cur.itemId());
    }

    public static int voteCount(RoomSnapshot s) {
        return voteActive(s) ? s.voteSkip().count() : 0;
    }

    public static int voteRequired(RoomSnapshot s) {
        return voteActive(s) ? Math.max(1, s.voteSkip().required()) : 0;
    }

    /** 自己已为当前曲目投过票。 */
    public static boolean hasVoted(RoomSnapshot s, String selfUuid) {
        return voteActive(s) && s.voteSkip().hasVoted(selfUuid);
    }

    /** 投票切歌按钮文案：没有进行中的投票时 {@link Messages.Room#VOTE_SKIP}，否则 {@link Messages.Room#VOTE_SKIP_PROGRESS}。 */
    public static String voteLabel(RoomSnapshot s) {
        return voteActive(s) ? Messages.Room.VOTE_SKIP_PROGRESS.formatted(voteCount(s), voteRequired(s)) : Messages.Room.VOTE_SKIP;
    }

    // ---------------- 大厅 ----------------

    public static boolean isOfficial(RoomSummary r) {
        return r != null && r.isOfficial();
    }

    /** 官方频道卡片副标题：在播曲目，空闲时 {@link Messages.Lobby#OFFICIAL_CHANNEL_IDLE}。 */
    public static String officialSubtitle(RoomSummary r) {
        if (r == null) return Labels.IDLE;
        if (r.idlePlaying()) return Messages.Lobby.OFFICIAL_CHANNEL_IDLE
                + (r.currentTrack() == null ? "" : " · " + r.currentTrack().title());
        if (r.currentTrack() == null) return Labels.IDLE;
        return Labels.PLAYING_PREFIX + titleLine(r.currentTrack());
    }

    /** 以服务端下发的 joinable 为准（官方频道容量已满时同样不可加入）。 */
    public static boolean joinable(RoomSummary r) {
        return r != null && r.joinable();
    }

    /** 顶栏可见性标签。 */
    public static String visibilityTag(String visibility) {
        if (RoomSnapshot.PUBLIC.equals(visibility)) return Labels.TAG_PUBLIC;
        if (RoomSnapshot.FRIENDS.equals(visibility)) return Labels.TAG_FRIENDS;
        return Labels.TAG_PRIVATE;
    }

    /** 成员健康 / 在线态。 */
    public static String memberStatus(RoomMember m) {
        if (m == null) return "";
        if ("RECONNECTING".equals(m.presence())) return Labels.HEALTH_RECONNECTING;
        String h = m.playbackHealth();
        if (h == null) return Labels.HEALTH_SYNCED;
        return switch (h) {
            case "BUFFERING", "ERROR" -> Labels.HEALTH_BUFFERING;
            case "UNAVAILABLE_VIP" -> Labels.HEALTH_NO_VIP;
            case "UNAVAILABLE_COPYRIGHT" -> Labels.HEALTH_NO_COPYRIGHT;
            default -> m.sharedStream() ? Labels.HEALTH_SHARED : Labels.HEALTH_SYNCED;
        };
    }

    /** 成员状态是否属于「需要注意」（用于次要强调色）。 */
    public static boolean memberDegraded(RoomMember m) {
        String s = memberStatus(m);
        return !Labels.HEALTH_SYNCED.equals(s) && !Labels.HEALTH_SHARED.equals(s);
    }

    /** 在线且多人时的人数角标，否则 null。 */
    public static String listenersBadge(RoomSnapshot s) {
        if (s == null || s.local() || s.members().size() < 2) return null;
        return Labels.listeners(s.members().size());
    }

    /** 含同房共享音源的提示条：使用中 / 失效时用共享文案，其余沿用 {@link #degradeNotice(PlaybackState, Throwable)}。 */
    public static String degradeNotice(PlaybackState state, Throwable lastError, StreamShareStatus share) {
        boolean playing = state == PlaybackState.PLAYING || state == PlaybackState.PAUSED;
        if (share == StreamShareStatus.PLAYING && playing) return Messages.STREAM_SHARED;
        boolean muted = state == PlaybackState.UNAVAILABLE
                || (state == PlaybackState.ERROR && lastError instanceof SharedStreamException);
        if (!muted) return degradeNotice(state, lastError);
        return share == StreamShareStatus.FAILED ? Messages.STREAM_SHARE_LOST
                : degradeNotice(PlaybackState.UNAVAILABLE, lastError);
    }

    /** 本机降级提示条（无 VIP / 无版权 / 加载失败），正常时 null。 */
    public static String degradeNotice(PlaybackState state, Throwable lastError) {
        if (state == PlaybackState.UNAVAILABLE) {
            boolean vip = lastError instanceof TrackUnavailableException t && t.reason() == TrackUnavailableException.Reason.VIP;
            return vip ? Messages.UNAVAILABLE_VIP : Messages.UNAVAILABLE_COPYRIGHT;
        }
        if (state == PlaybackState.ERROR) return Messages.LOAD_FAILED;
        return null;
    }

    /** 「晴天 · 周杰伦」。 */
    public static String titleLine(TrackRef t) {
        if (t == null) return "";
        String ar = artists(t);
        return ar.isEmpty() ? t.title() : t.title() + " · " + ar;
    }

    public static String artists(TrackRef t) {
        if (t == null) return "";
        List<String> a = t.artists();
        return String.join(" / ", a);
    }
}
