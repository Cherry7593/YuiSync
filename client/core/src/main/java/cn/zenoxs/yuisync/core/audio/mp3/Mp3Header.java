package cn.zenoxs.yuisync.core.audio.mp3;

/**
 * MPEG 音频帧头（只接受 MPEG-1 Layer III，即网易云等主流 MP3 的编码）。
 */
public record Mp3Header(int bitrateKbps, int sampleRate, boolean padding, boolean crc, int channels, int frameBytes) {
    static final int SAMPLES_PER_FRAME = 1152;
    private static final int[] BITRATES = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, -1};
    private static final int[] RATES = {44100, 48000, 32000, -1};

    /** 侧信息长度（字节）。 */
    int sideInfoBytes() {
        return channels == 1 ? 17 : 32;
    }

    /** main_data_begin 所在字节（相对帧起点）。 */
    int sideInfoOffset() {
        return 4 + (crc ? 2 : 0);
    }

    /** 与 JavaMP3 解码器一致的 main data 长度算法（用于跟踪 bit reservoir）。 */
    int decoderMainDataBytes() {
        return frameBytes - sideInfoBytes() - 4;
    }

    static boolean isSync(int b0, int b1) {
        return b0 == 0xFF && (b1 & 0xE0) == 0xE0;
    }

    /** 是否是任意版本 / 层的合法 MPEG 音频帧头（用于给出「不支持的编码」而非「不是 MP3」）。 */
    static boolean looksLikeAnyMpeg(int b0, int b1, int b2) {
        if (!isSync(b0, b1)) return false;
        int version = (b1 >> 3) & 3;
        int layer = (b1 >> 1) & 3;
        int br = (b2 >> 4) & 0xF;
        int sr = (b2 >> 2) & 3;
        return version != 1 && layer != 0 && br != 0xF && sr != 3;
    }

    /** 解析 4 字节帧头；不是 MPEG-1 Layer III 合法帧头时返回 null。 */
    static Mp3Header parse(int b0, int b1, int b2, int b3) {
        if (!isSync(b0, b1)) return null;
        int version = (b1 >> 3) & 3;
        int layer = (b1 >> 1) & 3;
        if (version != 3 || layer != 1) return null;
        int brIdx = (b2 >> 4) & 0xF;
        int srIdx = (b2 >> 2) & 3;
        int br = BITRATES[brIdx];
        int sr = RATES[srIdx];
        if (br <= 0 || sr <= 0) return null;
        boolean padding = ((b2 >> 1) & 1) == 1;
        boolean crc = (b1 & 1) == 0;
        int mode = (b3 >> 6) & 3;
        int frame = 144_000 * br / sr + (padding ? 1 : 0);
        return new Mp3Header(br, sr, padding, crc, mode == 3 ? 1 : 2, frame);
    }

    boolean compatible(Mp3Header o) {
        return o != null && o.sampleRate == sampleRate && o.channels == channels;
    }
}
