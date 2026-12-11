package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.OpenJoinRoom;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.ServerHello;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeState;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.mod.ui.BaseScreen;
import cn.zenoxs.yuisync.mod.ui.Screens;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.client.multiplayer.ClientPacketListener;
//? if >=26.1 {
import net.fabricmc.fabric.api.client.networking.v1.ServerboundPlayChannelEvents;
//?} else {
/*import net.fabricmc.fabric.api.client.networking.v1.C2SPlayChannelEvents;
*///?}

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

/**
 * {@code yuisync:bridge} 客户端侧：注册双向 payload、进服即上报 {@code CLIENT_HELLO}、处理 {@code SERVER_HELLO}（临时同步服地址）
 * 与 {@code OPEN_JOIN_ROOM}（一键进房）。所有回调最终在 Minecraft 主线程执行，网络与连接操作仍是异步的。
 */
final class ServerBridgeNetworking {
    private static final Logger LOG = Logger.getLogger("YuiSync/Bridge");

    private final YuiSyncSession session;
    private final ServerBridgeState state;
    private final String version;
    /** 当前 MC 连接（只在主线程读写）：过滤旧连接迟到的 DISCONNECT / REGISTER 回调。 */
    private ClientPacketListener activeHandler;

    private ServerBridgeNetworking(YuiSyncSession session) {
        this.session = session;
        this.state = session.bridge();
        this.version = ServerBridgeProtocol.reportedVersion(McBridge.modVersion());
    }

