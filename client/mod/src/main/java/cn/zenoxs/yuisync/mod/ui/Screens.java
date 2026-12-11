package cn.zenoxs.yuisync.mod.ui;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.mod.McBridge;
import cn.zenoxs.yuisync.mod.YuiSyncSession;
import net.minecraft.client.gui.screens.Screen;

/** 界面导航。 */
public final class Screens {
    private Screens() {
    }

    /** 快捷键入口：在在线房间里直达音乐房间，否则进房间大厅。 */
    public static void openMain(YuiSyncSession s) {
        if (s.client().rooms().inOnlineRoom()) room(s);
        else lobby(s);
    }

    public static void lobby(YuiSyncSession s) {
        McBridge.setScreen(new LobbyScreen(s));
    }

    public static void room(YuiSyncSession s) {
        McBridge.setScreen(new RoomScreen(s));
    }

    public static void settings(YuiSyncSession s, Screen back) {
        McBridge.setScreen(new SettingsScreen(s, back));
    }

    /** 是否任一 YuiSync 界面在最前（HUD 让位）。 */
    public static boolean ownScreenOpen() {
        return McBridge.currentScreen() instanceof BaseScreen;
    }

    /** 需要同步服的操作前检查；未连接时轻提示并返回 false。 */
    public static boolean requireOnline(YuiSyncSession s) {
        if (s.client().connectionState() == SyncConnection.State.CONNECTED) return true;
        s.toast(Messages.Lobby.SYNC_DISCONNECTED);
        return false;
    }
}
