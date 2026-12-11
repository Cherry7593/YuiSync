package cn.zenoxs.yuisync.core.sync.social;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.util.List;

/** 阶段四 B 社交视图（字段与 {@code server/README.md}「视图结构」一一对应）。 */
public final class SocialModels {
    private SocialModels() {
    }

    /**
     * 房间摘要；{@code roomName / hostUuid / hostName} 在隐私打码时为 null（UI 显示为「好友房间」）。
     *
     * @param isOfficial  服务器常驻官方频道（大厅 publicRooms 永远置顶）
     * @param idlePlaying 当前正在播放兜底歌单曲目
     */
    public record RoomSummary(String roomId, String roomName, String visibility, String hostUuid, String hostName,
                              int memberCount, String status, TrackRef currentTrack, boolean joinable,
                              boolean isOfficial, boolean idlePlaying) {

        /** 兼容构造：普通房间。 */
        public RoomSummary(String roomId, String roomName, String visibility, String hostUuid, String hostName,
                           int memberCount, String status, TrackRef currentTrack, boolean joinable) {
            this(roomId, roomName, visibility, hostUuid, hostName, memberCount, status, currentTrack, joinable, false, false);
        }
    }

    /** 好友；{@code roomSummary} 为 null 表示不在房间或对方关闭了分享。 */
    public record FriendView(String uuid, String username, boolean online, RoomSummary roomSummary, long sinceMs) {
    }

    public record RequestView(String requestId, String fromUuid, String fromName, String toUuid, String toName,
                              long createdAtMs) {
    }

    public record InviteView(String inviteId, String roomId, String roomCode, String roomName, String visibility,
                             String fromUuid, String fromName, TrackRef currentTrack, int memberCount, long expiresAtMs) {
    }

    public record BlockedUser(String uuid, String username, long createdAtMs) {
    }

    public record Privacy(boolean allowFriendRequests, boolean shareListeningStatus) {
    }

    public record FriendList(List<FriendView> friends, List<RequestView> incomingRequests,
                             List<RequestView> outgoingRequests, List<BlockedUser> blocked, Privacy privacy) {
    }

    public record UserRef(String uuid, String username) {
    }

    public record FriendRoom(RoomSummary room, List<UserRef> friends) {
    }

    public record Lobby(String currentRoomId, List<FriendRoom> friendRooms, List<InviteView> invites,
                        List<RoomSummary> publicRooms) {
    }

    /** {@code result}：{@code SENT}（已发送申请）或 {@code FRIENDS}（对方已向我申请，自动互加）。 */
    public record FriendRequestResult(String result, RequestView request, FriendView friend) {
        public boolean becameFriends() {
            return "FRIENDS".equals(result);
        }
    }

    public record InviteResult(String inviteId, long expiresAtMs, boolean delivered) {
    }
}
