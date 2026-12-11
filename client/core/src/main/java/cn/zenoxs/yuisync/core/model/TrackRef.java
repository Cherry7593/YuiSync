package cn.zenoxs.yuisync.core.model;

import java.util.List;
import java.util.Objects;

/**
 * 曲目引用：只包含 ID 与展示元数据，绝不携带音频直链或凭据（ADR-002）。
 *
 * @param coverUrl 可空，仅 https 图片地址
 */
public record TrackRef(String source, String trackId, String title, List<String> artists, long durationMs, String coverUrl) {
    public TrackRef {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(trackId, "trackId");
        title = title == null ? trackId : title;
        artists = artists == null ? List.of() : List.copyOf(artists);
        if (durationMs <= 0) throw new IllegalArgumentException("durationMs 必须为正数");
    }

    public TrackRef(String source, String trackId, String title, List<String> artists, long durationMs) {
        this(source, trackId, title, artists, durationMs, null);
    }

    /** 稳定的曲目键（来源 + ID + 时长），用于缓存与「是否同一首」判断。 */
    public String key() {
        return source + ":" + trackId + ":" + durationMs;
    }
}
