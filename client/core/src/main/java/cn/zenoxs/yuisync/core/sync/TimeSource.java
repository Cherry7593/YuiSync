package cn.zenoxs.yuisync.core.sync;

/**
 * 本地时间源（毫秒，含小数）。基于单调时钟外推，避免系统时间被 NTP 调整时引起跳变。
 */
@FunctionalInterface
public interface TimeSource {
    double nowMs();

    /** 系统时间锚点 + 单调时钟外推。 */
    static TimeSource monotonic() {
        return skewed(0);
    }

    /** 带固定偏差的时间源（测试用：模拟本机时钟不准）。 */
    static TimeSource skewed(double skewMs) {
        final double baseWall = System.currentTimeMillis() + skewMs;
        final long baseNano = System.nanoTime();
        return () -> baseWall + (System.nanoTime() - baseNano) / 1_000_000.0;
    }
}
