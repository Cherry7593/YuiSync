package cn.zenoxs.yuisync.core.sync;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClockSyncTest {

    /** 模拟一次对时：本地 t0 发出，单向延迟 up / down，服务端处理 proc。 */
    private static double[] exchange(double localT0, double trueOffset, double up, double down, double proc) {
        double t1 = localT0 + up + trueOffset;
        double t2 = t1 + proc;
        double t3 = localT0 + up + proc + down;
        return new double[]{localT0, t1, t2, t3};
    }

    @Test
    void exactOffsetWithSymmetricPath() {
        ClockSync c = new ClockSync();
        double[] s = exchange(1000, 4321.5, 12, 12, 1);
        ClockSync.Sample sample = c.addSample(s[0], s[1], s[2], s[3]);
        assertEquals(24, sample.rttMs(), 1e-9);
        assertEquals(4321.5, c.offsetMs(), 1e-9);
        assertEquals(24, c.rttMs(), 1e-9);
    }

    @Test
    void convergesUnderJitterAndOneWaySpikes() {
        Random rnd = new Random(42);
        double trueOffset = -2750;
        ClockSync c = new ClockSync();
        List<Double> naive = new ArrayList<>();
        double worstEstimate = 0;
        double worstNaive = 0;
        double t = 0;
        for (int i = 0; i < 200; i++) {
            t += 500;
            double up = 15 + rnd.nextGaussian() * 3;
            double down = 15 + rnd.nextGaussian() * 3;
            // 约 30% 样本出现严重的单向尖刺（排队 / 重传），会把单样本 offset 拉偏 100ms 以上。
            if (rnd.nextDouble() < 0.3) {
                if (rnd.nextBoolean()) up += 150 + rnd.nextDouble() * 250;
                else down += 150 + rnd.nextDouble() * 250;
            }
            double[] s = exchange(t, trueOffset, Math.max(1, up), Math.max(1, down), 0.5);
            ClockSync.Sample sample = c.addSample(s[0], s[1], s[2], s[3]);
            naive.add(sample.offsetMs());
            if (naive.size() > ClockSync.WINDOW) naive.remove(0);
            if (i >= ClockSync.WINDOW) {
                worstEstimate = Math.max(worstEstimate, Math.abs(c.offsetMs() - trueOffset));
                double mean = naive.stream().mapToDouble(Double::doubleValue).average().orElse(0);
                worstNaive = Math.max(worstNaive, Math.abs(mean - trueOffset));
            }
        }
        System.out.printf("ClockSync 抗抖动：最小 RTT 中位数估计最大误差 %.2fms，朴素滑窗均值最大误差 %.2fms%n",
                worstEstimate, worstNaive);
        assertTrue(worstEstimate < 20, "估计误差应 < 20ms，实际 " + worstEstimate);
        assertTrue(worstNaive > worstEstimate * 2, "低 RTT 中位数应显著优于朴素均值");
    }

    @Test
    void keepsOnlyLatestEightSamples() {
        ClockSync c = new ClockSync();
        // 两个 RTT 极低但 offset 错误的旧样本，会在滑窗外被淘汰。
        c.addSample(0, 500, 500, 1);
        c.addSample(10, 510, 510, 11);
        for (int i = 0; i < 8; i++) {
            double[] s = exchange(100 + i * 100, 100, 20, 20, 1);
            c.addSample(s[0], s[1], s[2], s[3]);
        }
        assertEquals(8, c.sampleCount());
        assertEquals(100, c.offsetMs(), 1e-9);
    }

    @Test
    void medianOfBestThreeIgnoresSingleOutlier() {
        ClockSync c = new ClockSync();
        double[][] samples = {
                exchange(0, 50, 10, 10, 0),      // rtt 20, offset 50
                exchange(100, 50, 11, 11, 0),    // rtt 22, offset 50
                exchange(200, 50, 1, 20, 0),     // rtt 21, offset 50 - 9.5（不对称）
                exchange(300, 50, 200, 5, 0),    // rtt 205，大尖刺
        };
        for (double[] s : samples) c.addSample(s[0], s[1], s[2], s[3]);
        assertEquals(50, c.offsetMs(), 1e-9);
        assertEquals(21, c.rttMs(), 1e-9);
    }

    @Test
    void negativeRttIsClampedAndResetClears() {
        ClockSync c = new ClockSync();
        ClockSync.Sample s = c.addSample(0, 10, 30, 5);
        assertEquals(0, s.rttMs(), 1e-9);
        c.reset();
        assertEquals(0, c.sampleCount());
        assertEquals(0, c.offsetMs(), 1e-9);
        assertTrue(Double.isNaN(c.rttMs()));
    }
}
