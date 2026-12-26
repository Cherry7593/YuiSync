package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.ui.Palette;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.core.ui.RisingEdgeDrag;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.YuiSyncKeys;
import cn.zenoxs.yuisync.mod.YuiSyncSession;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.function.DoubleConsumer;
import java.util.function.IntConsumer;

//? if >=26.1 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
//?} else {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}

/**
 * YuiSync 界面基类：原生 {@link Screen} + 即时模式的轻量组件（按钮 / 开关 / 分段 / 滑块 / 卡片 / 滚动区）。
 * <ul>
 *   <li>每帧绘制时登记点击热区，点击按上一帧热区分发；</li>
 *   <li>输入框全部是原版 {@link EditBox}（无边框，由本类画外框），保证中文输入法与焦点切换正常；</li>
 *   <li>滑块 / 进度条拖动走 {@link RisingEdgeDrag}：只认滑槽内左键上升沿，并每帧用物理左键状态兜底；</li>
 *   <li>渲染期间只读内存状态，绝不做网络 / 磁盘 I/O。</li>
 * </ul>
 */
public abstract class BaseScreen extends Screen {
    protected static final int PAD = 10;
    protected static final int GAP = 6;
    protected static final int ROW = 18;
    protected static final int BTN_H = 16;
    private static final long TOAST_MS = 3200;

    public enum Btn { PRIMARY, SECONDARY, GHOST, DANGER, SUCCESS }

    private record Hit(Rect r, Runnable action) {
    }

    /** 滑块 / 进度条拖动槽位：{@code live} 拖动中实时回调，{@code commit} 松开时提交。 */
    protected static final class DragSlot {
        final RisingEdgeDrag drag = new RisingEdgeDrag(McBridge.leftMouseDown());
        final DoubleConsumer live;
        final DoubleConsumer commit;

        DragSlot(DoubleConsumer live, DoubleConsumer commit) {
            this.live = live;
            this.commit = commit;
        }

        public RisingEdgeDrag drag() {
            return drag;
        }
    }

    private static final class InputSlot {
        final EditBox box;
        final Runnable submit;
        final String hint;
        Rect chrome = Rect.EMPTY;
        Boolean styledDark;

        InputSlot(EditBox box, String hint, Runnable submit) {
            this.box = box;
            this.hint = hint;
            this.submit = submit;
        }
    }

    /** 滚动区状态（跨帧保存）。 */
    protected static final class Scroll {
        double offset;
        int content;
        Rect viewport = Rect.EMPTY;

        void clamp() {
            int max = Math.max(0, content - viewport.h());
            offset = Math.max(0, Math.min(max, offset));
        }

        public void reset() {
            offset = 0;
        }
    }

    protected final YuiSyncSession session;
    protected Palette p = Palette.DARK;
    protected int mouseX = -1;
    protected int mouseY = -1;
    private final List<Hit> hits = new ArrayList<>();
    private final List<DragSlot> drags = new ArrayList<>();
    private final List<InputSlot> inputs = new ArrayList<>();
    private final List<Scroll> frameScrolls = new ArrayList<>();
    private final Deque<Rect> clips = new ArrayDeque<>();
    private final Map<String, Float> hoverAnim = new HashMap<>();
    /** 本帧悬停提示（绘制时登记，最后画在最上层）。 */
    private String tooltip;
    private long lastFrameNanos;
    private float frameDt;

    protected BaseScreen(YuiSyncSession session, String title) {
        super(Component.literal(title));
        this.session = session;
    }

    // ======================= 生命周期 =======================

    @Override
    protected final void init() {
        inputs.clear();
        drags.clear();
        build();
    }

    /** 创建输入框与拖动槽（init / 尺寸变化时调用，需保留已输入内容）。 */
    protected void build() {
    }

    /** 每帧绘制内容（自绘部分，在原版控件之下）。 */
    protected abstract void draw(Gfx g, float delta);

    /** 每 tick（主线程）。 */
    protected void update() {
    }

    @Override
    public void tick() {
        update();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void removed() {
        for (DragSlot s : drags) s.drag.cancel();
        super.removed();
    }

    // ======================= 渲染入口（版本适配） =======================

    //? if >=26.1 {
    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        renderAll(new Gfx(g), mx, my, delta);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
        // 背景由 draw() 自绘（不使用原版模糊，避免每帧重复模糊与额外开销）
    }

