package cn.zenoxs.yuisync.core.audio;

import java.util.function.BooleanSupplier;

/**
 * 本机可分享给同房成员的限时直链（只在内存中短暂存在；toString 不输出地址）。
 *
 * @param valid 解析它的账号此刻是否仍然有效；实际发送前必须再核对一次
 */
public record ShareableStream(String url, long expiresInMs, BooleanSupplier valid) {
    @Override
    public String toString() {
        return "ShareableStream[expiresInMs=" + expiresInMs + "]";
    }
}
