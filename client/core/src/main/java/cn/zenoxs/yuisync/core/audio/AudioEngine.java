package cn.zenoxs.yuisync.core.audio;

import cn.zenoxs.yuisync.core.model.TrackRef;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 流式音频引擎：独立音频线程拉流、解码并写入 {@link AudioOutput}，绝不在 Minecraft 主线程做任何 I/O 或解码。
 * <p>
 * 所有公开方法都是非阻塞的命令投递，可从任意线程调用；{@link #positionMs()} 返回「设备真实已播出」的曲目位置。
 * <p>
 * 状态机：{@code IDLE → BUFFERING → PLAYING / PAUSED / UNAVAILABLE / ERROR}；自然结束严格以解码器真 EOF 且设备
 * 播完缓冲为准，不按时长提前截断曲尾。
 */
public final class AudioEngine implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger("YuiSync/Audio");
    /** 恢复播放时偏差超过该值才做追赶。 */
    private static final double RESUME_CATCH_UP_MS = 20;
    /** 起播追赶超过该值时改为重新定位打开，而不是顺序跳读。 */
    private static final double CATCH_UP_REOPEN_MS = 30_000;
    private static final int CHUNK_BYTES = 4096;

    public interface Listener {
        default void onStateChanged(PlaybackState state, TrackRef track) {
        }

        /** 真 EOF 且设备缓冲播完。 */
        default void onTrackEnded(TrackRef track) {
        }
    }

    private sealed interface Cmd permits Load, Seek, Play, Pause, Stop, Nudge, Device, Shutdown {
    }

    private record Load(TrackRef track, DoubleSupplier position, boolean play) implements Cmd {
    }

    private record Seek(DoubleSupplier position) implements Cmd {
    }

    private record Play(DoubleSupplier expected) implements Cmd {
    }

    private record Pause() implements Cmd {
    }

    private record Stop() implements Cmd {
    }

    private record Nudge(double deltaMs) implements Cmd {
    }

    private record Device(String name, CompletableFuture<JavaSoundOutput.DeviceStatus> result) implements Cmd {
    }

    private record Shutdown() implements Cmd {
    }

    private static final class OpenReq {
        final TrackRef track;
        final DoubleSupplier position;
        boolean play;

        OpenReq(TrackRef track, DoubleSupplier position, boolean play) {
            this.track = track;
            this.position = position;
            this.play = play;
        }
    }

    /** 写入位置 → 曲目帧的分段映射（跳读 / 插静音时产生新段）。 */
    private record Marker(long writtenIdx, long trackFrame, boolean silent) {
    }

    private final MusicSourceProvider source;
    private final AudioOutput output;
    private final Thread thread;
    private final LinkedBlockingDeque<Cmd> commands = new LinkedBlockingDeque<>();
    private boolean closed; // 与生产者入队共用 commands 监视器，消费者不持锁执行命令。
    private volatile Listener listener = new Listener() {
    };
    private volatile PlaybackState state = PlaybackState.IDLE;
    private volatile TrackRef track;
    private volatile boolean ended;
    /** 主音量 0..1。 */
    private volatile float volume = 1f;
    /** 失焦降音倍率 0..1（1 = 不降）。 */
    private volatile float duckFactor = 1f;
    /** 音量渐变时长：主音量 / 失焦倍率变化在该时间内线性过渡，避免爆音。 */
    private static final double GAIN_RAMP_MS = 250;
    private volatile Throwable lastError;
    private volatile double lastOpenLatencyMs = Double.NaN;

    // ---- 位置映射（posLock 保护）----
    private final Object posLock = new Object();
    private boolean timelineValid;
    private double idlePositionMs;
    private long writtenFrames;
    private PcmFormat posFormat;
    private final List<Marker> markers = new ArrayList<>();

    // ---- 仅音频线程 ----
    private AudioStreamDecoder decoder;
    private PcmFormat format;
    private PcmFormat outputFormat;
    private final byte[] buf = new byte[CHUNK_BYTES];
    private final byte[] zero = new byte[CHUNK_BYTES];
    private int pendOff;
    private int pendLen;
    private long silenceFrames;
    private boolean draining;
    private long drainStartNanos;
    private long waitMs = 50;
    private volatile float currentGain = 1f;

    public AudioEngine(MusicSourceProvider source, AudioOutput output) {
        this.source = source;
        this.output = output;
        this.thread = new Thread(this::run, "yuisync-audio");
        this.thread.setDaemon(true);
        this.thread.setPriority(Thread.NORM_PRIORITY + 1);
        this.thread.start();
    }

    // ======================= 公开 API（任意线程） =======================

    public void setListener(Listener l) {
        this.listener = l;
    }

    /** 待处理指令数（包内诊断，不含正在执行的指令）。 */
    int pendingCommandCount() {
        return commands.size();
    }

    private boolean post(Cmd command) {
        synchronized (commands) {
            if (closed) return false;
            // 解码或打开设备阻塞时，只保留连续拖动 / 连续切歌的最后一个目标。
            // 单消费者只从队首取，队尾若已被取走，pollLast 只会得到 null。
            if ((command instanceof Seek && commands.peekLast() instanceof Seek)
                    || (command instanceof Load && commands.peekLast() instanceof Load)) {
                commands.pollLast();
            }
            if (command instanceof Shutdown) closed = true;
            commands.addLast(command);
            return true;
        }
    }

    /** 加载曲目；{@code position} 会在打开完成、真正起播前再次取值，用于缓冲追赶补偿。 */
    public void load(TrackRef track, DoubleSupplier position, boolean play) {
        post(new Load(track, position, play));
    }

    /** 立即硬对齐：清空设备缓冲并重新定位（同样做缓冲追赶补偿）。 */
    public void seek(DoubleSupplier position) {
        post(new Seek(position));
    }

    /** 从暂停恢复；{@code expected} 非空时按期望位置做追赶。 */
    public void play(DoubleSupplier expected) {
        post(new Play(expected));
    }

    public void pause() {
        post(new Pause());
    }

    public void stop() {
        post(new Stop());
    }

    /**
     * 平滑重定位（不清空设备缓冲）：{@code deltaMs > 0} 表示本机落后，向前跳读；{@code < 0} 表示超前，插入静音等待。
     */
    public void nudge(double deltaMs) {
        post(new Nudge(deltaMs));
    }

    /** null 查询，空串恢复系统默认。枚举和切换都串行投递，不在调用线程打开或关闭音频设备。 */
    public CompletableFuture<JavaSoundOutput.DeviceStatus> audioDevice(String name) {
        CompletableFuture<JavaSoundOutput.DeviceStatus> result = new CompletableFuture<>();
        if (!post(new Device(name, result))) {
            result.completeExceptionally(new IllegalStateException("音频引擎已关闭"));
        }
        return result;
    }

    /** 主音量 0.0 – 1.0（软件增益，平滑过渡到后续解码数据）。 */
    public void setVolume(float v) {
        volume = clamp01(v);
    }

    public float volume() {
        return volume;
    }

    /** 失焦降音倍率 0.0 – 1.0（1 表示不降音），平滑过渡。 */
    public void setDuckFactor(float f) {
        duckFactor = clamp01(f);
    }

    public float duckFactor() {
        return duckFactor;
    }

    /** 目标实际增益 = 主音量 × 失焦倍率。 */
    public float targetGain() {
        return volume * duckFactor;
    }

    private static float clamp01(float v) {
        return Float.isNaN(v) ? 1f : Math.max(0f, Math.min(1f, v));
    }

    public PlaybackState state() {
        return state;
    }

    public TrackRef track() {
        return track;
    }

    /** 当前曲目已因真 EOF 自然结束。 */
    public boolean ended() {
        return ended;
    }

    public Throwable lastError() {
        return lastError;
    }

    /** 最近一次「打开 → 可起播」的耗时（毫秒）。 */
    public double lastOpenLatencyMs() {
        return lastOpenLatencyMs;
    }

    /** 设备真实已播出的曲目位置（毫秒）。缓冲中返回目标位置。 */
    public double positionMs() {
        synchronized (posLock) {
            return positionLocked();
        }
    }

    private double positionLocked() {
        if (!timelineValid || posFormat == null || markers.isEmpty()) return idlePositionMs;
        long played = Math.min(output.playedFrames(), writtenFrames);
        while (markers.size() > 1 && markers.get(1).writtenIdx() <= played) markers.remove(0);
        Marker m = markers.get(0);
        long tf = m.silent() ? m.trackFrame() : m.trackFrame() + Math.max(0, played - m.writtenIdx());
        return posFormat.framesToMs(tf);
    }

    @Override
    public void close() {
        post(new Shutdown());
        if (Thread.currentThread() == thread) return;
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) thread.interrupt();
    }

    // ======================= 音频线程 =======================

    private void run() {
        try {
            while (true) {
                Cmd c = waitMs <= 0 ? commands.poll() : commands.poll(waitMs, TimeUnit.MILLISECONDS);
                OpenReq open = null;
                boolean shutdown = false;
                try {
                    while (c != null) {
                        if (c instanceof Shutdown) {
                            shutdown = true;
                            break;
                        }
                        open = handle(c, open);
                        c = commands.poll();
                    }
                    if (shutdown) break;
                    if (open != null) doOpen(open);
                    waitMs = state == PlaybackState.PLAYING && decoder != null ? pump() : 50;
                } catch (InterruptedException e) {
                    throw e;
                } catch (Throwable t) {
                    fail(t);
                    waitMs = 50;
                }
            }
        } catch (InterruptedException ignored) {
            // 关闭
        } finally {
            synchronized (commands) {
                closed = true;
            }
            // 中断可能发生在处理 Shutdown 之前；设备查询也必须有结果。
            for (Cmd cmd; (cmd = commands.poll()) != null; ) {
                if (cmd instanceof Device d) d.result().completeExceptionally(new IllegalStateException("音频引擎已关闭"));
            }
            try {
                closeDecoder();
            } finally {
                output.close();
            }
        }
    }

    private OpenReq handle(Cmd c, OpenReq open) throws IOException, InterruptedException {
        switch (c) {
            case Load l -> {
                return new OpenReq(l.track(), l.position(), l.play());
            }
            case Seek s -> {
                TrackRef t = open != null ? open.track : track;
                if (t == null) return open;
                boolean play = open != null ? open.play : state == PlaybackState.PLAYING;
                return new OpenReq(t, s.position(), play);
            }
            case Play p -> {
                if (open != null) {
                    open.play = true;
                    return open;
                }
                if (state == PlaybackState.PAUSED && decoder != null) {
                    output.resume();
                    setState(PlaybackState.PLAYING);
                    if (p.expected() != null) {
                        double d = p.expected().getAsDouble() - positionMs();
                        if (Math.abs(d) >= RESUME_CATCH_UP_MS) nudgeInternal(d);
                    }
                }
                return null;
            }
            case Pause p -> {
                if (open != null) open.play = false;
                if (state == PlaybackState.PLAYING) {
                    output.pause();
                    setState(PlaybackState.PAUSED);
                }
                return open;
            }
            case Stop s -> {
                closeDecoder();
                resetTimeline(0);
                output.pause();
                output.flush();
                track = null;
                ended = false;
                setState(PlaybackState.IDLE);
                return null;
            }
            case Nudge n -> {
                if (open == null && state == PlaybackState.PLAYING && decoder != null) nudgeInternal(n.deltaMs());
                return open;
            }
            case Device d -> {
                try {
                    if (!(output instanceof JavaSoundOutput sound)) throw new UnsupportedOperationException();
                    d.result().complete(sound.device(d.name(), writtenFrames));
                } catch (AudioOutput.AudioOutputException | RuntimeException e) {
                    // 两条线都无法打开时保留原输出，不能让设备指令触发引擎 fail()。
                    LOG.log(Level.WARNING, "音频设备操作失败", e);
                    d.result().completeExceptionally(e);
                }
                return open;
            }
            case Shutdown s -> {
                return open;
            }
        }
    }

    private static double clampMs(TrackRef t, double ms) {
        return Math.max(0, Math.min(ms, t.durationMs()));
    }

    private void resetTimeline(double idleMs) {
        synchronized (posLock) {
            timelineValid = false;
            idlePositionMs = idleMs;
            markers.clear();
            writtenFrames = 0;
        }
    }

    private void doOpen(OpenReq r) throws InterruptedException {
        closeDecoder();
        draining = false;
        pendLen = 0;
        pendOff = 0;
        silenceFrames = 0;
        ended = false;
        double start = clampMs(r.track, r.position.getAsDouble());
        resetTimeline(start);
        output.pause();
        output.flush();
        track = r.track;
        setState(PlaybackState.BUFFERING);
        long t0 = System.nanoTime();
        AudioStreamDecoder d;
        try {
            d = source.open(r.track, (long) start);
        } catch (TrackUnavailableException e) {
            lastError = e;
            setState(PlaybackState.UNAVAILABLE);
            return;
        } catch (IOException e) {
            lastError = e;
            LOG.log(Level.WARNING, "打开音频失败：" + r.track.key(), e);
            setState(PlaybackState.ERROR);
            return;
        }
        decoder = d;
        format = d.format();
        currentGain = targetGain();
        try {
            if (!format.equals(outputFormat)) {
                outputFormat = null;
                output.open(format);
                outputFormat = format;
            }
            if (r.play) {
                // 缓冲起播追赶补偿：打开 / 首包缓冲期间房间时间轴已经前进，起播前把这段跳过。
                for (int i = 0; i < 4; i++) {
                    double target = clampMs(r.track, r.position.getAsDouble());
                    long behind = format.msToFrames(target) - decoder.positionFrames();
                    if (behind <= format.msToFrames(2)) break;
                    if (format.framesToMs(behind) > CATCH_UP_REOPEN_MS) {
                        closeDecoder();
                        decoder = source.open(r.track, (long) target);
                        continue;
                    }
                    decoder.skipFrames(behind);
                }
            }
        } catch (TrackUnavailableException e) {
            lastError = e;
            closeDecoder();
            setState(PlaybackState.UNAVAILABLE);
            return;
        } catch (IOException | AudioOutput.AudioOutputException e) {
            lastError = e;
            LOG.log(Level.WARNING, "音频起播失败", e);
            closeDecoder();
            setState(PlaybackState.ERROR);
            return;
        }
        synchronized (posLock) {
            posFormat = format;
            markers.clear();
            writtenFrames = 0;
            markers.add(new Marker(0, decoder.positionFrames(), false));
            timelineValid = true;
        }
        lastOpenLatencyMs = (System.nanoTime() - t0) / 1e6;
        lastError = null;
        if (r.play) {
            output.resume();
            setState(PlaybackState.PLAYING);
        } else {
            setState(PlaybackState.PAUSED);
        }
    }

    private long writeHeadFrame() {
        return decoder.positionFrames() - pendLen / format.frameBytes();
    }

    private void nudgeInternal(double deltaMs) throws IOException {
        if (decoder == null) return;
        int fb = format.frameBytes();
        if (deltaMs > 0) {
            long frames = format.msToFrames(deltaMs);
            if (frames <= 0) return;
            if (silenceFrames > 0) {
                long c = Math.min(silenceFrames, frames);
                silenceFrames -= c;
                frames -= c;
            }
            long fromPend = Math.min(frames, pendLen / fb);
            pendOff += (int) (fromPend * fb);
            pendLen -= (int) (fromPend * fb);
            frames -= fromPend;
            if (frames > 0) decoder.skipFrames(frames);
            synchronized (posLock) {
                markers.add(new Marker(writtenFrames, writeHeadFrame(), silenceFrames > 0));
            }
        } else {
            long frames = format.msToFrames(-deltaMs);
            if (frames <= 0) return;
            synchronized (posLock) {
                if (silenceFrames == 0) markers.add(new Marker(writtenFrames, writeHeadFrame(), true));
            }
            silenceFrames += frames;
        }
    }

    /** 尽量写满设备缓冲；返回下一轮等待命令的毫秒数。 */
    private long pump() throws IOException {
        int fb = format.frameBytes();
        boolean progressed = false;
        for (int iter = 0; iter < 16; iter++) {
            if (silenceFrames > 0) {
                int bytes = (int) Math.min(zero.length / fb, silenceFrames) * fb;
                int w = output.write(zero, 0, bytes);
                if (w <= 0) return progressed ? 0 : 3;
                long f = w / fb;
                silenceFrames -= f;
                synchronized (posLock) {
                    writtenFrames += f;
                    if (silenceFrames == 0) markers.add(new Marker(writtenFrames, writeHeadFrame(), false));
                }
                progressed = true;
                continue;
            }
            if (pendLen == 0) {
                if (draining) {
                    long written;
                    synchronized (posLock) {
                        written = writtenFrames;
                    }
                    boolean timeout = System.nanoTime() - drainStartNanos > 3_000_000_000L;
                    if (output.playedFrames() >= written || timeout) finishTrack();
                    return 5;
                }
                int n = decoder.read(buf, 0, buf.length);
                if (n < 0) {
                    draining = true;
                    drainStartNanos = System.nanoTime();
                    return 5;
                }
                if (n == 0) return 3;
                applyVolume(buf, n);
                pendOff = 0;
                pendLen = n;
            }
            int w = output.write(buf, pendOff, pendLen);
            if (w <= 0) return progressed ? 0 : 3;
            pendOff += w;
            pendLen -= w;
            synchronized (posLock) {
                writtenFrames += w / fb;
            }
            progressed = true;
        }
        return 0;
    }

    private void finishTrack() {
        draining = false;
        TrackRef t = track;
        synchronized (posLock) {
            idlePositionMs = positionLocked();
            timelineValid = false;
        }
        closeDecoder();
        output.pause();
        output.flush();
        ended = true;
        setState(PlaybackState.IDLE);
        Listener l = listener;
        try {
            l.onTrackEnded(t);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "音频监听器异常", e);
        }
    }

    /** 逐帧应用增益，并以 {@link #GAIN_RAMP_MS} 的速率线性逼近目标增益。 */
    private void applyVolume(byte[] b, int n) {
        float target = targetGain();
        float g = currentGain;
        if (g == target && target >= 0.999f) return;
        int ch = format.channels();
        float step = (float) (1.0 / (GAIN_RAMP_MS / 1000.0 * format.sampleRate()));
        int fb = ch * 2;
        for (int i = 0; i + fb <= n; i += fb) {
            if (g < target) g = Math.min(target, g + step);
            else if (g > target) g = Math.max(target, g - step);
            for (int c = 0; c < ch; c++) {
                int o = i + c * 2;
                int s = (short) ((b[o] & 0xff) | (b[o + 1] << 8));
                int x = Math.round(s * g);
                b[o] = (byte) x;
                b[o + 1] = (byte) (x >> 8);
            }
        }
        currentGain = g;
    }

    /** 当前实际增益（测试 / 诊断用）。 */
    public float currentGain() {
        return currentGain;
    }

    private void fail(Throwable t) {
        lastError = t;
        LOG.log(Level.WARNING, "音频播放出错", t);
        synchronized (posLock) {
            idlePositionMs = positionLocked();
            timelineValid = false;
        }
        closeDecoder();
        output.pause();
        output.flush();
        setState(PlaybackState.ERROR);
    }

    private void closeDecoder() {
        if (decoder != null) {
            decoder.close();
            decoder = null;
        }
        pendLen = 0;
        silenceFrames = 0;
    }

    private void setState(PlaybackState s) {
        if (state == s) return;
        state = s;
        Listener l = listener;
        try {
            l.onStateChanged(s, track);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "音频监听器异常", e);
        }
    }
}
