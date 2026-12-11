package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.ui.Labels;
import cn.zenoxs.yuisync.core.ui.Rect;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.YuiSyncSession;
import net.minecraft.client.gui.components.EditBox;

/**
 * 创建房间轻量弹窗：房间名 + 可见性（好友可见 / 公开）。私人房间正在播放时会携带当前曲目 / 进度 / 队列无缝升级。
 */
public final class CreateRoomScreen extends ModalScreen {
    private EditBox name;
    private int visibility;
    private boolean creating;

    public CreateRoomScreen(YuiSyncSession session, BaseScreen parent) {
        super(session, parent, Messages.Lobby.CREATE_ROOM);
    }

    @Override
    protected int panelWidth() {
        return 260;
    }

    @Override
    protected int panelHeight() {
        return 128;
    }

    @Override
    protected void buildModal() {
        String prev = name == null ? McBridge.username() + " 的房间" : name.getValue();
        name = input(Labels.ROOM_NAME, 24, prev, this::create);
        setInitialFocus(name);
    }

    @Override
    protected void drawModal(Gfx g, Rect body, float delta) {
        int lw = 52;
        int y = body.y() + 2;
        g.text(Labels.ROOM_NAME, body.x(), y + 5, p.textDim());
        inputChrome(g, name, new Rect(body.x() + lw, y, body.w() - lw, BTN_H + 2));
        y += 24;
        g.text(Labels.VISIBILITY, body.x(), y + 5, p.textDim());
        segmented(g, new Rect(body.x() + lw, y, body.w() - lw, 16),
                new String[]{Messages.Room.VIS_FRIENDS, Messages.Room.VIS_PUBLIC}, visibility, true, i -> visibility = i);
        int[] cur = {body.right()};
        int by = body.bottom() - BTN_H;
        Rect create = takeRight(g, cur, by, Labels.CREATE);
        Rect cancel = takeRight(g, cur, by, Labels.CANCEL);
        button(g, cancel, Labels.CANCEL, Btn.GHOST, true, this::onClose);
        button(g, create, Labels.CREATE, Btn.PRIMARY, !creating && !name.getValue().isBlank(), this::create);
    }

    private void create() {
        String n = name.getValue().trim();
        if (n.isEmpty() || creating || !Screens.requireOnline(session)) return;
        creating = true;
        String vis = visibility == 1 ? RoomSnapshot.PUBLIC : RoomSnapshot.FRIENDS;
        session.client().createRoom(n, vis).whenComplete((s, e) -> McBridge.onMain(() -> {
            creating = false;
            if (e != null) {
                session.toastError(e);
                return;
            }
            session.toast(Messages.JOINED_ROOM);
            if (McBridge.currentScreen() == this) Screens.room(session);
        }));
    }
}
