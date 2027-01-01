package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.VoteSkipState;

import java.util.List;

/**
 * 统一房间不可变快照：私人房间与在线房间共用同一模型，UI / 指令层只读它。
 *
 * @param local             是否本地私人房间（不经过同步服）
 * @param visibility        {@code PRIVATE}（本地私人房间）/ {@code FRIENDS} / {@code PUBLIC}
 * @param isOfficial        服务器常驻官方频道（服务端 {@code isOfficial}）
 * @param maxQueuePerMember 房间层面公示的每人待播上限，0 表示不限（房主 / 官方频道管理员豁免）
 * @param voteSkip          当前曲目的投票切歌进度，null 表示没有进行中的投票
 * @param streamShare       本房间支持同房成员共享音源（同步服显式开启且为非公开房；私人 / 公开 / 官方房恒为 false）
 */
public record RoomSnapshot(String roomId, String roomCode, String name, boolean local, String hostUuid,
                           List<RoomMember> members, List<QueueItem> queue, long queueVersion,
                           PlaybackTimeline timeline, String visibility, RoomPermissions permissions,
                           boolean isOfficial, int maxQueuePerMember, VoteSkipState voteSkip, boolean streamShare) {

    public static final String PRIVATE = "PRIVATE";
    public static final String FRIENDS = "FRIENDS";
    public static final String PUBLIC = "PUBLIC";

    public RoomSnapshot {
        queue = List.copyOf(queue);
        if (visibility == null) visibility = local ? PRIVATE : FRIENDS;
        if (permissions == null) permissions = RoomPermissions.DEFAULT;
        maxQueuePerMember = Math.max(0, maxQueuePerMember);
        // 客户端自行兜底：即便服务端误报，公开房与官方频道也绝不启用。
        streamShare = streamShare && !local && !isOfficial && !PUBLIC.equals(visibility);
        members = streamShare ? List.copyOf(members) : withoutShared(members);
    }

    /** 共享标记只对当前曲目有效：换歌或房间不再支持共享后立即去掉，等成员重新上报。 */
    private static List<RoomMember> withoutShared(List<RoomMember> members) {
        if (members.stream().noneMatch(RoomMember::sharedStream)) return List.copyOf(members); // 已不可变时不复制
        return members.stream().map(m -> m.sharedStream() ? new RoomMember(m.uuid(), m.username(), m.host(),
                m.playbackHealth(), m.presence(), m.joinedAtMs(), m.isAdmin(), false) : m).toList();
    }

    /** 兼容构造：不支持共享音源。 */
    public RoomSnapshot(String roomId, String roomCode, String name, boolean local, String hostUuid,
                        List<RoomMember> members, List<QueueItem> queue, long queueVersion, PlaybackTimeline timeline,
                        String visibility, RoomPermissions permissions, boolean isOfficial, int maxQueuePerMember,
                        VoteSkipState voteSkip) {
        this(roomId, roomCode, name, local, hostUuid, members, queue, queueVersion, timeline, visibility, permissions,
                isOfficial, maxQueuePerMember, voteSkip, false);
    }

    /** 兼容构造：非官方频道、不限每人待播、无投票。 */
    public RoomSnapshot(String roomId, String roomCode, String name, boolean local, String hostUuid,
                        List<RoomMember> members, List<QueueItem> queue, long queueVersion, PlaybackTimeline timeline,
                        String visibility, RoomPermissions permissions) {
        this(roomId, roomCode, name, local, hostUuid, members, queue, queueVersion, timeline, visibility, permissions,
                false, 0, null);
    }

    /** 兼容构造：可见性按本地 / 在线推断，权限取默认。 */
    public RoomSnapshot(String roomId, String roomCode, String name, boolean local, String hostUuid,
                        List<RoomMember> members, List<QueueItem> queue, long queueVersion, PlaybackTimeline timeline) {
        this(roomId, roomCode, name, local, hostUuid, members, queue, queueVersion, timeline, null, null);
    }

    /** 更新时间轴；若当前曲目已变化则作废旧投票（服务端任何切歌都会清零投票）。 */
    public RoomSnapshot withTimeline(PlaybackTimeline t) {
        VoteSkipState v = voteSkip;
        if (v != null && (t == null || t.currentItem() == null || !v.isFor(t.currentItem().itemId()))) v = null;
        String before = timeline == null || timeline.currentItem() == null ? null : timeline.currentItem().itemId();
        String after = t == null || t.currentItem() == null ? null : t.currentItem().itemId();
        List<RoomMember> m = java.util.Objects.equals(before, after) ? members : withoutShared(members);
        return new RoomSnapshot(roomId, roomCode, name, local, hostUuid, m, queue, queueVersion, t, visibility,
                permissions, isOfficial, maxQueuePerMember, v, streamShare);
    }

    public RoomSnapshot withQueue(List<QueueItem> q, long version) {
        return new RoomSnapshot(roomId, roomCode, name, local, hostUuid, members, q, version, timeline, visibility,
                permissions, isOfficial, maxQueuePerMember, voteSkip, streamShare);
    }

    public RoomSnapshot withMembers(List<RoomMember> m, String host) {
        return new RoomSnapshot(roomId, roomCode, name, local, host, m, queue, queueVersion, timeline, visibility,
                permissions, isOfficial, maxQueuePerMember, voteSkip, streamShare);
    }

    public RoomSnapshot withName(String n) {
        return new RoomSnapshot(roomId, roomCode, n, local, hostUuid, members, queue, queueVersion, timeline, visibility,
                permissions, isOfficial, maxQueuePerMember, voteSkip, streamShare);
    }

    /** 房间设置更新（null 项保持不变）。 */
    public RoomSnapshot withSettings(String n, String v, RoomPermissions p) {
        return withSettings(n, v, p, null, null);
    }

    /** 房间设置更新（null 项保持不变；后两项对应 {@code ROOM_SETTINGS_UPDATED} 的 maxQueuePerMember / streamShare）。 */
    public RoomSnapshot withSettings(String n, String v, RoomPermissions p, Integer maxQueue, Boolean share) {
        return new RoomSnapshot(roomId, roomCode, n == null ? name : n, local, hostUuid, members, queue, queueVersion,
                timeline, v == null ? visibility : v, p == null ? permissions : p, isOfficial,
                maxQueue == null ? maxQueuePerMember : maxQueue, voteSkip, share == null ? streamShare : share);
    }

    /** 替换投票切歌进度（null = 没有进行中的投票）。 */
    public RoomSnapshot withVoteSkip(VoteSkipState v) {
        return new RoomSnapshot(roomId, roomCode, name, local, hostUuid, members, queue, queueVersion, timeline,
                visibility, permissions, isOfficial, maxQueuePerMember, v, streamShare);
    }

    public QueueItem currentItem() {
        return timeline.currentItem();
    }

    // ======================= 权限（与服务端 Room 校验一致） =======================

    public RoomMember member(String uuid) {
        if (uuid == null) return null;
        for (RoomMember m : members) if (uuid.equals(m.uuid())) return m;
        return null;
    }

    /** 私人房间里自己就是房主；在线房间按同步服签发的 UUID 判断（官方频道没有房主）。 */
    public boolean isHost(String uuid) {
        if (local) return true;
        return uuid != null && !uuid.isEmpty() && uuid.equals(hostUuid);
    }

    /** 官方频道管理员（普通房间恒为 false）。 */
    public boolean isAdmin(String uuid) {
        if (!isOfficial) return false;
        RoomMember m = member(uuid);
        return m != null && m.isAdmin();
    }

    /** 管理角色：私人房间本人、普通房间房主、官方频道管理员。 */
    public boolean canManage(String uuid) {
        return local || (isOfficial ? isAdmin(uuid) : isHost(uuid));
    }

    /** 官方频道只认管理员；成员控播开关只适用于普通房间。 */
    public boolean canControl(String uuid) {
        return (!isOfficial && permissions.membersCanControl()) || canManage(uuid);
    }

    public boolean canLoopAndPin(String uuid) {
        return canManage(uuid);
    }

    public boolean canAddQueue(String uuid) {
        return permissions.membersCanAddQueue() || canManage(uuid);
    }

    /** 可移除队列项：有控播权者，或点歌人本人（兜底歌单曲目只有控播者可删）。 */
    public boolean canRemoveQueueItem(String uuid, QueueItem item) {
        if (item == null) return false;
        if (canControl(uuid)) return true;
        return uuid != null && uuid.equals(item.addedByUuid());
    }

    /** 该成员实际受到的每人待播上限：私人房间、房主与官方频道管理员豁免，0 表示不限。 */
    public int queueLimitFor(String uuid) {
        return canManage(uuid) ? 0 : maxQueuePerMember;
    }

}
