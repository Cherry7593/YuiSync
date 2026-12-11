package cn.zenoxs.yuisync.core.netease;

/** 网易云歌单摘要。 */
public record NeteasePlaylist(long id, String name, int trackCount, String coverUrl, String creatorName, boolean subscribed) {
}
