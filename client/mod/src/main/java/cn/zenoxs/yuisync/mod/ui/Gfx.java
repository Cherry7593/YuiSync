package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.ui.Palette;
import cn.zenoxs.yuisync.core.ui.Rect;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;

//? if >=26.1 {
import net.minecraft.client.gui.GuiGraphicsExtractor;
//?} else {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}

/**
 * 原生 GUI 绘制的极薄版本适配层：1.21.11 的 {@code GuiGraphics} 与 26.x 的 {@code GuiGraphicsExtractor} 只在本类里区分。
 * 只用纯色填充、原版字体与动态纹理，零外部渲染依赖。可选整体透明度（HUD 用）。只在渲染线程使用。
 */
public final class Gfx {
    public static final String ELLIPSIS = "…";

    //? if >=26.1 {
    private final GuiGraphicsExtractor g;
    //?} else {
    /*private final GuiGraphics g;
    *///?}
    public final Font font;
    private double opacity = 1.0;

    //? if >=26.1 {
    public Gfx(GuiGraphicsExtractor g) {
        this.g = g;
        this.font = Minecraft.getInstance().font;
    }

    public GuiGraphicsExtractor raw() {
        return g;
    }
    //?} else {
    /*public Gfx(GuiGraphics g) {
        this.g = g;
        this.font = Minecraft.getInstance().font;
    }

    public GuiGraphics raw() {
        return g;
    }
    *///?}

    /** 之后所有绘制的整体不透明度（0–1）。 */
    public Gfx opacity(double v) {
        this.opacity = Math.max(0, Math.min(1, v));
        return this;
    }

    private int c(int argb) {
        return opacity >= 1 ? argb : Palette.alpha(argb, opacity);
    }

    public int guiWidth() {
        return g.guiWidth();
    }

    public int guiHeight() {
        return g.guiHeight();
    }

    // ---------------- 填充 ----------------

    public void fill(int x1, int y1, int x2, int y2, int argb) {
        if (x2 <= x1 || y2 <= y1) return;
        g.fill(x1, y1, x2, y2, c(argb));
    }

    public void rect(Rect r, int argb) {
        fill(r.x(), r.y(), r.right(), r.bottom(), argb);
    }

    /** 1px 细边框。 */
    public void outline(Rect r, int argb) {
        fill(r.x(), r.y(), r.right(), r.y() + 1, argb);
        fill(r.x(), r.bottom() - 1, r.right(), r.bottom(), argb);
        fill(r.x(), r.y() + 1, r.x() + 1, r.bottom() - 1, argb);
        fill(r.right() - 1, r.y() + 1, r.right(), r.bottom() - 1, argb);
    }

    /** 圆角矩形（按 GUI 像素逐行收缩角部，radius 1–3）。 */
    public void round(Rect r, int radius, int argb) {
        int rad = Math.max(0, Math.min(radius, Math.min(r.w(), r.h()) / 2));
        if (rad == 0) {
            rect(r, argb);
            return;
        }
        for (int i = 0; i < rad; i++) {
            int inset = inset(rad, i);
            fill(r.x() + inset, r.y() + i, r.right() - inset, r.y() + i + 1, argb);
            fill(r.x() + inset, r.bottom() - i - 1, r.right() - inset, r.bottom() - i, argb);
        }
        fill(r.x(), r.y() + rad, r.right(), r.bottom() - rad, argb);
    }

    private static int inset(int rad, int row) {
        double d = rad - row - 0.5;
        return (int) Math.round(rad - Math.sqrt(Math.max(0, rad * rad - d * d)));
    }

    /** 带 1px 边框的圆角面板。 */
    public void panel(Rect r, int radius, int fillArgb, int borderArgb) {
        round(r, radius, borderArgb);
        round(r.inset(1), Math.max(0, radius - 1), fillArgb);
    }

    // ---------------- 文字 ----------------

    public int lineHeight() {
        return font.lineHeight;
    }

    public int width(String s) {
        return s == null ? 0 : font.width(s);
    }

