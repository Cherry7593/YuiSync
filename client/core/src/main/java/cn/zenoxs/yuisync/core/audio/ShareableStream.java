package cn.zenoxs.yuisync.core.audio;

/** 本机可分享给同房成员的限时直链（只在内存中短暂存在；toString 不输出地址）。 */
public record ShareableStream(String url, long expiresInMs) {
    @Override
    public String toString() {
        return "ShareableStream[expiresInMs=" + expiresInMs + "]";
    }
}
