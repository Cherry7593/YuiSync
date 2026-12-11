package cn.zenoxs.yuisync.core.netease;

import java.net.URI;

/** 本机可播放的完整音频地址（只在本机使用，绝不外发；toString 不输出地址）。 */
public record PlayableUrl(long id, URI uri, int bitrate, String type, long size) {
    @Override
    public String toString() {
        return "PlayableUrl[id=" + id + ", br=" + bitrate + ", type=" + type + "]";
    }
}
