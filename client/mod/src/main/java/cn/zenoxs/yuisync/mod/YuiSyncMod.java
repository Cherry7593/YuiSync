package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.mod.ui.Gfx;
import cn.zenoxs.yuisync.mod.ui.InGameHud;
import cn.zenoxs.yuisync.mod.ui.Screens;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.resources.Identifier;

/**
 * YuiSync Fabric 客户端入口：只做注册与生命周期清理，所有逻辑在版本中立的 {@code core} 中。
 */
public final class YuiSyncMod implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        YuiSyncSession session = new YuiSyncSession();
        YuiSyncKeys.register();
        ServerBridgeNetworking.register(session);
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                YuiSyncCommands.register(dispatcher, session));
        InGameHud hud = new InGameHud(session);
        // 画在聊天栏之下：聊天展开时盖住 HUD，而不是反过来。
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, Identifier.fromNamespaceAndPath("yuisync", "hud"),
                (graphics, tickCounter) -> hud.render(new Gfx(graphics)));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // 失焦降音：每 tick 只比较一个布尔值，焦点变化时才通知音频引擎（引擎内部平滑过渡）。
            session.onWindowFocus(client.isWindowActive());
            session.onClientTick();
            if (YuiSyncKeys.consumeOpen() && McBridge.currentScreen() == null) Screens.openMain(session);
        });
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> session.autoConnect());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> session.shutdown());
    }
}
