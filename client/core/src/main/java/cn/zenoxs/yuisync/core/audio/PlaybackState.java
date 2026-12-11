package cn.zenoxs.yuisync.core.audio;

/** 本机音频播放状态机：IDLE → BUFFERING → PLAYING / PAUSED / UNAVAILABLE / ERROR。 */
public enum PlaybackState {
    IDLE, BUFFERING, PLAYING, PAUSED, UNAVAILABLE, ERROR
}
