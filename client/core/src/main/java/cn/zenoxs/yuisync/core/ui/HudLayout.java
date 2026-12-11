package cn.zenoxs.yuisync.core.ui;

import cn.zenoxs.yuisync.core.config.YuiSyncConfig.HudAnchor;

/**
 * 游戏内 HUD 摆放：四角锚点 + 缩放，保证不压准星（屏幕中心）与物品栏（底部居中 182×22 + 血量 / 饥饿 / 经验约 40px）。
 */
public final class HudLayout {
    /** 与屏幕边缘的距离。 */
    public static final int MARGIN = 6;
    /** 原版物品栏宽度与底部状态区高度（物品栏 + 经验条 + 血量 / 护甲 / 饥饿两行）。 */
    static final int HOTBAR_W = 182;
    static final int BOTTOM_RESERVED = 62;
    /** 准星周围保留区。 */
    static final int CROSSHAIR_CLEAR = 12;

    private HudLayout() {
    }

    /**
     * @param w     HUD 未缩放宽度
     * @param h     HUD 未缩放高度
     * @param scale 缩放倍率
     * @return 缩放后 HUD 在屏幕上的包围盒
     */
    public static Rect place(HudAnchor anchor, int screenW, int screenH, int w, int h, double scale) {
        int sw = (int) Math.ceil(w * scale);
        int sh = (int) Math.ceil(h * scale);
        boolean right = anchor == HudAnchor.TOP_RIGHT || anchor == HudAnchor.BOTTOM_RIGHT;
        boolean bottom = anchor == HudAnchor.BOTTOM_LEFT || anchor == HudAnchor.BOTTOM_RIGHT;
        int x = right ? screenW - MARGIN - sw : MARGIN;
        int y = bottom ? screenH - MARGIN - sh : MARGIN;
        if (bottom) {
            int hotbarL = (screenW - HOTBAR_W) / 2;
            int hotbarR = hotbarL + HOTBAR_W;
            boolean overlapsHotbar = x < hotbarR && x + sw > hotbarL;
            if (overlapsHotbar) y = Math.min(y, screenH - BOTTOM_RESERVED - MARGIN - sh);
        }
        // 小窗口下仍要避开准星：与中心保留区相交则沿垂直方向推开。
        int cx = screenW / 2;
        int cy = screenH / 2;
        boolean coversCrosshair = x < cx + CROSSHAIR_CLEAR && x + sw > cx - CROSSHAIR_CLEAR
                && y < cy + CROSSHAIR_CLEAR && y + sh > cy - CROSSHAIR_CLEAR;
        if (coversCrosshair) y = bottom ? Math.max(0, cy + CROSSHAIR_CLEAR) : Math.max(0, cy - CROSSHAIR_CLEAR - sh);
        x = Math.max(0, Math.min(x, Math.max(0, screenW - sw)));
        y = Math.max(0, Math.min(y, Math.max(0, screenH - sh)));
        return new Rect(x, y, sw, sh);
    }

    /** HUD 显示条件：开启 HUD 且（正在播放 或 处于在线房间），并且未隐藏界面（F1）、没打开 YuiSync 自己的界面。 */
    public static boolean visible(boolean hudEnabled, boolean playing, boolean inOnlineRoom, boolean guiHidden,
                                  boolean ownScreenOpen) {
        return hudEnabled && (playing || inOnlineRoom) && !guiHidden && !ownScreenOpen;
    }
}
