package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.io.IOException;

/**
 * 音乐来源适配器：负责把 {@link TrackRef} 变成本机可解码的音频流。
 * 凭据只存在于实现内部；直链默认也不外露，唯一出口是 {@link #shareable}（ADR-002 例外）。
 */
public interface MusicSourceProvider {
    boolean supports(TrackRef track);

    /** 打开曲目并定位到 {@code startMs}（阻塞，只在音频 / I/O 线程调用）。 */
    AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException;

    /** 后台预缓存（可选）。 */
    default void prefetch(TrackRef track) {
    }

    /**
     * 解析一条可分享给同房成员的限时直链（阻塞，不在房间 / 音频线程调用）；不支持或地址不合规返回 null。
     * 只在同步服显式开启共享时使用（ADR-002 例外）。
     *
     * @param refresh 绕过本机缓存重新解析
     */
    default ShareableStream shareable(TrackRef track, boolean refresh) throws IOException, InterruptedException {
        return null;
    }
}
