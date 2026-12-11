package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendView;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.SocialState;
import cn.zenoxs.yuisync.mod.YuiSyncSession;

import java.util.List;

/** 邀请好友弹窗：房间码一键复制 + 在线好友一键发站内邀请。 */
public final class InviteFriendsScreen extends ModalScreen {
    private final Scroll scroll = new Scroll();
    private boolean closeNext;

    public InviteFriendsScreen(YuiSyncSession session, BaseScreen parent) {
        super(session, parent, Messages.Room.INVITE_FRIENDS);
    }

    @Override
    protected int panelWidth() {
        return 280;
    }

    @Override
    protected int panelHeight() {
        return 240;
    }

    @Override
    protected void update() {
        if (closeNext) onClose();
    }

    @Override
    protected void buildModal() {
        session.social().refreshFriends();
    }

    @Override
    protected void drawModal(Gfx g, Rect body, float delta) {
        RoomSnapshot s = session.client().rooms().snapshot();
        if (s == null || s.local()) {
            closeNext = true;
            return;
        }
        // 房间码 + 复制
        String code = s.roomCode() == null ? "" : s.roomCode();
        g.text(Messages.Room.COPY_CODE, body.x(), body.y() + 4, p.textDim());
        int cw = btnW(g, Labels.COPY);
        Rect copy = new Rect(body.right() - cw, body.y(), cw, BTN_H);
        g.textRight(code, copy.x() - 8, body.y() + 4, p.accent());
        button(g, copy, Labels.COPY, Btn.SECONDARY, true, () -> {
            McBridge.copyToClipboard(code);
            session.toast(Messages.Room.CODE_COPIED);
        });
        g.fill(body.x(), body.y() + 22, body.right(), body.y() + 23, p.border());

        SocialState social = session.social();
        List<FriendView> friends = social.friends();
        Rect view = new Rect(body.x(), body.y() + 28, body.w() + 4, body.bottom() - body.y() - 28);
        int y0 = beginScroll(g, view, scroll);
        int y = y0;
        if (friends.isEmpty()) {
            g.text(Labels.NO_FRIENDS, body.x() + 2, y + 4, p.textDim());
            y += 18;
        }
        for (FriendView f : friends) {
            Rect r = new Rect(body.x(), y, body.w(), 22);
            if (hit(r, null)) g.round(r, 2, p.hover());
            dot(g, r.x() + 4, y + 8, f.online() ? p.online() : p.offline());
            boolean inRoom = f.roomSummary() != null && s.roomId().equals(f.roomSummary().roomId());
            boolean done = social.invited(s.roomId(), f.uuid());
            String label = inRoom ? Labels.CURRENT_ROOM : done ? Labels.INVITED : Labels.INVITE;
            int bw = btnW(g, label);
            Rect btn = new Rect(r.right() - 2 - bw, y + 3, bw, BTN_H);
            button(g, btn, label, Btn.PRIMARY, f.online() && !done && !inRoom, () -> social.invite(s.roomId(), f));
            int tx = r.x() + 14;
            int nw = g.text(f.username(), tx, y + 7, btn.x() - tx - 40, p.text());
            g.text(f.online() ? Labels.ONLINE : Labels.OFFLINE, tx + nw + 6, y + 7, p.textDim());
            y += 24;
        }
        endScroll(g, scroll, y - y0);
    }
}
