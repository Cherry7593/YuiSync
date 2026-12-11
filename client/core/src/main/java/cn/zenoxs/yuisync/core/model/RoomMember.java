package cn.zenoxs.yuisync.core.model;

/**
 * 房间成员视图。
 *
 * @param isAdmin 官方频道管理员（服务端 {@code isAdmin}；普通房间恒为 false）
 */
public record RoomMember(String uuid, String username, boolean host, String playbackHealth, String presence,
                         long joinedAtMs, boolean isAdmin) {

    /** 兼容构造：非管理员。 */
    public RoomMember(String uuid, String username, boolean host, String playbackHealth, String presence, long joinedAtMs) {
        this(uuid, username, host, playbackHealth, presence, joinedAtMs, false);
    }

    /** 房主变更时只改房主标记，其余字段（含管理员标记）保持不变。 */
    public RoomMember withHost(boolean isHost) {
        return new RoomMember(uuid, username, isHost, playbackHealth, presence, joinedAtMs, isAdmin);
    }
}
