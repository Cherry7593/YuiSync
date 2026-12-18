package cn.zenoxs.yuisync.core.bridge;

import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.ServerHello;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeState.HelloDecision;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeState.Restore;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeState.RestoreKind;
import cn.zenoxs.yuisync.core.config.YuiSyncConfig;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务器临时地址状态机：按 Mod 会话的真实调用顺序驱动（进服 → 握手 → SERVER_HELLO → 按决策连接 → 退服）。
 */
class ServerBridgeStateTest {
    private static final String SAVED = "https://yuisync.zenoxs.cn";
    private static final String PUSHED = "https://sync.mc-server.example";

    @TempDir
    Path dir;

    /** 模拟 Mod 会话：收到 SERVER_HELLO 后按决策「连接」临时地址（只回调状态机，从不写配置）。 */
    private static HelloDecision receive(ServerBridgeState s, String url, boolean autoConnect, boolean alive, long now) {
        ServerHello h = (ServerHello) ServerBridgeProtocol.decode(frame(url, autoConnect)).orElseThrow();
        HelloDecision d = s.onServerHello(h, alive, now);
        if (d.shouldConnect()) s.onConnectStarted(d.connectUrl(), true);
        return d;
    }

    private static byte[] frame(String url, boolean autoConnect) {
        return ("{\"v\":1,\"op\":\"SERVER_HELLO\",\"d\":{\"serverUrl\":\"" + url
                + "\",\"officialRoomId\":\"server-channel\",\"officialRoomCode\":\"SERVER\",\"autoConnect\":" + autoConnect + "}}")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** 启动时按本地配置连接。 */
    private static ServerBridgeState startedWith(String saved) {
        ServerBridgeState s = new ServerBridgeState();
        if (saved != null && !saved.isBlank()) s.onConnectStarted(saved, false);
        return s;
    }

    @Test
    void officialJoinRequiresOptInValidHelloAndReadyTarget() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        assertNull(s.claimOfficialJoin(true, 1, null));
        s.onServerHello(new ServerHello(SAVED, null, "SERVER", true), true, 0);
        assertNull(s.claimOfficialJoin(true, 1, null), "不能用房间码代替 roomId");
        receive(s, PUSHED, false, true, 100);
        assertNull(s.claimOfficialJoin(true, 1, null), "不能把推送的 roomId 发往另一同步服");
        s.onConnectStarted(PUSHED, true);
        assertNull(s.claimOfficialJoin(false, 1, null));
        assertNull(s.claimOfficialJoin(true, 0, null), "等待连接就绪和 ROOM_RESUME");
        var first = s.claimOfficialJoin(true, 1, "old-room");
        assertEquals("server-channel", first.roomId());
        receive(s, PUSHED, true, true, 5000);
        assertNull(s.claimOfficialJoin(true, 1, null), "握手重发或上次请求在途时不重复加入");
        assertNull(s.claimOfficialJoin(true, 2, "server-channel"), "重连已成功恢复时不二次进房");
        assertFalse(s.stillCurrent(first));
        assertEquals("server-channel", s.claimOfficialJoin(true, 3, null).roomId(), "若恢复失去成员资格则自动回房");
        s.onConnectStarted(PUSHED, true);
        assertEquals("server-channel", s.claimOfficialJoin(true, 1, null).roomId(), "切换连接对象后重新决策");
    }

    @Test
    void manualLeaveOrSwitchSuppressesRejoinUntilNextServerSession() {
        for (RoomSnapshot target : new RoomSnapshot[]{null,
                new RoomSnapshot("other", "ABCDEF", "other", false, "host", List.of(), List.of(), 0, null)}) {
            ServerBridgeState s = startedWith(SAVED);
            s.onJoinServer();
            receive(s, SAVED, true, true, 0);
            var join = s.claimOfficialJoin(true, 1, null);
            CompletableFuture<RoomSnapshot> manual = new CompletableFuture<>();
            s.manualRoomChange(manual);
            assertNull(s.claimOfficialJoin(true, 2, null), "手动操作在途时不抢房");
            manual.complete(target);
            assertFalse(s.stillCurrent(join));
            receive(s, SAVED, true, true, 9000);
            assertNull(s.claimOfficialJoin(true, 3, null));
            s.onLeaveServer(SAVED);
            assertNull(s.claimOfficialJoin(true, 4, null));
            s.onJoinServer();
            receive(s, SAVED, true, true, 10000);
            assertEquals("server-channel", s.claimOfficialJoin(true, 4, null).roomId());
        }
    }

