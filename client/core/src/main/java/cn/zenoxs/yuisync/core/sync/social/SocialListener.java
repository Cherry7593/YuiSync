package cn.zenoxs.yuisync.core.sync.social;

import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.InviteView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RequestView;

/** 社交推送回调（在同步网络线程上触发，UI 需自行切回主线程）。 */
public interface SocialListener {
    default void onFriendRequestReceived(RequestView request) {
    }

    /** 成为好友（同意 / 互发自动互加）。 */
    default void onFriendUpdated(FriendView friend) {
    }

    default void onFriendRemoved(String uuid) {
    }

    /** 好友上线 / 下线 / 进出房间 / 切歌。 */
    default void onFriendPresence(FriendView friend) {
    }

    default void onInviteReceived(InviteView invite) {
    }
}
