package cn.zenoxs.yuisync.core.audio;

import java.io.IOException;

/** 音频容器 / 编码暂不支持（例如非 MPEG-1 Layer III 的 MP3、FLAC）：清晰报错，播放状态进入 ERROR。 */
public class UnsupportedAudioFormatException extends IOException {
    private static final long serialVersionUID = 1L;

    public UnsupportedAudioFormatException(String message) {
        super(message);
    }
}