    private void widgetsPass(Gfx g, int mx, int my, float delta) {
        super.extractRenderState(g.raw(), mx, my, delta);
    }
    //?} else {
    /*@Override
    public void render(GuiGraphics g, int mx, int my, float delta) {
        renderAll(new Gfx(g), mx, my, delta);
    }

    @Override
    public void renderBackground(GuiGraphics g, int mx, int my, float delta) {
        // 背景由 draw() 自绘（不使用原版模糊，避免每帧重复模糊与额外开销）
    }

    private void widgetsPass(Gfx g, int mx, int my, float delta) {
        super.render(g.raw(), mx, my, delta);
    }
    *///?}

    /** 完整绘制一帧（弹窗用 {@code mx = my = -1} 把父界面画成背景）。 */
    public final void renderAll(Gfx g, int mx, int my, float delta) {
        p = Palette.of(session.config().theme());
        mouseX = mx;
        mouseY = my;
        long now = System.nanoTime();
        frameDt = lastFrameNanos == 0 ? 0 : Math.min(0.1f, (now - lastFrameNanos) / 1e9f);
        lastFrameNanos = now;
        tooltip = null;
        hits.clear();
        frameScrolls.clear();
        clips.clear();
        boolean down = McBridge.leftMouseDown();
        for (DragSlot s : drags) s.drag.poll(down);
        draw(g, delta);
        styleInputs();
        widgetsPass(g, mx, my, delta);
        if (McBridge.currentScreen() == this) {
            drawTooltip(g);
            drawToast(g);
        }
    }

    // ======================= 输入 =======================

