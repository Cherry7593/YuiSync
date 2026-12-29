package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.core.netease.QrMatrix;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.sounds.SoundEvents;

import java.nio.file.Path;
import java.util.UUID;

/** Minecraft 版本相关的极薄桥接：会话握手、聊天提示、目录、界面切换。 */
public final class McBridge {
    private McBridge() {
    }

    /** 切换界面（null = 回到游戏）。只能在主线程调用。 */
    public static void setScreen(Screen s) {
        //? if >=26.2 {
        Minecraft.getInstance().gui.setScreen(s);
        //?} else {
        /*Minecraft.getInstance().setScreen(s);
        *///?}
    }

    public static Screen currentScreen() {
        //? if >=26.2 {
        return Minecraft.getInstance().gui.screen();
        //?} else {
        /*return Minecraft.getInstance().screen;
        *///?}
    }

    /** F1 隐藏界面。 */
    public static boolean hudHidden() {
        //? if >=26.2 {
        return Minecraft.getInstance().gui.hud.isHidden();
        //?} else {
        /*return Minecraft.getInstance().options.hideGui;
        *///?}
    }

    /** 物理左键状态（进度条上升沿检测兜底）。 */
    public static boolean leftMouseDown() {
        return Minecraft.getInstance().mouseHandler.isLeftPressed();
    }

    public static void copyToClipboard(String text) {
        Minecraft.getInstance().keyboardHandler.setClipboard(text);
    }

    /** 播放原版按钮点击提示音，增强交互触感。 */
    public static void playClickSound() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
        }
    }

    /** 已在主线程则立即执行，否则投递到主线程。 */
    public static void runOnMain(Runnable r) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) r.run();
        else mc.execute(r);
    }

    /** 投递到主（渲染）线程。 */
    public static void onMain(Runnable r) {
        Minecraft.getInstance().execute(r);
    }

    /** 普通聊天命令包长度上限（原版服务端拒收更长的命令）。 */
    private static final int MAX_COMMAND_LENGTH = 256;

    /**
     * 把命令发给 MC 服务端执行（去掉前导 {@code /}）。只能在主线程调用；未进入多人服务器时返回 false。
     * <p>
     * 直接发送 {@link ServerboundChatCommandPacket}，不走 {@code ClientPacketListener.sendCommand}：Fabric 客户端指令 API
     * 会拦截后者先交给客户端 {@code /yuisync} 分发器，转发会变成自己调自己。转发的都是无签名参数的插件指令，
     * 与原版对无签名参数指令的发包方式一致。两个 MC 版本的包与 {@code send} 签名相同，无需条件编译。
     */
    public static boolean sendServerCommand(String commandWithoutLeadingSlash) {
        if (commandWithoutLeadingSlash == null) return false;
        String cmd = commandWithoutLeadingSlash.strip();
        while (cmd.startsWith("/")) cmd = cmd.substring(1).strip();
        if (cmd.isEmpty() || cmd.length() > MAX_COMMAND_LENGTH) return false;
        // 原版服务端收到含控制字符或 § 的命令会直接踢出玩家。
        for (int i = 0; i < cmd.length(); i++) {
            char c = cmd.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\u00A7') return false;
        }
        ClientPacketListener conn = multiplayerConnection();
        if (conn == null) return false;
        conn.send(new ServerboundChatCommandPacket(cmd));
        return true;
    }

    /** 是否连着远程多人服务器（单人世界 / 局域网主机返回 false）。 */
    public static boolean inMultiplayer() {
        return multiplayerConnection() != null;
    }

    private static ClientPacketListener multiplayerConnection() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.hasSingleplayerServer()) return null;
        return mc.getConnection();
    }

    /** 本 Mod 在 Fabric 元数据里的版本号（例如 {@code 0.1.4+mc26.3}）。 */
    static String modVersion() {
        return FabricLoader.getInstance().getModContainer("yuisync")
                .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("");
    }

    public static String username() {
        return Minecraft.getInstance().getUser().getName();
    }

    /** 当前游戏账号 UUID（离线账号为按名字派生的 UUID）。 */
    static UUID profileId() {
        return Minecraft.getInstance().getUser().getProfileId();
    }

    static Path gameDir() {
        return FabricLoader.getInstance().getGameDir();
    }

    static Path configDir() {
        return FabricLoader.getInstance().getConfigDir();
    }

    /**
     * 生产握手：用 MC 内置会话调用 Mojang {@code joinServer}。accessToken 只在本方法内使用，绝不交给核心层或上传同步服。
     */
    static MojangJoinHook mojangJoinHook() {
        return serverId -> {
            Minecraft mc = Minecraft.getInstance();
            User user = mc.getUser();
            mc.services().sessionService().joinServer(user.getProfileId(), user.getAccessToken(), serverId);
        };
    }

    static MutableComponent prefixed(String message, ChatFormatting color) {
        return Component.literal("[YuiSync] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(message).withStyle(color));
    }

    /** 线程安全：投递到主线程后显示在聊天栏。 */
    public static void chat(String message) {
        chat(message, ChatFormatting.WHITE);
    }

    public static void chatError(String message) {
        chat(message, ChatFormatting.RED);
    }

    public static void chat(String message, ChatFormatting color) {
        show(prefixed(message, color));
    }

    /**
     * 阶段四 A 临时方案：在聊天栏用整块字符画出二维码（深色模块黑、浅色模块白，含 2 格静区，保证在深色聊天背景上对比正确）。
     * 4C 会改为原生界面按 {@link QrMatrix} 直接绘制。
     */
    static void chatQr(QrMatrix m) {
        MutableComponent all = Component.empty();
        int quiet = 2;
        for (int y = -quiet; y < m.size() + quiet; y++) {
            MutableComponent row = Component.empty();
            for (int x = -quiet; x < m.size() + quiet; x++) {
                row.append(Component.literal("\u2588").withStyle(m.dark(x, y) ? ChatFormatting.BLACK : ChatFormatting.WHITE));
            }
            if (y > -quiet) all.append("\n");
            all.append(row);
        }
        show(all);
    }

    private static void show(Component c) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player == null) return;
            //? if >=26.1 {
            mc.player.sendSystemMessage(c);
            //?} else {
            /*mc.player.displayClientMessage(c, false);
            *///?}
        });
    }
}
