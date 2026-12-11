package cn.zenoxs.yuisync.core.netease;

import cn.zenoxs.yuisync.core.model.TrackRef;

/**
 * 网易云曲目：{@link #ref()} 是可以安全发给同步服的 {@link TrackRef}（只含 ID 与展示元数据，无直链 / 凭据）。
 *
 * @param vipOnly 网易云标记为 VIP / 付费专享（fee = 1 / 4）；仅用于 UI 提示，能否播放以本机取流结果为准
 */
public record NeteaseTrack(long id, TrackRef ref, String album, boolean vipOnly) {
    public static final String SOURCE = "netease";
}
