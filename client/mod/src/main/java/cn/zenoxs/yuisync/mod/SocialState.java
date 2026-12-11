package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.sync.social.SocialApi;
import cn.zenoxs.yuisync.core.sync.social.SocialListener;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendList;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.InviteView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Lobby;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Privacy;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RequestView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 大厅 / 好友界面的社交数据（主线程读写）。推送在同步网络线程到达后统一投递回主线程；列表按需刷新并做最小间隔节流。
 */
public final class SocialState implements SocialListener {
    private static final long LOBBY_REFRESH_MS = 8_000;

    private final YuiSyncSession session;
    private SocialApi attached;
    private Lobby lobby;
    private FriendList friendList;
    private final List<RequestView> incoming = new ArrayList<>();
    private final Set<String> ignoredInvites = new HashSet<>();
    /** 已发出且未过期的邀请：roomId/uuid → 过期时间。 */
    private final java.util.Map<String, Long> invitedUntil = new java.util.HashMap<>();
    /** 正在处理（等待 ACK）的好友申请。 */
    private final Set<String> busyRequests = new HashSet<>();
    private long lobbyAtMs;
    private boolean lobbyLoading;
    private boolean friendsLoading;

    SocialState(YuiSyncSession session) {
        this.session = session;
    }

    /** 绑定当前连接的社交接口（连接 / 切换同步服后调用，主线程）。 */
    void attach(SocialApi api) {
        if (api == attached) return;
        if (attached != null) attached.removeListener(this);
        attached = api;
        lobby = null;
        friendList = null;
        incoming.clear();
        if (api != null) api.addListener(this);
    }

    private SocialApi api() {
        SocialApi api = session.client().social();
        if (api != attached) attach(api);
        return api;
    }

    public boolean connected() {
        return session.client().connectionState() == SyncConnection.State.CONNECTED && api() != null;
    }

    // ======================= 刷新 =======================

    public void refreshAll() {
        refreshLobby();
        refreshFriends();
    }

    /** 大厅打开时每帧调用：到期自动刷新。 */
    public void tickLobby() {
        if (connected() && !lobbyLoading && System.currentTimeMillis() - lobbyAtMs > LOBBY_REFRESH_MS) refreshLobby();
    }

    public void refreshLobby() {
        SocialApi api = api();
        if (api == null || lobbyLoading || !connected()) return;
        lobbyLoading = true;
        lobbyAtMs = System.currentTimeMillis();
        api.lobby().whenComplete((l, e) -> McBridge.onMain(() -> {
            lobbyLoading = false;
            if (e == null && api == attached) lobby = l;
        }));
    }

    public void refreshFriends() {
        SocialApi api = api();
        if (api == null || friendsLoading || !connected()) return;
        friendsLoading = true;
        api.friendList().whenComplete((fl, e) -> McBridge.onMain(() -> {
            friendsLoading = false;
            if (e == null && api == attached) {
                friendList = fl;
                incoming.clear();
                incoming.addAll(fl.incomingRequests());
            }
        }));
    }

    // ======================= 读取（主线程） =======================

    public Lobby lobby() {
        return lobby;
    }

    public FriendList friendList() {
        return friendList;
    }

    /** 在线优先的好友（含实时在线态推送）。 */
    public List<FriendView> friends() {
        SocialApi api = api();
        return api == null ? List.of() : api.friends();
    }

    public List<RequestView> incomingRequests() {
        return incoming;
    }

    public int pendingRequestCount() {
        return incoming.size();
    }

    /** 未忽略、未过期的房间邀请（排除我已在其中的房间）。 */
    public List<InviteView> invites() {
        SocialApi api = api();
        if (api == null) return List.of();
        String current = session.client().rooms().inOnlineRoom() ? session.client().rooms().snapshot().roomId() : null;
        List<InviteView> out = new ArrayList<>();
        for (InviteView i : api.pendingInvites()) {
            if (!ignoredInvites.contains(i.inviteId()) && !java.util.Objects.equals(i.roomId(), current)) out.add(i);
        }
        return out;
    }

    public void ignoreInvite(InviteView i) {
        ignoredInvites.add(i.inviteId());
    }

    /** 本房间已邀请且邀请尚未过期的好友（按钮显示「已邀请」；过期后可再次邀请）。 */
    public boolean invited(String roomId, String uuid) {
        Long until = invitedUntil.get(roomId + "/" + uuid);
        return until != null && until > System.currentTimeMillis();
    }

