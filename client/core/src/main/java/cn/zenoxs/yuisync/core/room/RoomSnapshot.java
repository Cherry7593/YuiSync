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
 */
public record RoomSnapshot(String roomId, String roomCode, String name, boolean local, String hostUuid,
                           List<RoomMember> members, List<QueueItem> queue, long queueVersion,
                           PlaybackTimeline timeline, String visibility, RoomPermissions permissions,
                           boolean isOfficial, int maxQueuePerMember, VoteSkipState voteSkip) {

    public static final String PRIVATE = "PRIVATE";
    public static final String FRIENDS = "FRIENDS";
    public static final String PUBLIC = "PUBLIC";

    public RoomSnapshot {
        members = List.copyOf(members);
        queue = List.copyOf(queue);
        if (visibility == null) visibility = local ? PRIVATE : FRIENDS;
        if (permissions == null) permissions = RoomPermissions.DEFAULT;
        maxQueuePerMember = Math.max(0, maxQueuePerMember);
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
        return new RoomSnapshot(roomId, roomCode, name, local, hostUuid, members, queue, queueVersion, t, visibility,
                permissions, isOfficial, maxQueuePerMember, v);
    }

    public RoomSnapshot withQueue(List<QueueItem> q, long version) {
        return new RoomSnapshot(roomId, roomCode, name, local, hostUuid, members, q, version, timeline, visibility,
                permissions, isOfficial, maxQueuePerMember, voteSkip);
    }

    public RoomSnapshot withMembers(List<RoomMember> m, String host) {
        return new RoomSnapshot(roomId, roomCode, name, local, host, m, queue, queueVersion, timeline, visibility,
                permissions, isOfficial, maxQueuePerMember, voteSkip);
    }

    public RoomSnapshot withName(String n) {
        return new RoomSnapshot(roomId, roomCode, n, local, hostUuid, members, queue, queueVersion, timeline, visibility,
                permissions, isOfficial, maxQueuePerMember, voteSkip);
    }

    /** 房间设置更新（null 项保持不变）。 */
    public RoomSnapshot withSettings(String n, String v, RoomPermissions p) {
        return withSettings(n, v, p, null);
    }

    /** 房间设置更新（null 项保持不变；{@code maxQueue} 对应 {@code ROOM_SETTINGS_UPDATED.maxQueuePerMember}）。 */
    public RoomSnapshot withSettings(String n, String v, RoomPermissions p, Integer maxQueue) {
        return new RoomSnapshot(roomId, roomCode, n == null ? name : n, local, hostUuid, members, queue, queueVersion,
                timeline, v == null ? visibility : v, p == null ? permissions : p, isOfficial,
                maxQueue == null ? maxQueuePerMember : maxQueue, voteSkip);
    }

    /** 替换投票切歌进度（null = 没有进行中的投票）。 */
    public RoomSnapshot withVoteSkip(VoteSkipState v) {
        return new RoomSnapshot(roomId, roomCode, name, local, hostUuid, members, queue, queueVersion, timeline,
                visibility, permissions, isOfficial, maxQueuePerMember, v);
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

    /** 可直接控播（播放 / 暂停 / Seek / 切歌 / 删除任意待播）：官方频道按管理员、其余房间按房主判断，并读取成员控播开关。 */
    public boolean canControl(String uuid) {
        if (local) return true;
        return (isOfficial ? isAdmin(uuid) : isHost(uuid)) || permissions.membersCanControl();
    }

    /** 可操作单曲循环与置顶：房主 / 官方频道管理员，不随成员控播开关放开。 */
    public boolean canLoopAndPin(String uuid) {
        if (local) return true;
        return isOfficial ? isAdmin(uuid) : isHost(uuid);
    }

    public boolean canAddQueue(String uuid) {
        if (local) return true;
        if (isOfficial) return isAdmin(uuid) || permissions.membersCanAddQueue();
        return isHost(uuid) || permissions.membersCanAddQueue();
    }

    /** 可移除队列项：有控播权者，或点歌人本人（兜底歌单曲目只有控播者可删）。 */
    public boolean canRemoveQueueItem(String uuid, QueueItem item) {
        if (item == null) return false;
        if (canControl(uuid)) return true;
        return uuid != null && uuid.equals(item.addedByUuid());
    }

    /** 该成员实际受到的每人待播上限：私人房间、房主与官方频道管理员豁免，0 表示不限。 */
    public int queueLimitFor(String uuid) {
        if (local) return 0;
        if (isOfficial ? isAdmin(uuid) : isHost(uuid)) return 0;
        return maxQueuePerMember;
    }

}
