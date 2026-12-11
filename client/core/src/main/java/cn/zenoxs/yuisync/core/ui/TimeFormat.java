package cn.zenoxs.yuisync.core.ui;

/** 进度时间格式化。 */
public final class TimeFormat {
    private TimeFormat() {
    }

    /** {@code 4:29} / {@code 1:02:03}；负数与 NaN 视为 0。 */
    public static String clock(double ms) {
        long total = Double.isNaN(ms) || ms < 0 ? 0 : (long) (ms / 1000);
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        if (h > 0) return h + ":" + two(m) + ":" + two(s);
        return m + ":" + two(s);
    }

    private static String two(long v) {
        return v < 10 ? "0" + v : Long.toString(v);
    }
}
