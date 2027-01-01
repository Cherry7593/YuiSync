package cn.zenoxs.yuisync.core.room;

/** 当前曲目在本机的共享音源状态（供界面展示）。 */
public enum StreamShareStatus {
    /** 未使用（默认；等待期间也保持此状态，界面沿用原有 VIP 文案）。 */
    NONE,
    /** 正通过同房成员共享音源播放。 */
    PLAYING,
    /** 曾拿到共享音源，但失效后重新获取失败。 */
    FAILED
}
