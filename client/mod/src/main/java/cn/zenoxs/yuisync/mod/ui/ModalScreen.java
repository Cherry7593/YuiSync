package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.YuiSyncSession;

/**
 * 轻量弹窗：把父界面画成背景（不响应悬停），新开一层画半透明遮罩与居中面板。关闭回到父界面。
 */
public abstract class ModalScreen extends BaseScreen {
    protected final BaseScreen parent;
    protected Rect panel = Rect.EMPTY;

    protected ModalScreen(YuiSyncSession session, BaseScreen parent, String title) {
        super(session, title);
        this.parent = parent;
    }

    /** 面板期望尺寸（会被屏幕尺寸收敛）。 */
    protected abstract int panelWidth();

    protected abstract int panelHeight();

    @Override
    protected void build() {
        if (parent != null && (parent.width != width || parent.height != height)) parent.resize(width, height);
        buildModal();
    }

    protected void buildModal() {
    }

    @Override
    public void onClose() {
        McBridge.setScreen(parent);
    }

    @Override
    protected final void draw(Gfx g, float delta) {
        if (parent != null) parent.renderAll(g, -1, -1, delta);
        else background(g);
        g.nextLayer();
        g.fill(0, 0, width, height, p.scrim());
        int w = Math.min(panelWidth(), width - 24);
        int h = Math.min(panelHeight(), height - 20);
        panel = new Rect((width - w) / 2, (height - h) / 2, w, h);
        g.panel(panel, 4, p.surface(), p.border());
        g.text(title.getString(), panel.x() + PAD, panel.y() + PAD, p.text());
        Rect close = new Rect(panel.right() - PAD - 12, panel.y() + PAD - 3, 14, 14);
        boolean hover = hit(close, this::onClose);
        if (hover) g.round(close, 2, p.hover());
        g.cross(close.x() + 4, close.y() + 4, 6, hover ? p.text() : p.textDim());
        // 点击面板外关闭
        hitOutside();
        drawModal(g, new Rect(panel.x() + PAD, panel.y() + PAD + 16, panel.w() - 2 * PAD, panel.h() - 2 * PAD - 16), delta);
    }

    private void hitOutside() {
        hit(new Rect(0, 0, width, panel.y()), this::onClose);
        hit(new Rect(0, panel.bottom(), width, height - panel.bottom()), this::onClose);
        hit(new Rect(0, panel.y(), panel.x(), panel.h()), this::onClose);
        hit(new Rect(panel.right(), panel.y(), width - panel.right(), panel.h()), this::onClose);
    }

    /** 面板内容区（标题以下）。 */
    protected abstract void drawModal(Gfx g, Rect body, float delta);
}
