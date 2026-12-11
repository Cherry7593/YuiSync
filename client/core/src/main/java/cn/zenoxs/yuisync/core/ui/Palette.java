package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.config.YuiSyncConfig;

/**
 * 双色视觉系统（严格按 docs/DESIGN.md）。所有颜色为不透明 ARGB；需要透明度时用 {@link #alpha(int, double)}。
 *
 * @param onAccent 强调色按钮上的文字
 * @param online   在线绿点
 * @param offline  离线灰点
 * @param danger   危险操作 / 错误
 * @param warnBg   降级提示条底色
 * @param scrim    弹窗遮罩
 */
public record Palette(boolean dark, int bg, int surface, int hover, int border, int text, int textDim, int accent,
                      int accentHover, int onAccent, int online, int offline, int danger, int warnBg, int scrim) {

    public static final Palette DARK = new Palette(true,
            0xFF14161A, 0xFF1C1F26, 0xFF232731, 0xFF2A2F3A, 0xFFF2F4F8, 0xFF9AA3B2, 0xFFE88B5A,
            0xFFEE9C70, 0xFF14161A, 0xFF4CC38A, 0xFF5C6370, 0xFFE5484D, 0xFF3A2A20, 0xB0000000);

    public static final Palette LIGHT = new Palette(false,
            0xFFF6F7F9, 0xFFFFFFFF, 0xFFF0F2F6, 0xFFE2E6ED, 0xFF181B20, 0xFF667085, 0xFFD9723F,
            0xFFC9642F, 0xFFFFFFFF, 0xFF2FA36B, 0xFFB4BBC6, 0xFFD93036, 0xFFFBEDE4, 0x80181B20);

    public static Palette of(YuiSyncConfig.Theme theme) {
        return theme == YuiSyncConfig.Theme.LIGHT ? LIGHT : DARK;
    }

    /** 把颜色的不透明度乘以 {@code opacity}（0–1）。 */
    public static int alpha(int argb, double opacity) {
        int a = (argb >>> 24) & 0xFF;
        int na = (int) Math.round(a * Math.max(0, Math.min(1, opacity)));
        return (na << 24) | (argb & 0x00FFFFFF);
    }

    /** 两色线性插值（含 alpha），t ∈ [0,1]。用于细腻的悬停过渡。 */
    public static int mix(int from, int to, double t) {
        double k = Math.max(0, Math.min(1, t));
        int out = 0;
        for (int shift = 0; shift <= 24; shift += 8) {
            int a = (from >>> shift) & 0xFF;
            int b = (to >>> shift) & 0xFF;
            out |= ((int) Math.round(a + (b - a) * k) & 0xFF) << shift;
        }
        return out;
    }
}
