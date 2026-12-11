package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol;
import cn.zenoxs.yuisync.core.config.YuiSyncConfig;
import cn.zenoxs.yuisync.core.config.YuiSyncConfig.HudAnchor;
import cn.zenoxs.yuisync.core.netease.NeteaseAccount;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.core.ui.Steps;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.YuiSyncSession;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;

import java.util.Locale;

/**
 * 界面三：极简设置页（单页扁平，无多级菜单）。音频 / 游戏内 HUD / 外观 / 账号与服务。改动即时生效并落盘。
 */
public final class SettingsScreen extends BaseScreen {
    private static final int MAX_W = 380;
    private static final int LABEL_W = 92;

    private final Screen back;
    private final Scroll scroll = new Scroll();
    private EditBox server;
    private DragSlot volume;
    private DragSlot cache;
    private DragSlot hudScale;
    private DragSlot hudOpacity;
    /** 缓存档位拖动中的预览下标（-1 = 未拖动）。 */
    private int cachePreview = -1;
    private boolean clearing;

    public SettingsScreen(YuiSyncSession session, Screen back) {
        super(session, Messages.Settings.TITLE);
        this.back = back;
    }

    @Override
    protected void build() {
        YuiSyncConfig c = session.config();
        String prev = server == null ? c.serverUrl() : server.getValue();
        server = input("https://", 256, prev, this::saveServer);
        volume = dragSlot(f -> session.setVolume(vol(f), false), f -> session.setVolume(vol(f), true));
        cache = dragSlot(f -> cachePreview = cacheIndex(f), f -> {
            cachePreview = -1;
            session.setCacheLimitMb(Steps.CACHE_PRESETS_MB[cacheIndex(f)]);
        });
        hudScale = dragSlot(f -> c.setHudScale(scale(f)), f -> {
            c.setHudScale(scale(f));
            session.saveConfig();
        });
        hudOpacity = dragSlot(f -> c.setHudOpacity(opacity(f)), f -> {
            c.setHudOpacity(opacity(f));
            session.saveConfig();
        });
        session.ncm().ensureAccount();
    }

    private static int vol(double f) {
        return (int) Steps.value(f, 0, 100, 1);
    }

    private static int cacheIndex(double f) {
        return (int) Steps.value(f, 0, Steps.CACHE_PRESETS_MB.length - 1, 1);
    }

    private static double scale(double f) {
        return Steps.value(f, YuiSyncConfig.HUD_SCALE_MIN, YuiSyncConfig.HUD_SCALE_MAX, 0.05);
    }

    private static double opacity(double f) {
        return Steps.value(f, YuiSyncConfig.HUD_OPACITY_MIN, 1.0, 0.05);
    }

    @Override
    public void onClose() {
        McBridge.setScreen(back);
    }

