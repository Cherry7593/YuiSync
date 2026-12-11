package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.NeteaseAccount;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendRoom;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.InviteView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Lobby;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RoomSummary;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.Palette;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.core.ui.RoomView;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.SocialState;
import cn.zenoxs.yuisync.mod.YuiSyncSession;
import net.minecraft.client.gui.components.EditBox;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 界面一：房间大厅。突出「人和房间」：私人房间 / 建房 / 房间码加入 → 好友邀请 → 好友房间 → 公开房间。
 */
public final class LobbyScreen extends BaseScreen {
    private static final int MAX_W = 640;
    private final Scroll scroll = new Scroll();
    private EditBox code;
    private String codeValue = "";
    private boolean joining;

    public LobbyScreen(YuiSyncSession session) {
        super(session, Messages.Lobby.TITLE);
    }

    @Override
    protected void build() {
        code = input(Messages.Lobby.ROOM_CODE_HINT, 6, codeValue, this::joinByCode);
        code.setResponder(v -> {
            String up = v.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
            codeValue = up;
            if (!up.equals(v)) code.setValue(up);
        });
        session.social().refreshAll();
        session.ncm().ensureAccount();
    }

    @Override
    protected void update() {
        session.social().tickLobby();
    }

    @Override
    public void onClose() {
        McBridge.setScreen(null);
    }

    // ======================= 绘制 =======================

    @Override
    protected void draw(Gfx g, float delta) {
        background(g);
        int cw = Math.min(MAX_W, width - 2 * PAD);
        int left = (width - cw) / 2;
        drawTopBar(g, left, 8, cw);
        drawQuickBar(g, new Rect(left, 32, cw, 34));
        Rect view = new Rect(left, 74, cw + 4, height - 74 - 6);
        int y0 = beginScroll(g, view, scroll);
        int y = drawSections(g, left, y0, cw);
        endScroll(g, scroll, y - y0 + 4);
    }

    private void drawTopBar(Gfx g, int left, int y, int cw) {
        g.text(Labels.APP, left, y + 4, p.accent());
        g.text(Messages.Lobby.TITLE, left + g.width(Labels.APP) + 8, y + 4, p.textDim());
        int[] cur = {left + cw};
        // 设置
        Rect settings = takeRight(g, cur, y, Labels.SETTINGS);
        button(g, settings, Labels.SETTINGS, Btn.SECONDARY, true, () -> Screens.settings(session, this));
        // 好友（待处理申请角标）
        Rect friends = takeRight(g, cur, y, Labels.FRIENDS);
        boolean online = session.client().connectionState() == SyncConnection.State.CONNECTED;
        button(g, friends, Labels.FRIENDS, Btn.SECONDARY, online, () -> McBridge.setScreen(new FriendsScreen(session, this)));
        badge(g, friends.right(), friends.y(), session.social().pendingRequestCount());
        // 网易云
        NeteaseAccount acc = session.ncm().account();
        String ncm = acc == null ? Messages.Settings.LOGIN_NETEASE : g.trim(acc.nickname(), 90);
        Rect ncmBtn = takeRight(g, cur, y, ncm);
        button(g, ncmBtn, ncm, acc == null ? Btn.PRIMARY : Btn.SECONDARY, true,
                () -> McBridge.setScreen(new QrLoginScreen(session, this)));
        // 同步服状态灯
        drawSyncStatus(g, cur[0], y);
    }

    private void drawSyncStatus(Gfx g, int right, int y) {
        SyncConnection.State st = session.client().connectionState();
        boolean ok = st == SyncConnection.State.CONNECTED;
        boolean busy = st == SyncConnection.State.CONNECTING || st == SyncConnection.State.RECONNECTING;
        String label = ok ? Messages.Lobby.SYNC_CONNECTED : Messages.Lobby.SYNC_DISCONNECTED;
        int x = right;
        if (!ok && !busy) {
            int w = btnW(g, Messages.Lobby.RECONNECT);
            x -= w;
            button(g, new Rect(x, y, w, BTN_H), Messages.Lobby.RECONNECT, Btn.GHOST, true, this::reconnect);
            x -= 2;
        }
        x -= g.width(label) + 6;
        int dotColor = ok ? p.online() : busy ? pulse(p.accent()) : p.offline();
        g.text(label, x + 9, y + 4, ok ? p.textDim() : p.textDim());
        dot(g, x + 1, y + 6, dotColor);
    }

