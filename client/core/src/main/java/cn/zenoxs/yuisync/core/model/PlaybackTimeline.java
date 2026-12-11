package cn.zenoxs.yuisync.core.model;

/**
 * 房间权威时间轴。{@code expectedPos = anchorPositionMs + (serverNow - anchorServerTimeMs)}。
 */
public record PlaybackTimeline(long stateVersion, PlaybackStatus status, QueueItem currentItem,
                               long anchorServerTimeMs, long anchorPositionMs) {

    public static PlaybackTimeline stopped(long version, long serverNowMs) {
        return new PlaybackTimeline(version, PlaybackStatus.STOPPED, null, serverNowMs, 0);
    }

    public boolean playing() {
        return status == PlaybackStatus.PLAYING && currentItem != null;
    }

    /** 指定服务端时刻的期望播放位置（毫秒，含小数），封顶到曲目时长。 */
    public double positionAt(double serverNowMs) {
        if (currentItem == null) return 0;
        if (status != PlaybackStatus.PLAYING) return anchorPositionMs;
        double pos = anchorPositionMs + Math.max(0, serverNowMs - anchorServerTimeMs);
        return Math.min(currentItem.track().durationMs(), pos);
    }
}
