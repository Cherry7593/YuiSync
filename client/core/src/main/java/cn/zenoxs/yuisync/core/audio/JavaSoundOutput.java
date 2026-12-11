package cn.zenoxs.yuisync.core.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;

/**
 * JavaSound {@link SourceDataLine} 输出：完全脱离 Minecraft / OpenAL 声音引擎生命周期（ADR-004）。
 * 只由音频线程写入；写入不超过 {@code available()}，保证不阻塞命令处理。
 */
public final class JavaSoundOutput implements AudioOutput {
    private final int bufferMs;
    private SourceDataLine line;
    private PcmFormat format;
    private long flushBase;
    private boolean running;

    public JavaSoundOutput() {
        this(200);
    }

    public JavaSoundOutput(int bufferMs) {
        this.bufferMs = bufferMs;
    }

    @Override
    public synchronized void open(PcmFormat fmt) throws AudioOutputException {
        if (line != null && fmt.equals(format)) {
            flush();
            return;
        }
        closeLine();
        AudioFormat af = new AudioFormat(fmt.sampleRate(), 16, fmt.channels(), true, false);
        try {
            SourceDataLine l = AudioSystem.getSourceDataLine(af);
            int bytes = (int) (fmt.msToFrames(bufferMs) * fmt.frameBytes());
            l.open(af, Math.max(bytes, fmt.frameBytes() * 256));
            line = l;
            format = fmt;
            flushBase = 0;
            running = false;
        } catch (LineUnavailableException | IllegalArgumentException | SecurityException e) {
            throw new AudioOutputException("无法打开音频设备：" + e.getMessage(), e);
        }
    }

    @Override
    public synchronized int write(byte[] buf, int off, int len) {
        if (line == null) return 0;
        int fb = format.frameBytes();
        int n = Math.min(len, line.available());
        n -= n % fb;
        if (n <= 0) return 0;
        return line.write(buf, off, n);
    }

    @Override
    public synchronized long playedFrames() {
        return line == null ? 0 : Math.max(0, line.getLongFramePosition() - flushBase);
    }

    @Override
    public synchronized void pause() {
        running = false;
        if (line != null) line.stop();
    }

    @Override
    public synchronized void resume() {
        running = true;
        if (line != null) line.start();
    }

    @Override
    public synchronized void flush() {
        if (line == null) return;
        line.stop();
        line.flush();
        flushBase = line.getLongFramePosition();
        if (running) line.start();
    }

    private void closeLine() {
        if (line != null) {
            line.stop();
            line.flush();
            line.close();
            line = null;
        }
    }

    @Override
    public synchronized void close() {
        closeLine();
        format = null;
    }
}