    @Override
    protected void draw(Gfx g, float delta) {
        background(g);
        YuiSyncConfig c = session.config();
        int cw = Math.min(MAX_W, width - 2 * PAD);
        int left = (width - cw) / 2;
        int bw = btnW(g, Labels.RETURN);
        button(g, new Rect(left, 8, bw, BTN_H), Labels.RETURN, Btn.GHOST, true, this::onClose);
        g.text(Messages.Settings.TITLE, left + bw + 8, 12, p.text());

        Rect view = new Rect(left - 4, 30, cw + 10, height - 36);
        int y0 = beginScroll(g, view, scroll);
        int y = y0;
        int x = left;

        // ---------------- 音频 ----------------
        y = group(g, x, y, cw, Labels.SECTION_AUDIO);
        y = sliderRow(g, x, y, cw, Messages.Settings.VOLUME, volume, Steps.fraction(c.volume(), 0, 100), c.volume() + "%");
        toggleRow(g, new Rect(x - 4, y, cw + 8, ROW), Messages.Settings.DUCK, c.duckOnUnfocus(), true,
                () -> session.setDuck(!c.duckOnUnfocus()));
        y += ROW + 2;
        int idx = cachePreview >= 0 ? cachePreview : Steps.cachePresetIndex(c.cacheLimitMb());
        int clearW = btnW(g, Messages.Settings.CLEAR_CACHE);
        y = sliderRow(g, x, y, cw - clearW - 6, Messages.Settings.CACHE_LIMIT, cache,
                Steps.fraction(idx, 0, Steps.CACHE_PRESETS_MB.length - 1), Steps.cacheLabel(Steps.CACHE_PRESETS_MB[idx]));
        button(g, new Rect(x + cw - clearW, y - ROW - 1, clearW, BTN_H), Messages.Settings.CLEAR_CACHE, Btn.SECONDARY,
                !clearing, this::clearCache);
        y += 8;

        // ---------------- HUD ----------------
        y = group(g, x, y, cw, Labels.SECTION_HUD);
        toggleRow(g, new Rect(x - 4, y, cw + 8, ROW), Messages.Settings.HUD_ENABLED, c.hudEnabled(), true, () -> {
            c.setHudEnabled(!c.hudEnabled());
            session.saveConfig();
        });
        y += ROW + 2;
        g.text(Messages.Settings.HUD_POSITION, x, y + 5, LABEL_W - 4, p.text());
        String[] pos = {Labels.POS_TOP_LEFT, Labels.POS_TOP_RIGHT, Labels.POS_BOTTOM_LEFT, Labels.POS_BOTTOM_RIGHT};
        segmented(g, new Rect(x + LABEL_W, y, cw - LABEL_W, 16), pos, c.hudAnchor().ordinal(), c.hudEnabled(), i -> {
            c.setHudAnchor(HudAnchor.values()[i]);
            session.saveConfig();
        });
        y += ROW + 2;
        y = sliderRow(g, x, y, cw, Messages.Settings.HUD_SCALE, hudScale,
                Steps.fraction(c.hudScale(), YuiSyncConfig.HUD_SCALE_MIN, YuiSyncConfig.HUD_SCALE_MAX),
                String.format(Locale.ROOT, "%.2fx", c.hudScale()));
        y = sliderRow(g, x, y, cw, Messages.Settings.HUD_OPACITY, hudOpacity,
                Steps.fraction(c.hudOpacity(), YuiSyncConfig.HUD_OPACITY_MIN, 1.0), Math.round(c.hudOpacity() * 100) + "%");
        y += 8;

        // ---------------- 外观 ----------------
        y = group(g, x, y, cw, Labels.SECTION_LOOK);
        g.text(Messages.Settings.THEME, x, y + 5, LABEL_W - 4, p.text());
        segmented(g, new Rect(x + LABEL_W, y, Math.min(160, cw - LABEL_W), 16),
                new String[]{Messages.Settings.DARK, Messages.Settings.LIGHT}, c.theme().ordinal(), true, i -> {
                    c.setTheme(YuiSyncConfig.Theme.values()[i]);
                    session.saveConfig();
                });
        y += ROW + 10;

        // ---------------- 账号与服务 ----------------
        y = group(g, x, y, cw, Labels.SECTION_ACCOUNT);
        g.text(Messages.Settings.SERVER, x, y + 5, LABEL_W - 4, p.text());
        int saveW = btnW(g, Messages.Settings.SAVE_RECONNECT);
        inputChrome(g, server, new Rect(x + LABEL_W, y, cw - LABEL_W - saveW - 4, BTN_H));
        button(g, new Rect(x + cw - saveW, y, saveW, BTN_H), Messages.Settings.SAVE_RECONNECT, Btn.PRIMARY, true, this::saveServer);
        y += ROW + 4;
        String pushed = session.bridge().pushedUrlInUse(c.serverUrl());
        if (pushed != null) {
            g.text(Messages.Bridge.usingPushedUrl(ServerBridgeProtocol.displayHost(pushed)), x + LABEL_W, y, cw - LABEL_W, p.textDim());
            y += 14;
        }
        g.text(Labels.NETEASE_ACCOUNT, x, y + 5, LABEL_W - 4, p.text());
        NeteaseAccount acc = session.ncm().account();
        if (acc == null) {
            int lw = btnW(g, Labels.QR_LOGIN);
            button(g, new Rect(x + LABEL_W, y, lw, BTN_H), Labels.QR_LOGIN, Btn.PRIMARY, true,
                    () -> McBridge.setScreen(new QrLoginScreen(session, this)));
        } else {
            int ow = btnW(g, Messages.Settings.LOGOUT);
            g.text(acc.nickname() + (acc.vip() ? "  " + Labels.VIP : ""), x + LABEL_W, y + 5, cw - LABEL_W - ow - 8, p.textDim());
            button(g, new Rect(x + cw - ow, y, ow, BTN_H), Messages.Settings.LOGOUT, Btn.DANGER, true,
                    () -> after(session.ncm().logout(), v -> session.toast(Messages.NETEASE_LOGGED_OUT)));
        }
        y += ROW + 6;
        endScroll(g, scroll, y - y0);
    }

    private int group(Gfx g, int x, int y, int w, String title) {
        g.text(title, x, y + 2, p.accent());
        g.fill(x + g.width(title) + 6, y + 6, x + w, y + 7, p.border());
        return y + 15;
    }

    private int sliderRow(Gfx g, int x, int y, int w, String label, DragSlot slot, double fraction, String value) {
        g.text(label, x, y + 5, LABEL_W - 4, p.text());
        int valW = 42;
        Rect track = new Rect(x + LABEL_W, y + 6, w - LABEL_W - valW - 6, 4);
        slider(g, slot, track, fraction, true);
        g.textRight(value, x + w, y + 5, p.textDim());
        return y + ROW + 2;
    }

    private void saveServer() {
        String url = server.getValue().trim();
        if (url.isEmpty()) return;
        after(session.connect(url, false), v -> session.toast(Messages.CONNECTED));
    }

    private void clearCache() {
        clearing = true;
        session.clearCache().whenComplete((v, e) -> McBridge.onMain(() -> {
            clearing = false;
            if (e != null) session.toastError(e);
            else session.toast(Messages.Settings.CACHE_CLEARED);
        }));
    }
}
