package cn.zenoxs.yuisync.core.sync;

import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.model.VoteSkipState;
import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.room.VoteSkipResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/** 协议 v1 的 JSON 编解码（对齐 docs/PROTOCOL.md 与 server/src/protocol.ts）。 */
public final class Protocol {
    public static final int VERSION = 1;

    // C2S
    public static final String AUTH = "AUTH";
    public static final String TIME_PING = "TIME_PING";
    public static final String ROOM_CREATE = "ROOM_CREATE";
    public static final String ROOM_JOIN = "ROOM_JOIN";
    public static final String ROOM_LEAVE = "ROOM_LEAVE";
    public static final String ROOM_RESUME = "ROOM_RESUME";
    public static final String ROOM_UPDATE_SETTINGS = "ROOM_UPDATE_SETTINGS";
    public static final String QUEUE_ADD = "QUEUE_ADD";
    public static final String QUEUE_ADD_BATCH = "QUEUE_ADD_BATCH";
    public static final String QUEUE_REMOVE = "QUEUE_REMOVE";
    /** 待播歌曲移到队首 {@code { itemId, roomId? }}。 */
    public static final String QUEUE_PIN = "QUEUE_PIN";
    public static final String PLAYBACK_PLAY = "PLAYBACK_PLAY";
    public static final String PLAYBACK_PAUSE = "PLAYBACK_PAUSE";
    public static final String PLAYBACK_SEEK = "PLAYBACK_SEEK";
    public static final String PLAYBACK_SKIP = "PLAYBACK_SKIP";
    /** 成员投票切当前曲目 {@code { itemId?, roomId? }}。 */
    public static final String PLAYBACK_VOTE_SKIP = "PLAYBACK_VOTE_SKIP";
    /** 开关当前曲目的单曲循环 {@code { enabled, itemId?, roomId? }}。 */
    public static final String PLAYBACK_SET_LOOP = "PLAYBACK_SET_LOOP";
    public static final String MEMBER_HEALTH_REPORT = "MEMBER_HEALTH_REPORT";
    /** 请求当前曲目的同房共享音源 {@code { roomId, itemId, staleShareId? }}（仅 {@code streamShare} 房间）。 */
    public static final String STREAM_SHARE_REQUEST = "STREAM_SHARE_REQUEST";
    /** 应询提供限时直链 {@code { roomId, itemId, streamUrl, expiresInMs }}。 */
    public static final String STREAM_SHARE_OFFER = "STREAM_SHARE_OFFER";
    // 社交（阶段四 B）
    public static final String FRIEND_LIST = "FRIEND_LIST";
    public static final String FRIEND_REQUEST_SEND = "FRIEND_REQUEST_SEND";
    public static final String FRIEND_REQUEST_ACCEPT = "FRIEND_REQUEST_ACCEPT";
    public static final String FRIEND_REQUEST_REJECT = "FRIEND_REQUEST_REJECT";
    public static final String FRIEND_REMOVE = "FRIEND_REMOVE";
    public static final String USER_BLOCK = "USER_BLOCK";
    public static final String USER_UNBLOCK = "USER_UNBLOCK";
    public static final String PRIVACY_UPDATE = "PRIVACY_UPDATE";
    public static final String ROOM_INVITE_SEND = "ROOM_INVITE_SEND";
    public static final String LOBBY_SNAPSHOT = "LOBBY_SNAPSHOT";

