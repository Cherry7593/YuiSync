package cn.zenoxs.yuisync.core.model;

/** 成员对当前曲目的本机播放状态（MEMBER_HEALTH_REPORT）。 */
public enum PlaybackHealth {
    READY, BUFFERING, UNAVAILABLE_VIP, UNAVAILABLE_COPYRIGHT, ERROR
}