    static void register(YuiSyncSession session) {
        ServerBridgeNetworking n = new ServerBridgeNetworking(session);
        //? if >=26.1 {
        PayloadTypeRegistry.clientboundPlay().register(BridgePacket.TYPE, BridgePacket.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(BridgePacket.TYPE, BridgePacket.CODEC);
        //?} else {
        /*PayloadTypeRegistry.playS2C().register(BridgePacket.TYPE, BridgePacket.CODEC);
        PayloadTypeRegistry.playC2S().register(BridgePacket.TYPE, BridgePacket.CODEC);
        *///?}
        // 注册全局接收器后 Fabric 会向服务端声明本通道，Paper 才会向本客户端发插件消息。处理器在主线程执行。
        ClientPlayNetworking.registerGlobalReceiver(BridgePacket.TYPE, (payload, ctx) -> n.onPayload(payload.data()));
        // JOIN 在主线程触发：立即处理，保证先于随后到达的 SERVER_HELLO。
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> McBridge.runOnMain(() -> n.onJoin(handler)));
        // DISCONNECT 可能在网络线程触发：只切换回主线程处理，并按连接对象过滤迟到的旧连接回调。
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> McBridge.onMain(() -> n.onLeave(handler)));
        // 服务端晚于 JOIN 才声明通道时补发握手。
        //? if >=26.1 {
        ServerboundPlayChannelEvents.REGISTER.register((handler, sender, client, ids) -> {
            if (ids.contains(BridgePacket.TYPE.id())) McBridge.onMain(() -> n.onChannelRegistered(handler));
        });
        //?} else {
        /*C2SPlayChannelEvents.REGISTER.register((handler, sender, client, ids) -> {
            if (ids.contains(BridgePacket.TYPE.id())) McBridge.onMain(() -> n.onChannelRegistered(handler));
        });
        *///?}
    }

    // ======================= 握手 =======================

    private void onJoin(ClientPacketListener handler) {
        // 切服时新连接的 JOIN 可能先于旧连接排队的 DISCONNECT：先结算旧会话（恢复临时地址），旧回调随后被过滤。
        if (activeHandler != null && activeHandler != handler) onLeave(activeHandler);
        activeHandler = handler;
        state.onJoinServer();
        trySendHello();
    }

    private void onChannelRegistered(ClientPacketListener handler) {
        if (handler == activeHandler) trySendHello();
    }

    /** 本次进服尚未握手且服务端声明了通道时发送 {@code CLIENT_HELLO}（不等 {@code SERVER_HELLO}）。 */
    private void trySendHello() {
        if (state.helloPending()) sendHello();
    }

    private void sendHello() {
        try {
            if (!ClientPlayNetworking.canSend(BridgePacket.TYPE)) return;
            ClientPlayNetworking.send(new BridgePacket(ServerBridgeProtocol.clientHello(version)));
            state.markHelloSent(System.currentTimeMillis());
        } catch (RuntimeException e) {
            LOG.fine("CLIENT_HELLO 发送失败：" + e);
        }
    }

    private void onLeave(ClientPacketListener handler) {
        if (handler != activeHandler) return;
        activeHandler = null;
        ServerBridgeState.Restore r = state.onLeaveServer(session.config().serverUrl());
        if (session.closing()) return;
        switch (r.kind()) {
            case RECONNECT_SAVED -> session.connectSaved(r.url()).exceptionally(e -> {
                if (!SyncException.hasCode(e, "CLOSED")) McBridge.chat(Messages.Lobby.SYNC_DISCONNECTED + "：" + SyncException.describe(e), ChatFormatting.GRAY);
                return null;
            });
            case DISCONNECT -> session.disconnectSync();
            case NONE -> {
            }
        }
    }

    // ======================= S2C 帧 =======================

    private void onPayload(byte[] data) {
        ServerBridgeProtocol.decode(data).ifPresent(frame -> {
            switch (frame) {
                case ServerHello h -> onServerHello(h);
                case OpenJoinRoom j -> onOpenJoinRoom(j);
            }
        });
    }

    private void onServerHello(ServerHello h) {
        ServerBridgeState.HelloDecision d = state.onServerHello(h, connectionAlive(), System.currentTimeMillis());
        if (d.resendClientHello()) sendHello();
        if (!d.shouldConnect()) return;
        String url = d.connectUrl();
        session.connectTemporary(url).whenComplete((v, e) -> {
            if (e == null) {
                String msg = Messages.Bridge.autoConnected(ServerBridgeProtocol.displayHost(url));
                session.toast(msg);
                McBridge.chat(msg, ChatFormatting.GRAY);
            } else if (!SyncException.hasCode(e, "CLOSED")) {
                // CLOSED = 建连途中被退服 / 手动改地址取代，不提示。
                McBridge.chat(Messages.Lobby.SYNC_DISCONNECTED + "：" + SyncException.describe(e), ChatFormatting.GRAY);
            }
        });
    }

    /** 连接可用或正在建立（含已提交、尚未切到 CONNECTING 的在途连接）。 */
    private boolean connectionAlive() {
        if (session.pendingConnect() != null) return true;
        SyncConnection.State s = session.client().connectionState();
        return s != SyncConnection.State.DISCONNECTED && s != SyncConnection.State.CLOSED;
    }

    // ======================= 一键进房 =======================

    private void onOpenJoinRoom(OpenJoinRoom j) {
        String saved = session.config().serverUrl();
        CompletableFuture<Void> pending = session.pendingConnect();
        boolean settled = pending == null && session.client().connectionState() == SyncConnection.State.CONNECTED;
        ServerBridgeState.JoinPlan plan = state.planJoin(saved, settled);
        CompletableFuture<Void> ready;
        switch (plan.kind()) {
            case USE_CURRENT -> ready = CompletableFuture.completedFuture(null);
            case NO_TARGET -> {
                fail(new SyncException("NO_SERVER", "请先在设置里填写同步服务器地址"));
                return;
            }
            default -> {
                String target = plan.url();
                session.toast(Messages.Bridge.CONNECTING_AND_JOINING);
                McBridge.chat(Messages.Bridge.CONNECTING_AND_JOINING, ChatFormatting.GRAY);
                if (pending != null && ServerBridgeProtocol.sameTarget(state.activeUrl(), target)) ready = pending;
                else if (state.isTemporaryTarget(target, saved)) ready = session.connectTemporary(target);
                else ready = session.connectSaved(target);
            }
        }
        ready.thenCompose(v -> join(j)).whenComplete((s, e) -> McBridge.onMain(() -> {
            if (e != null) {
                // CLOSED = 等待中的连接被退服 / 改地址取代，不当作入房失败。
                if (!SyncException.hasCode(e, "CLOSED")) fail(e);
                return;
            }
            session.toast(Messages.JOINED_ROOM);
            // 已打开 YuiSync 界面则切到房间页；正在玩游戏则静默切房，不弹界面打断（服务端已在聊天栏提示）。
            if (McBridge.currentScreen() instanceof BaseScreen) Screens.room(session);
        }));
    }

    /** 优先按 roomId；roomId 为空或房间不存在且有房间码时回落按房间码加入。已在目标房间则直接成功。 */
    private CompletableFuture<RoomSnapshot> join(OpenJoinRoom j) {
        RoomSnapshot cur = session.client().rooms().snapshot();
        if (cur != null && !cur.local() && (equalsIgnoreCase(cur.roomId(), j.roomId()) || equalsIgnoreCase(cur.roomCode(), j.roomCode()))) {
            return CompletableFuture.completedFuture(cur);
        }
        if (j.roomId() == null) return session.client().joinRoom(j.roomCode());
        return session.client().joinRoomById(j.roomId()).exceptionallyCompose(e -> {
            if (j.roomCode() != null && SyncException.hasCode(e, "ROOM_NOT_FOUND")) return session.client().joinRoom(j.roomCode());
            return CompletableFuture.failedFuture(e);
        });
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a != null && b != null && a.toLowerCase(Locale.ROOT).equals(b.toLowerCase(Locale.ROOT));
    }

    private void fail(Throwable e) {
        String msg = Messages.Bridge.joinFailed(SyncException.describe(e));
        McBridge.chatError(msg);
        session.toastError(msg);
    }
}
