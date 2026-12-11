package cn.zenoxs.yuisync.core.audio;

/**
 * 可替换的音频输出设备：真实实现为 JavaSound {@code SourceDataLine}，无头测试为 {@link MockAudioOutput}。
 * 只会被音频线程调用写入；{@link #playedFrames()} 可被任意线程读取。
 */
public interface AudioOutput extends AutoCloseable {
    /** 以指定格式打开（格式变化时重新打开），打开后处于暂停态。 */
    void open(PcmFormat format) throws AudioOutputException;

    /**
     * 非阻塞写入：最多写入当前可用空间，返回实际写入字节数（帧对齐，可能为 0）。
     */
    int write(byte[] buf, int off, int len);

    /** 自上次 open / flush 以来设备已真正播放出去的帧数。 */
    long playedFrames();

    void pause();

    void resume();

    /** 丢弃设备缓冲区中尚未播放的数据，并把 {@link #playedFrames()} 归零。 */
    void flush();

    @Override
    void close();

    class AudioOutputException extends Exception {
        private static final long serialVersionUID = 1L;

        public AudioOutputException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