    /** 申请正在提交中（按钮置灰，防重复点击）。 */
    public boolean busy(RequestView r) {
        return busyRequests.contains(r.requestId());
    }

    public Privacy privacy() {
        return friendList == null ? null : friendList.privacy();
    }

    // ======================= 操作 =======================

    private <T> void run(Supplier<CompletableFuture<T>> op, Runnable onOk, String okToast) {
        SocialApi api = api();
        if (api == null) {
            session.toast(Messages.Lobby.SYNC_DISCONNECTED);
            return;
        }
        CompletableFuture<T> f;
        try {
            f = op.get();
        } catch (RuntimeException e) {
            session.toastError(e);
            return;
        }
        f.whenComplete((v, e) -> McBridge.onMain(() -> {
            if (e != null) {
                session.toastError(e);
                return;
            }
            if (onOk != null) onOk.run();
            if (okToast != null) session.toast(okToast);
        }));
    }

    public void sendRequest(String name, Runnable onOk) {
        if (name == null || name.isBlank()) return;
        run(() -> api().sendFriendRequest(name.trim()), () -> {
            refreshFriends();
            if (onOk != null) onOk.run();
        }, "已发送好友申请");
    }

    /** 收到 ACK 后才移除申请；失败时保留条目可重试。 */
    public void accept(RequestView r) {
        respond(r, () -> api().acceptFriendRequest(r.requestId()));
    }

    public void reject(RequestView r) {
        respond(r, () -> api().rejectFriendRequest(r.requestId()));
    }

    private <T> void respond(RequestView r, Supplier<CompletableFuture<T>> op) {
        if (!busyRequests.add(r.requestId())) return;
        SocialApi api = api();
        if (api == null) {
            busyRequests.remove(r.requestId());
            session.toast(Messages.Lobby.SYNC_DISCONNECTED);
            return;
        }
        CompletableFuture<T> f;
        try {
            f = op.get();
        } catch (RuntimeException e) {
            busyRequests.remove(r.requestId());
            session.toastError(e);
            return;
        }
        f.whenComplete((v, e) -> McBridge.onMain(() -> {
            busyRequests.remove(r.requestId());
            if (e != null) {
                session.toastError(e);
                return;
            }
            incoming.removeIf(x -> x.requestId().equals(r.requestId()));
            refreshFriends();
        }));
    }

    public void remove(FriendView f) {
        run(() -> api().removeFriend(f.uuid()), this::refreshFriends, null);
    }

    public void block(FriendView f) {
        run(() -> api().block(f.uuid()), this::refreshFriends, null);
    }

    public void unblock(String uuid) {
        run(() -> api().unblock(uuid), this::refreshFriends, null);
    }

    public void setPrivacy(Boolean allowRequests, Boolean share) {
        run(() -> api().updatePrivacy(allowRequests, share), this::refreshFriends, null);
    }

    public void invite(String roomId, FriendView f) {
        SocialApi api = api();
        if (api == null) {
            session.toast(Messages.Lobby.SYNC_DISCONNECTED);
            return;
        }
        api.inviteToRoom(f.uuid()).whenComplete((r, e) -> McBridge.onMain(() -> {
            if (e != null) {
                session.toastError(e);
                return;
            }
            long until = r.expiresAtMs() > 0 ? r.expiresAtMs() : System.currentTimeMillis() + 60_000;
            invitedUntil.values().removeIf(t -> t < System.currentTimeMillis());
            invitedUntil.put(roomId + "/" + f.uuid(), until);
        }));
    }

    // ======================= 推送（同步线程 → 主线程） =======================

    @Override
    public void onFriendRequestReceived(RequestView request) {
        McBridge.onMain(() -> {
            incoming.removeIf(x -> x.requestId().equals(request.requestId()));
            incoming.add(request);
        });
        session.notice(request.fromName() + " 想加你为好友");
    }

    @Override
    public void onFriendUpdated(FriendView friend) {
        McBridge.onMain(this::refreshFriends);
    }

    @Override
    public void onFriendRemoved(String uuid) {
        McBridge.onMain(this::refreshFriends);
    }

    @Override
    public void onFriendPresence(FriendView friend) {
        McBridge.onMain(() -> lobbyAtMs = 0);
    }

    @Override
    public void onInviteReceived(InviteView invite) {
        session.notice(invite.fromName() + " 邀请你加入「" + (invite.roomName() == null ? "好友房间" : invite.roomName()) + "」");
        McBridge.onMain(() -> lobbyAtMs = 0);
    }
}
