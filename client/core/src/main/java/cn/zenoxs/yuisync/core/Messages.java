package cn.zenoxs.yuisync.core;

import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.VoteSkipResult;

/** 玩家向文案（维护者定稿，统一在此引用，不得自由改写）。 */
public final class Messages {
    private Messages() {
    }

    // 登录
    public static final String QR_SCAN = "请用网易云音乐 App 扫码登录";
    public static final String QR_SCANNED = "二维码已扫描，请在手机上确认";
    public static final String NETEASE_LOGGED_IN = "网易云账号已登录";
    public static final String QR_EXPIRED = "二维码已过期，请重新获取";
    public static final String NETEASE_LOGGED_OUT = "已退出网易云登录";

    // 音频输出
    public static final String DEVICE_SYSTEM = "跟随系统";
    public static final String DEVICE_CURRENT = "当前输出设备：%s";
    public static final String DEVICE_FALLBACK = "当前输出设备：%s（未找到，已回退系统默认）";
    public static final String DEVICE_LIST = "可用输出设备：";
    public static final String DEVICE_SET = "输出设备已设为：%s";
    public static final String DEVICE_RESET = "输出设备已恢复为跟随系统";
    public static final String DEVICE_MISSING = "未找到匹配的输出设备：%s，已保留设置并回退系统默认";

    // 降级
    public static final String UNAVAILABLE_VIP = "当前歌曲需要网易云 VIP，已静音同步房间进度";
    public static final String UNAVAILABLE_COPYRIGHT = "当前歌曲暂无版权，已静音同步房间进度";
    public static final String SKIPPED_VIP = "当前歌曲需要网易云 VIP，已自动跳过";
    public static final String SKIPPED_COPYRIGHT = "当前歌曲暂无版权，已自动跳过";
    public static final String NO_PLAYABLE_VIP = "当前歌曲需要网易云 VIP，队列中暂无可播曲目";
    public static final String NO_PLAYABLE_COPYRIGHT = "当前歌曲暂无版权，队列中暂无可播曲目";
    public static final String STREAM_SHARED = "正在通过同房成员共享音源播放";
    public static final String STREAM_SHARE_LOST = "共享音源暂时不可用，已静音同步房间进度";
    public static final String LOAD_FAILED = "歌曲加载失败，等待下一首";

    // 房间与操作
    public static final String CONNECTED = "已连接同步服";
    public static final String OFFLINE_FALLBACK = "同步服离线，已切换至本地私人房间";
    public static final String JOINED_ROOM = "已加入房间";
    public static final String NOT_IN_ONLINE_ROOM = "当前不在在线房间";
    public static final String LEFT_ROOM = "已离开房间";
    public static final String QUEUED = "已加入队列";
    public static final String QUEUED_TITLE = "已加入队列：%s";
    public static final String NO_SEARCH_RESULT = "暂无搜索结果";

    /** 单曲点歌成功提示（带歌名，明确告知已加入队列）。 */
    public static String queued(String title) {
        return title == null || title.isBlank() ? QUEUED : String.format(QUEUED_TITLE, title);
    }

    // 批量点歌
    public static final String BATCH_QUEUED = "已加入 %d 首歌曲";
    public static final String BATCH_QUEUED_PARTIAL = "已加入 %d 首，队列已满跳过 %d 首";
    public static final String QUEUE_FULL = "队列已满，暂时无法加入";
    public static final String PLAYLIST_EMPTY = "这个歌单里还没有可播放的歌曲";
    public static final String PLAYLIST_LOAD_FAILED = "读取歌单失败，请检查链接或稍后再试";

    public static final String MEMBER_QUEUE_LIMIT = "你在当前房间最多同时排队 %d 首，等播完一首再点吧";
    public static final String BATCH_QUEUED_MEMBER_LIMIT = "已加入 %d 首，已达每人排队上限（%d 首）跳过 %d 首";

    public static String memberQueueLimit(int limit) {
        return MEMBER_QUEUE_LIMIT.formatted(limit);
    }

    public static String batchQueued(BatchAddResult r) {
        return batchQueued(r.addedCount(), r.skippedCount(), r.limitReason(), r.memberLimit());
    }

