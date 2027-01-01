package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.FavoritesStore;
import cn.zenoxs.yuisync.core.netease.NeteaseClient;
import cn.zenoxs.yuisync.core.netease.NeteasePlaylist;
import cn.zenoxs.yuisync.core.netease.NeteaseTrack;
import cn.zenoxs.yuisync.core.netease.PersonalFmController;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.LyricDisplay;
import cn.zenoxs.yuisync.core.ui.Palette;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.core.ui.RoomLayout;
import cn.zenoxs.yuisync.core.ui.RoomView;
import cn.zenoxs.yuisync.core.ui.TimeFormat;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.NeteaseState;
import cn.zenoxs.yuisync.mod.YuiSyncSession;
import net.minecraft.client.gui.components.EditBox;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

/**
 * 界面二：音乐房间（私人 / 好友 / 公开统一界面）。左：封面 + 播控 + 歌词；中：搜歌点歌 + 共同队列 + 我的歌单 + 私人漫游 + 我的收藏；
 * 右：成员 + 邀请 + 房主设置。全部只读 {@link RoomSnapshot} 与内存状态，操作异步提交。
 */
public final class RoomScreen extends BaseScreen {
    private enum Tab { QUEUE, RESULTS, PLAYLISTS, FM, FAVORITES }

    private static Tab lastTab = Tab.QUEUE;
    private static final int MAX_W = 780;

    private final Scroll listScroll = new Scroll();
    private final Scroll memberScroll = new Scroll();
    private EditBox search;
    private DragSlot progress;
    private Tab tab = lastTab;
    /** 提交 seek 后、新时间轴到达前显示提交位置，避免进度条回跳。 */
    private double pendingSeek = Double.NaN;
    private long pendingSeekVersion;
    private long pendingSeekAt;
    private boolean busy;
    /** 正在拖动的曲目（roomId/itemId）。 */
    private String dragItem;
    /** 多选模式与已勾选曲目（网易云 ID）；列表变化（切 Tab / 重新搜索 / 换歌单）时自动清空。 */
    private boolean multi;
    private final Set<Long> selected = new LinkedHashSet<>();
    private Object selectionScope;
    /** 批量点歌提交中（防双击重复提交）。 */
    private boolean batchBusy;
    /** 单曲点歌在途防连点，与刚成功入队的短时就地反馈（1.8 秒）。 */
    private final Set<String> addingKeys = new HashSet<>();
    private final Map<String, Long> recentlyAddedAt = new HashMap<>();
    private static final long ADDED_BADGE_MS = 1800;
    private static final long QUEUE_PULSE_MS = 1400;
    private long queuePulseAt;
    /** 等待投票回执时防止重复提交；票数与高亮只读服务端快照。 */
    private boolean voteBusy;
    /** 单曲循环 / 置顶请求在途，防止重复提交。 */
    private boolean loopBusy;
    private boolean pinBusy;
    /** 正在落盘的收藏操作（账号/网易云 ID），防止重复提交。 */
    private final Set<String> favoriteBusy = new HashSet<>();
    /** 双击保护：落盘很快，第二击可能落在已翻转的按钮或上移的下一首上。 */
    private static final long FAVORITE_CLICK_GAP_MS = 300;
    private long favoriteClickAt;

    public RoomScreen(YuiSyncSession session) {
        super(session, Messages.Room.SHARED_QUEUE);
    }

    @Override
    protected void build() {
        String prev = search == null ? session.ncm().query() : search.getValue();
        // 歌单分享链接常带 userid / uct2 等参数，放宽长度上限。
        search = input(Messages.Room.SEARCH_HINT, 256, prev, this::doSearch);
        progress = dragSlot(f -> {
            // 按下（上升沿）时绑定当前曲目：拖动中切歌则作废，绝不把旧手势的位置提交给新歌。
            RoomSnapshot s = client().rooms().snapshot();
            if (dragItem == null && s != null && s.currentItem() != null) dragItem = s.roomId() + "/" + s.currentItem().itemId();
        }, this::commitSeek);
        session.ncm().ensureAccount();
        session.retryFavorites();
    }

    @Override
    public void onClose() {
        lastTab = tab;
        McBridge.setScreen(null);
    }

    private YuiSyncClient client() {
        return session.client();
    }

    // ======================= 绘制 =======================

