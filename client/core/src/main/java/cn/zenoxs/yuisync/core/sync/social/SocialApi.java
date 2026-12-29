package cn.zenoxs.yuisync.core.sync.social;

import cn.zenoxs.yuisync.core.sync.Protocol;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.BlockedUser;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendList;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendRequestResult;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendRoom;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.InviteResult;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.InviteView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Lobby;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Privacy;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RequestView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RoomSummary;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.UserRef;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.regex.Pattern;

import static cn.zenoxs.yuisync.core.sync.Protocol.bool;

/**
 * 社交操作与推送（对齐 {@code server/README.md}「社交（阶段四 B）」）。维护一份在线好友 / 待处理邀请的本地视图，
 * 供 4C 界面直接读取；推送通过 {@link SocialListener} 分发。
 */
public final class SocialApi implements SyncConnection.Listener {
    private static final Pattern UUID_RE = Pattern.compile("(?i)^[0-9a-f]{32}$|^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    private final SyncConnection conn;
    private final List<SocialListener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, FriendView> friends = new LinkedHashMap<>();
    private List<FriendView> sortedFriends;
    private final Map<String, InviteView> invites = new LinkedHashMap<>();

    public SocialApi(SyncConnection conn) {
        this.conn = conn;
        conn.addListener(this);
    }

    public void addListener(SocialListener l) {
        listeners.add(l);
    }

    public void removeListener(SocialListener l) {
        listeners.remove(l);
    }

    // ======================= 本地视图 =======================

    /** 邀请截止时间使用发出邀请的同步服时钟。 */
    public long serverNowMs() {
        return (long) conn.serverNowMs();
    }

    /** 已知好友（在线优先，按名字排序的只读快照）。 */
    public synchronized List<FriendView> friends() {
        if (sortedFriends == null) {
            sortedFriends = friends.values().stream()
                    .sorted(Comparator.comparing((FriendView f) -> !f.online()).thenComparing(f -> f.username().toLowerCase()))
                    .toList();
        }
        return sortedFriends;
    }

    /** 尚未过期的房间邀请。 */
    public synchronized List<InviteView> pendingInvites() {
        expireInvites();
        return List.copyOf(invites.values());
    }

    private void expireInvites() {
        long now = serverNowMs();
        invites.values().removeIf(i -> i.expiresAtMs() > 0 && i.expiresAtMs() <= now);
    }

    private synchronized void putFriend(FriendView f) {
        friends.put(f.uuid(), f);
        sortedFriends = null;
    }

    private synchronized void forgetFriend(String uuid) {
        if (uuid == null) return;
        friends.remove(uuid);
        sortedFriends = null;
        invites.values().removeIf(i -> uuid.equals(i.fromUuid()));
    }

    // ======================= 请求 =======================

    static JsonObject target(String userOrUuid) {
        JsonObject d = new JsonObject();
        String t = userOrUuid.trim();
        if (UUID_RE.matcher(t).matches()) d.addProperty("targetUuid", t);
        else d.addProperty("username", t);
        return d;
    }

    private <T> CompletableFuture<T> call(String op, JsonObject d, Function<JsonObject, T> map) {
        return conn.request(op, d, f -> map.apply(f.d()));
    }

    public CompletableFuture<FriendList> friendList() {
        return call(Protocol.FRIEND_LIST, new JsonObject(), d -> {
            FriendList fl = parseFriendList(d);
            synchronized (this) {
                friends.clear();
                sortedFriends = null;
                fl.friends().forEach(f -> friends.put(f.uuid(), f));
            }
            return fl;
        });
    }

    public CompletableFuture<FriendRequestResult> sendFriendRequest(String userOrUuid) {
        return call(Protocol.FRIEND_REQUEST_SEND, target(userOrUuid), d -> {
            FriendView f = obj(d, "friend") == null ? null : parseFriend(obj(d, "friend"));
            if (f != null) putFriend(f);
            return new FriendRequestResult(Protocol.str(d, "result"),
                    obj(d, "request") == null ? null : parseRequest(obj(d, "request")), f);
        });
    }

    public CompletableFuture<FriendView> acceptFriendRequest(String requestId) {
        JsonObject d = new JsonObject();
        d.addProperty("requestId", requestId);
        return call(Protocol.FRIEND_REQUEST_ACCEPT, d, r -> {
            FriendView f = parseFriend(obj(r, "friend"));
            putFriend(f);
            return f;
        });
    }

    public CompletableFuture<Void> rejectFriendRequest(String requestId) {
        JsonObject d = new JsonObject();
        d.addProperty("requestId", requestId);
        return call(Protocol.FRIEND_REQUEST_REJECT, d, r -> null);
    }

    public CompletableFuture<Void> removeFriend(String userOrUuid) {
        return removeRelationship(Protocol.FRIEND_REMOVE, userOrUuid);
    }

    public CompletableFuture<Void> block(String userOrUuid) {
        return removeRelationship(Protocol.USER_BLOCK, userOrUuid);
    }

    private CompletableFuture<Void> removeRelationship(String op, String userOrUuid) {
        return call(op, target(userOrUuid), r -> {
            forgetFriend(Protocol.str(r, "uuid"));
            return null;
        });
    }

    public CompletableFuture<Void> unblock(String userOrUuid) {
        return call(Protocol.USER_UNBLOCK, target(userOrUuid), r -> null);
    }

    /** 只修改非 null 的项。 */
    public CompletableFuture<Privacy> updatePrivacy(Boolean allowFriendRequests, Boolean shareListeningStatus) {
        JsonObject d = new JsonObject();
        if (allowFriendRequests != null) d.addProperty("allowFriendRequests", allowFriendRequests);
        if (shareListeningStatus != null) d.addProperty("shareListeningStatus", shareListeningStatus);
        return call(Protocol.PRIVACY_UPDATE, d, r -> parsePrivacy(obj(r, "privacy")));
    }

    /** 邀请好友进入我当前所在的房间。 */
    public CompletableFuture<InviteResult> inviteToRoom(String userOrUuid) {
        return call(Protocol.ROOM_INVITE_SEND, target(userOrUuid), r -> new InviteResult(Protocol.str(r, "inviteId"),
                Protocol.num(r, "expiresAtMs"), bool(r, "delivered")));
    }

    public CompletableFuture<Lobby> lobby() {
        return call(Protocol.LOBBY_SNAPSHOT, new JsonObject(), d -> {
            Lobby l = parseLobby(d);
            synchronized (this) {
                invites.clear();
                l.invites().forEach(i -> invites.put(i.inviteId(), i));
            }
            return l;
        });
    }

    // ======================= 推送 =======================

    @Override
    public void onConnected(JsonObject authOk, boolean reconnect) {
        JsonArray online = arr(authOk, "friendsOnline");
        synchronized (this) {
            sortedFriends = null;
            friends.replaceAll((k, f) -> new FriendView(f.uuid(), f.username(), false, null, f.sinceMs()));
            for (JsonElement e : online) {
                FriendView f = parseFriend(e.getAsJsonObject());
                friends.put(f.uuid(), f);
            }
        }
    }

    @Override
    public void onEvent(String op, JsonObject d) {
        switch (op) {
            case Protocol.FRIEND_REQUEST_RECEIVED -> {
                RequestView r = parseRequest(obj(d, "request"));
                listeners.forEach(l -> l.onFriendRequestReceived(r));
            }
            case Protocol.FRIEND_UPDATED -> {
                FriendView f = parseFriend(obj(d, "friend"));
                putFriend(f);
                listeners.forEach(l -> l.onFriendUpdated(f));
            }
            case Protocol.FRIEND_REMOVED -> {
                String uuid = Protocol.str(d, "uuid");
                forgetFriend(uuid);
                listeners.forEach(l -> l.onFriendRemoved(uuid));
            }
            case Protocol.FRIEND_PRESENCE_UPDATE -> {
                FriendView f = parseFriend(d);
                FriendView merged;
                synchronized (this) {
                    FriendView old = friends.get(f.uuid());
                    merged = new FriendView(f.uuid(), f.username(), f.online(), f.roomSummary(),
                            old == null ? f.sinceMs() : old.sinceMs());
                    putFriend(merged);
                }
                listeners.forEach(l -> l.onFriendPresence(merged));
            }
            case Protocol.INVITE_RECEIVED -> {
                InviteView i = parseInvite(d);
                synchronized (this) {
                    expireInvites();
                    // 服务端同一发起人对同房间的邀请是续期，不是另一张入场券。
                    invites.values().removeIf(old -> java.util.Objects.equals(old.fromUuid(), i.fromUuid())
                            && java.util.Objects.equals(old.roomId(), i.roomId()));
                    invites.put(i.inviteId(), i);
                }
                listeners.forEach(l -> l.onInviteReceived(i));
            }
            default -> {
                // 非社交事件
            }
        }
    }

    // ======================= 解析 =======================

    private static JsonObject obj(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonObject() ? o.getAsJsonObject(k) : null;
    }

    private static JsonArray arr(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonArray() ? o.getAsJsonArray(k) : new JsonArray();
    }

    static RoomSummary parseRoom(JsonObject o) {
        if (o == null) return null;
        JsonObject t = obj(o, "currentTrack");
        return new RoomSummary(Protocol.str(o, "roomId"), Protocol.str(o, "roomName"), Protocol.str(o, "visibility"),
                Protocol.str(o, "hostUuid"), Protocol.str(o, "hostName"), (int) Protocol.num(o, "memberCount"),
                Protocol.str(o, "status"), t == null ? null : Protocol.parseTrack(t), bool(o, "joinable"),
                bool(o, "isOfficial"), bool(o, "idlePlaying"));
    }

    static FriendView parseFriend(JsonObject o) {
        return new FriendView(Protocol.str(o, "uuid"), Protocol.str(o, "username"), bool(o, "online"),
                parseRoom(obj(o, "roomSummary")), Protocol.num(o, "sinceMs"));
    }

    static RequestView parseRequest(JsonObject o) {
        return new RequestView(Protocol.str(o, "requestId"), Protocol.str(o, "fromUuid"), Protocol.str(o, "fromName"),
                Protocol.str(o, "toUuid"), Protocol.str(o, "toName"), Protocol.num(o, "createdAtMs"));
    }

    static InviteView parseInvite(JsonObject o) {
        JsonObject t = obj(o, "currentTrack");
        return new InviteView(Protocol.str(o, "inviteId"), Protocol.str(o, "roomId"), Protocol.str(o, "roomCode"),
                Protocol.str(o, "roomName"), Protocol.str(o, "visibility"), Protocol.str(o, "fromUuid"),
                Protocol.str(o, "fromName"), t == null ? null : Protocol.parseTrack(t), (int) Protocol.num(o, "memberCount"),
                Protocol.num(o, "expiresAtMs"));
    }

    static Privacy parsePrivacy(JsonObject o) {
        if (o == null) return new Privacy(true, true);
        return new Privacy(!o.has("allowFriendRequests") || bool(o, "allowFriendRequests"),
                !o.has("shareListeningStatus") || bool(o, "shareListeningStatus"));
    }

    static FriendList parseFriendList(JsonObject d) {
        List<FriendView> fs = new ArrayList<>();
        for (JsonElement e : arr(d, "friends")) fs.add(parseFriend(e.getAsJsonObject()));
        List<RequestView> in = new ArrayList<>();
        for (JsonElement e : arr(d, "incomingRequests")) in.add(parseRequest(e.getAsJsonObject()));
        List<RequestView> out = new ArrayList<>();
        for (JsonElement e : arr(d, "outgoingRequests")) out.add(parseRequest(e.getAsJsonObject()));
        List<BlockedUser> blocked = new ArrayList<>();
        for (JsonElement e : arr(d, "blocked")) {
            JsonObject b = e.getAsJsonObject();
            blocked.add(new BlockedUser(Protocol.str(b, "uuid"), Protocol.str(b, "username"), Protocol.num(b, "createdAtMs")));
        }
        return new FriendList(fs, in, out, blocked, parsePrivacy(obj(d, "privacy")));
    }

    static Lobby parseLobby(JsonObject d) {
        List<FriendRoom> fr = new ArrayList<>();
        for (JsonElement e : arr(d, "friendRooms")) {
            JsonObject o = e.getAsJsonObject();
            List<UserRef> who = new ArrayList<>();
            for (JsonElement w : arr(o, "friends")) {
                JsonObject u = w.getAsJsonObject();
                who.add(new UserRef(Protocol.str(u, "uuid"), Protocol.str(u, "username")));
            }
            fr.add(new FriendRoom(parseRoom(o), who));
        }
        List<InviteView> inv = new ArrayList<>();
        for (JsonElement e : arr(d, "invites")) inv.add(parseInvite(e.getAsJsonObject()));
        List<RoomSummary> pub = new ArrayList<>();
        for (JsonElement e : arr(d, "publicRooms")) pub.add(parseRoom(e.getAsJsonObject()));
        return new Lobby(Protocol.str(d, "currentRoomId"), fr, inv, pub);
    }
}
