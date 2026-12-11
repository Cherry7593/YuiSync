package cn.zenoxs.yuisync.core.model;

/** 房间简化权限（PRD：成员可点歌默认开、成员可控播默认关；房主始终可管理）。 */
public record RoomPermissions(boolean membersCanAddQueue, boolean membersCanControl) {
    public static final RoomPermissions DEFAULT = new RoomPermissions(true, false);

    /** 权限补丁：只修改非 null 的字段（与服务端 ROOM_UPDATE_SETTINGS 的 permissions 补丁语义一致）。 */
    public record Patch(Boolean membersCanAddQueue, Boolean membersCanControl) {
        public static Patch queue(boolean v) {
            return new Patch(v, null);
        }

        public static Patch control(boolean v) {
            return new Patch(null, v);
        }

        public boolean empty() {
            return membersCanAddQueue == null && membersCanControl == null;
        }
    }
}
