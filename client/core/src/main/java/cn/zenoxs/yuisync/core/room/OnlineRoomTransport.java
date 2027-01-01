package cn.zenoxs.yuisync.core.room;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.audio.ShareableStream;
import cn.zenoxs.yuisync.core.model.PlaybackHealth;
import cn.zenoxs.yuisync.core.model.PlaybackTimeline;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomMember;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.model.VoteSkipState;
import cn.zenoxs.yuisync.core.sync.Protocol;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import cn.zenoxs.yuisync.core.sync.SyncException;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 在线房间适配层：把 {@link SyncConnection} 的请求 / 广播映射为统一 {@link RoomSnapshot}。
 * <ul>
 *   <li>严格丢弃 {@code stateVersion} / {@code queueVersion} 不新于当前的过期帧；</li>
 *   <li>断线重连成功后自动 {@code ROOM_RESUME { roomId, lastStateVersion }} 追赶最新快照。</li>
 * </ul>
 * 快照只在同步网络线程上修改。
 */
public final class OnlineRoomTransport implements RoomTransport, SyncConnection.Listener {

    /** 面向房间控制器的连接事件。 */
    public interface Events {
        default void notice(String message) {
        }

        /** 非主动离开却失去了房间（重连宽限期已过 / 房间已回收）。 */
        default void roomLost(RoomSnapshot last, String reason) {
        }

        default void connectionChanged(boolean connected) {
        }

        /** 已重连但没能恢复房间（超时等），快照仍是断线前的。 */
        default void resumeFailed() {
        }

        /** 即将发布一份服务端完整快照（建房 / 加入 / 恢复成功）。 */
        default void roomConfirmed() {
        }

        /** 同步服询问本机能否提供当前曲目的共享音源。 */
        default void streamShareNeeded(String itemId, boolean refresh) {
        }

        /** 收到共享直链（未校验，使用前必须过白名单；不得记录日志）。 */
        default void streamShareGranted(String itemId, String shareId, String url, long expiresInMs) {
        }

        default void streamShareRevoked(String shareId) {
        }
    }

    /** 批量入队分片：每片最多首数与序列化字节数（远离服务端 64KB 帧上限）。 */
    static final int BATCH_CHUNK = 25;
    static final int BATCH_MAX_BYTES = 48 * 1024;
    /** 信封与 {@code roomId} 等外层开销预留。 */
    private static final int FRAME_OVERHEAD_BYTES = 1024;

    private final SyncConnection conn;
    private volatile Events events = new Events() {
    };
    private volatile Consumer<RoomSnapshot> sink = s -> {
    };
    private volatile RoomSnapshot current;
    private long generation;
    private volatile long readyGeneration;
    private record HealthReport(String roomId, String itemId, PlaybackHealth health, boolean sharedStream) {}
    private volatile HealthReport lastHealth;
    private final AtomicLong staleDropped = new AtomicLong();
    /**
     * 切房纪元：发出建房 / 加入 / 离开请求时（而非收到响应时）递增。旧服逐首降级没有服务端房间校验，
     * 每首发送前核对纪元未变，保证不会有 QUEUE_ADD 排在切房请求之后被投进新房间。
     */
    private volatile long roomEpoch;
    private final Object roomRequests = new Object();

    public OnlineRoomTransport(SyncConnection conn) {
        this.conn = conn;
        conn.addListener(this);
    }

    public void setEvents(Events e) {
        this.events = e;
    }

    public SyncConnection connection() {
        return conn;
    }

    /** 每次鉴权并完成可能的 ROOM_RESUME 后递增，0 表示尚未就绪。 */
    public long readyGeneration() {
        return readyGeneration;
    }

    /** 被丢弃的过期帧计数（诊断 / 测试用）。 */
    public long staleDropped() {
        return staleDropped.get();
    }

    @Override
    public boolean online() {
        return true;
    }

    @Override
    public double serverNowMs() {
        return conn.serverNowMs();
    }

    @Override
    public RoomSnapshot snapshot() {
        return current;
    }

    @Override
    public void setSink(Consumer<RoomSnapshot> sink) {
        this.sink = sink;
    }

    private void publish(RoomSnapshot s) {
        current = s;
        sink.accept(s);
    }

    // ======================= 操作 =======================

    /** 仅串行化入队，不持锁等待网络；与旧服单点的纪元检查、入队互斥。 */
    private <T> CompletableFuture<T> changeRoom(String op, JsonObject d, Function<SyncConnection.Frame, T> apply) {
        synchronized (roomRequests) {
            roomEpoch++;
            return conn.request(op, d, apply);
        }
    }

