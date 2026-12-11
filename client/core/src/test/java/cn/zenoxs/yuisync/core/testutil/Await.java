package cn.zenoxs.yuisync.core.testutil;

import java.util.function.BooleanSupplier;

public final class Await {
    private Await() {
    }

    public static void until(String what, long timeoutMs, BooleanSupplier cond) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000;
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("等待超时：" + what);
            Thread.sleep(10);
        }
    }

    public static double percentile(double[] sorted, double p) {
        if (sorted.length == 0) return Double.NaN;
        double idx = p / 100.0 * (sorted.length - 1);
        int lo = (int) Math.floor(idx);
        int hi = (int) Math.ceil(idx);
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (idx - lo);
    }
}
