package cn.zenoxs.yuisync.core.model;

import java.util.Objects;

/**
 * 房间权威时间轴。{@code expectedPos = anchorPositionMs + (serverNow - anchorServerTimeMs)}。
 *
 * @param singleLoop 当前曲目自然播完后重播；只对 {@code currentItem} 有效，换歌或停播即为 false（旧同步服不下发，恒为 false）
 */
public record PlaybackTimeline(long stateVersion, PlaybackStatus status, QueueItem currentItem,
                               long anchorServerTimeMs, long anchorPositionMs, boolean singleLoop) {

    /** 兼容构造：未开启单曲循环。 */
    public PlaybackTimeline(long stateVersion, PlaybackStatus status, QueueItem currentItem,
                            long anchorServerTimeMs, long anchorPositionMs) {
        this(stateVersion, status, currentItem, anchorServerTimeMs, anchorPositionMs, false);
    }

    public static PlaybackTimeline stopped(long version, long serverNowMs) {
        return new PlaybackTimeline(version, PlaybackStatus.STOPPED, null, serverNowMs, 0);
    }

    public boolean playing() {
        return status == PlaybackStatus.PLAYING && currentItem != null;
    }

    /** 与 {@code other} 的播放内容、状态和锚点一致（只差版本号 / 循环开关），无需重新对齐音频。 */
    public boolean samePlayback(PlaybackTimeline other) {
        return other != null && status == other.status && anchorServerTimeMs == other.anchorServerTimeMs
                && anchorPositionMs == other.anchorPositionMs && Objects.equals(currentItem, other.currentItem);
    }

    /** 指定服务端时刻的期望播放位置（毫秒，含小数），封顶到曲目时长。 */
    public double positionAt(double serverNowMs) {
        if (currentItem == null) return 0;
        if (status != PlaybackStatus.PLAYING) return anchorPositionMs;
        double pos = anchorPositionMs + Math.max(0, serverNowMs - anchorServerTimeMs);
        return Math.min(currentItem.track().durationMs(), pos);
    }
}
