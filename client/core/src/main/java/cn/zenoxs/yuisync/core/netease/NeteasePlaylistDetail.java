package cn.zenoxs.yuisync.core.netease;

import java.util.List;

/** 歌单详情：摘要信息 + 按歌单原顺序排列的曲目。 */
public record NeteasePlaylistDetail(NeteasePlaylist info, List<NeteaseTrack> tracks) {
    public NeteasePlaylistDetail {
        tracks = List.copyOf(tracks);
    }
}