    public static String batchQueued(int added, int skipped, String limitReason, int memberLimit) {
        if (BatchAddResult.MEMBER_QUEUE_LIMIT.equals(limitReason) && memberLimit > 0 && skipped > 0) {
            return added == 0 ? memberQueueLimit(memberLimit) : BATCH_QUEUED_MEMBER_LIMIT.formatted(added, memberLimit, skipped);
        }
        return batchQueued(added, skipped);
    }

    public static String voteSkipResult(VoteSkipResult r) {
        if (r.passed()) return Room.VOTE_SKIP_PASSED;
        return (r.alreadyVoted() ? Room.VOTE_SKIP_ALREADY : Room.VOTE_SKIP_CAST).formatted(r.count(), r.required());
    }

    // 私人漫游
    public static final String FM_DISABLED_OFFICIAL = "官方频道暂不支持开启私人漫游";
    public static final String FM_DESC = "根据你的网易云听歌口味持续推荐，队列见底自动续歌";
    public static final String FM_GUEST_HINT = "当前为游客漫游，登录网易云可享专属推荐";
    public static final String FM_STARTED = "已开启私人漫游";
    public static final String FM_STOPPED = "已停止私人漫游";
    public static final String FM_STOPPED_NO_PERM = "当前房间无点歌权限，已停止私人漫游";
    public static final String FM_STOPPED_ERROR = "获取漫游推荐多次失败，已暂停私人漫游";
    public static final String FM_TRASHED = "已标记不喜欢并切到下一首";
    public static final String FM_EMPTY = "暂时没有新的推荐歌曲，稍后再试试";

    /** 批量点歌结果提示（全部加入 / 部分加入 / 队列已满）。 */
    public static String batchQueued(int added, int skipped) {
        if (added <= 0) return QUEUE_FULL;
        return skipped > 0 ? String.format(BATCH_QUEUED_PARTIAL, added, skipped) : String.format(BATCH_QUEUED, added);
    }

    // ======================= 界面（4C 定稿） =======================

    /** 房间大厅。 */
    public static final class Lobby {
        private Lobby() {
        }

        public static final String TITLE = "房间大厅";
        public static final String MY_PRIVATE_ROOM = "我的私人房间";
        public static final String CREATE_ROOM = "创建房间";
        public static final String ROOM_CODE_HINT = "输入 6 位房间码";
        public static final String JOIN = "加入";
        public static final String IGNORE = "忽略";
        public static final String INVITES = "好友邀请";
        public static final String FRIEND_ROOMS = "好友房间";
        public static final String OFFICIAL_CHANNEL_BADGE = "官方频道";
        public static final String OFFICIAL_CHANNEL_IDLE = "电台自动播放中";
        public static final String PUBLIC_ROOMS = "公开房间";
        public static final String NO_FRIEND_ROOMS = "暂无好友正在听歌";
        public static final String NO_PUBLIC_ROOMS = "暂无公开房间";
        public static final String SYNC_CONNECTED = "同步服已连接";
        public static final String SYNC_DISCONNECTED = "同步服未连接";
        public static final String RECONNECT = "重连";
    }

    /** 音乐房间。 */
    public static final class Room {
        private Room() {
        }

