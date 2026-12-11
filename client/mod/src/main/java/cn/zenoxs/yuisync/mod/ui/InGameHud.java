package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.config.YuiSyncConfig;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.RoomController;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.ui.HudLayout;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.LyricDisplay;
import cn.zenoxs.yuisync.core.ui.Palette;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.core.ui.RoomView;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.YuiSyncSession;

/**
 * 游戏内极简 HUD：小封面 + 歌名 · 歌手 + 当前一行歌词 + 在线多人角标。按配置的四角位置 / 缩放 / 透明度绘制，
 * 不压准星与物品栏，无 3D 歌词与复杂动效。每帧只读内存快照与已上传纹理。
 */
public final class InGameHud {
    private static final int H = 34;
    private static final int ART = 26;
    private static final int MIN_W = 120;
    private static final int MAX_W = 220;

    private final YuiSyncSession session;

    public InGameHud(YuiSyncSession session) {
        this.session = session;
    }

    public void render(Gfx g) {
        YuiSyncConfig cfg = session.config();
        RoomController rooms = session.client().rooms();
        RoomSnapshot s = rooms.snapshot();
        if (s == null) return;
        boolean online = rooms.inOnlineRoom();
        boolean playing = s.timeline().status() == PlaybackStatus.PLAYING && s.currentItem() != null;
        if (!HudLayout.visible(cfg.hudEnabled(), playing, online, McBridge.hudHidden(), Screens.ownScreenOpen())) return;

        Palette p = Palette.of(cfg.theme());
        TrackRef track = s.currentItem() != null && s.timeline().status() != PlaybackStatus.STOPPED ? s.currentItem().track() : null;
        String line1 = track == null ? s.name() : RoomView.titleLine(track);
        String badge = RoomView.listenersBadge(s);
        double pos = rooms.expectedPositionMs();
        String line2 = track == null ? Labels.IDLE : LyricDisplay.at(session.lyrics().get(track), pos).hudLine();
        if (line2 == null) line2 = "";

        int badgeW = badge == null ? 0 : g.width("♫ " + badge) + 8;
        int textW = Math.max(g.width(line1) + badgeW + 6, g.width(line2));
        int w = Math.max(MIN_W, Math.min(MAX_W, ART + 14 + textW + 6));
        double scale = cfg.hudScale();
        Rect box = HudLayout.place(cfg.hudAnchor(), g.guiWidth(), g.guiHeight(), w, H, scale);

        g.push();
        g.translate(box.x(), box.y());
        g.scale((float) scale);
        g.opacity(cfg.hudOpacity());
        Rect r = new Rect(0, 0, w, H);
        g.panel(r, 3, Palette.alpha(p.surface(), 0.92), Palette.alpha(p.border(), 0.92));
        Rect art = new Rect(4, 4, ART, ART);
        UiTextures.Tex tex = track == null ? null : session.textures().cover(track.coverUrl());
        if (tex != null) {
            g.image(tex.id(), art.x(), art.y(), art.w(), art.h(), tex.width(), tex.height());
        } else {
            g.round(art, 2, p.dark() ? p.hover() : p.border());
            g.round(new Rect(art.x() + 9, art.y() + 9, 8, 8), 3, Palette.alpha(p.accent(), 0.6));
        }
        int tx = art.right() + 6;
        int right = w - 6;
        if (badge != null) right = right - g.width("♫ " + badge) - 6;
        if (line2.isEmpty()) {
            // 没有歌词（前奏 / 无歌词曲目）时单行垂直居中，不留空行
            if (badge != null) g.text("♫ " + badge, right + 6, 13, p.accent());
            g.text(line1, tx, 13, right - tx, p.text());
        } else {
            if (badge != null) g.text("♫ " + badge, right + 6, 6, p.accent());
            g.text(line1, tx, 6, right - tx, p.text());
            g.text(line2, tx, 19, w - 6 - tx, p.textDim());
        }
        if (track != null && !Double.isNaN(pos)) {
            int pw = (int) Math.round((w - 2) * Math.max(0, Math.min(1, pos / track.durationMs())));
            g.fill(1, H - 2, 1 + pw, H - 1, Palette.alpha(p.accent(), 0.8));
        }
        g.opacity(1);
        g.pop();
    }
}
