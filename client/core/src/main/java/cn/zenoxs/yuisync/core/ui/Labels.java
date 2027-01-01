package cn.zenoxs.yuisync.core.ui;

/**
 * 界面上的短标签（按钮 / 角标 / 标签页）。均取自阶段四 C 任务书中的界面描述；正式文案见 {@code Messages}。
 */
public final class Labels {
    private Labels() {
    }

    public static final String APP = "YuiSync";
    public static final String FRIENDS = "好友";
    public static final String SETTINGS = "设置";
    public static final String CREATE_ROOM_BUTTON = "+ 创建房间";
    public static final String JOIN_BY_CODE = "输入房间码加入";
    public static final String IDLE = "当前空闲";
    public static final String PLAYING_PREFIX = "正在放 ";
    public static final String CURRENT_ROOM = "当前房间";

    // 可见性短标签
    public static final String TAG_PRIVATE = "私人";
    public static final String TAG_FRIENDS = "好友可见";
    public static final String TAG_PUBLIC = "公开";

    // 房间
    public static final String BACK = "< 返回大厅";
    public static final String RETURN = "< 返回";
    public static final String COPY = "复制";
    public static final String TO_ONLINE = "转为在线房间";
    public static final String TAB_QUEUE = "队列";
    public static final String TAB_RESULTS = "搜索结果";
    public static final String VIP = "VIP";
    public static final String ADD = "点歌";
    public static final String ADDED = "已加入";
    public static final String ADDING = "加入中…";
    public static final String REMOVE = "移除";
    public static final String HOST = "房主";
    public static final String INVITE_FRIENDS_BUTTON = "+ 邀请好友";
    public static final String VISIBILITY = "可见性";
    public static final String PLAYING_NOW = "播放中";
    public static final String NOTHING_PLAYING = "还没有在放的歌";

    // 批量点歌
    public static final String ADD_ALL = "全部加入";
    public static final String MULTI_SELECT = "多选";
    public static final String DONE_SELECT = "完成";
    public static final String SELECT_ALL = "全选";
    public static final String UNSELECT_ALL = "全不选";
    public static final String ADD_SELECTED = "加入已选";

    // 私人漫游
    public static final String TAB_FM = "私人漫游";
    public static final String FM_START = "开启私人漫游";
    public static final String FM_STOP = "停止漫游";
    public static final String FM_ACTIVE = "漫游中";
    public static final String FM_REFRESH = "换一批";
    public static final String FM_TRASH = "不喜欢";
    public static final String FM_UPCOMING = "推荐候选";

    // 成员状态
    public static final String HEALTH_SYNCED = "同步中";
    public static final String HEALTH_BUFFERING = "缓冲中";
    public static final String HEALTH_RECONNECTING = "重连中";
    public static final String HEALTH_NO_VIP = "无VIP";
    public static final String HEALTH_NO_COPYRIGHT = "无版权";
    public static final String HEALTH_SHARED = "共享音源";

    // HUD
    public static final String POS_TOP_LEFT = "左上";
    public static final String POS_TOP_RIGHT = "右上";
    public static final String POS_BOTTOM_LEFT = "左下";
    public static final String POS_BOTTOM_RIGHT = "右下";

    // 设置
    public static final String SECTION_AUDIO = "音频";
    public static final String SECTION_HUD = "游戏内 HUD";
    public static final String SECTION_LOOK = "外观";
    public static final String SECTION_ACCOUNT = "账号与服务";
    public static final String QR_LOGIN = "扫码登录";
    public static final String NETEASE_ACCOUNT = "网易云";

    // 好友与隐私
    public static final String FRIEND_LIST = "好友列表";
    public static final String FRIEND_REQUESTS = "好友申请";
    public static final String BLOCKED = "已屏蔽";
    public static final String ADD_FRIEND_HINT = "输入玩家名";
    public static final String SEND_REQUEST = "发送申请";
    public static final String ACCEPT = "同意";
    public static final String REJECT = "拒绝";
    public static final String INVITE = "邀请";
    public static final String BLOCK = "拉黑";
    public static final String UNBLOCK = "解除屏蔽";
    public static final String ALLOW_REQUESTS = "允许好友申请";
    public static final String SHARE_STATUS = "向好友分享听歌状态";
    public static final String ONLINE = "在线";
    public static final String OFFLINE = "离线";
    public static final String NO_FRIENDS = "还没有好友";
    public static final String NO_REQUESTS = "暂无好友申请";
    public static final String NO_BLOCKED = "没有屏蔽任何人";
    public static final String INVITED = "已邀请";

    // 创建房间弹窗
    public static final String ROOM_NAME = "房间名";
    public static final String CREATE = "创建";
    public static final String CANCEL = "取消";
    public static final String CLOSE = "关闭";

    /** 「加入已选 (3)」。 */
    public static String addSelected(int n) {
        return ADD_SELECTED + " (" + n + ")";
    }

    /** 「3 人一起听」角标。 */
    public static String listeners(int n) {
        return n + " 人一起听";
    }
}