    @Override
    public CompletableFuture<RoomSnapshot> create(String name, String visibility, InitialState initial) {
        JsonObject d = new JsonObject();
        if (name != null && !name.isBlank()) d.addProperty("name", name);
        if (visibility != null) d.addProperty("visibility", visibility);
        if (initial != null) {
            JsonObject init = new JsonObject();
            if (initial.currentTrack() != null) {
                init.add("currentTrack", Protocol.trackToJson(initial.currentTrack()));
                init.addProperty("positionMs", Math.max(0, initial.positionMs()));
                init.addProperty("status", initial.status().name());
                if (initial.singleLoop()) init.addProperty("singleLoop", true);
            }
            JsonArray q = new JsonArray();
            initial.queue().forEach(t -> q.add(Protocol.trackToJson(t)));
            init.add("queue", q);
            d.add("initial", init);
        }
        return changeRoom(Protocol.ROOM_CREATE, d, f -> applySnapshot(f.d()));
    }

    @Override
    public CompletableFuture<RoomSnapshot> join(String roomCode) {
        return join("roomCode", roomCode.trim().toUpperCase(java.util.Locale.ROOT));
    }

    @Override
    public CompletableFuture<RoomSnapshot> joinById(String roomId) {
        return join("roomId", roomId);
    }

    private CompletableFuture<RoomSnapshot> join(String key, String value) {
        JsonObject d = new JsonObject();
        d.addProperty(key, value);
        return changeRoom(Protocol.ROOM_JOIN, d, f -> applySnapshot(f.d()));
    }

    @Override
    public CompletableFuture<Void> leave() {
        CompletableFuture<Void> out = new CompletableFuture<>();
        changeRoom(Protocol.ROOM_LEAVE, new JsonObject(), f -> {
            lastHealth = null;
            publish(null);
            return (Void) null;
        }).whenComplete((v, e) -> {
            // NOT_IN_ROOM 也视为已离开。
            Throwable c = e == null ? null : cause(e);
            if (c == null || (c instanceof SyncException se && "NOT_IN_ROOM".equals(se.code()))) {
                if (c != null) {
                    lastHealth = null;
                    publish(null);
                }
                out.complete(null);
            } else {
                out.completeExceptionally(c);
            }
        });
        return out;
    }

    @Override
    public CompletableFuture<Void> queueAdd(TrackRef track) {
        JsonObject d = new JsonObject();
        d.add("track", Protocol.trackToJson(track));
        return ack(Protocol.QUEUE_ADD, d);
    }

