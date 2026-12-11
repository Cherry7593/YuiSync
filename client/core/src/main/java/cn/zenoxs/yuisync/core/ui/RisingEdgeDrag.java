package cn.zenoxs.yuisync.core.ui;

import java.util.OptionalDouble;

/**
 * 进度条 / 滑块的拖动状态机：<b>只有</b>「左键在滑槽区域内的上升沿」才能开始拖动，松开（下降沿）才提交。
 * <ul>
 *   <li>界面打开时若左键仍按着（切屏 / 游戏按键残留），必须先观察到一次松开才会「上膛」；</li>
 *   <li>按下发生在滑槽外、按住后再滑进来，都不会开始拖动；</li>
 *   <li>拖动中丢失松开事件（窗口失焦 / 切屏），由每帧 {@link #poll(boolean)} 发现物理左键已松开后直接取消，不提交。</li>
 * </ul>
 * 纯逻辑，只在渲染线程使用。
 */
public final class RisingEdgeDrag {
    public static final int LEFT = 0;

    private Rect track = Rect.EMPTY;
    private boolean enabled;
    /** 已观察到左键处于松开状态，之后的按下才算有效上升沿。 */
    private boolean armed;
    /** 最近一次已知的物理左键状态。 */
    private boolean down;
    private boolean dragging;
    private double fraction;

    /**
     * @param leftDownAtOpen 创建时（界面打开瞬间）左键是否按着
     */
    public RisingEdgeDrag(boolean leftDownAtOpen) {
        this.down = leftDownAtOpen;
        this.armed = !leftDownAtOpen;
    }

    /** 每帧布局后更新滑槽区域与可用性（无控制权时置灰，不可拖）。 */
    public void setTrack(Rect r, boolean canDrag) {
        this.track = r;
        this.enabled = canDrag;
        if (!canDrag) dragging = false;
    }

    /** 鼠标按下事件。返回 true 表示开始了一次拖动（事件已消费）。 */
    public boolean press(int button, double x, double y) {
        if (button != LEFT) return false;
        boolean risingEdge = armed && !down;
        down = true;
        if (!risingEdge || !enabled || !track.contains(x, y) || track.w() <= 0) return false;
        dragging = true;
        fraction = track.fractionX(x);
        return true;
    }

    public void move(double x) {
        if (dragging) fraction = track.fractionX(x);
    }

    /** 鼠标松开事件：正在拖动时返回最终比例（0–1）供提交 seek。 */
    public OptionalDouble release(int button, double x) {
        if (button != LEFT) return OptionalDouble.empty();
        down = false;
        armed = true;
        if (!dragging) return OptionalDouble.empty();
        dragging = false;
        fraction = track.fractionX(x);
        return OptionalDouble.of(fraction);
    }

    /** 每帧用物理左键状态兜底：拖动中左键已松开却没收到松开事件 → 取消且不提交。 */
    public void poll(boolean physicallyDown) {
        if (!physicallyDown) {
            if (dragging) dragging = false;
            down = false;
            armed = true;
        }
    }

    /** 失焦 / 关闭界面：取消拖动并重新要求一次松开。 */
    public void cancel() {
        dragging = false;
        armed = false;
        down = true;
    }

    /** 当前滑槽热区（含放宽的上下边距）。 */
    public Rect track() {
        return track;
    }

    public boolean dragging() {
        return dragging;
    }

    /** 拖动中的预览比例。 */
    public double fraction() {
        return fraction;
    }

    /** 拖动时显示拖动预览，否则显示真实进度。 */
    public double display(double actualFraction) {
        return dragging ? fraction : Math.max(0, Math.min(1, actualFraction));
    }
}
