package cn.zenoxs.yuisync.core.ui;

/** 界面坐标系下的整数矩形（GUI 缩放后的像素）。 */
public record Rect(int x, int y, int w, int h) {
    public static final Rect EMPTY = new Rect(0, 0, 0, 0);

    public int right() {
        return x + w;
    }

    public int bottom() {
        return y + h;
    }

    public boolean contains(double px, double py) {
        return w > 0 && h > 0 && px >= x && px < x + w && py >= y && py < y + h;
    }

    /** 横向比例（夹到 0–1）。 */
    public double fractionX(double px) {
        if (w <= 0) return 0;
        return Math.max(0, Math.min(1, (px - x) / w));
    }

    public Rect inset(int d) {
        return new Rect(x + d, y + d, Math.max(0, w - 2 * d), Math.max(0, h - 2 * d));
    }

    /** 上下各扩展 {@code dy}（细滑槽的点击热区）。 */
    public Rect growY(int dy) {
        return new Rect(x, y - dy, w, h + 2 * dy);
    }
}
