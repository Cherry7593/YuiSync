package cn.zenoxs.yuisync.core.model;

/**
 * 队列项。
 *
 * @param isIdle 官方频道空闲兜底歌单曲目（服务端 {@code isIdle}，{@code addedByUuid} 为 {@link #IDLE_REQUESTER_UUID}）
 */
public record QueueItem(String itemId, TrackRef track, String addedByUuid, String addedByName, long addedAtMs,
                        boolean isIdle) {
    /** 兜底歌单曲目的点歌人占位 UUID（与服务端 {@code IDLE_REQUESTER_UUID} 一致）。 */
    public static final String IDLE_REQUESTER_UUID = "system:idle";

    /** 兼容构造：普通玩家点歌（非兜底曲目）。 */
    public QueueItem(String itemId, TrackRef track, String addedByUuid, String addedByName, long addedAtMs) {
        this(itemId, track, addedByUuid, addedByName, addedAtMs, false);
    }
}
