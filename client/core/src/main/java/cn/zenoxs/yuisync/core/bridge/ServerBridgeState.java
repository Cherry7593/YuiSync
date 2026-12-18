package cn.zenoxs.yuisync.core.bridge;

import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.ServerHello;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * 「当前 MC 服务器会话」的桥接状态机（纯逻辑，无 I/O、无 MC 依赖，线程安全）。
 * <p>
 * 核心约束：服务器推送的同步服地址只在本次进服期间<b>临时生效</b>，绝不写入本地 {@code yuisync.json}；
 * 玩家在本服会话里手动保存的地址优先，不会被同服重发的 {@code SERVER_HELLO} 顶掉；退服后若当前连接的是临时地址，
 * 恢复为本地保存的地址（本地为空则断开在线连接，回到本地私人房间）。
 * <p>
 * 调用方（Mod 会话）负责真正发起连接 / 发送数据包，并在发起连接时回调 {@link #onConnectStarted}。
 */
public final class ServerBridgeState {
    /** 收到重发的 {@code SERVER_HELLO} 时，距离上次 {@code CLIENT_HELLO} 超过该间隔才重报版本。 */
    public static final long HELLO_RESEND_INTERVAL_MS = 3_000;

    /** 收到 {@code SERVER_HELLO} 后调用方应执行的动作。 */
    public record HelloDecision(boolean resendClientHello, String connectUrl) {
        public boolean shouldConnect() {
            return connectUrl != null;
        }
    }

    /** 退服后的恢复动作。 */
    public enum RestoreKind { NONE, RECONNECT_SAVED, DISCONNECT }

    public record Restore(RestoreKind kind, String url) {
        static final Restore NONE = new Restore(RestoreKind.NONE, null);
    }

    // ---- 本服会话（进服 / 退服时清零） ----
    private boolean serverHasPlugin;
    private String pushedUrl;
    private boolean pushedAutoConnect;
    private String officialRoomId;
    private String officialRoomCode;
    private boolean userOverride;
    private boolean manualRoomOverride;
    private int pendingRoomChanges;
    private long serverSession;
    private OfficialJoin claimed;
    private boolean helloSent;
    private long lastHelloAtMs;

    // ---- 同步连接目标（跨 MC 服务器会话保留） ----
    private String activeUrl;
    private boolean activeTemporary;

    // ======================= MC 服务器会话 =======================

    /** 进入任意世界 / 服务器：清空上一服的桥接状态（同步连接本身不动）。 */
    public synchronized void onJoinServer() {
        resetServerSession();
    }

    /** 本次进服是否还需要发送 {@code CLIENT_HELLO}。 */
    public synchronized boolean helloPending() {
        return !helloSent;
    }

    /**
     * {@code CLIENT_HELLO} 已发出。只有服务端声明了 {@code yuisync:bridge} 通道（Paper 插件注册入站通道后会发
     * {@code minecraft:register}）才能发送，因此同时标记本服装有插件——服主关闭自动推送、收不到 {@code SERVER_HELLO} 时
     * 也能转发 {@code /yuisync join} 并显示「分享到聊天」。
     */
    public synchronized void markHelloSent(long nowMs) {
        helloSent = true;
        lastHelloAtMs = nowMs;
        serverHasPlugin = true;
    }

    /**
     * 收到合法 {@code SERVER_HELLO}。
     *
     * @param connectionAlive 当前同步连接是否可用（非 DISCONNECTED / CLOSED）
     */
    public synchronized HelloDecision onServerHello(ServerHello hello, boolean connectionAlive, long nowMs) {
        serverHasPlugin = true;
        String target = ServerBridgeProtocol.roomField(hello.officialRoomId());
        if (!Objects.equals(officialRoomId, target) || !Objects.equals(pushedUrl, hello.serverUrl())) claimed = null;
        pushedUrl = hello.serverUrl();
        pushedAutoConnect = hello.autoConnect();
        officialRoomId = target;
        officialRoomCode = hello.officialRoomCode();
        boolean resend = !helloSent || nowMs - lastHelloAtMs >= HELLO_RESEND_INTERVAL_MS;
        String connect = null;
        if (pushedAutoConnect && !userOverride) {
            boolean same = ServerBridgeProtocol.sameTarget(activeUrl, pushedUrl);
            if (!(same && connectionAlive)) connect = pushedUrl;
        }
        return new HelloDecision(resend, connect);
    }

    /**
     * 退出当前 MC 服务器：清空桥接状态，并给出同步连接的恢复动作。
     *
     * @param savedUrl 本地配置中保存的地址（可为空）
     */
    public synchronized Restore onLeaveServer(String savedUrl) {
        Restore r = Restore.NONE;
        if (activeTemporary && activeUrl != null && !ServerBridgeProtocol.sameTarget(activeUrl, savedUrl)) {
            r = savedUrl == null || savedUrl.isBlank()
                    ? new Restore(RestoreKind.DISCONNECT, null)
                    : new Restore(RestoreKind.RECONNECT_SAVED, savedUrl.strip());
        }
        resetServerSession();
        activeTemporary = false;
        if (r.kind() == RestoreKind.DISCONNECT) activeUrl = null;
        else if (r.kind() == RestoreKind.RECONNECT_SAVED) activeUrl = r.url();
        return r;
    }

    private void resetServerSession() {
        serverHasPlugin = false;
        pushedUrl = null;
        pushedAutoConnect = false;
        officialRoomId = null;
        officialRoomCode = null;
        userOverride = false;
        manualRoomOverride = false;
        pendingRoomChanges = 0;
        serverSession++;
        claimed = null;
        helloSent = false;
        lastHelloAtMs = 0;
    }

    // ======================= 自动加入官方频道 =======================

    public record OfficialJoin(String roomId, long generation) {
    }

    /**
     * 每个已完成恢复的同步连接、每个目标只决策一次。即使入房失败，重复握手或 tick 也不会刷请求。
     * roomId 只在下发它的同步服上有效，不能向玩家手动选择的其他同步服发起加入。
     */
    public synchronized OfficialJoin claimOfficialJoin(boolean enabled, long generation, String onlineRoomId) {
        if (!enabled || officialRoomId == null || manualRoomOverride || pendingRoomChanges != 0 || generation == 0
                || (claimed != null && claimed.generation() == generation)) return null;
        claimed = new OfficialJoin(officialRoomId, generation);
        if (!ServerBridgeProtocol.sameTarget(activeUrl, pushedUrl)) return null;
        return officialRoomId.equals(onlineRoomId) ? null : claimed;
    }

    public synchronized boolean stillCurrent(OfficialJoin join) {
        return claimed == join && !manualRoomOverride && pendingRoomChanges == 0;
    }

    /** 只跟踪玩家发起的建房、切房和离开；失败、断线降级及旧 MC 会话的迟到结果不算手动覆盖。 */
    public synchronized <T> CompletableFuture<T> manualRoomChange(CompletableFuture<T> operation) {
        long session = serverSession;
        pendingRoomChanges++;
        return operation.whenComplete((result, error) -> {
            synchronized (this) {
                if (session != serverSession) return;
                pendingRoomChanges--;
                if (error == null && (!(result instanceof RoomSnapshot room) || !room.roomId().equals(officialRoomId))) {
                    manualRoomOverride = true;
                }
            }
        });
    }

    // ======================= 同步连接目标 =======================

    /**
     * 调用方即将连接 {@code url}。
     *
     * @param temporary 是否为服务器推送的临时地址（不落盘）
     */
    public synchronized void onConnectStarted(String url, boolean temporary) {
        claimed = null;
        activeUrl = url == null || url.isBlank() ? null : url.strip();
        activeTemporary = temporary && activeUrl != null;
    }

    /** 玩家手动保存并连接（设置页「保存并重连」/ 指令）：本服会话内不再被推送地址覆盖。 */
    public synchronized void onManualConnect(String url) {
        userOverride = true;
        onConnectStarted(url, false);
    }

    /** 调用方主动断开同步连接。 */
    public synchronized void onDisconnected() {
        claimed = null;
        activeUrl = null;
        activeTemporary = false;
    }

    /** 一键进房且当前未连接时的目标地址：优先本服推送地址（玩家未手动覆盖时），其次本地保存地址；都没有返回 null。 */
    public synchronized String joinTargetUrl(String savedUrl) {
        if (pushedUrl != null && !userOverride) return pushedUrl;
        return savedUrl == null || savedUrl.isBlank() ? null : savedUrl.strip();
    }

    /** 一键进房前的连接决策。 */
    public enum JoinPlanKind { USE_CURRENT, CONNECT, NO_TARGET }

    public record JoinPlan(JoinPlanKind kind, String url) {
    }

    /**
     * 一键进房（{@code OPEN_JOIN_ROOM}）前决定是否需要先连接：只有当前连接已就绪且指向目标同步服时才直接使用，
     * 否则连接 {@link #joinTargetUrl}（例如已连着默认公共服、本服推送了另一个地址但未自动连接）。
     *
     * @param connectedAndSettled 连接已 CONNECTED 且没有在途的切换
     */
    public synchronized JoinPlan planJoin(String savedUrl, boolean connectedAndSettled) {
        String target = joinTargetUrl(savedUrl);
        if (connectedAndSettled && activeUrl != null
                && (target == null || ServerBridgeProtocol.sameTarget(activeUrl, target))) {
            return new JoinPlan(JoinPlanKind.USE_CURRENT, null);
        }
        if (target == null) return new JoinPlan(JoinPlanKind.NO_TARGET, null);
        return new JoinPlan(JoinPlanKind.CONNECT, target);
    }

    /** 大厅「重连」的目标：正在使用临时推送地址时重连它，否则用本地保存地址。 */
    public synchronized String reconnectTargetUrl(String savedUrl) {
        if (activeTemporary && activeUrl != null) return activeUrl;
        return savedUrl == null || savedUrl.isBlank() ? null : savedUrl.strip();
    }

    /** 连接 {@code url} 时应否按「临时推送地址」处理（与本地保存地址不同且来自本服推送）。 */
    public synchronized boolean isTemporaryTarget(String url, String savedUrl) {
        return pushedUrl != null && ServerBridgeProtocol.sameTarget(url, pushedUrl)
                && !ServerBridgeProtocol.sameTarget(url, savedUrl);
    }

    /** 设置页提示：正在使用与本地保存不同的本服推送地址时返回它，否则 null。 */
    public synchronized String pushedUrlInUse(String savedUrl) {
        if (activeTemporary && activeUrl != null && !ServerBridgeProtocol.sameTarget(activeUrl, savedUrl)) return activeUrl;
        return null;
    }

    // ======================= 只读 =======================

    public synchronized boolean serverHasPlugin() {
        return serverHasPlugin;
    }

    public synchronized String pushedUrl() {
        return pushedUrl;
    }

    public synchronized String officialRoomId() {
        return officialRoomId;
    }

    public synchronized String officialRoomCode() {
        return officialRoomCode;
    }

    public synchronized boolean userOverride() {
        return userOverride;
    }

    public synchronized String activeUrl() {
        return activeUrl;
    }

    public synchronized boolean activeTemporary() {
        return activeTemporary;
    }
}