        public static final String OFFICIAL_TAG = "官方频道";
        public static final String ADMIN_TAG = "管理员";
        public static final String IDLE_RADIO_TAG = "电台兜底";
        public static final String VOTE_SKIP = "投票切歌";
        public static final String VOTE_SKIP_PROGRESS = "投票切歌 %d/%d";
        public static final String VOTE_SKIP_CAST = "已投票切歌（%d/%d）";
        public static final String VOTE_SKIP_ALREADY = "你已投过切歌票（%d/%d）";
        public static final String VOTE_SKIP_PASSED = "投票通过，已切到下一首";
        public static final String LOOP_OFF = "单曲循环";
        public static final String LOOP_ON = "单曲循环：开";
        public static final String LOOP_TIP = "开启后，当前歌曲播完会自动重播；再次点击关闭";
        public static final String LOOP_ENABLED = "已开启单曲循环";
        public static final String LOOP_DISABLED = "已关闭单曲循环";
        public static final String PIN = "置顶";
        public static final String PIN_TIP = "移到下一首播放";
        public static final String PINNED = "已置顶，将在下一首播放";
        public static final String LOOP_PIN_HOST_ONLY = "仅房主可操作单曲循环与置顶";
        public static final String LOOP_PIN_ADMIN_ONLY = "官方公共频道仅管理员可操作单曲循环与置顶";
        public static final String LOOP_PIN_UNSUPPORTED = "当前同步服暂不支持此操作";
        public static final String QUEUE_LIMIT_HINT = "每人最多排 %d 首";
        public static final String BACK_TO_LOBBY = "返回大厅";
        public static final String LEAVE = "离开房间";
        public static final String COPY_CODE = "复制房间码";
        public static final String CODE_COPIED = "已复制房间码";
        public static final String INVITE_FRIENDS_LISTEN = "邀请好友一起听";
        public static final String SEARCH_HINT = "搜索网易云歌曲或粘贴歌单链接...";
        public static final String SEARCH = "搜索";
        public static final String SHARED_QUEUE = "共同队列";
        public static final String MY_PLAYLISTS = "我的歌单";
        public static final String QUEUE_EMPTY = "队列还是空的，搜首歌一起听吧";
        public static final String MEMBERS = "房间成员";
        public static final String INVITE_FRIENDS = "邀请好友";
        public static final String SETTINGS = "房间设置";
        public static final String MEMBERS_CAN_QUEUE = "成员可点歌";
        public static final String MEMBERS_CAN_CONTROL = "成员可控播";
        public static final String VIS_PRIVATE = "仅自己可见";
        public static final String VIS_FRIENDS = "好友可见";
        public static final String VIS_PUBLIC = "公开房间";
    }

    /** 我的收藏（本机）。 */
    public static final class Favorites {
        private Favorites() {
        }

        public static final String ADD = "收藏";
        public static final String REMOVE = "取消收藏";
        public static final String TITLE = "我的收藏";
        public static final String LOCAL_ONLY = "仅保存在本机";
        public static final String EMPTY = "还没有收藏，播放时点一下收藏吧";
        public static final String SAVE_FAILED = "收藏保存失败，请重试";
        public static final String READ_FAILED = "收藏读取失败，请检查本地文件";
        public static final String UNPLAYABLE = "这首歌暂时无法播放";
    }

    /** MC 服务端插件联动（{@code yuisync:bridge}）。 */
    public static final class Bridge {
        private Bridge() {
        }

        public static final String AUTO_JOINED = "已自动加入服务器官方频道";
        public static final String AUTO_CONNECTED = "已自动连接本服同步服务：%s";
        public static final String CONNECTING_AND_JOINING = "正在连接同步服务并加入房间…";
        public static final String JOIN_FAILED = "加入房间失败：%s";
        public static final String USING_PUSHED_URL = "当前使用本服推送地址：%s";
        public static final String SHARE_TO_CHAT = "分享到聊天";

        public static String autoConnected(String host) {
            return AUTO_CONNECTED.formatted(host);
        }

        public static String joinFailed(String reason) {
            return JOIN_FAILED.formatted(reason);
        }

        public static String usingPushedUrl(String host) {
            return USING_PUSHED_URL.formatted(host);
        }
    }

    /** 极简设置页。 */
    public static final class Settings {
        private Settings() {
        }

        public static final String TITLE = "设置";
        public static final String VOLUME = "主音量";
        public static final String DUCK = "窗口失焦时降低音量";
        public static final String CACHE_LIMIT = "缓存上限";
        public static final String CLEAR_CACHE = "清理缓存";
        public static final String CACHE_CLEARED = "已清理缓存";
        public static final String HUD_ENABLED = "显示游戏内 HUD";
        public static final String HUD_POSITION = "HUD 位置";
        public static final String HUD_SCALE = "HUD 缩放";
        public static final String HUD_OPACITY = "HUD 透明度";
        public static final String THEME = "界面外观";
        public static final String DARK = "深色";
        public static final String LIGHT = "浅色";
        public static final String SERVER = "同步服务器";
        public static final String SAVE_RECONNECT = "保存并重连";
        public static final String LOGIN_NETEASE = "登录网易云";
        public static final String LOGOUT = "退出登录";
    }
}