    @Test
    void lateOrFailedManualActionsDoNotOverrideNewSession() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        CompletableFuture<Void> late = new CompletableFuture<>();
        s.manualRoomChange(late);
        s.onLeaveServer(SAVED);
        s.onJoinServer();
        receive(s, SAVED, true, true, 0);
        late.complete(null);
        s.manualRoomChange(CompletableFuture.failedFuture(new IllegalArgumentException()));
        assertEquals("server-channel", s.claimOfficialJoin(true, 1, null).roomId());
    }

    @Test
    void serverHelloNeverTouchesLocalConfig() throws Exception {
        Path file = dir.resolve("yuisync.json");
        YuiSyncConfig cfg = YuiSyncConfig.load(file);
        cfg.setServerUrl(SAVED);
        cfg.save();
        byte[] before = Files.readAllBytes(file);

        ServerBridgeState s = startedWith(cfg.serverUrl());
        s.onJoinServer();
        HelloDecision d = receive(s, PUSHED, true, true, 1_000);

        assertEquals(PUSHED, d.connectUrl());
        assertTrue(s.serverHasPlugin());
        assertEquals(PUSHED, s.activeUrl());
        assertTrue(s.activeTemporary());
        assertEquals(SAVED, cfg.serverUrl(), "内存中的本地配置不变");
        assertEquals(new String(before, StandardCharsets.UTF_8), Files.readString(file), "磁盘上的 yuisync.json 不变");
        assertEquals(SAVED, YuiSyncConfig.load(file).serverUrl());
        assertEquals(PUSHED, s.pushedUrlInUse(cfg.serverUrl()), "设置页应提示正在使用本服推送地址");
        assertEquals("server-channel", s.officialRoomId());
        assertEquals("SERVER", s.officialRoomCode());
    }

    @Test
    void sameNormalizedUrlDoesNotReconnect() {
        ServerBridgeState s = startedWith("https://SYNC.mc-server.example/");
        s.onJoinServer();
        HelloDecision d = receive(s, PUSHED, true, true, 1_000);
        assertFalse(d.shouldConnect(), "归一化后同一地址且连接可用：不重复重连");
        assertFalse(s.activeTemporary());
        assertNull(s.pushedUrlInUse("https://SYNC.mc-server.example/"));

        // 同一地址但连接已断开（DISCONNECTED / CLOSED）：需要重新连接
        assertTrue(receive(s, PUSHED, true, false, 5_000).shouldConnect());
    }

    @Test
    void repeatedHelloFromSameServerDoesNotReconnectOnceConnected() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        assertTrue(receive(s, PUSHED, true, true, 1_000).shouldConnect());
        // /yuisyncadmin reload 重发
        assertFalse(receive(s, PUSHED + "/", true, true, 9_000).shouldConnect());
    }

    @Test
    void manualOverrideIsNotReplacedByResentHello() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        receive(s, PUSHED, true, true, 1_000);
        // 玩家在设置页「保存并重连」到自建服（Mod 会话同时落盘配置）
        s.onManualConnect("https://my-own.example");
        assertTrue(s.userOverride());
        HelloDecision d = receive(s, PUSHED, true, true, 10_000);
        assertFalse(d.shouldConnect(), "同一服务器重发 SERVER_HELLO 不能顶掉玩家手动地址");
        assertEquals("https://my-own.example", s.activeUrl());
        assertNull(s.pushedUrlInUse("https://my-own.example"));
        assertEquals("https://my-own.example", s.joinTargetUrl("https://my-own.example"));
        // 退服：不是临时地址，不恢复
        assertEquals(RestoreKind.NONE, s.onLeaveServer("https://my-own.example").kind());
        // 换一个服务器：覆盖标记清零，推送重新生效
        s.onJoinServer();
        assertFalse(s.userOverride());
        assertTrue(receive(s, PUSHED, true, true, 20_000).shouldConnect());
    }

    @Test
    void leavingServerRestoresSavedUrl() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        receive(s, PUSHED, true, true, 1_000);
        Restore r = s.onLeaveServer(SAVED);
        assertEquals(RestoreKind.RECONNECT_SAVED, r.kind());
        assertEquals(SAVED, r.url());
        assertFalse(s.serverHasPlugin());
        assertNull(s.pushedUrl());
        assertNull(s.officialRoomId());
        assertNull(s.officialRoomCode());
        assertEquals(SAVED, s.activeUrl());
        assertFalse(s.activeTemporary());
        // 再次退出（例如 DISCONNECT 重复触发）不会重复恢复
        assertEquals(RestoreKind.NONE, s.onLeaveServer(SAVED).kind());
    }

    @Test
    void leavingServerWithEmptySavedUrlDisconnects() {
        ServerBridgeState s = startedWith("");
        s.onJoinServer();
        assertTrue(receive(s, PUSHED, true, false, 1_000).shouldConnect());
        Restore r = s.onLeaveServer("");
        assertEquals(RestoreKind.DISCONNECT, r.kind());
        assertNull(s.activeUrl());
    }

    @Test
    void leavingServerWhosePushedUrlEqualsSavedDoesNothing() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        // 本地连接已断开，按推送地址（与本地相同）重连
        receive(s, SAVED + "/", true, false, 1_000);
        assertEquals(RestoreKind.NONE, s.onLeaveServer(SAVED).kind());
    }

    @Test
    void autoConnectFalseOnlyRecordsServer() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        HelloDecision d = receive(s, PUSHED, false, true, 1_000);
        assertFalse(d.shouldConnect());
        assertTrue(s.serverHasPlugin());
        assertEquals(SAVED, s.activeUrl());
        // 一键进房且当前未连接：优先本服推送地址
        assertEquals(PUSHED, s.joinTargetUrl(SAVED));
        assertTrue(s.isTemporaryTarget(PUSHED, SAVED));
        assertFalse(s.isTemporaryTarget(SAVED, SAVED));
        assertEquals(RestoreKind.NONE, s.onLeaveServer(SAVED).kind());
        // 未装插件的服务器：回到本地配置
        assertEquals(SAVED, s.joinTargetUrl(SAVED));
        assertNull(s.joinTargetUrl(" "));
    }

    @Test
    void clientHelloHandshakeTiming() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        assertTrue(s.helloPending());
        // 进服即发 CLIENT_HELLO
        s.markHelloSent(1_000);
        assertFalse(s.helloPending());
        // 进服后立刻收到 SERVER_HELLO：已握手且未超过 3 秒，不重复上报
        assertFalse(receive(s, PUSHED, true, true, 1_500).resendClientHello());
        // /yuisyncadmin reload 重发（超过 3 秒）：重报版本
        assertTrue(receive(s, PUSHED, true, true, 4_000).resendClientHello());
        s.markHelloSent(4_000);
        assertFalse(receive(s, PUSHED, true, true, 6_999).resendClientHello());
        assertTrue(receive(s, PUSHED, true, true, 7_000).resendClientHello());

        // 新服务器：握手状态清零；没能发出 CLIENT_HELLO 时收到 SERVER_HELLO 要补发
        s.onLeaveServer(SAVED);
        s.onJoinServer();
        assertTrue(s.helloPending());
        assertTrue(receive(s, PUSHED, true, true, 7_100).resendClientHello());
    }

    @Test
    void pluginDetectedFromHandshakeWhenAutoPushDisabled() {
        // 服主关闭 auto-push-server-url：收不到 SERVER_HELLO，但服务端声明了通道、CLIENT_HELLO 已发出
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        assertFalse(s.serverHasPlugin());
        s.markHelloSent(1_000);
        assertTrue(s.serverHasPlugin(), "能发 CLIENT_HELLO 即说明本服装有插件");
        assertNull(s.pushedUrl());
        assertEquals(SAVED, s.joinTargetUrl(SAVED));
        assertEquals(RestoreKind.NONE, s.onLeaveServer(SAVED).kind());
        assertFalse(s.serverHasPlugin(), "退服清零");
    }

    @Test
    void joinPlanChecksCurrentConnectionTarget() {
        ServerBridgeState s = startedWith(SAVED);
        s.onJoinServer();
        // 未收到推送：已连着本地地址 → 直接入房
        assertEquals(ServerBridgeState.JoinPlanKind.USE_CURRENT, s.planJoin(SAVED, true).kind());
        // 连接在途 / 未就绪 → 连接本地地址
        ServerBridgeState.JoinPlan p = s.planJoin(SAVED, false);
        assertEquals(ServerBridgeState.JoinPlanKind.CONNECT, p.kind());
        assertEquals(SAVED, p.url());

        // 本服推送了另一个地址但不自动连接：已连默认服也要先切到本服地址
        receive(s, PUSHED, false, true, 1_000);
        p = s.planJoin(SAVED, true);
        assertEquals(ServerBridgeState.JoinPlanKind.CONNECT, p.kind());
        assertEquals(PUSHED, p.url());
        assertTrue(s.isTemporaryTarget(p.url(), SAVED));
        s.onConnectStarted(p.url(), true);
        assertEquals(ServerBridgeState.JoinPlanKind.USE_CURRENT, s.planJoin(SAVED, true).kind());
        assertEquals(RestoreKind.RECONNECT_SAVED, s.onLeaveServer(SAVED).kind());

        // 本地未配置、也没有推送：无目标
        ServerBridgeState empty = startedWith("");
        empty.onJoinServer();
        assertEquals(ServerBridgeState.JoinPlanKind.NO_TARGET, empty.planJoin("", false).kind());
        // 刚手动断开（activeUrl 已清空，底层连接状态短暂仍为 CONNECTED）：不能在即将关闭的连接上入房
        ServerBridgeState dropped = startedWith(SAVED);
        dropped.onDisconnected();
        assertEquals(ServerBridgeState.JoinPlanKind.NO_TARGET, dropped.planJoin("", true).kind());
        assertEquals(ServerBridgeState.JoinPlanKind.CONNECT, dropped.planJoin(SAVED, true).kind());
    }

    @Test
    void reconnectTargetFollowsTemporaryConnection() {
        ServerBridgeState s = startedWith(SAVED);
        assertEquals(SAVED, s.reconnectTargetUrl(SAVED));
        s.onJoinServer();
        receive(s, PUSHED, true, true, 1_000);
        assertEquals(PUSHED, s.reconnectTargetUrl(SAVED));
        s.onDisconnected();
        assertNull(s.activeUrl());
        assertEquals(SAVED, s.reconnectTargetUrl(SAVED));
        assertEquals(RestoreKind.NONE, s.onLeaveServer(SAVED).kind(), "已手动断开则退服不再恢复");
    }
}
