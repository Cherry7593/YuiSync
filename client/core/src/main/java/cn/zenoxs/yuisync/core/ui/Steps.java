package cn.zenoxs.yuisync.core.ui;

/** 滑块数值 ↔ 比例换算（带步进吸附）。 */
public final class Steps {
    /** 缓存上限可选档位（MB）。 */
    public static final int[] CACHE_PRESETS_MB = {128, 256, 500, 1024, 2048, 4096, 8192};

    private Steps() {
    }

    public static double fraction(double value, double min, double max) {
        if (max <= min) return 0;
        return Math.max(0, Math.min(1, (value - min) / (max - min)));
    }

    /** 比例 → 数值，按 {@code step} 吸附并夹到 [min, max]。 */
    public static double value(double fraction, double min, double max, double step) {
        double f = Math.max(0, Math.min(1, fraction));
        double v = min + f * (max - min);
        if (step > 0) v = min + Math.round((v - min) / step) * step;
        v = Math.max(min, Math.min(max, v));
        return Math.round(v * 1000.0) / 1000.0;
    }

    /** 当前缓存上限最接近的档位下标。 */
    public static int cachePresetIndex(int mb) {
        int best = 0;
        for (int i = 1; i < CACHE_PRESETS_MB.length; i++) {
            if (Math.abs(CACHE_PRESETS_MB[i] - mb) < Math.abs(CACHE_PRESETS_MB[best] - mb)) best = i;
        }
        return best;
    }

    public static String cacheLabel(int mb) {
        return mb >= 1024 && mb % 1024 == 0 ? (mb / 1024) + " GB" : mb + " MB";
    }
}
