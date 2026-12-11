package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.BlockedUser;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendList;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Privacy;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RequestView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RoomSummary;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.SocialState;
import cn.zenoxs.yuisync.mod.YuiSyncSession;
import net.minecraft.client.gui.components.EditBox;

import java.util.List;

/** 好友与隐私弹窗：好友列表（加入 / 邀请 / 移除 / 拉黑）、好友申请、已屏蔽与两个隐私开关。 */
public final class FriendsScreen extends ModalScreen {
    private enum Tab { FRIENDS, REQUESTS, BLOCKED }

    private final Scroll scroll = new Scroll();
    private Tab tab = Tab.FRIENDS;
    private EditBox name;
    private boolean joining;

    public FriendsScreen(YuiSyncSession session, BaseScreen parent) {
        super(session, parent, Labels.FRIENDS);
    }

    @Override
    protected int panelWidth() {
        return 400;
    }

    @Override
    protected int panelHeight() {
        return 280;
    }

    @Override
    protected void buildModal() {
        String prev = name == null ? "" : name.getValue();
        name = input(Labels.ADD_FRIEND_HINT, 16, prev, this::send);
        session.social().refreshFriends();
    }

    @Override
    protected void drawModal(Gfx g, Rect body, float delta) {
        SocialState social = session.social();
        int tx = body.x();
        tx = tabLabel(g, tx, body.y(), Labels.FRIEND_LIST, Tab.FRIENDS, 0);
        tx = tabLabel(g, tx, body.y(), Labels.FRIEND_REQUESTS, Tab.REQUESTS, social.pendingRequestCount());
        tabLabel(g, tx, body.y(), Labels.BLOCKED, Tab.BLOCKED, 0);
        g.fill(body.x(), body.y() + 14, body.right(), body.y() + 15, p.border());

        int top = body.y() + 20;
        if (tab == Tab.REQUESTS) {
            int sw = btnW(g, Labels.SEND_REQUEST);
            inputChrome(g, name, new Rect(body.x(), top, body.w() - sw - 4, BTN_H));
            button(g, new Rect(body.right() - sw, top, sw, BTN_H), Labels.SEND_REQUEST, Btn.PRIMARY, true, this::send);
            top += BTN_H + 8;
        } else {
            inputChrome(g, name, null);
        }
        int bottomReserve = tab == Tab.BLOCKED ? 40 : 0;
        Rect view = new Rect(body.x(), top, body.w() + 4, body.bottom() - top - bottomReserve);
        int y0 = beginScroll(g, view, scroll);
        int y = switch (tab) {
            case FRIENDS -> drawFriends(g, social, body, y0);
            case REQUESTS -> drawRequests(g, social, body, y0);
            case BLOCKED -> drawBlocked(g, social, body, y0);
        };
        endScroll(g, scroll, y - y0);
        if (tab == Tab.BLOCKED) drawPrivacy(g, social, new Rect(body.x(), body.bottom() - 36, body.w(), 36));
    }

    private int tabLabel(Gfx g, int x, int y, String label, Tab t, int badge) {
        int w = g.width(label) + 12;
        Rect r = new Rect(x, y, w, 14);
        boolean sel = tab == t;
        boolean hover = hit(r, () -> {
            tab = t;
            scroll.reset();
        });
        g.text(label, x + 6, y + 3, sel || hover ? p.text() : p.textDim());
        if (sel) g.fill(x + 4, y + 13, x + w - 4, y + 15, p.accent());
        badge(g, x + w + 2, y + 2, badge);
        return x + w + (badge > 0 ? 8 : 0);
    }

