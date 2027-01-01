package cn.zenoxs.yuisync.core.netease;

import java.net.URI;

/**
 * 本机可播放的完整音频地址（默认只在本机使用，外发仅限 ADR-002 例外；toString 不输出地址）。
 *
 * @param expiresInMs 自解析时刻起的有效期
 */
public record PlayableUrl(long id, URI uri, int bitrate, String type, long size, long expiresInMs) {
    @Override
    public String toString() {
        return "PlayableUrl[id=" + id + ", br=" + bitrate + ", type=" + type + "]";
    }
}
