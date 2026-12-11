package cn.zenoxs.yuisync.core.audio;

/** 解码器输出 / 音频设备输入统一格式：16-bit 有符号小端 PCM，交错声道。 */
public record PcmFormat(int sampleRate, int channels) {
    public PcmFormat {
        if (sampleRate <= 0 || channels <= 0) throw new IllegalArgumentException("非法 PCM 格式");
    }

    public int frameBytes() {
        return 2 * channels;
    }

    public long msToFrames(double ms) {
        return (long) Math.floor(ms * sampleRate / 1000.0);
    }

    public double framesToMs(long frames) {
        return frames * 1000.0 / sampleRate;
    }
}