    private int drawFriends(Gfx g, SocialState social, Rect body, int y) {
        List<FriendView> friends = social.friends();
        if (friends.isEmpty()) {
            g.text(Labels.NO_FRIENDS, body.x() + 2, y + 4, p.textDim());
            return y + 18;
        }
        RoomSnapshot mine = session.client().rooms().snapshot();
        boolean inOnline = session.client().rooms().inOnlineRoom();
        String myRoom = inOnline && mine != null ? mine.roomId() : null;
        for (FriendView f : friends) {
            Rect r = new Rect(body.x(), y, body.w(), 26);
            if (hit(r, null)) g.round(r, 2, p.hover());
            dot(g, r.x() + 4, y + 6, f.online() ? p.online() : p.offline());
            int[] cur = {r.right() - 2};
            Rect block = takeRight(g, cur, y + 5, Labels.BLOCK);
            Rect remove = takeRight(g, cur, y + 5, Labels.REMOVE);
            button(g, block, Labels.BLOCK, Btn.DANGER, true, () -> social.block(f));
            button(g, remove, Labels.REMOVE, Btn.GHOST, true, () -> social.remove(f));
            RoomSummary room = f.roomSummary();
            boolean inMyRoom = room != null && room.roomId() != null && room.roomId().equals(myRoom);
            if (myRoom != null && f.online() && !inMyRoom) {
                boolean done = social.invited(myRoom, f.uuid());
                String label = done ? Labels.INVITED : Labels.INVITE;
                Rect inv = takeRight(g, cur, y + 5, label);
                button(g, inv, label, Btn.SECONDARY, !done, () -> social.invite(myRoom, f));
            }
            if (room != null && room.joinable() && !inMyRoom) {
                Rect join = takeRight(g, cur, y + 5, Messages.Lobby.JOIN);
                button(g, join, Messages.Lobby.JOIN, Btn.PRIMARY, !joining, () -> join(room.roomId()));
            }
            int tx = r.x() + 14;
            int tw = cur[0] - tx - 4;
            g.text(f.username(), tx, y + 3, tw, p.text());
            String sub;
            if (room != null && room.currentTrack() != null) sub = Labels.PLAYING_PREFIX + "《" + room.currentTrack().title() + "》";
            else if (room != null) sub = "「" + (room.roomName() == null ? Messages.Lobby.FRIEND_ROOMS : room.roomName()) + "」";
            else sub = f.online() ? Labels.ONLINE : Labels.OFFLINE;
            g.text(sub, tx, y + 14, tw, room != null ? p.accent() : p.textDim());
            y += 28;
        }
        return y;
    }

    private int drawRequests(Gfx g, SocialState social, Rect body, int y) {
        List<RequestView> in = social.incomingRequests();
        if (in.isEmpty()) {
            g.text(Labels.NO_REQUESTS, body.x() + 2, y + 4, p.textDim());
            return y + 18;
        }
        for (RequestView r : List.copyOf(in)) {
            Rect row = new Rect(body.x(), y, body.w(), 22);
            if (hit(row, null)) g.round(row, 2, p.hover());
            int[] cur = {row.right() - 2};
            Rect reject = takeRight(g, cur, y + 3, Labels.REJECT);
            Rect accept = takeRight(g, cur, y + 3, Labels.ACCEPT);
            boolean busy = social.busy(r);
            button(g, reject, Labels.REJECT, Btn.GHOST, !busy, () -> social.reject(r));
            button(g, accept, Labels.ACCEPT, Btn.PRIMARY, !busy, () -> social.accept(r));
            g.text(r.fromName(), row.x() + 6, y + 7, cur[0] - row.x() - 10, p.text());
            y += 24;
        }
        return y;
    }

    private int drawBlocked(Gfx g, SocialState social, Rect body, int y) {
        FriendList fl = social.friendList();
        List<BlockedUser> blocked = fl == null ? List.of() : fl.blocked();
        if (blocked.isEmpty()) {
            g.text(Labels.NO_BLOCKED, body.x() + 2, y + 4, p.textDim());
            return y + 18;
        }
        for (BlockedUser b : blocked) {
            Rect row = new Rect(body.x(), y, body.w(), 22);
            if (hit(row, null)) g.round(row, 2, p.hover());
            int uw = btnW(g, Labels.UNBLOCK);
            Rect un = new Rect(row.right() - 2 - uw, y + 3, uw, BTN_H);
            button(g, un, Labels.UNBLOCK, Btn.SECONDARY, true, () -> social.unblock(b.uuid()));
            g.text(b.username(), row.x() + 6, y + 7, un.x() - row.x() - 10, p.text());
            y += 24;
        }
        return y;
    }

    private void drawPrivacy(Gfx g, SocialState social, Rect r) {
        g.fill(r.x(), r.y() - 2, r.right(), r.y() - 1, p.border());
        Privacy pv = social.privacy();
        boolean enabled = pv != null;
        boolean allow = pv == null || pv.allowFriendRequests();
        boolean share = pv == null || pv.shareListeningStatus();
        toggleRow(g, new Rect(r.x() - 4, r.y() + 1, r.w() + 8, 16), Labels.ALLOW_REQUESTS, allow, enabled,
                () -> social.setPrivacy(!allow, null));
        toggleRow(g, new Rect(r.x() - 4, r.y() + 18, r.w() + 8, 16), Labels.SHARE_STATUS, share, enabled,
                () -> social.setPrivacy(null, !share));
    }

    private void send() {
        String n = name.getValue().trim();
        if (n.isEmpty()) return;
        session.social().sendRequest(n, () -> name.setValue(""));
    }

    private void join(String roomId) {
        if (!Screens.requireOnline(session)) return;
        joining = true;
        session.client().joinRoomById(roomId).whenComplete((s, e) -> McBridge.onMain(() -> {
            joining = false;
            if (e != null) {
                session.toastError(e);
                return;
            }
            session.toast(Messages.JOINED_ROOM);
            if (McBridge.currentScreen() == this) Screens.room(session);
        }));
    }
}
