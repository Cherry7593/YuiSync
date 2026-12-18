package cn.zenoxs.yuisync.core.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import java.util.List;
import java.util.logging.Logger;

/**
 * JavaSound 输出（ADR-004）。只有音频线程操作设备；其他线程可读取播放游标。
 * 慢速的枚举、开线、关线不持有游标锁。切换时先开新线，失败不拆旧线，也不重开解码流。
 */
public final class JavaSoundOutput implements AudioOutput {
    private static final Logger LOG = Logger.getLogger("YuiSync/Audio");
    private final int bufferMs;
    private final JavaSoundDevices devices;
    private String configured;
    private Mixer.Info selected;
    private SourceDataLine line;
    private PcmFormat format;
    private long flushBase;
    private boolean running;

    public record DeviceStatus(String configured, boolean fallback, List<String> available) {
    }

    public JavaSoundOutput() {
        this(200);
    }

    public JavaSoundOutput(int bufferMs) {
        this(bufferMs, "", new JavaSoundDevices());
    }

    public JavaSoundOutput(String device) {
        this(200, device, new JavaSoundDevices());
    }

    JavaSoundOutput(int bufferMs, String device, JavaSoundDevices devices) {
        this.bufferMs = bufferMs;
        this.configured = device.strip();
        this.devices = devices;
    }

    private static AudioFormat audioFormat(PcmFormat fmt) {
        return new AudioFormat(fmt.sampleRate(), 16, fmt.channels(), true, false);
    }

    @Override
    public void open(PcmFormat fmt) throws AudioOutputException {
        if (line != null && fmt.equals(format)) {
            flush();
            return;
        }
        close();
        AudioFormat af = audioFormat(fmt);
        Mixer.Info match = configured.isEmpty() ? null : resolve(configured, devices.outputs(af));
        bind(fmt, af, match, 0);
    }

    /** null 只查询。未起播时按设备能力预判；有打开的线时以实际绑定结果为准。 */
    DeviceStatus device(String request, long writtenFrames) throws AudioOutputException {
        AudioFormat af = format == null ? null : audioFormat(format);
        List<Mixer.Info> outputs = devices.outputs(af);
        Mixer.Info match;
        if (request == null) {
            match = line == null ? JavaSoundDevices.match(configured, outputs) : selected;
        } else {
            String target = request.strip();
            match = resolve(target, outputs);
            if (line != null) {
                bind(format, af, match, writtenFrames);
                match = selected;
            }
            // 只有指定线或默认线绑定成功才提交；两者都失败时仍沿用旧线和旧配置。
            configured = target;
        }
        boolean fallback = !configured.isEmpty() && match == null;
        return new DeviceStatus(configured, fallback, outputs.stream().map(Mixer.Info::getName).toList());
    }

    private void bind(PcmFormat fmt, AudioFormat af, Mixer.Info match, long writtenFrames) throws AudioOutputException {
        int bytes = Math.max((int) (fmt.msToFrames(bufferMs) * fmt.frameBytes()), fmt.frameBytes() * 256);
        if (match != null) {
            if (line != null && selected == match) return;
            try {
                replace(fmt, af, match, bytes, writtenFrames);
                return;
            } catch (LineUnavailableException | RuntimeException e) {
                LOG.warning("无法打开指定音频设备 " + match.getName() + "，回退系统默认：" + e);
            }
        }
        if (line != null && selected == null) return;
        try {
            replace(fmt, af, null, bytes, writtenFrames);
        } catch (LineUnavailableException | RuntimeException e) {
            throw new AudioOutputException("无法打开系统默认音频设备：" + e.getMessage(), e);
        }
    }

    private static Mixer.Info resolve(String name, List<Mixer.Info> outputs) {
        Mixer.Info match = JavaSoundDevices.match(name, outputs);
        if (match == null && !name.isEmpty()) LOG.warning("未找到指定音频输出设备 " + name + "，回退系统默认");
        return match;
    }

    private void replace(PcmFormat fmt, AudioFormat af, Mixer.Info info, int bytes, long writtenFrames)
            throws LineUnavailableException {
        SourceDataLine next = devices.line(af, info);
        try {
            next.open(af, bytes);
            if (running) next.start();
        } catch (LineUnavailableException | RuntimeException e) {
            closeLine(next);
            throw e;
        }
        SourceDataLine previous = line;
        synchronized (this) {
            // 旧设备缓冲随旧线丢弃，新设备的第 0 帧对应引擎当前的写入头，时间轴不从曲首重算。
            flushBase = -writtenFrames;
            line = next;
        }
        format = fmt;
        selected = info;
        closeLine(previous);
    }

    @Override
    public int write(byte[] buf, int off, int len) {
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
    public void pause() {
        running = false;
        if (line != null) line.stop();
    }

    @Override
    public void resume() {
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

    private static void closeLine(SourceDataLine old) {
        if (old == null) return;
        try {
            old.close();
        } catch (RuntimeException e) {
            LOG.warning("关闭音频设备失败：" + e);
        }
    }

    @Override
    public void close() {
        SourceDataLine old = line;
        synchronized (this) {
            line = null;
        }
        closeLine(old);
        selected = null;
        format = null;
        running = false;
    }
}