    @Override
    public boolean mouseClicked(MouseButtonEvent e, boolean doubleClick) {
        double x = e.x();
        double y = e.y();
        boolean left = e.button() == InputConstants.MOUSE_BUTTON_LEFT;
        int dragButton = left ? RisingEdgeDrag.LEFT : -1;
        boolean started = false;
        for (DragSlot s : drags) {
            if (s.drag.press(dragButton, x, y)) {
                started = true;
                if (s.live != null) s.live.accept(s.drag.fraction());
            }
        }
        if (started) {
            setFocused(null);
            return true;
        }
        if (super.mouseClicked(e, doubleClick)) return true;
        for (InputSlot in : inputs) {
            if (in.box.isVisible() && in.chrome.contains(x, y)) {
                setFocused(in.box);
                return true;
            }
        }
        setFocused(null);
        if (!left) return false;
        for (int i = hits.size() - 1; i >= 0; i--) {
            Hit h = hits.get(i);
            if (h.r.contains(x, y)) {
                McBridge.playClickSound();
                h.action.run();
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent e) {
        boolean consumed = false;
        int dragButton = e.button() == InputConstants.MOUSE_BUTTON_LEFT ? RisingEdgeDrag.LEFT : -1;
        for (DragSlot s : drags) {
            OptionalDouble f = s.drag.release(dragButton, e.x());
            if (f.isPresent()) {
                consumed = true;
                if (s.commit != null) s.commit.accept(f.getAsDouble());
            }
        }
        return consumed || super.mouseReleased(e);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent e, double dx, double dy) {
        for (DragSlot s : drags) {
            if (s.drag.dragging()) {
                s.drag.move(e.x());
                if (s.live != null) s.live.accept(s.drag.fraction());
                return true;
            }
        }
        return super.mouseDragged(e, dx, dy);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double h, double v) {
        for (int i = frameScrolls.size() - 1; i >= 0; i--) {
            Scroll s = frameScrolls.get(i);
            if (s.viewport.contains(x, y)) {
                s.offset -= v * 18;
                s.clamp();
                return true;
            }
        }
        return super.mouseScrolled(x, y, h, v);
    }

    @Override
    public boolean keyPressed(KeyEvent e) {
        int key = e.key();
        GuiEventListener f = getFocused();
        if ((key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER) && f instanceof EditBox eb) {
            for (InputSlot in : inputs) {
                if (in.box == eb && in.submit != null) {
                    in.submit.run();
                    return true;
                }
            }
        }
        if (!(f instanceof EditBox) && YuiSyncKeys.matchesOpen(e)) {
            onClose();
            return true;
        }
        return super.keyPressed(e);
    }

    // ======================= 输入框 =======================

    /** 创建原版输入框（无边框，外框由 {@link #inputChrome} 绘制）。 */
    protected EditBox input(String hint, int maxLength, String value, Runnable submit) {
        EditBox box = new EditBox(font, 0, 0, 100, 10, Component.literal(hint));
        box.setBordered(false);
        box.setTextShadow(false);
        box.setMaxLength(maxLength);
        if (value != null) box.setValue(value);
        box.moveCursorToStart(false);
        addRenderableWidget(box);
        inputs.add(new InputSlot(box, hint, submit));
        return box;
    }

    private void styleInputs() {
        for (InputSlot in : inputs) {
            if (in.styledDark != null && in.styledDark == p.dark()) continue;
            in.styledDark = p.dark();
            in.box.setTextColor(p.text());
            in.box.setTextColorUneditable(p.textDim());
        }
    }

    /** 画输入框外框并把原版 EditBox 摆进去；{@code r == null} 时隐藏。 */
    protected void inputChrome(Gfx g, EditBox box, Rect r) {
        InputSlot slot = null;
        for (InputSlot in : inputs) if (in.box == box) slot = in;
        if (slot == null) return;
        if (r == null) {
            box.setVisible(false);
            slot.chrome = Rect.EMPTY;
            if (getFocused() == box) setFocused(null);
            return;
        }
        Rect clip = clips.peek();
        boolean fullyVisible = clip == null || intersect(r, clip).equals(r);
        if (!fullyVisible) {
            // 原版 EditBox 在滚动裁剪之外绘制：部分滚出视口时隐藏控件、只画被裁剪的外框与文字，并让出焦点。
            box.setVisible(false);
            slot.chrome = Rect.EMPTY;
            if (getFocused() == box) setFocused(null);
            g.panel(r, 2, p.dark() ? p.bg() : p.surface(), p.border());
            String v = box.getValue().isEmpty() ? slot.hint : box.getValue();
            g.text(v, r.x() + 6, r.y() + (r.h() - 8) / 2, r.w() - 12, box.getValue().isEmpty() ? p.textDim() : p.text());
            return;
        }
        box.setVisible(true);
        slot.chrome = r;
        boolean focused = box.isFocused();
        boolean hover = isHover(r);
        g.panel(r, 2, p.dark() ? p.bg() : p.surface(), focused ? p.accent() : hover ? Palette.mix(p.border(), p.textDim(), 0.4) : p.border());
        box.setX(r.x() + 6);
        box.setY(r.y() + (r.h() - 8) / 2);
        box.setWidth(Math.max(10, r.w() - 12));
        // 占位文字自绘（原版 hint 自带样式，浅色主题下对比不对）
        if (box.getValue().isEmpty()) g.text(slot.hint, box.getX(), box.getY(), r.w() - 12, p.textDim());
    }

    // ======================= 拖动 =======================

    protected DragSlot dragSlot(DoubleConsumer live, DoubleConsumer commit) {
        DragSlot s = new DragSlot(live, commit);
        drags.add(s);
        return s;
    }

    /**
     * 滑槽：细轨道 + 已播放段 + 圆点；热区上下各放宽 5px（但仍要求按下发生在热区内）。
     *
     * @return 实际显示的比例（拖动中为预览）
     */
    protected double slider(Gfx g, DragSlot slot, Rect track, double fraction, boolean enabled) {
        return slider(g, slot, track, fraction, enabled, 5);
    }

    /** @param slop 按下热区相对滑槽上下放宽的像素（进度条传 0：严格以滑槽区域为准） */
    protected double slider(Gfx g, DragSlot slot, Rect track, double fraction, boolean enabled, int slop) {
        Rect hot = slop > 0 ? track.growY(slop) : track;
        Rect c = clips.peek();
        // 滚动区内只有可见部分可拖（被裁掉的滑槽不响应按下）。
        slot.drag.setTrack(c == null ? hot : intersect(hot, c), enabled);
        double f = slot.drag.display(fraction);
        boolean active = enabled && (slot.drag.dragging() || isHover(hot));
        int ty = track.y() + track.h() / 2 - 1;
        g.round(new Rect(track.x(), ty, track.w(), 3), 1, p.border());
        int fx = track.x() + (int) Math.round(track.w() * f);
        g.round(new Rect(track.x(), ty, Math.max(0, fx - track.x()), 3), 1, enabled ? p.accent() : p.textDim());
        if (enabled) {
            int k = active ? 7 : 5;
            g.round(new Rect(fx - k / 2, ty + 1 - k / 2, k, k), 2, active ? p.accentHover() : p.accent());
        }
        return f;
    }

    // ======================= 热区与悬停 =======================

    protected boolean isHover(Rect r) {
        if (!r.contains(mouseX, mouseY)) return false;
        Rect c = clips.peek();
        return c == null || c.contains(mouseX, mouseY);
    }

    /** 登记点击热区（在滚动区内自动与可视区求交），返回是否悬停。 */
    protected boolean hit(Rect r, Runnable action) {
        Rect c = clips.peek();
        Rect eff = c == null ? r : intersect(r, c);
        if (eff.w() > 0 && eff.h() > 0 && action != null) hits.add(new Hit(eff, action));
        return isHover(r);
    }

    private static Rect intersect(Rect a, Rect b) {
        int x1 = Math.max(a.x(), b.x());
        int y1 = Math.max(a.y(), b.y());
        int x2 = Math.min(a.right(), b.right());
        int y2 = Math.min(a.bottom(), b.bottom());
        return new Rect(x1, y1, Math.max(0, x2 - x1), Math.max(0, y2 - y1));
    }

    /** 平滑悬停系数 0–1（约 80ms 过渡）。 */
    protected float hoverT(String id, boolean hovered) {
        float t = hoverAnim.getOrDefault(id, 0f);
        float target = hovered ? 1f : 0f;
        t += (target - t) * Math.min(1f, frameDt * 14f);
        if (Math.abs(target - t) < 0.01f) t = target;
        hoverAnim.put(id, t);
        return t;
    }

    // ======================= 组件 =======================

    protected int btnW(Gfx g, String label) {
        return g.width(label) + 14;
    }

    protected void button(Gfx g, Rect r, String label, Btn style, boolean enabled, Runnable action) {
        boolean hover = enabled && hit(r, enabled ? action : null);
        float t = hoverT("b" + r.x() + ":" + r.y() + ":" + label, hover);
        int bg;
        int fg;
        int border = 0;
        switch (style) {
            case PRIMARY -> {
                bg = enabled ? Palette.mix(p.accent(), p.accentHover(), t) : p.border();
                fg = enabled ? p.onAccent() : p.textDim();
            }
            case SECONDARY -> {
                bg = Palette.mix(p.surface(), p.hover(), t);
                border = p.border();
                fg = enabled ? p.text() : p.textDim();
            }
            case SUCCESS -> {
                bg = Palette.mix(Palette.alpha(p.online(), 0.22), Palette.alpha(p.online(), 0.34), t);
                border = Palette.alpha(p.online(), 0.72);
                fg = p.online();
            }
            case DANGER -> {
                bg = Palette.alpha(p.hover(), t);
                fg = enabled ? p.danger() : p.textDim();
            }
            default -> {
                bg = Palette.alpha(p.hover(), t);
                fg = enabled ? Palette.mix(p.textDim(), p.text(), t) : Palette.alpha(p.textDim(), 0.5);
            }
        }
        if (border != 0) g.panel(r, 2, bg, border);
        else if ((bg >>> 24) != 0) g.round(r, 2, bg);
        String s = g.trim(label, r.w() - 6);
        g.text(s, r.x() + (r.w() - g.width(s)) / 2, r.y() + (r.h() - 8) / 2, enabled ? fg : Palette.alpha(fg, 0.6));
    }

    /** 右对齐依次放按钮的小工具：返回按钮矩形，游标左移。 */
    protected Rect takeRight(Gfx g, int[] cursorRight, int y, String label) {
        int w = btnW(g, label);
        cursorRight[0] -= w;
        Rect r = new Rect(cursorRight[0], y, w, BTN_H);
        cursorRight[0] -= 4;
        return r;
    }

    protected void card(Gfx g, Rect r) {
        g.panel(r, 3, p.surface(), p.border());
    }

    /** 可点击的整行卡片（悬停变色）。 */
    protected boolean hoverCard(Gfx g, Rect r, String id, Runnable action) {
        boolean hover = hit(r, action);
        float t = hoverT(id, hover);
        g.panel(r, 3, Palette.mix(p.surface(), p.hover(), t), p.border());
        return hover;
    }

    /** 开关（20×10）。 */
    protected void switchAt(Gfx g, int x, int y, boolean on, boolean enabled) {
        Rect track = new Rect(x, y, 20, 10);
        int bg = on ? (enabled ? p.accent() : Palette.alpha(p.accent(), 0.45)) : p.border();
        g.round(track, 3, bg);
        int kx = on ? x + 11 : x + 1;
        g.round(new Rect(kx, y + 1, 8, 8), 3, on ? p.onAccent() : (p.dark() ? p.textDim() : p.surface()));
    }

    /** 标签 + 右侧开关的整行（整行可点）。 */
    protected void toggleRow(Gfx g, Rect row, String label, boolean on, boolean enabled, Runnable toggle) {
        boolean hover = enabled && hit(row, toggle);
        float t = hoverT("t" + label, hover);
        if (t > 0) g.round(row, 2, Palette.alpha(p.hover(), t));
        g.text(label, row.x() + 4, row.y() + (row.h() - 8) / 2, row.w() - 34, enabled ? p.text() : p.textDim());
        switchAt(g, row.right() - 24, row.y() + (row.h() - 10) / 2, on, enabled);
    }

    /** 分段选择。 */
    protected void segmented(Gfx g, Rect r, String[] labels, int selected, boolean enabled, IntConsumer pick) {
        g.panel(r, 2, p.dark() ? p.bg() : p.hover(), p.border());
        int n = labels.length;
        for (int i = 0; i < n; i++) {
            int x0 = r.x() + 1 + (r.w() - 2) * i / n;
            int x1 = r.x() + 1 + (r.w() - 2) * (i + 1) / n;
            Rect cell = new Rect(x0, r.y() + 1, x1 - x0, r.h() - 2);
            final int idx = i;
            boolean hover = enabled && i != selected && hit(cell, () -> pick.accept(idx));
            if (i == selected) g.round(cell, 2, enabled ? p.accent() : p.border());
            else if (hover) g.round(cell, 2, p.hover());
            int fg = i == selected ? (enabled ? p.onAccent() : p.text()) : hover ? p.text() : p.textDim();
            String s = g.trim(labels[i], cell.w() - 4);
            g.text(s, cell.x() + (cell.w() - g.width(s)) / 2, cell.y() + (cell.h() - 8) / 2, fg);
        }
    }

    /** 小胶囊标签，返回宽度。 */
    protected int tag(Gfx g, int x, int y, String s, int fg, int bg) {
        int w = g.width(s) + 6;
        g.round(new Rect(x, y, w, 11), 2, bg);
        g.text(s, x + 3, y + 2, fg);
        return w;
    }

    /** 状态圆点（5×5）。 */
    protected void dot(Gfx g, int x, int y, int color) {
        g.round(new Rect(x, y, 5, 5), 2, color);
    }

    /** 数字角标（右上角）。 */
    protected void badge(Gfx g, int right, int y, int n) {
        if (n <= 0) return;
        String s = n > 99 ? "99+" : Integer.toString(n);
        int w = Math.max(9, g.width(s) + 4);
        Rect r = new Rect(right - w + 3, y - 3, w, 9);
        g.round(r, 3, p.danger());
        g.text(s, r.x() + (w - g.width(s)) / 2 + 1, r.y() + 1, 0xFFFFFFFF);
    }

    /** 专辑封面：纹理就绪前（及无封面曲目）画简洁默认封面。 */
    protected void cover(Gfx g, Rect r, String url) {
        Rect c = clips.peek();
        if (c != null) {
            Rect vis = intersect(r, c);
            if (vis.w() == 0 || vis.h() == 0) return; // 滚动区外的行不请求封面（避免无谓地占满 LRU）
        }
        UiTextures.Tex t = session.textures().cover(url);
        if (t != null) {
            g.image(t.id(), r.x(), r.y(), r.w(), r.h(), t.width(), t.height());
            return;
        }
        g.round(r, 2, p.dark() ? p.hover() : p.border());
        int inner = Math.max(4, Math.min(r.w(), r.h()) / 3);
        Rect disc = new Rect(r.x() + (r.w() - inner) / 2, r.y() + (r.h() - inner) / 2, inner, inner);
        g.round(disc, Math.max(1, inner / 2), Palette.alpha(p.accent(), 0.55));
        int hole = Math.max(1, inner / 5);
        g.round(new Rect(disc.x() + (inner - hole) / 2, disc.y() + (inner - hole) / 2, hole, hole), 0,
                p.dark() ? p.hover() : p.border());
    }

    /** 分区标题，返回标题下方 y。 */
    protected int section(Gfx g, int x, int y, String title, int count) {
        g.text(title, x, y, p.text());
        if (count > 0) g.text(String.valueOf(count), x + g.width(title) + 4, y, p.textDim());
        return y + 13;
    }

    // ======================= 滚动区 =======================

    /** 开始滚动区：裁剪到视口并返回内容起始 y。 */
    protected int beginScroll(Gfx g, Rect viewport, Scroll s) {
        s.viewport = viewport;
        s.clamp();
        frameScrolls.add(s);
        g.scissor(viewport);
        clips.push(viewport);
        return viewport.y() - (int) Math.round(s.offset);
    }

    /** 结束滚动区：记录内容高度、夹紧偏移并画细滚动条。 */
    protected void endScroll(Gfx g, Scroll s, int contentHeight) {
        clips.pop();
        g.endScissor();
        s.content = contentHeight;
        s.clamp();
        Rect v = s.viewport;
        if (contentHeight > v.h() && v.h() > 0) {
            int barH = Math.max(12, v.h() * v.h() / contentHeight);
            int maxOff = contentHeight - v.h();
            int barY = v.y() + (int) ((v.h() - barH) * (s.offset / maxOff));
            g.round(new Rect(v.right() - 2, barY, 2, barH), 1, Palette.alpha(p.textDim(), 0.5));
        }
    }

    // ======================= 背景 / 提示 =======================

    protected void background(Gfx g) {
        g.fill(0, 0, width, height, p.bg());
    }

    /** 鼠标悬停在 {@code r} 上时显示提示。 */
    protected void tooltip(Rect r, String text) {
        if (isHover(r)) tooltip = text;
    }

    private void drawTooltip(Gfx g) {
        if (tooltip == null) return;
        List<String> lines = g.wrap(tooltip, Math.min(200, width - 24), 3);
        int w = 0;
        for (String line : lines) w = Math.max(w, g.width(line));
        w += 10;
        int h = lines.size() * 10 + 6;
        int x = Math.max(4, Math.min(mouseX + 8, width - w - 4));
        int y = mouseY - h - 4 >= 4 ? mouseY - h - 4 : mouseY + 12;
        g.nextLayer();
        g.panel(new Rect(x, y, w, h), 3, p.surface(), p.border());
        for (int i = 0; i < lines.size(); i++) g.text(lines.get(i), x + 5, y + 4 + i * 10, p.text());
    }

    private void drawToast(Gfx g) {
        YuiSyncSession.Notice n = session.lastNotice();
        if (n == null) return;
        long age = System.currentTimeMillis() - n.atMs();
        if (age < 0 || age > TOAST_MS) return;
        double in = age < 140 ? age / 140.0 : 1.0;
        double out = age > TOAST_MS - 320 ? (TOAST_MS - age) / 320.0 : 1.0;
        double a = Math.max(0.0, Math.min(in, out));
        int slide = (int) Math.round((1.0 - in) * 6.0);
        String s = g.trim(n.text(), Math.min(width - 48, 380));
        int status = n.error() ? p.danger() : p.online();
        int w = g.width(s) + 28;
        Rect r = new Rect((width - w) / 2, 30 - slide, w, 22);
        int bg = Palette.mix(p.surface(), status, p.dark() ? 0.16f : 0.10f);
        g.nextLayer();
        g.opacity(a);
        g.panel(r, 4, bg, Palette.alpha(status, 0.78));
        g.fill(r.x() + 1, r.y() + 3, r.x() + 3, r.bottom() - 3, status);
        dot(g, r.x() + 8, r.y() + 9, status);
        g.text(s, r.x() + 18, r.y() + 7, n.error() ? p.danger() : p.text());
        g.opacity(1);
    }

    /** 统一异步操作反馈：失败提示，成功可选提示。 */
    protected <T> void after(java.util.concurrent.CompletableFuture<T> f, java.util.function.Consumer<T> onOk) {
        f.whenComplete((v, e) -> McBridge.onMain(() -> {
            if (e != null) session.toastError(e);
            else if (onOk != null) onOk.accept(v);
        }));
    }
}