    // S2C
    public static final String AUTH_OK = "AUTH_OK";
    public static final String TIME_PONG = "TIME_PONG";
    public static final String ACK = "ACK";
    public static final String ERROR = "ERROR";
    public static final String ROOM_SNAPSHOT = "ROOM_SNAPSHOT";
    public static final String ROOM_MEMBER_JOIN = "ROOM_MEMBER_JOIN";
    public static final String ROOM_MEMBER_LEAVE = "ROOM_MEMBER_LEAVE";
    public static final String ROOM_MEMBER_UPDATE = "ROOM_MEMBER_UPDATE";
    public static final String ROOM_HOST_CHANGED = "ROOM_HOST_CHANGED";
    public static final String ROOM_SETTINGS_UPDATED = "ROOM_SETTINGS_UPDATED";
    public static final String ROOM_TIMELINE_UPDATE = "ROOM_TIMELINE_UPDATE";
    public static final String ROOM_QUEUE_UPDATE = "ROOM_QUEUE_UPDATE";
    /** 投票切歌状态变化 {@code { roomId, voteSkip: VoteSkipState | null }}。 */
    public static final String ROOM_VOTE_SKIP_UPDATE = "ROOM_VOTE_SKIP_UPDATE";
    public static final String STREAM_SHARE_NEEDED = "STREAM_SHARE_NEEDED";
    public static final String STREAM_SHARE_GRANT = "STREAM_SHARE_GRANT";
    public static final String STREAM_SHARE_REVOKED = "STREAM_SHARE_REVOKED";
    public static final String FRIEND_REQUEST_RECEIVED = "FRIEND_REQUEST_RECEIVED";
    public static final String FRIEND_UPDATED = "FRIEND_UPDATED";
    public static final String FRIEND_REMOVED = "FRIEND_REMOVED";
    public static final String FRIEND_PRESENCE_UPDATE = "FRIEND_PRESENCE_UPDATE";
    public static final String INVITE_RECEIVED = "INVITE_RECEIVED";

    // 错误码（与 server/src/protocol.ts ErrorCode 对齐，仅列客户端需要特殊处理的）
    public static final String UNKNOWN_OP = "UNKNOWN_OP";
    public static final String PERMISSION_DENIED = "PERMISSION_DENIED";
    public static final String QUEUE_FULL = "QUEUE_FULL";
    /** 每人待播上限：ERROR 附 {@code limit}；批量 ACK 以 {@code limitReason} 出现。 */
    public static final String MEMBER_QUEUE_LIMIT = "MEMBER_QUEUE_LIMIT";
    public static final String NOTHING_TO_PLAY = "NOTHING_TO_PLAY";
    public static final String STALE_STATE = "STALE_STATE";

    private Protocol() {
    }

    public static JsonObject envelope(String op, String reqId, long ts, JsonObject d) {
        JsonObject o = new JsonObject();
        o.addProperty("v", VERSION);
        o.addProperty("op", op);
        if (reqId != null) o.addProperty("reqId", reqId);
        o.addProperty("ts", ts);
        o.add("d", d == null ? new JsonObject() : d);
        return o;
    }

    public static JsonObject trackToJson(TrackRef t) {
        JsonObject o = new JsonObject();
        o.addProperty("source", t.source());
        o.addProperty("trackId", t.trackId());
        o.addProperty("title", t.title());
        JsonArray a = new JsonArray();
        t.artists().forEach(a::add);
        o.add("artists", a);
        o.addProperty("durationMs", t.durationMs());
        if (t.coverUrl() != null) o.addProperty("coverUrl", t.coverUrl());
        return o;
    }

    public static TrackRef parseTrack(JsonObject o) {
        List<String> artists = new ArrayList<>();
        if (o.has("artists") && o.get("artists").isJsonArray()) {
            for (JsonElement e : o.getAsJsonArray("artists")) artists.add(e.getAsString());
        }
        return new TrackRef(str(o, "source"), str(o, "trackId"), str(o, "title"), artists,
                o.get("durationMs").getAsLong(), str(o, "coverUrl"));
    }

    public static QueueItem parseItem(JsonElement e) {
        if (e == null || e.isJsonNull()) return null;
        JsonObject o = e.getAsJsonObject();
        return new QueueItem(str(o, "itemId"), parseTrack(o.getAsJsonObject("track")), str(o, "addedByUuid"),
                str(o, "addedByName"), num(o, "addedAtMs"), bool(o, "isIdle"));
    }

