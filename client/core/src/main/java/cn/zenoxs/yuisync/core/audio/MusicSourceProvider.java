package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.io.IOException;

/**
 * 音乐来源适配器：负责把 {@link TrackRef} 变成本机可解码的音频流。
 * 凭据与直链只存在于实现内部，绝不暴露给同步模块（ADR-002）。阶段四在此接入 NeteaseMusicSource。
 */
public interface MusicSourceProvider {
    boolean supports(TrackRef track);

    /** 打开曲目并定位到 {@code startMs}（阻塞，只在音频 / I/O 线程调用）。 */
    AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException;

    /** 后台预缓存（可选）。 */
    default void prefetch(TrackRef track) {
    }
}