    private int pulse(int color) {
        double t = (System.currentTimeMillis() % 1200) / 1200.0;
        return Palette.alpha(color, 0.45 + 0.55 * Math.abs(Math.sin(t * Math.PI)));
    }

    private void reconnect() {
        after(session.reconnect(), v -> session.toast(Messages.CONNECTED));
    }

    private void drawQuickBar(Gfx g, Rect bar) {
        int codeW = Math.min(170, bar.w() / 3);
        int createW = btnW(g, Labels.CREATE_ROOM_BUTTON) + 12;
        int privW = bar.w() - codeW - createW - 2 * GAP;
        Rect priv = new Rect(bar.x(), bar.y(), privW, bar.h());
        Rect create = new Rect(priv.right() + GAP, bar.y(), createW, bar.h());
        Rect codeCard = new Rect(create.right() + GAP, bar.y(), codeW, bar.h());

        // 我的私人房间 / 当前房间
        RoomSnapshot s = session.client().rooms().snapshot();
        boolean inOnline = session.client().rooms().inOnlineRoom();
        hoverCard(g, priv, "priv", () -> Screens.room(session));
        TrackRef cur = s != null && s.currentItem() != null && s.timeline().status() != PlaybackStatus.STOPPED
                ? s.currentItem().track() : null;
        Rect art = new Rect(priv.x() + 6, priv.y() + 6, priv.h() - 12, priv.h() - 12);
        cover(g, art, cur == null ? null : cur.coverUrl());
        int tx = art.right() + 8;
        int tw = priv.right() - tx - 6;
        String title = inOnline ? Labels.CURRENT_ROOM + " · " + s.name() : Messages.Lobby.MY_PRIVATE_ROOM;
        g.text(title, tx, priv.y() + 7, tw, p.text());
        String sub = cur == null ? Labels.IDLE : Labels.PLAYING_PREFIX + RoomView.titleLine(cur);
        g.text(sub, tx, priv.y() + 19, tw, cur == null ? p.textDim() : p.accent());

        // + 创建房间
        boolean hover = hoverCard(g, create, "create", this::openCreate);
        g.textCentered(Labels.CREATE_ROOM_BUTTON, create.x() + create.w() / 2, create.y() + 13, hover ? p.accent() : p.text());

        // 输入房间码加入
        card(g, codeCard);
        int joinW = btnW(g, Messages.Lobby.JOIN);
        Rect join = new Rect(codeCard.right() - 6 - joinW, codeCard.y() + 9, joinW, BTN_H);
        inputChrome(g, code, new Rect(codeCard.x() + 6, codeCard.y() + 9, join.x() - codeCard.x() - 10, BTN_H));
        button(g, join, Messages.Lobby.JOIN, Btn.PRIMARY, !joining && codeValue.length() == 6, this::joinByCode);
    }

    private int drawSections(Gfx g, int left, int y, int cw) {
        SocialState social = session.social();
        boolean online = social.connected();
        Lobby lobby = social.lobby();

        // 收到的房间邀请
        List<InviteView> invites = online ? social.invites() : List.of();
        if (!invites.isEmpty()) {
            y = section(g, left, y, Messages.Lobby.INVITES, invites.size());
            for (InviteView i : invites) {
                y = drawInvite(g, new Rect(left, y, cw, 24), i) + 4;
            }
            y += 6;
        }

        // 好友房间
        List<FriendRoom> rooms = lobby == null ? List.of() : lobby.friendRooms();
        y = section(g, left, y, Messages.Lobby.FRIEND_ROOMS, rooms.size());
        if (!online) {
            y = empty(g, left, y, Messages.Lobby.SYNC_DISCONNECTED);
        } else if (rooms.isEmpty()) {
            y = empty(g, left, y, Messages.Lobby.NO_FRIEND_ROOMS);
        } else {
            int cols = cw >= 360 ? 2 : 1;
            int cardW = (cw - GAP * (cols - 1)) / cols;
            for (int i = 0; i < rooms.size(); i++) {
                int col = i % cols;
                int rowY = y + (i / cols) * (40 + GAP);
                drawFriendRoom(g, new Rect(left + col * (cardW + GAP), rowY, cardW, 40), rooms.get(i));
            }
            y += ((rooms.size() + cols - 1) / cols) * (40 + GAP);
        }
        y += 8;

        // 公开房间：官方频道卡片置顶，其余公开房按服务端顺序列在下方。
        List<RoomSummary> allPub = lobby == null || !online ? List.of() : lobby.publicRooms();
        List<RoomSummary> official = allPub.stream().filter(RoomView::isOfficial).toList();
        List<RoomSummary> pub = allPub.stream().filter(r -> !RoomView.isOfficial(r)).toList();
        y = section(g, left, y, Messages.Lobby.PUBLIC_ROOMS, allPub.size());
        if (!online) {
            y = empty(g, left, y, Messages.Lobby.SYNC_DISCONNECTED);
        } else if (allPub.isEmpty()) {
            y = empty(g, left, y, Messages.Lobby.NO_PUBLIC_ROOMS);
        } else {
            for (RoomSummary r : official) {
                drawOfficialRoom(g, new Rect(left, y, cw, 44), r);
                y += 44 + 4;
            }
            for (RoomSummary r : pub) {
                drawPublicRoom(g, new Rect(left, y, cw, 22), r);
                y += 22 + 4;
            }
        }
        return y;
    }

