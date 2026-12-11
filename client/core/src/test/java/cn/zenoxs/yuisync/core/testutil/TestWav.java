package cn.zenoxs.yuisync.core.testutil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 确定性 16-bit PCM WAV 生成器：任意帧的样本值都可直接计算，便于校验 Range / Seek 精度。 */
public final class TestWav {
    public static final int HEADER = 44;

    private TestWav() {
    }

    public static short sample(long frame, int channel) {
        return (short) ((frame * 37 + channel * 1013 + (frame >> 5)) & 0xffff);
    }

    public static byte[] build(int sampleRate, int channels, long frames) {
        int dataBytes = (int) (frames * channels * 2);
        ByteBuffer b = ByteBuffer.allocate(HEADER + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + dataBytes).put("WAVE".getBytes());
        b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) channels).putInt(sampleRate)
                .putInt(sampleRate * channels * 2).putShort((short) (channels * 2)).putShort((short) 16);
        b.put("data".getBytes()).putInt(dataBytes);
        for (long f = 0; f < frames; f++) for (int c = 0; c < channels; c++) b.putShort(sample(f, c));
        return b.array();
    }
}