    /** 超宽时截断并加省略号。 */
    public String trim(String s, int maxWidth) {
        if (s == null) return "";
        if (maxWidth <= 0) return "";
        if (font.width(s) <= maxWidth) return s;
        int ell = font.width(ELLIPSIS);
        if (maxWidth <= ell) return "";
        return font.plainSubstrByWidth(s, maxWidth - ell) + ELLIPSIS;
    }

    /** 按宽度折行（最多 {@code maxLines} 行，末行超出加省略号）。 */
    public java.util.List<String> wrap(String s, int maxWidth, int maxLines) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (s == null || s.isEmpty() || maxWidth <= 0) return out;
        String rest = s;
        while (!rest.isEmpty() && out.size() < maxLines) {
            if (out.size() == maxLines - 1 || font.width(rest) <= maxWidth) {
                out.add(trim(rest, maxWidth));
                break;
            }
            String head = font.plainSubstrByWidth(rest, maxWidth);
            if (head.isEmpty()) head = rest.substring(0, 1);
            out.add(head);
            rest = rest.substring(head.length()).stripLeading();
        }
        return out;
    }

    public void text(String s, int x, int y, int argb) {
        if (s == null || s.isEmpty()) return;
        //? if >=26.1 {
        g.text(font, s, x, y, c(argb), false);
        //?} else {
        /*g.drawString(font, s, x, y, c(argb), false);
        *///?}
    }

    /** 截断后绘制，返回实际宽度。 */
    public int text(String s, int x, int y, int maxWidth, int argb) {
        String t = trim(s, maxWidth);
        text(t, x, y, argb);
        return width(t);
    }

    public void textCentered(String s, int cx, int y, int argb) {
        text(s, cx - width(s) / 2, y, argb);
    }

    public void textRight(String s, int right, int y, int argb) {
        text(s, right - width(s), y, argb);
    }

    // ---------------- 纹理 ----------------

    /** 把整张 {@code texW×texH} 动态纹理拉伸绘制到 {@code w×h}。 */
    public void image(Identifier id, int x, int y, int w, int h, int texW, int texH) {
        g.blit(RenderPipelines.GUI_TEXTURED, id, x, y, 0f, 0f, w, h, texW, texH, texW, texH, c(0xFFFFFFFF));
    }

    // ---------------- 裁剪 / 变换 / 层 ----------------

    public void scissor(Rect r) {
        g.enableScissor(r.x(), r.y(), r.right(), r.bottom());
    }

    public void endScissor() {
        g.disableScissor();
    }

    public void push() {
        g.pose().pushMatrix();
    }

    public void pop() {
        g.pose().popMatrix();
    }

    public void translate(float x, float y) {
        g.pose().translate(x, y);
    }

    public void scale(float s) {
        g.pose().scale(s, s);
    }

    /** 之后绘制的内容整体压在之前所有内容（含文字）之上：弹窗 / 提示用。 */
    public void nextLayer() {
        g.nextStratum();
    }

    // ---------------- 像素图标 ----------------

    /** 实心向右三角（播放）。 */
    public void triangleRight(int x, int y, int h, int argb) {
        int half = h / 2;
        for (int i = 0; i < h; i++) {
            int len = (i <= half ? i : h - 1 - i) + 1;
            fill(x, y + i, x + len, y + i + 1, argb);
        }
    }

    /** 实心向左三角。 */
    public void triangleLeft(int right, int y, int h, int argb) {
        int half = h / 2;
        for (int i = 0; i < h; i++) {
            int len = (i <= half ? i : h - 1 - i) + 1;
            fill(right - len, y + i, right, y + i + 1, argb);
        }
    }

    /** 小叉号。 */
    public void cross(int x, int y, int size, int argb) {
        for (int i = 0; i < size; i++) {
            fill(x + i, y + i, x + i + 1, y + i + 1, argb);
            fill(x + size - 1 - i, y + i, x + size - i, y + i + 1, argb);
        }
    }
}