    /**
     * 分片发送 {@code QUEUE_ADD_BATCH}（每片 ≤ {@link #BATCH_CHUNK} 首且 ≤ {@link #BATCH_MAX_BYTES} 字节），每片携带目标
     * {@code roomId} 由服务端核对，切房后余下分片被拒绝而不会投进新房间。队列中途填满或受每人待播上限截断时停止并把剩余曲目
     * 计为跳过（个人上限原因保留在 {@link BatchAddResult#limitReason()}）。
     * 旧同步服回 {@code UNKNOWN_OP} 时自动降级为逐首 {@code QUEUE_ADD}。
     */
    @Override
    public CompletableFuture<BatchAddResult> queueAddBatch(List<TrackRef> tracks, String expectedRoomId, boolean autoRefill) {
        long epoch = roomEpoch;
        RoomSnapshot cur = current;
        if (cur == null) return CompletableFuture.failedFuture(new SyncException("NOT_IN_ROOM", Messages.NOT_IN_ONLINE_ROOM));
        if (expectedRoomId != null && !expectedRoomId.equals(cur.roomId())) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "房间已变化，未加入歌曲"));
        }
        if (tracks == null || tracks.isEmpty()) {
            return CompletableFuture.failedFuture(new SyncException("INVALID_PAYLOAD", "没有要加入的歌曲"));
        }
        return sendChunks(List.copyOf(tracks), 0, new BatchAddResult(0, 0), cur.roomId(), epoch, autoRefill);
    }

    private CompletableFuture<BatchAddResult> sendChunks(List<TrackRef> all, int from, BatchAddResult acc, String roomId,
                                                         long epoch, boolean autoRefill) {
        if (from >= all.size()) return CompletableFuture.completedFuture(acc);
        JsonArray arr = new JsonArray();
        int to = from;
        int bytes = FRAME_OVERHEAD_BYTES;
        while (to < all.size() && to - from < BATCH_CHUNK) {
            JsonObject j = Protocol.trackToJson(all.get(to));
            int b = j.toString().getBytes(StandardCharsets.UTF_8).length + 1;
            // 单首合法曲目远小于预算（标题 / 歌手 / 封面均有长度上限），首首也计入，整帧不超过 BATCH_MAX_BYTES。
            if (bytes + b > BATCH_MAX_BYTES) {
                if (to == from) {
                    return stopped(new SyncException("INVALID_PAYLOAD", "歌曲信息过长"), all, from, acc);
                }
                break;
            }
            arr.add(j);
            bytes += b;
            to++;
        }
        int end = to;
        JsonObject d = new JsonObject();
        d.addProperty("roomId", roomId);
        d.add("tracks", arr);
        if (autoRefill) d.addProperty("autoRefill", true);
        return conn.request(Protocol.QUEUE_ADD_BATCH, d).handle((f, e) -> {
            if (e == null) {
                BatchAddResult r = Protocol.parseBatchAddResult(f.d());
                BatchAddResult sum = acc.plus(r);
                if (r.skippedCount() > 0) {
                    return CompletableFuture.completedFuture(sum.plus(new BatchAddResult(0, all.size() - end)));
                }
                return sendChunks(all, end, sum, roomId, epoch, autoRefill);
            }
            Throwable c = cause(e);
            if (SyncException.hasCode(c, "UNKNOWN_OP")) return addOneByOne(all, from, acc, roomId, epoch);
            return stopped(c, all, from, acc);
        }).thenCompose(x -> x);
    }

    /** 向后兼容：逐首 QUEUE_ADD（每首前核对仍在目标房间），遇错停止。 */
    private CompletableFuture<BatchAddResult> addOneByOne(List<TrackRef> all, int from, BatchAddResult acc, String roomId,
                                                          long epoch) {
        if (from >= all.size()) return CompletableFuture.completedFuture(acc);
        CompletableFuture<Void> add;
        synchronized (roomRequests) {
            RoomSnapshot cur = current;
            if (roomEpoch != epoch || cur == null || !roomId.equals(cur.roomId())) {
                return stopped(new SyncException("STALE_STATE", "房间已变化，未加入歌曲"), all, from, acc);
            }
            add = queueAdd(all.get(from));
        }
        return add.handle((v, e) -> {
            if (e == null) return addOneByOne(all, from + 1, acc.plus(new BatchAddResult(1, 0)), roomId, epoch);
            return stopped(cause(e), all, from, acc);
        }).thenCompose(x -> x);
    }

    /**
     * 批量中途停止：一首都没加入则原样失败；队列已满 / 个人额度用尽返回实际结果（其余计为跳过）；
     * 其他错误保留真实原因并注明已加入数量，避免玩家整批重试造成重复点歌。
     */
    private static CompletableFuture<BatchAddResult> stopped(Throwable c, List<TrackRef> all, int from, BatchAddResult acc) {
        if (acc.addedCount() == 0) return CompletableFuture.failedFuture(c);
        if (SyncException.hasCode(c, "QUEUE_FULL")) {
            return CompletableFuture.completedFuture(acc.plus(new BatchAddResult(0, all.size() - from)));
        }
        if (SyncException.hasCode(c, Protocol.MEMBER_QUEUE_LIMIT)) {
            SyncException se = SyncException.find(c);
            return CompletableFuture.completedFuture(acc.plus(
                    BatchAddResult.memberLimitedResult(0, all.size() - from, se == null ? 0 : se.limit())));
        }
        String code = c instanceof SyncException se ? se.code() : "ERROR";
        return CompletableFuture.failedFuture(new BatchAddException(code,
                SyncException.describe(c) + "（已加入 " + acc.addedCount() + " 首）", acc, c));
    }

    @Override
    public CompletableFuture<Void> queueRemove(String itemId) {
        JsonObject d = new JsonObject();
        d.addProperty("itemId", itemId);
        return ack(Protocol.QUEUE_REMOVE, d);
    }

    @Override
    public CompletableFuture<Void> queuePin(String itemId, String expectedRoomId) {
        JsonObject d = new JsonObject();
        d.addProperty("itemId", itemId);
        return loopOrPin(Protocol.QUEUE_PIN, d, expectedRoomId);
    }

    @Override
    public CompletableFuture<Void> setSingleLoop(boolean enabled, String expectedRoomId, String expectedItemId) {
        JsonObject d = new JsonObject();
        d.addProperty("enabled", enabled);
        if (expectedItemId != null) d.addProperty("itemId", expectedItemId);
        return loopOrPin(Protocol.PLAYBACK_SET_LOOP, d, expectedRoomId);
    }

    /** 旧同步服回 {@code UNKNOWN_OP} 时换成定稿提示，连接与房间状态不受影响。 */
    private CompletableFuture<Void> loopOrPin(String op, JsonObject d, String expectedRoomId) {
        RoomSnapshot cur = current;
        if (cur != null && !cur.roomId().equals(expectedRoomId)) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "房间已变化"));
        }
        d.addProperty("roomId", expectedRoomId);
        return ack(op, d).exceptionallyCompose(e -> CompletableFuture.failedFuture(
                SyncException.hasCode(e, Protocol.UNKNOWN_OP)
                        ? new SyncException(Protocol.UNKNOWN_OP, Messages.Room.LOOP_PIN_UNSUPPORTED) : cause(e)));
    }

    @Override
    public CompletableFuture<Void> play() {
        return ack(Protocol.PLAYBACK_PLAY, new JsonObject());
    }

    @Override
    public CompletableFuture<Void> pause() {
        return ack(Protocol.PLAYBACK_PAUSE, new JsonObject());
    }

    @Override
    public CompletableFuture<Void> seek(long positionMs) {
        JsonObject d = new JsonObject();
        d.addProperty("positionMs", positionMs);
        return ack(Protocol.PLAYBACK_SEEK, d);
    }

    @Override
    public CompletableFuture<Void> skip() {
        return ack(Protocol.PLAYBACK_SKIP, new JsonObject());
    }

    @Override
    public CompletableFuture<Void> skip(String expectedRoomId, long expectedStateVersion) {
        RoomSnapshot cur = current;
        if (cur != null && !cur.roomId().equals(expectedRoomId)) {
            return CompletableFuture.failedFuture(new SyncException("STALE_STATE", "房间已变化"));
        }
        JsonObject d = new JsonObject();
        d.addProperty("roomId", expectedRoomId);
        d.addProperty("expectedStateVersion", expectedStateVersion);
        return ack(Protocol.PLAYBACK_SKIP, d);
    }

    /** 投票切歌（{@code PLAYBACK_VOTE_SKIP}，payload 为 {}）；票况通过 {@code ROOM_VOTE_SKIP_UPDATE} 广播回到快照。 */
    @Override
    public CompletableFuture<VoteSkipResult> voteSkip() {
        if (current == null) return CompletableFuture.failedFuture(new SyncException("NOT_IN_ROOM", Messages.NOT_IN_ONLINE_ROOM));
        return conn.request(Protocol.PLAYBACK_VOTE_SKIP, new JsonObject()).thenApply(f -> Protocol.parseVoteSkipResult(f.d()));
    }

    /**
     * 房主修改房间设置（null 项不改；权限按字段打补丁，避免用旧快照覆盖另一项）。结果通过 {@code ROOM_SETTINGS_UPDATED} 广播回到快照。
     *
     * @param visibility {@code FRIENDS} / {@code PUBLIC}
     */
    public CompletableFuture<Void> updateSettings(String name, String visibility, RoomPermissions.Patch permissions) {
        JsonObject d = new JsonObject();
        if (name != null) d.addProperty("name", name);
        if (visibility != null) d.addProperty("visibility", visibility);
        if (permissions != null && !permissions.empty()) {
            JsonObject p = new JsonObject();
            if (permissions.membersCanAddQueue() != null) p.addProperty("membersCanAddQueue", permissions.membersCanAddQueue());
            if (permissions.membersCanControl() != null) p.addProperty("membersCanControl", permissions.membersCanControl());
            d.add("permissions", p);
        }
        return ack(Protocol.ROOM_UPDATE_SETTINGS, d);
    }

    @Override
    public HealthAction reportHealth(RoomSnapshot s, PlaybackHealth health) {
        return reportHealth(s, health, false);
    }

    @Override
    public HealthAction reportHealth(RoomSnapshot s, PlaybackHealth health, boolean sharedStream) {
        if (current == null || s.local() || s.currentItem() == null) return HealthAction.NONE;
        HealthReport report = new HealthReport(s.roomId(), s.currentItem().itemId(), health, sharedStream);
        if (report.equals(lastHealth)) return HealthAction.NONE;
        lastHealth = report;
        JsonObject d = new JsonObject();
        d.addProperty("roomId", report.roomId());
        d.addProperty("itemId", report.itemId());
        d.addProperty("health", health.name());
        if (sharedStream) d.addProperty("sharedStream", true);
        conn.request(Protocol.MEMBER_HEALTH_REPORT, d).exceptionally(e -> {
            if (lastHealth == report) lastHealth = null;
            return null;
        });
        return HealthAction.NONE;
    }

    @Override
    public CompletableFuture<Boolean> requestStreamShare(String roomId, String itemId, String staleShareId) {
        JsonObject d = new JsonObject();
        d.addProperty("roomId", roomId);
        d.addProperty("itemId", itemId);
        if (staleShareId != null) d.addProperty("staleShareId", staleShareId);
        return conn.request(Protocol.STREAM_SHARE_REQUEST, d).thenApply(f -> !"NONE".equals(Protocol.str(f.d(), "status")));
    }

    @Override
    public void offerStreamShare(String roomId, String itemId, ShareableStream stream) {
        JsonObject d = new JsonObject();
        d.addProperty("roomId", roomId);
        d.addProperty("itemId", itemId);
        d.addProperty("streamUrl", stream.url());
        d.addProperty("expiresInMs", stream.expiresInMs());
        conn.request(Protocol.STREAM_SHARE_OFFER, d).exceptionally(e -> null);
    }

    private CompletableFuture<Void> ack(String op, JsonObject d) {
        if (current == null) return CompletableFuture.failedFuture(new SyncException("NOT_IN_ROOM", Messages.NOT_IN_ONLINE_ROOM));
        return conn.request(op, d).thenApply(f -> null);
    }

    private static Throwable cause(Throwable e) {
        return e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause() : e;
    }

    /** 应用请求响应中的完整快照（同步线程）。同一房间内时间轴 / 队列只会前进，不会回退。 */
    private RoomSnapshot applySnapshot(JsonObject d) {
        RoomSnapshot s = Protocol.parseSnapshot(d);
        RoomSnapshot cur = current;
        if (cur != null && cur.roomId().equals(s.roomId())) {
            if (s.timeline().stateVersion() < cur.timeline().stateVersion()) {
                staleDropped.incrementAndGet();
                s = s.withTimeline(cur.timeline());
            }
            if (s.queueVersion() < cur.queueVersion()) s = s.withQueue(cur.queue(), cur.queueVersion());
        }
        lastHealth = null;
        events.roomConfirmed();
        publish(s);
        return s;
    }

    // ======================= SyncConnection.Listener（同步线程） =======================

    @Override
    public void onConnected(JsonObject authOk, boolean reconnect) {
        events.connectionChanged(true);
        RoomSnapshot cur = current;
        String roomId = cur != null ? cur.roomId() : Protocol.str(authOk, "currentRoomId");
        if (roomId == null) {
            readyGeneration = ++generation;
            if (reconnect) events.notice("已重新连接同步服");
            return;
        }
        JsonObject d = new JsonObject();
        d.addProperty("roomId", roomId);
        d.addProperty("lastStateVersion", cur == null ? 0 : cur.timeline().stateVersion());
        lastHealth = null;
        conn.request(Protocol.ROOM_RESUME, d, f -> applySnapshot(f.d())).whenComplete((s, e) -> {
            Throwable c = cause(e);
            if (e == null) {
                if (reconnect) events.notice("已重新连接同步服，房间 " + s.roomCode() + " 状态已追上");
            } else if (c instanceof SyncException se && ("NOT_MEMBER".equals(se.code()) || "ROOM_NOT_FOUND".equals(se.code()))) {
                RoomSnapshot last = current;
                current = null;
                lastHealth = null;
                // 只发一次降级事件（携带最后快照，房间控制器据此保留当前曲目 / 进度 / 队列）；
                // 不再先推空快照，否则控制器会先清空本地房间，随后的 roomLost 因适配层已切走被忽略。
                if (last != null) events.roomLost(last, se.getMessage());
            } else {
                events.resumeFailed();
                events.notice("恢复房间失败：" + SyncException.describe(c));
            }
            readyGeneration = ++generation;
        });
    }

    @Override
    public void onDisconnected(String reason, boolean willRetry) {
        readyGeneration = 0;
        events.connectionChanged(false);
        events.notice(willRetry ? "与同步服断开（" + reason + "），正在自动重连…" : "已与同步服断开：" + reason);
    }

    @Override
    public void onEvent(String op, JsonObject d) {
        RoomSnapshot cur = current;
        if (cur == null || !cur.roomId().equals(Protocol.str(d, "roomId"))) return;
        switch (op) {
            case Protocol.ROOM_TIMELINE_UPDATE -> {
                PlaybackTimeline tl = Protocol.parseTimeline(d.getAsJsonObject("timeline"));
                if (tl.stateVersion() <= cur.timeline().stateVersion()) {
                    staleDropped.incrementAndGet();
                    return;
                }
                publish(cur.withTimeline(tl));
            }
            case Protocol.ROOM_QUEUE_UPDATE -> {
                long v = Protocol.num(d, "queueVersion");
                if (v <= cur.queueVersion()) {
                    staleDropped.incrementAndGet();
                    return;
                }
                List<QueueItem> q = Protocol.parseQueue(d.getAsJsonArray("queue"));
                publish(cur.withQueue(q, v));
            }
            case Protocol.ROOM_MEMBER_JOIN, Protocol.ROOM_MEMBER_UPDATE -> {
                RoomMember m = Protocol.parseMember(d.getAsJsonObject("member"));
                List<RoomMember> list = new ArrayList<>(cur.members());
                boolean existed = list.removeIf(x -> x.uuid().equals(m.uuid()));
                list.add(m);
                publish(cur.withMembers(list, cur.hostUuid()));
                if (Protocol.ROOM_MEMBER_JOIN.equals(op) && !existed) events.notice(m.username() + " 加入了房间");
            }
            case Protocol.ROOM_MEMBER_LEAVE -> {
                String uuid = Protocol.str(d, "uuid");
                List<RoomMember> list = new ArrayList<>(cur.members());
                String name = list.stream().filter(x -> x.uuid().equals(uuid)).map(RoomMember::username).findFirst().orElse("有成员");
                list.removeIf(x -> x.uuid().equals(uuid));
                publish(cur.withMembers(list, cur.hostUuid()));
                events.notice(name + ("TIMEOUT".equals(Protocol.str(d, "reason")) ? " 掉线超时，已离开房间" : " 离开了房间"));
            }
            case Protocol.ROOM_HOST_CHANGED -> {
                String host = Protocol.str(d, "hostUuid");
                List<RoomMember> list = cur.members().stream().map(m -> m.withHost(m.uuid().equals(host))).toList();
                publish(cur.withMembers(list, host));
                String name = list.stream().filter(RoomMember::host).map(RoomMember::username).findFirst().orElse("新房主");
                events.notice(name + " 成为了房主");
            }
            case Protocol.ROOM_SETTINGS_UPDATED -> {
                Integer maxQueue = d.has("maxQueuePerMember") && !d.get("maxQueuePerMember").isJsonNull()
                        ? (int) Protocol.num(d, "maxQueuePerMember") : null;
                publish(cur.withSettings(Protocol.str(d, "name"), Protocol.str(d, "visibility"),
                        Protocol.parsePermissions(d.get("permissions")), maxQueue,
                        Protocol.bool(d, "streamShare")));
            }
            case Protocol.ROOM_VOTE_SKIP_UPDATE -> {
                VoteSkipState v = Protocol.parseVoteSkip(d.get("voteSkip"));
                QueueItem item = cur.currentItem();
                // 只接受针对当前曲目的票况；时间轴已切走的旧票况丢弃。
                if (v != null && (item == null || !v.isFor(item.itemId()))) {
                    staleDropped.incrementAndGet();
                    return;
                }
                if (Objects.equals(v, cur.voteSkip())) return;
                publish(cur.withVoteSkip(v));
            }
            case Protocol.STREAM_SHARE_NEEDED ->
                    events.streamShareNeeded(Protocol.str(d, "itemId"), Protocol.bool(d, "refresh"));
            case Protocol.STREAM_SHARE_GRANT -> events.streamShareGranted(Protocol.str(d, "itemId"),
                    Protocol.str(d, "shareId"), Protocol.str(d, "streamUrl"), Protocol.num(d, "expiresInMs"));
            case Protocol.STREAM_SHARE_REVOKED -> events.streamShareRevoked(Protocol.str(d, "shareId"));
            default -> {
                // 未知事件忽略（协议向后兼容）
            }
        }
    }
}