    private int empty(Gfx g, int left, int y, String text) {
        g.text(text, left + 2, y + 2, p.textDim());
        return y + 16;
    }

    private int drawInvite(Gfx g, Rect r, InviteView i) {
        card(g, r);
        g.fill(r.x() + 1, r.y() + 4, r.x() + 3, r.bottom() - 4, p.accent());
        int[] cur = {r.right() - 5};
        Rect ignore = takeRight(g, cur, r.y() + 4, Messages.Lobby.IGNORE);
        Rect join = takeRight(g, cur, r.y() + 4, Messages.Lobby.JOIN);
        String room = i.roomName() == null ? Messages.Lobby.FRIEND_ROOMS : i.roomName();
        String main = i.fromName() + " 邀请你加入「" + room + "」";
        int tx = r.x() + 10;
        int w = g.text(main, tx, r.y() + 8, cur[0] - tx - 6, p.text());
        if (i.currentTrack() != null) {
            g.text(" · " + Labels.PLAYING_PREFIX + "《" + i.currentTrack().title() + "》", tx + w, r.y() + 8,
                    cur[0] - tx - w - 6, p.textDim());
        }
        button(g, join, Messages.Lobby.JOIN, Btn.PRIMARY, !joining, () -> joinRoom(() -> session.client().joinRoomById(i.roomId())));
        button(g, ignore, Messages.Lobby.IGNORE, Btn.GHOST, true, () -> session.social().ignoreInvite(i));
        return r.bottom();
    }

    private void drawFriendRoom(Gfx g, Rect r, FriendRoom fr) {
        RoomSummary s = fr.room();
        hoverCard(g, r, "fr" + s.roomId(), null);
        Rect art = new Rect(r.x() + 6, r.y() + 6, 28, 28);
        cover(g, art, s.currentTrack() == null ? null : s.currentTrack().coverUrl());
        int jw = btnW(g, Labels.CURRENT_ROOM);
        Rect join = new Rect(r.right() - 6 - jw, r.y() + r.h() - 6 - BTN_H, jw, BTN_H);
        String count = s.memberCount() + "人";
        int cx = r.right() - 6 - g.width(count);
        g.text(count, cx, r.y() + 7, p.textDim());
        dot(g, cx - 8, r.y() + 9, p.online());
        int tx = art.right() + 8;
        String name = s.roomName() == null ? Messages.Lobby.FRIEND_ROOMS : s.roomName();
        g.text(name, tx, r.y() + 7, cx - 12 - tx, p.text());
        String track = s.currentTrack() == null ? Labels.IDLE : RoomView.titleLine(s.currentTrack());
        g.text(track, tx, r.y() + 22, join.x() - tx - 6, p.textDim());
        joinOrEnter(g, join, s);
    }

    /** 自己所在的房间显示「当前房间」直接进入，否则「加入」。 */
    private void joinOrEnter(Gfx g, Rect join, RoomSummary s) {
        RoomSnapshot mine = session.client().rooms().snapshot();
        boolean current = session.client().rooms().inOnlineRoom() && mine != null && s.roomId().equals(mine.roomId());
        if (current) {
            Rect r = new Rect(join.right() - btnW(g, Labels.CURRENT_ROOM), join.y(), btnW(g, Labels.CURRENT_ROOM), BTN_H);
            button(g, r, Labels.CURRENT_ROOM, Btn.SECONDARY, true, () -> Screens.room(session));
            return;
        }
        int jw = btnW(g, Messages.Lobby.JOIN);
        button(g, new Rect(join.right() - jw, join.y(), jw, BTN_H), Messages.Lobby.JOIN, Btn.PRIMARY, RoomView.joinable(s) && !joining,
                () -> joinRoom(() -> session.client().joinRoomById(s.roomId())));
    }

