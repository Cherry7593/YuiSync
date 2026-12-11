package cn.zenoxs.yuisync.core.sync;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * NTP 风格时钟偏移估算器（docs/PROTOCOL.md §3）。
 * <ul>
 *   <li>{@code rtt = (t3 - t0) - (t2 - t1)}</li>
 *   <li>{@code offset = ((t1 - t0) + (t2 - t3)) / 2}，{@code estimatedServerNow = localNow + offset}</li>
 *   <li>保留最近 8 个样本，取 RTT 最小的 3 个样本的 offset 中位数，过滤偶发网络尖刺。</li>
 * </ul>
 * 线程安全。
 */
public final class ClockSync {
    public static final int WINDOW = 8;
    public static final int BEST = 3;

    public record Sample(double rttMs, double offsetMs) {
    }

    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private double offsetMs;
    private double rttMs = Double.NaN;

    /** 加入一个 4 时间戳样本，返回该样本。 */
    public synchronized Sample addSample(double t0, double t1, double t2, double t3) {
        double rtt = Math.max(0, (t3 - t0) - (t2 - t1));
        double offset = ((t1 - t0) + (t2 - t3)) / 2.0;
        Sample s = new Sample(rtt, offset);
        samples.addLast(s);
        while (samples.size() > WINDOW) samples.removeFirst();
        recompute();
        return s;
    }

    private void recompute() {
        List<Sample> best = new ArrayList<>(samples);
        best.sort(Comparator.comparingDouble(Sample::rttMs));
        best = best.subList(0, Math.min(BEST, best.size()));
        double[] offsets = best.stream().mapToDouble(Sample::offsetMs).sorted().toArray();
        double[] rtts = best.stream().mapToDouble(Sample::rttMs).sorted().toArray();
        offsetMs = median(offsets);
        rttMs = median(rtts);
    }

    private static double median(double[] sorted) {
        int n = sorted.length;
        if (n == 0) return 0;
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
    }

    /** 当前时钟偏移估计（服务端时间 - 本地时间），无样本时为 0。 */
    public synchronized double offsetMs() {
        return offsetMs;
    }

    /** RTT 最小 3 个样本的 RTT 中位数，无样本时为 NaN。 */
    public synchronized double rttMs() {
        return rttMs;
    }

    public synchronized int sampleCount() {
        return samples.size();
    }

    public synchronized boolean calibrated() {
        return !samples.isEmpty();
    }

    public synchronized void reset() {
        samples.clear();
        offsetMs = 0;
        rttMs = Double.NaN;
    }
}
