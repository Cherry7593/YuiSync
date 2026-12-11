package cn.zenoxs.yuisync.core.audio;

import java.io.IOException;

/**
 * 流式解码器：输出 16-bit LE PCM。阶段三实现为 WAV/PCM；阶段四在此接口后接入 Lavaplayer（MP3/FLAC/M4A）。
 */
public interface AudioStreamDecoder extends AutoCloseable {
    PcmFormat format();

    /** 下一帧在曲目中的帧序号。 */
    long positionFrames();

    /** 曲目总帧数（未知时为 -1）。 */
    long totalFrames();

    /**
     * 读取帧对齐的 PCM。返回 -1 表示真正的曲目结尾（EOF）；底层流提前中断必须抛出 IOException，不得伪装成 EOF。
     */
    int read(byte[] buf, int off, int len) throws IOException;

    /** 向前跳过帧，返回实际跳过帧数。 */
    long skipFrames(long frames) throws IOException;

    @Override
    void close();
}