    /**
     * 公开房间区置顶的官方频道卡片：强调色左侧条 + 封面 + 名称与完整的官方频道徽章 + 副标题 + 人数与加入。
     * 加入按钮遵循服务端 joinable（容量已满时置灰）。窄屏优先保证徽章完整，房间名省略。
     */
    private void drawOfficialRoom(Gfx g, Rect r, RoomSummary s) {
        boolean hover = isHover(r);
        float t = hoverT("off" + s.roomId(), hover);
        g.panel(r, 3, Palette.mix(Palette.alpha(p.accent(), p.dark() ? 0.10 : 0.06), p.hover(), t * 0.5f),
                Palette.alpha(p.accent(), 0.55));
        g.fill(r.x() + 1, r.y() + 4, r.x() + 3, r.bottom() - 4, p.accent());
        Rect art = new Rect(r.x() + 8, r.y() + 6, r.h() - 12, r.h() - 12);
        cover(g, art, s.currentTrack() == null ? null : s.currentTrack().coverUrl());

        int jw = Math.max(btnW(g, Labels.CURRENT_ROOM), btnW(g, Messages.Lobby.JOIN));
        Rect join = new Rect(r.right() - 8 - jw, r.y() + (r.h() - BTN_H) / 2, jw, BTN_H);
        String count = s.memberCount() + " 人";
        int cx = join.x() - 10 - g.width(count);
        g.text(count, cx, r.y() + (r.h() - 8) / 2, p.textDim());
        dot(g, cx - 8, r.y() + (r.h() - 5) / 2, s.memberCount() > 0 ? p.online() : p.offline());

        int tx = art.right() + 8;
        String badgeText = Messages.Lobby.OFFICIAL_CHANNEL_BADGE;
        int tagW = g.width(badgeText) + 6;
        int avail = cx - 16 - tx;
        int nameMax = avail - tagW - 6;
        int nw = 0;
        if (s.roomName() != null && nameMax > 0) nw = g.text(s.roomName(), tx, r.y() + 9, nameMax, p.text());
        if (tagW <= avail) tag(g, tx + (nw > 0 ? nw + 6 : 0), r.y() + 7, badgeText, p.onAccent(), p.accent());
        String sub = RoomView.officialSubtitle(s);
        g.text(sub, tx, r.y() + 25, cx - 16 - tx, s.currentTrack() == null ? p.textDim() : p.accent());
        joinOrEnter(g, join, s);
    }

    private void drawPublicRoom(Gfx g, Rect r, RoomSummary s) {
        hoverCard(g, r, "pub" + s.roomId(), null);
        int jw = btnW(g, Labels.CURRENT_ROOM);
        Rect join = new Rect(r.right() - 4 - jw, r.y() + 3, jw, BTN_H);
        String count = s.memberCount() + " 人";
        int cx = join.x() - 10 - g.width(count);
        g.text(count, cx, r.y() + 7, p.textDim());
        int tx = r.x() + 8;
        String name = s.roomName() == null ? Messages.Lobby.PUBLIC_ROOMS : s.roomName();
        int nameMax = Math.max(60, (cx - tx) / 2);
        int w = g.text(name, tx, r.y() + 7, nameMax, p.text());
        if (s.currentTrack() != null) {
            g.text(" · " + Labels.PLAYING_PREFIX + "《" + s.currentTrack().title() + "》", tx + w, r.y() + 7,
                    cx - tx - w - 8, p.textDim());
        }
        joinOrEnter(g, join, s);
    }

    // ======================= 操作 =======================

    private void openCreate() {
        if (!Screens.requireOnline(session)) return;
        McBridge.setScreen(new CreateRoomScreen(session, this));
    }

    private void joinByCode() {
        if (codeValue.length() != 6) {
            session.toast(Messages.Lobby.ROOM_CODE_HINT);
            return;
        }
        joinRoom(() -> session.client().joinRoom(codeValue));
    }

    private void joinRoom(Supplier<CompletableFuture<RoomSnapshot>> op) {
        if (joining || !Screens.requireOnline(session)) return;
        joining = true;
        CompletableFuture<RoomSnapshot> f = op.get();
        f.whenComplete((s, e) -> McBridge.onMain(() -> {
            joining = false;
            if (e != null) {
                session.toastError(e);
                return;
            }
            session.toast(Messages.JOINED_ROOM);
            codeValue = "";
            if (McBridge.currentScreen() == this) Screens.room(session);
        }));
    }
}
