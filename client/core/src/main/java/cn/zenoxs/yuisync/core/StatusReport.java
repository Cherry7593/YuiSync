package cn.zenoxs.yuisync.core;

import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.sync.SyncConnection;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** {@code /yuisync status} 所需的只读状态汇总。 */
public record StatusReport(SyncConnection.State connection, boolean onlineRoom, String roomName, String roomCode,
                           int memberCount, PlaybackStatus roomStatus, PlaybackState engineState, String trackTitle,
                           long stateVersion, double clockOffsetMs, double rttMs, double expectedMs, double actualMs,
                           float volume) {

    /** 当前误差（实际 - 期望，毫秒），无曲目时 NaN。 */
    public double errorMs() {
        return actualMs - expectedMs;
    }

    public List<String> lines() {
        List<String> out = new ArrayList<>();
        String conn = switch (connection) {
            case CONNECTED -> "已连接";
            case CONNECTING -> "连接中";
            case RECONNECTING -> "重连中";
            case DISCONNECTED -> "未连接";
            case CLOSED -> "已关闭";
        };
        out.add(onlineRoom
                ? "房间：" + roomName + "（" + roomCode + "）· " + memberCount + " 人"
                : "房间：本地私人房间");
        out.add("同步服：" + conn + " · 时钟偏移 " + fmt("%+.1f", clockOffsetMs) + "ms · RTT "
                + (Double.isNaN(rttMs) ? "-" : fmt("%.1f", rttMs)) + "ms");
        String rs = switch (roomStatus) {
            case PLAYING -> "播放中";
            case PAUSED -> "已暂停";
            case STOPPED -> "空闲";
        };
        out.add("状态：" + rs + " · 本机 " + engineState + " · stateVersion " + stateVersion);
        if (trackTitle != null) {
            out.add("曲目：" + trackTitle);
            out.add("进度：期望 " + sec(expectedMs) + " · 实际 " + sec(actualMs) + " · 当前同步误差 "
                    + (Double.isNaN(errorMs()) ? "-" : Math.round(Math.abs(errorMs())) + "ms"
                    + (Math.abs(errorMs()) >= 1 ? (errorMs() > 0 ? "（超前）" : "（落后）") : "")));
        }
        out.add("音量：" + Math.round(volume * 100) + "%");
        return out;
    }

    private static String sec(double ms) {
        return Double.isNaN(ms) ? "-" : fmt("%.2f", ms / 1000.0) + "s";
    }

    private static String fmt(String f, double v) {
        return String.format(Locale.ROOT, f, v);
    }
}
