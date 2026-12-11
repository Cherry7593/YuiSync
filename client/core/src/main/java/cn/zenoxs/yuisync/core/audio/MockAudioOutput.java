package cn.zenoxs.yuisync.core.audio;

/**
 * 无头计时音频输出：按真实挂钟速率「消费」写入的帧，模拟一块带固定缓冲区的声卡。
 * 不出声，但播放游标与真实设备一样随时间推进，便于自动化测量同步误差。线程安全。
 */
public final class MockAudioOutput implements AudioOutput {
    private final double bufferMs;
    private PcmFormat format;
    private long capacityFrames;
    private long written;
    private long base;
    private long anchorNanos;
    private boolean running;
    private boolean clockRunning;
    private long underruns;
    private long totalWrittenFrames;

    public MockAudioOutput() {
        this(100);
    }

    public MockAudioOutput(double bufferMs) {
        this.bufferMs = bufferMs;
    }

    @Override
    public synchronized void open(PcmFormat format) {
        this.format = format;
        this.capacityFrames = Math.max(1, format.msToFrames(bufferMs));
        written = 0;
        base = 0;
        running = false;
        clockRunning = false;
    }

    private long played(long now) {
        if (!running || !clockRunning) return base;
        long p = base + (long) Math.floor((now - anchorNanos) * (double) format.sampleRate() / 1e9);
        if (p >= written) {
            // 缓冲区耗尽：设备停在已写入末尾，等待下一次写入再继续计时。
            base = written;
            clockRunning = false;
            underruns++;
            return base;
        }
        return p;
    }

    private void restartClockIfNeeded(long now) {
        if (running && !clockRunning && written > base) {
            anchorNanos = now;
            clockRunning = true;
        }
    }

    @Override
    public synchronized int write(byte[] buf, int off, int len) {
        if (format == null) return 0;
        long now = System.nanoTime();
        long p = played(now);
        long space = capacityFrames - (written - p);
        long frames = Math.min(space, len / format.frameBytes());
        if (frames <= 0) return 0;
        written += frames;
        totalWrittenFrames += frames;
        restartClockIfNeeded(now);
        return (int) (frames * format.frameBytes());
    }

    @Override
    public synchronized long playedFrames() {
        return format == null ? 0 : played(System.nanoTime());
    }

    @Override
    public synchronized void pause() {
        if (format != null) base = played(System.nanoTime());
        running = false;
        clockRunning = false;
    }

    @Override
    public synchronized void resume() {
        running = true;
        restartClockIfNeeded(System.nanoTime());
    }

    @Override
    public synchronized void flush() {
        written = 0;
        base = 0;
        clockRunning = false;
    }

    public synchronized long underruns() {
        return underruns;
    }

    public synchronized long totalWrittenFrames() {
        return totalWrittenFrames;
    }

    @Override
    public synchronized void close() {
        format = null;
        running = false;
        clockRunning = false;
    }
}