    public static PlaybackTimeline parseTimeline(JsonObject o) {
        return new PlaybackTimeline(num(o, "stateVersion"), PlaybackStatus.valueOf(str(o, "status")),
                parseItem(o.get("currentItem")), num(o, "anchorServerTimeMs"), num(o, "anchorPositionMs"),
                bool(o, "singleLoop"));
    }

    public static RoomMember parseMember(JsonObject o) {
        return new RoomMember(str(o, "uuid"), str(o, "username"), o.has("isHost") && o.get("isHost").getAsBoolean(),
                str(o, "playbackHealth"), str(o, "presence"), num(o, "joinedAtMs"), bool(o, "isAdmin"),
                bool(o, "sharedStream"));
    }

    public static List<QueueItem> parseQueue(JsonArray a) {
        List<QueueItem> out = new ArrayList<>();
        if (a != null) for (JsonElement e : a) out.add(parseItem(e));
        return out;
    }

    public static RoomSnapshot parseSnapshot(JsonObject o) {
        List<RoomMember> members = new ArrayList<>();
        if (o.has("members")) for (JsonElement e : o.getAsJsonArray("members")) members.add(parseMember(e.getAsJsonObject()));
        return new RoomSnapshot(str(o, "roomId"), str(o, "roomCode"), str(o, "name"), false, str(o, "hostUuid"),
                members, parseQueue(o.getAsJsonArray("queue")), num(o, "queueVersion"),
                parseTimeline(o.getAsJsonObject("timeline")), str(o, "visibility"), parsePermissions(o.get("permissions")),
                bool(o, "isOfficial"), (int) num(o, "maxQueuePerMember"), parseVoteSkip(o.get("voteSkip")),
                bool(o, "streamShare"));
    }

    /** 缺失 / null / 非对象表示没有进行中的投票。 */
    public static VoteSkipState parseVoteSkip(JsonElement e) {
        if (e == null || !e.isJsonObject()) return null;
        JsonObject o = e.getAsJsonObject();
        List<String> voters = new ArrayList<>();
        JsonElement v = o.get("voters");
        if (v != null && v.isJsonArray()) {
            for (JsonElement x : v.getAsJsonArray()) if (x != null && !x.isJsonNull()) voters.add(x.getAsString());
        }
        return new VoteSkipState(str(o, "itemId"), voters, (int) num(o, "required"), num(o, "expiresAtMs"));
    }

    /** {@code PLAYBACK_VOTE_SKIP} 的 ACK。 */
    public static VoteSkipResult parseVoteSkipResult(JsonObject o) {
        return new VoteSkipResult(bool(o, "voted"), bool(o, "alreadyVoted"), bool(o, "passed"),
                (int) num(o, "count"), (int) num(o, "required"));
    }

    /** {@code QUEUE_ADD_BATCH} 的 ACK（旧服务端不带 {@code limitReason / memberLimit}）。 */
    public static BatchAddResult parseBatchAddResult(JsonObject o) {
        return new BatchAddResult((int) num(o, "addedCount"), (int) num(o, "skippedCount"), str(o, "limitReason"),
                (int) num(o, "memberLimit"));
    }

    /** 缺失 / 非对象时返回 null（调用方保持原值或用默认）。 */
    public static RoomPermissions parsePermissions(JsonElement e) {
        if (e == null || !e.isJsonObject()) return null;
        JsonObject p = e.getAsJsonObject();
        RoomPermissions d = RoomPermissions.DEFAULT;
        return new RoomPermissions(bool(p, "membersCanAddQueue", d.membersCanAddQueue()),
                bool(p, "membersCanControl", d.membersCanControl()));
    }

    public static boolean bool(JsonObject o, String k) {
        return bool(o, k, false);
    }

    private static boolean bool(JsonObject o, String k, boolean fallback) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? fallback : e.getAsBoolean();
    }

    public static String str(JsonObject o, String k) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    public static long num(JsonObject o, String k) {
        JsonElement e = o == null ? null : o.get(k);
        return e == null || e.isJsonNull() ? 0 : e.getAsLong();
    }
}