    @Override
    protected void draw(Gfx g, float delta) {
        background(g);
        RoomSnapshot s = client().rooms().snapshot();
        if (s == null) return;
        String self = client().selfUuid();
        int cw = Math.min(MAX_W, width - 2 * PAD);
        int left = (width - cw) / 2;
        drawTopBar(g, s, left, 8, cw);

        int top = 32;
        int colH = height - top - 8;
        int leftW = clamp((int) (cw * 0.31), 132, 220);
        int rightW = clamp((int) (cw * 0.22), 108, 164);
        int midW = cw - leftW - rightW - 2 * GAP;
        Rect lc = new Rect(left, top, leftW, colH);
        Rect mc = new Rect(lc.right() + GAP, top, midW, colH);
        Rect rc = new Rect(mc.right() + GAP, top, rightW, colH);
        drawPlayer(g, s, self, lc);
        drawMiddle(g, s, self, mc);
        drawRight(g, s, self, rc);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------------- 顶栏 ----------------

    private void drawTopBar(Gfx g, RoomSnapshot s, int left, int y, int cw) {
        int[] cur = {left + cw};
        Rect settings = takeRight(g, cur, y, Labels.SETTINGS);
        button(g, settings, Labels.SETTINGS, Btn.GHOST, true, () -> Screens.settings(session, this));
        if (!s.local()) {
            Rect leave = takeRight(g, cur, y, Messages.Room.LEAVE);
            button(g, leave, Messages.Room.LEAVE, Btn.DANGER, !busy, this::leave);
            // 本服装有 YuiSync 插件：交给服务端 /yuisync share（复用服务端冷却与广播）。点击音效由 BaseScreen 统一播放。
            if (session.serverBridgeActive()) {
                Rect share = takeRight(g, cur, y, Messages.Bridge.SHARE_TO_CHAT);
                button(g, share, Messages.Bridge.SHARE_TO_CHAT, Btn.SECONDARY, true,
                        () -> McBridge.sendServerCommand("yuisync share"));
            }
        }
        int x = left;
        int bw = btnW(g, Labels.BACK);
        button(g, new Rect(x, y, bw, BTN_H), Labels.BACK, Btn.GHOST, true, () -> {
            lastTab = tab;
            Screens.lobby(session);
        });
        x += bw + 8;

        // 右侧：房间码 + 复制 / 本地升级按钮（从右往左排，剩余宽度给房间名）
        if (!s.local()) {
            Rect copy = takeRight(g, cur, y, Labels.COPY);
            button(g, copy, Labels.COPY, Btn.SECONDARY, true, () -> {
                McBridge.copyToClipboard(s.roomCode());
                session.toast(Messages.Room.CODE_COPIED);
            });
            String code = s.roomCode() == null ? "" : s.roomCode();
            int codeW = g.width(code) + 10;
            cur[0] -= codeW;
            Rect chip = new Rect(cur[0], y, codeW, BTN_H);
            g.panel(chip, 2, p.dark() ? p.bg() : p.hover(), p.border());
            g.text(code, chip.x() + 5, y + 4, p.accent());
            cur[0] -= 6;
        } else {
            Rect invite = takeRight(g, cur, y, Messages.Room.INVITE_FRIENDS_LISTEN);
            button(g, invite, Messages.Room.INVITE_FRIENDS_LISTEN, Btn.PRIMARY, !busy, this::upgradeAndInvite);
            Rect toOnline = takeRight(g, cur, y, Labels.TO_ONLINE);
            button(g, toOnline, Labels.TO_ONLINE, Btn.SECONDARY, !busy, () -> {
                if (Screens.requireOnline(session)) McBridge.setScreen(new CreateRoomScreen(session, this));
            });
        }
        // 官方频道恒为公开：用实心官方频道徽章代替可见性标签；窄屏优先保证徽章完整，房间名省略。
        boolean official = RoomView.isOfficial(s);
        String tagText = official ? Messages.Room.OFFICIAL_TAG : RoomView.visibilityTag(s.visibility());
        int tagW = g.width(tagText) + 6;
        int avail = cur[0] - x - 4;
        int nameMax = avail - tagW - 6;
        int nw = nameMax > 0 ? g.text(s.name(), x, y + 4, nameMax, p.text()) : 0;
        int tagFg = official ? p.onAccent() : s.local() ? p.textDim() : p.accent();
        int tagBg = official ? p.accent() : s.local() ? p.hover() : Palette.alpha(p.accent(), 0.16);
        if (tagW <= avail) tag(g, x + (nw > 0 ? nw + 6 : 0), y + 2, tagText, tagFg, tagBg);
    }

    // ---------------- 左栏：播放主区 ----------------

    private void drawPlayer(Gfx g, RoomSnapshot s, String self, Rect col) {
        card(g, col);
        int ix = col.x() + 10;
        int iw = col.w() - 20;
        QueueItem item = s.currentItem();
        boolean active = item != null && s.timeline().status() != PlaybackStatus.STOPPED;
        TrackRef track = active ? item.track() : null;
        boolean canControl = RoomView.canControl(s, self);
        boolean fmOn = session.ncm().fm().active();
        // 投票切歌：无控播权的在线成员可投票（有控播权者直接用播控）。
        boolean voting = !canControl && !s.local() && track != null && client().connectionState() == SyncConnection.State.CONNECTED;
        boolean showVoteProgress = canControl && RoomView.voteActive(s);

        // 无 VIP / 无版权降级提示（窄栏自动折两行）
        PlaybackState state = client().engine().state();
        String notice = track == null || (s.local() && state == PlaybackState.UNAVAILABLE) ? null
                : RoomView.degradeNotice(state, client().engine().lastError(), client().rooms().streamShareStatus());
        List<String> noticeLines = notice == null ? List.of() : g.wrap(notice, iw - 8, 2);
        // 封面按剩余空间自适应：先保证标题 / 提示 / 进度 / 播控 / 两行歌词放得下
        int reserved = 24 + (noticeLines.isEmpty() ? 0 : noticeLines.size() * 10 + 8) + 24 + 30 + 20 + 26 + (fmOn ? 18 : 0)
                + (showVoteProgress ? 14 : 0);
        int coverSize = Math.max(28, Math.min(Math.min(iw, 112), col.h() - 18 - reserved));
        Rect art = new Rect(col.x() + (col.w() - coverSize) / 2, col.y() + 10, coverSize, coverSize);
        cover(g, art, track == null ? null : track.coverUrl());
        int y = art.bottom() + 8;
        if (track == null) {
            g.textCentered(Labels.NOTHING_PLAYING, col.x() + col.w() / 2, y, p.textDim());
            y += 12;
        } else {
            String t = g.trim(track.title(), iw);
            g.textCentered(t, col.x() + col.w() / 2, y, p.text());
            String a = g.trim(RoomView.artists(track), iw);
            g.textCentered(a, col.x() + col.w() / 2, y + 11, p.textDim());
            y += 24;
        }

        if (!noticeLines.isEmpty()) {
            Rect bar = new Rect(ix, y, iw, noticeLines.size() * 10 + 4);
            g.round(bar, 2, p.warnBg());
            int ly = bar.y() + 3;
            for (String line : noticeLines) {
                g.text(line, bar.x() + 4, ly, p.accent());
                ly += 10;
            }
            y = bar.bottom() + 4;
        }

        // 进度条
        long dur = track == null ? 0 : track.durationMs();
        double pos = track == null ? 0 : client().rooms().expectedPositionMs();
        if (Double.isNaN(pos)) pos = 0;
        double frac = dur <= 0 ? 0 : pos / dur;
        if (!Double.isNaN(pendingSeek)) {
            boolean arrived = s.timeline().stateVersion() != pendingSeekVersion;
            if (arrived || System.currentTimeMillis() - pendingSeekAt > 1500) pendingSeek = Double.NaN;
            else frac = pendingSeek;
        }
        String itemKey = item == null ? null : s.roomId() + "/" + item.itemId();
        if (progress.drag().dragging() && dragItem != null && !dragItem.equals(itemKey)) {
            progress.drag().cancel();
            dragItem = null;
        }
        if (!progress.drag().dragging()) dragItem = null;
        // 滑槽区域即可点击区域（高 8px，细轨道居中绘制）；严格只认该区域内的左键上升沿。
        Rect track3 = new Rect(ix, y, iw, 8);
        double shown = slider(g, progress, track3, frac, canControl && track != null, 0);
        double shownMs = shown * dur;
        g.text(TimeFormat.clock(shownMs), ix, y + 10, p.textDim());
        g.textRight(TimeFormat.clock(dur), ix + iw, y + 10, p.textDim());
        y += 24;

        // 播控
        boolean playing = s.timeline().status() == PlaybackStatus.PLAYING;
        int cx = col.x() + col.w() / 2;
        Rect prev = new Rect(cx - 13 - 8 - 22, y, 22, 18);
        Rect play = new Rect(cx - 13, y - 2, 26, 22);
        Rect next = new Rect(cx + 13 + 8, y, 22, 18);
        boolean hasAnything = track != null || !s.queue().isEmpty();
        if (voting) {
            drawVote(g, s, self, cx, y, iw);
        } else {
            iconButton(g, prev, "prev", canControl && track != null, () -> after(client().seek(0), null));
            iconButton(g, play, playing ? "pause" : "play", canControl && hasAnything,
                    () -> after(playing ? client().pause() : client().play(), null));
            iconButton(g, next, "next", canControl && hasAnything, () -> after(client().skip(), null));
        }
        y += 30;
        RoomLayout.PlayerActions actions = RoomLayout.playerActions(ix, y - 4, iw, btnW(g, Messages.Room.LOOP_ON),
                btnW(g, Messages.Favorites.REMOVE));
        drawLoop(g, s, self, track != null, actions.loop());
        drawFavorite(g, track, actions.favorite());
        y += 20;
        if (showVoteProgress) {
            g.textCentered(g.trim(RoomView.voteLabel(s), iw), cx, y, p.textDim());
            y += 14;
        }

        // 漫游快捷条：「漫游中」徽标 + 「不喜欢」（已计入 reserved，不挤占封面与歌词）
        if (fmOn) {
            int tagW = g.width(Labels.FM_ACTIVE) + 6;
            int tw = btnW(g, Labels.FM_TRASH) - 4;
            int sx = cx - (tagW + 6 + tw) / 2;
            tag(g, sx, y + 2, Labels.FM_ACTIVE, p.onAccent(), p.accent());
            button(g, new Rect(sx + tagW + 6, y, tw, 14), Labels.FM_TRASH, Btn.GHOST, canTrash(s, self),
                    () -> session.ncm().fmTrash(s));
            y += 18;
        }

        // 歌词：当前高亮行 + 下一行
        if (track != null) {
            LyricDisplay ly = LyricDisplay.at(session.lyrics().get(track), pos);
            int maxY = col.bottom() - 10;
            if (ly.current() != null && y + 9 <= maxY) {
                g.textCentered(g.trim(ly.current(), iw), cx, y, p.accent());
                y += 12;
            }
            if (ly.translation() != null && y + 9 <= maxY) {
                g.textCentered(g.trim(ly.translation(), iw), cx, y, p.textDim());
                y += 12;
            }
            if (ly.next() != null && y + 9 <= maxY) {
                g.textCentered(g.trim(ly.next(), iw), cx, y, Palette.alpha(p.textDim(), 0.75));
            }
        }
    }

    /**
     * 投票切歌行：次级按钮，投票进行中显示票数进度。自己已投时只加一圈强调色描边微高亮，
     * 仍可点击（服务端幂等回 alreadyVoted，弹出定稿提示）。
     */
    private void drawVote(Gfx g, RoomSnapshot s, String self, int cx, int y, int maxW) {
        boolean voted = RoomView.hasVoted(s, self);
        String text = RoomView.voteLabel(s);
        String label = voteBusy ? "…" : text;
        int w = Math.min(maxW, Math.max(btnW(g, Messages.Room.VOTE_SKIP), btnW(g, text)) + 8);
        Rect r = new Rect(cx - w / 2, y, w, BTN_H);
        button(g, r, label, Btn.SECONDARY, !voteBusy, this::voteSkip);
        if (voted) {
            int c = Palette.alpha(p.accent(), 0.6);
            g.fill(r.x() + 1, r.y(), r.right() - 1, r.y() + 1, c);
            g.fill(r.x() + 1, r.bottom() - 1, r.right() - 1, r.bottom(), c);
            g.fill(r.x(), r.y() + 1, r.x() + 1, r.bottom() - 1, c);
            g.fill(r.right() - 1, r.y() + 1, r.right(), r.bottom() - 1, c);
        }
        int required = RoomView.voteRequired(s);
        if (required > 0) {
            double frac = Math.min(1.0, RoomView.voteCount(s) / (double) required);
            int bx = r.x() + 3;
            int bw = r.w() - 6;
            g.fill(bx, r.bottom() - 3, bx + bw, r.bottom() - 2, Palette.alpha(p.accent(), 0.25));
            g.fill(bx, r.bottom() - 3, bx + (int) Math.round(bw * frac), r.bottom() - 2, p.accent());
        }
    }

    /** 单曲循环开关：所有成员可见状态；无权限时置灰，点击给出权限提示。 */
    private void drawLoop(Gfx g, RoomSnapshot s, String self, boolean active, Rect r) {
        String denied = RoomView.loopPinDenied(s, self);
        boolean on = RoomView.singleLoop(s);
        button(g, r, RoomView.loopLabel(s), on ? Btn.PRIMARY : Btn.SECONDARY, denied == null && active && !loopBusy, () -> {
            loopBusy = true;
            client().setSingleLoop(!on, s.roomId(), s.currentItem().itemId()).whenComplete((v, e) -> McBridge.onMain(() -> {
                loopBusy = false;
                if (e != null) session.toastError(e);
                else session.toast(on ? Messages.Room.LOOP_DISABLED : Messages.Room.LOOP_ENABLED);
            }));
        });
        if (denied != null) hit(r, () -> session.toastError(denied));
        tooltip(r, denied == null ? Messages.Room.LOOP_TIP : denied);
    }

    /** 收藏 / 取消收藏当前歌曲：只写本机，与房间权限无关；操作绑定本帧显示的账号与曲目，切歌或切账号后不会误存。 */
    private void drawFavorite(Gfx g, TrackRef track, Rect r) {
        UUID account = session.accountId();
        FavoritesStore.View fav = session.favorites(account);
        long id = FavoritesStore.songId(track);
        boolean on = fav.ids().contains(id);
        // 读取失败时仍可点击：会重读文件，仍读不了则提示检查本地文件。
        boolean enabled = id > 0 && fav.state() != FavoritesStore.State.LOADING && !favoriteBusy.contains(account + "/" + id);
        button(g, r, on ? Messages.Favorites.REMOVE : Messages.Favorites.ADD, Btn.SECONDARY, enabled,
                () -> setFavorite(account, track, !on));
        tooltip(r, Messages.Favorites.LOCAL_ONLY);
    }

    private void setFavorite(UUID account, TrackRef track, boolean on) {
        long now = System.currentTimeMillis();
        if (Math.abs(now - favoriteClickAt) < FAVORITE_CLICK_GAP_MS) return;
        String key = account + "/" + FavoritesStore.songId(track);
        if (!favoriteBusy.add(key)) return;
        favoriteClickAt = now;
        session.setFavorite(account, track, on).whenComplete((v, e) -> McBridge.onMain(() -> {
            favoriteBusy.remove(key);
            if (e != null) session.toastError(e);
        }));
    }

    /** 置顶按钮；无权限时置灰，点击给出权限提示。 */
    private void drawPin(Gfx g, RoomSnapshot s, QueueItem q, String denied, Rect r) {
        button(g, r, Messages.Room.PIN, Btn.GHOST, denied == null && !pinBusy, () -> {
            pinBusy = true;
            client().pinInQueue(q.itemId(), s.roomId()).whenComplete((v, e) -> McBridge.onMain(() -> {
                pinBusy = false;
                if (e != null) session.toastError(e);
                else session.toast(Messages.Room.PINNED);
            }));
        });
        if (denied != null) hit(r, () -> session.toastError(denied));
        tooltip(r, denied == null ? Messages.Room.PIN_TIP : denied);
    }

    private void voteSkip() {
        if (voteBusy) return;
        voteBusy = true;
        client().voteSkip().whenComplete((r, e) -> McBridge.onMain(() -> {
            voteBusy = false;
            if (e != null) {
                session.toastError(e);
                return;
            }
            session.toast(Messages.voteSkipResult(r));
        }));
    }

    private void iconButton(Gfx g, Rect r, String kind, boolean enabled, Runnable action) {
        boolean primary = kind.equals("play") || kind.equals("pause");
        boolean hover = enabled && hit(r, action);
        float t = hoverT("ic" + kind + r.x(), hover);
        int fg;
        if (primary) {
            g.round(r, 4, enabled ? Palette.mix(p.accent(), p.accentHover(), t) : p.border());
            fg = enabled ? p.onAccent() : p.textDim();
        } else {
            if (t > 0) g.round(r, 3, Palette.alpha(p.hover(), t));
            fg = enabled ? Palette.mix(p.textDim(), p.text(), t) : Palette.alpha(p.textDim(), 0.45);
        }
        int cx = r.x() + r.w() / 2;
        int cy = r.y() + r.h() / 2;
        switch (kind) {
            case "play" -> g.triangleRight(cx - 3, cy - 4, 9, fg);
            case "pause" -> {
                g.fill(cx - 4, cy - 4, cx - 1, cy + 5, fg);
                g.fill(cx + 1, cy - 4, cx + 4, cy + 5, fg);
            }
            case "prev" -> {
                g.fill(cx - 5, cy - 4, cx - 3, cy + 5, fg);
                g.triangleLeft(cx + 4, cy - 4, 9, fg);
            }
            default -> {
                g.triangleRight(cx - 4, cy - 4, 9, fg);
                g.fill(cx + 3, cy - 4, cx + 5, cy + 5, fg);
            }
        }
    }

    private void commitSeek(double fraction) {
        RoomSnapshot s = client().rooms().snapshot();
        String bound = dragItem;
        dragItem = null;
        if (s == null || s.currentItem() == null) return;
        if (bound != null && !bound.equals(s.roomId() + "/" + s.currentItem().itemId())) return;
        long dur = s.currentItem().track().durationMs();
        long ms = Math.max(0, Math.min(dur - 1, Math.round(fraction * dur)));
        pendingSeek = fraction;
        pendingSeekVersion = s.timeline().stateVersion();
        pendingSeekAt = System.currentTimeMillis();
        after(client().seek(ms), null);
    }

    // ---------------- 中栏：点歌与队列 ----------------

    private void drawMiddle(Gfx g, RoomSnapshot s, String self, Rect col) {
        int sw = btnW(g, Messages.Room.SEARCH);
        Rect box = new Rect(col.x(), col.y(), col.w() - sw - 4, BTN_H + 2);
        inputChrome(g, search, box);
        button(g, new Rect(box.right() + 4, col.y() + 1, sw, BTN_H), Messages.Room.SEARCH, Btn.PRIMARY, true, this::doSearch);

        int ty = col.y() + 24;
        int qCount = s.queue().size();
        boolean qPulse = System.currentTimeMillis() - queuePulseAt <= QUEUE_PULSE_MS;
        boolean fmOn = session.ncm().fm().active();
        // 小窗口一行放不下时换行，避免压到右栏。
        List<Rect> tabs = RoomLayout.tabs(col.x(), ty, col.w(), 15, List.of(tabW(g, Labels.TAB_QUEUE, false, qCount),
                tabW(g, Labels.TAB_RESULTS, false, 0), tabW(g, Messages.Room.MY_PLAYLISTS, false, 0),
                tabW(g, Labels.TAB_FM, fmOn, 0), tabW(g, Messages.Favorites.TITLE, false, 0)));
        tabLabel(g, tabs.get(0), Labels.TAB_QUEUE, Tab.QUEUE, false, qCount, qPulse);
        tabLabel(g, tabs.get(1), Labels.TAB_RESULTS, Tab.RESULTS, false, 0, false);
        tabLabel(g, tabs.get(2), Messages.Room.MY_PLAYLISTS, Tab.PLAYLISTS, false, 0, false);
        tabLabel(g, tabs.get(3), Labels.TAB_FM, Tab.FM, fmOn, 0, false);
        tabLabel(g, tabs.get(4), Messages.Favorites.TITLE, Tab.FAVORITES, false, 0, false);
        ty = tabs.get(4).y();
        g.fill(col.x(), ty + 14, col.right(), ty + 15, p.border());

        // 批量点歌：列表一变（切 Tab / 新搜索结果 / 换歌单）就清空勾选并退出多选。
        List<NeteaseTrack> batch = batchList();
        Object scope = batch == null ? tab : batch;
        if (scope != selectionScope) {
            selectionScope = scope;
            clearSelection();
        }

        Rect list = new Rect(col.x(), ty + 19, col.w(), col.bottom() - ty - 19);
        card(g, list);
        Rect view = list.inset(3);
        if (batch != null && !batch.isEmpty()) {
            Rect bar = new Rect(list.x() + 6, list.y() + 4, list.w() - 12, BTN_H);
            drawBatchBar(g, s, self, bar, batch);
            g.fill(list.x() + 1, bar.bottom() + 3, list.right() - 1, bar.bottom() + 4, p.border());
            view = new Rect(view.x(), bar.bottom() + 5, view.w(), Math.max(0, list.bottom() - 3 - (bar.bottom() + 5)));
        }
        int y0 = beginScroll(g, view, listScroll);
        int y = switch (tab) {
            case QUEUE -> drawQueue(g, s, self, view, y0);
            case RESULTS -> drawResults(g, s, self, view, y0);
            case PLAYLISTS -> drawPlaylists(g, s, self, view, y0);
            case FM -> drawFm(g, s, self, view, y0);
            case FAVORITES -> drawFavorites(g, s, self, view, y0);
        };
        endScroll(g, listScroll, y - y0);
    }

    /** 当前 Tab 下可批量点歌的曲目列表（搜索结果 / 已打开的歌单），没有则 null。 */
    private List<NeteaseTrack> batchList() {
        NeteaseState n = session.ncm();
        return switch (tab) {
            case RESULTS -> n.searching() || !n.searched() || n.searchError() != null ? null : n.results();
            case PLAYLISTS -> n.openPlaylist() == null ? null : n.playlistTracks();
            default -> null;
        };
    }

    private void clearSelection() {
        multi = false;
        selected.clear();
    }

    /** 批量工具栏：普通模式「全部加入 / 多选」；多选模式「全选|全不选 / 加入已选 (N) / 完成」。 */
    private void drawBatchBar(Gfx g, RoomSnapshot s, String self, Rect bar, List<NeteaseTrack> tracks) {
        boolean canQueue = RoomView.canQueue(s, self);
        int x = bar.x();
        int y = bar.y();
        if (!multi) {
            String allLabel = batchBusy ? Labels.ADDING : Labels.ADD_ALL;
            int aw = btnW(g, allLabel);
            button(g, new Rect(x, y, aw, BTN_H), allLabel, Btn.SECONDARY, canQueue && !batchBusy,
                    () -> addBatch(refs(tracks), false));
            x += aw + 4;
            int mw = btnW(g, Labels.MULTI_SELECT);
            button(g, new Rect(x, y, mw, BTN_H), Labels.MULTI_SELECT, Btn.GHOST, canQueue && !batchBusy, () -> {
                selected.clear();
                multi = true;
            });
            String count = tracks.size() + " 首";
            if (x + mw + 8 + g.width(count) <= bar.right()) g.textRight(count, bar.right(), y + 4, p.textDim());
            return;
        }
        boolean all = tracks.stream().allMatch(t -> selected.contains(t.id()));
        String toggle = all ? Labels.UNSELECT_ALL : Labels.SELECT_ALL;
        int tw = btnW(g, toggle);
        // 提交在途时锁定勾选，避免旧请求回来后清掉玩家的新选择。
        button(g, new Rect(x, y, tw, BTN_H), toggle, Btn.GHOST, !batchBusy, () -> {
            if (all) selected.clear();
            else tracks.forEach(t -> selected.add(t.id()));
        });
        x += tw + 4;
        int dw = btnW(g, Labels.DONE_SELECT);
        Rect done = new Rect(bar.right() - dw, y, dw, BTN_H);
        button(g, done, Labels.DONE_SELECT, Btn.GHOST, !batchBusy, this::clearSelection);
        List<TrackRef> picked = tracks.stream().filter(t -> selected.contains(t.id())).map(NeteaseTrack::ref).toList();
        String label = batchBusy ? Labels.ADDING : Labels.addSelected(picked.size());
        int aw = Math.max(24, Math.min(btnW(g, label), done.x() - 4 - x));
        button(g, new Rect(x, y, aw, BTN_H), label, Btn.PRIMARY, canQueue && !picked.isEmpty() && !batchBusy,
                () -> addBatch(picked, true));
    }

    private static List<TrackRef> refs(List<NeteaseTrack> tracks) {
        return tracks.stream().map(NeteaseTrack::ref).toList();
    }

    /** 小复选框（9×9）。 */
    private void checkbox(Gfx g, int x, int y, boolean on) {
        Rect box = new Rect(x, y, 9, 9);
        g.panel(box, 1, on ? p.accent() : p.surface(), on ? p.accent() : p.textDim());
        if (!on) return;
        int c = p.onAccent();
        int[][] pts = {{2, 4}, {3, 5}, {4, 6}, {5, 5}, {6, 4}, {7, 3}};
        for (int[] pt : pts) g.fill(x + pt[0], y + pt[1] - 1, x + pt[0] + 1, y + pt[1] + 1, c);
    }

    private static int tabW(Gfx g, String label, boolean indicator, int badgeCount) {
        return g.width(label) + 12 + (indicator ? 5 : 0) + (badgeCount > 0 ? g.width(String.valueOf(badgeCount)) + 10 : 0);
    }

    private void tabLabel(Gfx g, Rect cell, String label, Tab t, boolean indicator, int badgeCount, boolean pulse) {
        int x = cell.x();
        int y = cell.y();
        int w = cell.w();
        // 标签被压窄时收缩左右内边距，文字与角标保持完整。
        int pad = Math.max(1, 6 - (tabW(g, label, indicator, badgeCount) - w + 1) / 2);
        String badge = badgeCount > 0 ? String.valueOf(badgeCount) : null;
        int bw = badge == null ? 0 : g.width(badge) + 8;
        Rect r = new Rect(x, y, w, 14);
        boolean sel = tab == t;
        boolean hover = hit(r, () -> {
            if (tab != t) {
                tab = t;
                listScroll.reset();
                if (t == Tab.FAVORITES) session.retryFavorites();
            }
        });
        g.text(label, x + pad, y + 3, sel ? p.text() : hover ? p.text() : p.textDim());
        int right = x + pad + g.width(label);
        if (badge != null) {
            int bx = right + 3;
            int bg = pulse ? p.online() : (sel ? Palette.alpha(p.accent(), 0.22) : p.hover());
            int fg = pulse ? p.onAccent() : (sel ? p.accent() : p.textDim());
            g.round(new Rect(bx, y + 1, bw, 11), 3, bg);
            g.text(badge, bx + 4, y + 3, fg);
        }
        if (indicator) dot(g, right + 2, y + 2, p.accent());
        if (sel) g.fill(x + 4, y + 13, x + w - 4, y + 15, p.accent());
    }

    private int drawQueue(Gfx g, RoomSnapshot s, String self, Rect v, int y) {
        int x = v.x() + 4;
        int w = v.w() - 8;
        g.text(Messages.Room.SHARED_QUEUE, x, y + 4, p.text());
        String count = String.valueOf(s.queue().size());
        int headW = g.width(Messages.Room.SHARED_QUEUE) + 4 + g.width(count);
        g.text(count, x + g.width(Messages.Room.SHARED_QUEUE) + 4, y + 4, p.textDim());
        // 每人待播上限：宽度够时与标题同行靠右，否则换到标题下方（最多两行）。只提示，不拦截点歌。
        String limitHint = RoomView.queueLimitHint(s, self);
        boolean hintInline = limitHint != null && headW + 10 + g.width(limitHint) <= w;
        if (hintInline) g.textRight(limitHint, x + w, y + 4, p.textDim());
        y += 16;
        if (limitHint != null && !hintInline) {
            for (String line : g.wrap(limitHint, w, 2)) {
                g.text(line, x, y, p.textDim());
                y += 10;
            }
            y += 4;
        }
        QueueItem cur = s.timeline().status() != PlaybackStatus.STOPPED ? s.currentItem() : null;
        if (cur == null && s.queue().isEmpty()) {
            g.text(Messages.Room.QUEUE_EMPTY, x, y + 4, w, p.textDim());
            return y + 18;
        }
        if (cur != null) {
            Rect r = new Rect(v.x(), y, v.w() - 4, 20);
            g.round(r, 2, Palette.alpha(p.accent(), 0.12));
            int lx = x + tag(g, x, y + 4, Labels.PLAYING_NOW, p.onAccent(), p.accent()) + 6;
            // 官方频道空闲兜底电台曲目：玩家点歌会优先播放
            if (RoomView.isIdle(cur)) {
                lx += tag(g, lx, y + 4, Messages.Room.IDLE_RADIO_TAG, p.accent(), Palette.alpha(p.accent(), 0.16)) + 6;
            }
            queueText(g, cur, lx, y, r.right() - 6 - lx, false);
            y += 22;
        }
        String pinDenied = RoomView.loopPinDenied(s, self);
        int pinW = btnW(g, Messages.Room.PIN) - 4;
        int idx = 1;
        for (QueueItem q : s.queue()) {
            // 窄栏放不下歌名和两个按钮：可置顶时按钮换到第二行。
            boolean twoLine = pinDenied == null && idx > 1 && v.w() - 4 < 120;
            Rect r = new Rect(v.x(), y, v.w() - 4, twoLine ? 36 : 20);
            boolean hover = hit(r, null);
            if (hover) g.round(r, 2, p.hover());
            String n = String.valueOf(idx++);
            g.text(n, x + 8 - g.width(n) / 2, y + 6, p.textDim());
            int right = r.right() - 4;
            // 控播者移除任意待播 / 点歌人撤回自己点的，共用同一个移除按钮。
            if (RoomView.canRemove(s, q, self)) {
                Rect rm = new Rect(right - 14, y + 3, 14, 14);
                boolean h = hit(rm, () -> after(client().removeFromQueue(q.itemId()), null));
                if (h) g.round(rm, 2, p.border());
                g.cross(rm.x() + 4, rm.y() + 4, 6, h ? p.danger() : p.textDim());
                right = rm.x() - 4;
            }
            // 队首已是下一首；窄栏或无权限时只在悬停行显示，给歌名留空间。
            if (twoLine) {
                drawPin(g, s, q, null, new Rect(r.right() - 4 - pinW, y + 19, pinW, 14));
            } else if (idx > 2 && r.w() >= 120 && (hover || (pinDenied == null && r.w() >= 180))) {
                Rect pin = new Rect(right - pinW, y + 3, pinW, 14);
                drawPin(g, s, q, pinDenied, pin);
                right = pin.x() - 4;
            }
            queueText(g, q, x + 20, y, right - (x + 20), true);
            y += r.h() + 1;
        }
        return y + 2;
    }

    /** 歌名优先，其次歌手（次要色），宽度充裕时右侧显示点歌人。 */
    private void queueText(Gfx g, QueueItem q, int x, int y, int w, boolean showAdder) {
        String by = showAdder && w >= 150 ? q.addedByName() : null;
        int byW = by == null ? 0 : Math.min(g.width(by), w / 5);
        int textW = w - (byW > 0 ? byW + 8 : 0);
        String ar = RoomView.artists(q.track());
        int titleMax = ar.isEmpty() ? textW : Math.max(textW * 7 / 10, textW - g.width(" · " + ar));
        int tw = g.text(q.track().title(), x, y + 6, titleMax, p.text());
        if (!ar.isEmpty() && textW - tw > 24) g.text(" · " + ar, x + tw, y + 6, textW - tw, p.textDim());
        if (byW > 0) g.text(g.trim(by, byW), x + w - byW, y + 6, Palette.alpha(p.textDim(), 0.8));
    }

    private int drawResults(Gfx g, RoomSnapshot s, String self, Rect v, int y) {
        NeteaseState n = session.ncm();
        int x = v.x() + 4;
        if (n.searching()) {
            g.text("…", x, y + 6, p.textDim());
            return y + 20;
        }
        if (!n.searched()) {
            g.text(Messages.Room.SEARCH_HINT, x, y + 6, v.w() - 8, p.textDim());
            return y + 20;
        }
        if (n.searchError() != null) {
            g.text(n.searchError(), x, y + 6, v.w() - 8, p.danger());
            return y + 20;
        }
        if (n.results().isEmpty()) {
            g.text(Messages.NO_SEARCH_RESULT, x, y + 6, p.textDim());
            return y + 20;
        }
        return drawTracks(g, s, self, v, y, n.results(), true);
    }

    /** @param selectable 该列表支持多选（多选模式下整行切换勾选，隐藏单行「点歌」） */
    private int drawTracks(Gfx g, RoomSnapshot s, String self, Rect v, int y, List<NeteaseTrack> tracks, boolean selectable) {
        boolean canQueue = RoomView.canQueue(s, self);
        boolean picking = selectable && multi;
        int x = v.x() + 4;
        for (NeteaseTrack t : tracks) {
            Rect r = new Rect(v.x(), y, v.w() - 4, 22);
            boolean on = picking && selected.contains(t.id());
            boolean hover = hit(r, picking && !batchBusy ? () -> {
                if (!selected.remove(t.id())) selected.add(t.id());
            } : null);
            if (hover) g.round(r, 2, p.hover());
            else if (on) g.round(r, 2, Palette.alpha(p.accent(), 0.10));
            int right;
            int tx = x;
            if (picking) {
                checkbox(g, x, y + 6, on);
                tx = x + 15;
                right = r.right() - 4;
            } else {
                int aw = addW(g, t.ref());
                Rect add = new Rect(r.right() - 3 - aw, y + 3, aw, BTN_H);
                addButton(g, add, t.ref(), canQueue);
                right = add.x() - 6;
            }
            if (t.vipOnly()) tx += tag(g, tx, y + 5, Labels.VIP, p.accent(), Palette.alpha(p.accent(), 0.16)) + 4;
            String sub = RoomView.artists(t.ref());
            int avail = right - tx;
            int titleMax = sub.isEmpty() ? avail : Math.max(avail * 7 / 10, avail - g.width(" · " + sub));
            int tw = g.text(t.ref().title(), tx, y + 7, titleMax, p.text());
            if (!sub.isEmpty() && avail - tw > 24) g.text(" · " + sub, tx + tw, y + 7, avail - tw, p.textDim());
            y += 23;
        }
        return y;
    }

    /** 单曲「点歌」按钮文案：提交中 / 刚加入 / 点歌。 */
    private String addLabel(TrackRef ref) {
        if (addingKeys.contains(ref.key())) return "…";
        return justAdded(ref) ? Labels.ADDED : Labels.ADD;
    }

    private boolean justAdded(TrackRef ref) {
        Long okAt = recentlyAddedAt.get(ref.key());
        return okAt != null && System.currentTimeMillis() - okAt <= ADDED_BADGE_MS;
    }

    private int addW(Gfx g, TrackRef ref) {
        return Math.max(btnW(g, Labels.ADD), btnW(g, addLabel(ref)));
    }

    private void addButton(Gfx g, Rect r, TrackRef ref, boolean canQueue) {
        boolean pending = addingKeys.contains(ref.key());
        button(g, r, addLabel(ref), !pending && justAdded(ref) ? Btn.SUCCESS : Btn.SECONDARY, canQueue && !pending, () -> addTrack(ref));
    }

    /** 我的收藏：只读本机内存视图；点歌仍按房间权限，已知不可播的歌保留并提示。 */
    private int drawFavorites(Gfx g, RoomSnapshot s, String self, Rect v, int y) {
        UUID account = session.accountId();
        FavoritesStore.View fav = session.favorites(account);
        int x = v.x() + 4;
        int w = v.w() - 8;
        String count = String.valueOf(fav.tracks().size());
        int headW = g.width(Messages.Favorites.TITLE) + 4 + g.width(count);
        g.text(Messages.Favorites.TITLE, x, y + 4, w, p.text());
        if (fav.state() == FavoritesStore.State.READY && headW <= w) {
            g.text(count, x + g.width(Messages.Favorites.TITLE) + 4, y + 4, p.textDim());
        }
        if (headW + 10 + g.width(Messages.Favorites.LOCAL_ONLY) <= w) {
            g.textRight(Messages.Favorites.LOCAL_ONLY, x + w, y + 4, p.textDim());
            y += 16;
        } else {
            y = lines(g, Messages.Favorites.LOCAL_ONLY, x, y + 16, w, p.textDim()) + 4;
        }
        if (fav.state() == FavoritesStore.State.LOADING) {
            g.text("…", x, y + 4, p.textDim());
            return y + 18;
        }
        if (fav.state() == FavoritesStore.State.FAILED) return lines(g, Messages.Favorites.READ_FAILED, x, y + 4, w, p.danger()) + 4;
        if (fav.tracks().isEmpty()) return lines(g, Messages.Favorites.EMPTY, x, y + 4, w, p.textDim()) + 4;
        boolean canQueue = RoomView.canQueue(s, self);
        for (NeteaseTrack t : fav.tracks()) {
            RoomLayout.FavoriteRow row = RoomLayout.favoriteRow(v.x(), y, v.w() - 4, addW(g, t.ref()));
            y = row.row().bottom() + 1;
            if (row.row().bottom() <= v.y() || row.row().y() >= v.bottom()) continue;
            if (hit(row.row(), null)) g.round(row.row(), 2, p.hover());
            boolean unplayable = session.ncm().knownUnavailable(t.id());
            String sub = unplayable ? Messages.Favorites.UNPLAYABLE : RoomView.artists(t.ref());
            Rect text = row.text();
            int titleMax = sub.isEmpty() ? text.w() : Math.max(text.w() * 7 / 10, text.w() - g.width(" · " + sub));
            int tw = g.text(t.ref().title(), text.x(), text.y(), titleMax, unplayable ? p.textDim() : p.text());
            if (!sub.isEmpty() && text.w() - tw > 24) g.text(" · " + sub, text.x() + tw, text.y(), text.w() - tw, p.textDim());
            if (unplayable) tooltip(row.row(), Messages.Favorites.UNPLAYABLE);
            addButton(g, row.add(), t.ref(), canQueue);
            Rect rm = row.remove();
            boolean busyRow = favoriteBusy.contains(account + "/" + t.id());
            boolean h = hit(rm, busyRow ? null : () -> setFavorite(account, t.ref(), false)) && !busyRow;
            if (h) g.round(rm, 2, p.border());
            g.cross(rm.x() + (rm.w() - 6) / 2, rm.y() + 4, 6, h ? p.danger() : p.textDim());
            tooltip(rm, Messages.Favorites.REMOVE);
        }
        return y;
    }

    /** 折行绘制，返回末行下方 y。 */
    private int lines(Gfx g, String s, int x, int y, int w, int color) {
        for (String line : g.wrap(s, w, 5)) {
            g.text(line, x, y, color);
            y += 10;
        }
        return y;
    }

    private int drawPlaylists(Gfx g, RoomSnapshot s, String self, Rect v, int y) {
        NeteaseState n = session.ncm();
        int x = v.x() + 4;
        NeteasePlaylist open = n.openPlaylist();
        if (open == null && !n.loggedIn()) {
            g.text(Messages.Room.MY_PLAYLISTS, x, y + 6, p.textDim());
            int bw = btnW(g, Messages.Settings.LOGIN_NETEASE);
            button(g, new Rect(x, y + 20, bw, BTN_H), Messages.Settings.LOGIN_NETEASE, Btn.PRIMARY, true,
                    () -> McBridge.setScreen(new QrLoginScreen(session, this)));
            return y + 42;
        }
        if (open != null) {
            int bw = btnW(g, "< " + Messages.Room.MY_PLAYLISTS);
            button(g, new Rect(v.x(), y + 1, bw, BTN_H), "< " + Messages.Room.MY_PLAYLISTS, Btn.GHOST, true, () -> {
                n.open(null);
                listScroll.reset();
            });
            g.text(open.name(), v.x() + bw + 6, y + 5, v.w() - bw - 12, p.text());
            y += 20;
            List<NeteaseTrack> tracks = n.playlistTracks();
            if (tracks == null) {
                g.text("…", x, y + 6, p.textDim());
                return y + 20;
            }
            if (tracks.isEmpty()) {
                g.text(Messages.PLAYLIST_EMPTY, x, y + 6, v.w() - 8, p.textDim());
                return y + 20;
            }
            return drawTracks(g, s, self, v, y, tracks, true);
        }
        n.ensurePlaylists();
        List<NeteasePlaylist> lists = n.playlists();
        if (lists == null) {
            g.text("…", x, y + 6, p.textDim());
            return y + 20;
        }
        for (NeteasePlaylist pl : lists) {
            Rect r = new Rect(v.x(), y, v.w() - 4, 22);
            boolean hover = hit(r, () -> {
                n.open(pl);
                listScroll.reset();
            });
            if (hover) g.round(r, 2, p.hover());
            Rect art = new Rect(r.x() + 3, y + 3, 16, 16);
            cover(g, art, pl.coverUrl());
            String count = pl.trackCount() + " 首";
            g.textRight(count, r.right() - 6, y + 7, p.textDim());
            g.text(pl.name(), art.right() + 6, y + 7, r.right() - 12 - g.width(count) - art.right() - 6, p.text());
            y += 23;
        }
        return y;
    }

    // ---------------- 私人漫游 ----------------

    /** 当前在播网易云曲目且可控播时，「不喜欢」可用。 */
    private boolean canTrash(RoomSnapshot s, String self) {
        QueueItem cur = s.currentItem();
        return cur != null && s.timeline().status() != PlaybackStatus.STOPPED
                && NeteaseTrack.SOURCE.equals(cur.track().source()) && RoomView.canControl(s, self);
    }

    private int drawFm(Gfx g, RoomSnapshot s, String self, Rect v, int y) {
        NeteaseState n = session.ncm();
        PersonalFmController fm = n.fm();
        boolean active = fm.active();
        boolean canQueue = RoomView.canQueue(s, self);
        boolean official = RoomView.isOfficial(s);
        boolean guest = !n.loggedIn();
        int ix = v.x() + 8;
        int iw = v.w() - 20;
        List<String> desc = g.wrap(Messages.FM_DESC, iw, 3);
        List<String> hint = guest ? g.wrap(Messages.FM_GUEST_HINT, iw, 2) : List.of();
        List<String> offHint = official && !active ? g.wrap(Messages.FM_DISABLED_OFFICIAL, iw, 2) : List.of();
        int h = 8 + desc.size() * 10 + (guest ? 4 + hint.size() * 10 + 4 + BTN_H : 0)
                + (offHint.isEmpty() ? 0 : 4 + offHint.size() * 10) + 6 + BTN_H + 8;
        Rect cardR = new Rect(v.x(), y, v.w() - 4, h);
        g.panel(cardR, 3, active ? Palette.alpha(p.accent(), 0.08) : p.surface(),
                active ? Palette.alpha(p.accent(), 0.55) : p.border());
        int cy = y + 8;
        for (String line : desc) {
            g.text(line, ix, cy, p.text());
            cy += 10;
        }
        if (guest) {
            cy += 4;
            for (String line : hint) {
                g.text(line, ix, cy, p.textDim());
                cy += 10;
            }
            cy += 4;
            int lw = btnW(g, Messages.Settings.LOGIN_NETEASE);
            button(g, new Rect(ix, cy, lw, BTN_H), Messages.Settings.LOGIN_NETEASE, Btn.SECONDARY, true,
                    () -> McBridge.setScreen(new QrLoginScreen(session, this)));
            cy += BTN_H;
        }
        if (!offHint.isEmpty()) {
            cy += 4;
            for (String line : offHint) {
                g.text(line, ix, cy, p.accent());
                cy += 10;
            }
        }
        cy += 6;
        if (!active) {
            int bw = Math.min(iw, btnW(g, Labels.FM_START));
            button(g, new Rect(ix, cy, bw, BTN_H), Labels.FM_START, Btn.PRIMARY, canQueue && !official, n::fmStart);
        } else {
            String[] labels = {Labels.FM_STOP, Labels.FM_REFRESH, Labels.FM_TRASH};
            int each = (iw - 8) / 3;
            int bx = ix;
            for (int i = 0; i < labels.length; i++) {
                int bw = Math.min(each, btnW(g, labels[i]));
                Rect r = new Rect(bx, cy, bw, BTN_H);
                switch (i) {
                    case 0 -> button(g, r, labels[i], Btn.SECONDARY, true, n::fmStop);
                    case 1 -> button(g, r, labels[i], Btn.SECONDARY, !fm.loading(), n::fmRefresh);
                    default -> button(g, r, labels[i], Btn.DANGER, canTrash(s, self), () -> n.fmTrash(s));
                }
                bx += bw + 4;
            }
        }
        y = cardR.bottom() + 8;

        List<NeteaseTrack> cands = fm.candidates();
        int x = v.x() + 4;
        g.text(Labels.FM_UPCOMING, x, y + 4, p.text());
        if (!cands.isEmpty()) {
            String allLabel = batchBusy ? Labels.ADDING : Labels.ADD_ALL;
            int aw = btnW(g, allLabel);
            button(g, new Rect(v.right() - 7 - aw, y, aw, BTN_H), allLabel, Btn.SECONDARY, canQueue && !batchBusy,
                    () -> addBatch(refs(cands), false));
        }
        y += 20;
        if (cands.isEmpty()) {
            if (fm.loading()) g.text("…", x, y + 4, p.textDim());
            return y + 18;
        }
        return drawTracks(g, s, self, v, y, cands, false);
    }

    private void doSearch() {
        String q = search.getValue();
        if (q == null || q.isBlank()) return;
        // 粘贴歌单链接 / playlist:ID：直接打开歌单，方便「全部加入」或「多选」。
        OptionalLong playlist = NeteaseClient.parsePlaylistId(q);
        if (playlist.isPresent()) {
            session.ncm().openPlaylistById(playlist.getAsLong());
            tab = Tab.PLAYLISTS;
        } else {
            session.ncm().search(q);
            tab = Tab.RESULTS;
        }
        clearSelection();
        listScroll.reset();
    }

    private void addTrack(TrackRef ref) {
        String key = ref.key();
        if (!addingKeys.add(key)) return;
        client().addTrack(ref).whenComplete((v, e) -> McBridge.onMain(() -> {
            addingKeys.remove(key);
            if (e != null) {
                session.toastError(e);
                return;
            }
            long now = System.currentTimeMillis();
            recentlyAddedAt.put(key, now);
            queuePulseAt = now;
            session.toast(Messages.queued(ref.title()));
        }));
    }

    /** 批量点歌：按结果提示「已加入 / 部分加入 / 队列已满」；{@code fromSelection} 成功后清空勾选并退出多选。 */
    private void addBatch(List<TrackRef> refs, boolean fromSelection) {
        if (batchBusy || refs.isEmpty()) return;
        batchBusy = true;
        Object scope = selectionScope;
        String roomId = client().rooms().snapshot() == null ? null : client().rooms().snapshot().roomId();
        client().addTracks(refs, roomId).whenComplete((r, e) -> McBridge.onMain(() -> {
            batchBusy = false;
            if (e != null) {
                if (SyncException.hasCode(e, "QUEUE_FULL")) session.toast(Messages.QUEUE_FULL);
                else session.toastError(e);
                return;
            }
            if (r.addedCount() > 0) {
                long now = System.currentTimeMillis();
                queuePulseAt = now;
                int n = Math.min(r.addedCount(), refs.size());
                for (int i = 0; i < n; i++) recentlyAddedAt.put(refs.get(i).key(), now);
            }
            session.toast(Messages.batchQueued(r));
            if (fromSelection && scope == selectionScope) clearSelection();
        }));
    }

    // ---------------- 右栏：成员与设置 ----------------

    private void drawRight(Gfx g, RoomSnapshot s, String self, Rect col) {
        card(g, col);
        int x = col.x() + 8;
        int w = col.w() - 16;
        int y = section(g, x, col.y() + 8, Messages.Room.MEMBERS, s.members().size());

        // 房间设置：普通在线房的房主 / 官方频道管理员；官方频道固定公开且成员不可控播（开关置灰）。
        boolean official = RoomView.isOfficial(s);
        boolean showSettings = RoomView.canManage(s, self);
        int settingsH = s.local() ? 32 : showSettings ? 92 : 0;
        int inviteH = 22;
        int membersBottom = col.bottom() - 8 - settingsH - inviteH;
        Rect mv = new Rect(col.x() + 4, y, col.w() - 8, Math.max(16, membersBottom - y));
        int y0 = beginScroll(g, mv, memberScroll);
        int my = y0;
        boolean twoLine = w < 150 && !s.local();
        for (RoomMember m : s.members()) {
            boolean reconnecting = "RECONNECTING".equals(m.presence());
            dot(g, x, my + 4, reconnecting ? p.accent() : p.online());
            String status = s.local() ? "" : RoomView.memberStatus(m);
            int statusColor = RoomView.memberDegraded(m) ? p.accent() : p.textDim();
            int sw = twoLine ? 0 : g.width(status);
            int nx = x + 9;
            String role = m.isAdmin() ? Messages.Room.ADMIN_TAG : m.host() ? Labels.HOST : null;
            int tagW = role == null ? 0 : g.width(role) + 10;
            int nw = g.text(m.username(), nx, my + 2, w - 9 - tagW - (sw > 0 ? sw + 6 : 0), p.text());
            if (role != null) {
                boolean admin = m.isAdmin();
                tag(g, nx + nw + 4, my, role, admin ? p.onAccent() : p.accent(), admin ? p.accent() : Palette.alpha(p.accent(), 0.16));
            }
            if (twoLine) {
                g.text(status, nx, my + 13, w - 9, statusColor);
                my += 25;
            } else {
                if (!status.isEmpty()) g.textRight(status, x + w, my + 2, statusColor);
                my += 14;
            }
        }
        endScroll(g, memberScroll, my - y0);

        int iy = mv.bottom() + 4;
        String inviteLabel = Labels.INVITE_FRIENDS_BUTTON;
        button(g, new Rect(x, iy, w, BTN_H), inviteLabel, Btn.SECONDARY, !busy, () -> {
            if (s.local()) upgradeAndInvite();
            else if (Screens.requireOnline(session)) McBridge.setScreen(new InviteFriendsScreen(session, this));
        });

        if (s.local()) {
            int sy = iy + inviteH;
            g.fill(x, sy - 2, x + w, sy - 1, p.border());
            g.text(Messages.Room.SETTINGS, x, sy + 3, p.text());
            g.text(Messages.Room.VIS_PRIVATE, x, sy + 16, w, p.textDim());
        } else if (showSettings) {
            int sy = iy + inviteH;
            g.fill(x, sy - 2, x + w, sy - 1, p.border());
            g.text(Messages.Room.SETTINGS, x, sy + 3, p.text());
            RoomPermissions perm = s.permissions();
            toggleRow(g, new Rect(x - 4, sy + 14, w + 8, 16), Messages.Room.MEMBERS_CAN_QUEUE, perm.membersCanAddQueue(), true,
                    () -> after(client().updateRoomSettings(null, null, RoomPermissions.Patch.queue(!perm.membersCanAddQueue())), null));
            boolean control = !official && perm.membersCanControl();
            toggleRow(g, new Rect(x - 4, sy + 31, w + 8, 16), Messages.Room.MEMBERS_CAN_CONTROL, control, !official,
                    () -> after(client().updateRoomSettings(null, null, RoomPermissions.Patch.control(!perm.membersCanControl())), null));
            int sel = official || RoomSnapshot.PUBLIC.equals(s.visibility()) ? 1 : 0;
            segmented(g, new Rect(x, sy + 51, w, 16), new String[]{Messages.Room.VIS_FRIENDS, Messages.Room.VIS_PUBLIC}, sel, !official,
                    i -> after(client().updateRoomSettings(null, i == 1 ? RoomSnapshot.PUBLIC : RoomSnapshot.FRIENDS, null), null));
        }
    }

    // ======================= 房间操作 =======================

    private void leave() {
        busy = true;
        client().leaveRoom().whenComplete((v, e) -> McBridge.onMain(() -> {
            busy = false;
            if (e != null) {
                session.toastError(e);
                return;
            }
            session.toast(Messages.LEFT_ROOM);
            if (McBridge.currentScreen() == this) Screens.lobby(session);
        }));
    }

    /** 私人房间一键升级：携带当前曲目 / 进度 / 队列创建好友可见的在线房间，然后选好友发邀请。 */
    private void upgradeAndInvite() {
        if (!Screens.requireOnline(session)) return;
        busy = true;
        client().createRoom(null, RoomSnapshot.FRIENDS).whenComplete((snap, e) -> McBridge.onMain(() -> {
            busy = false;
            if (e != null) {
                session.toastError(e);
                return;
            }
            if (McBridge.currentScreen() == this) McBridge.setScreen(new InviteFriendsScreen(session, this));
        }));
    }
}
