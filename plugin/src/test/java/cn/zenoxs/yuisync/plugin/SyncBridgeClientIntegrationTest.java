package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 真实集成测试：每个用例独立拉起一个 Node 同步服进程（{@code server/dist}），
 * 用模拟玩家走真实玩家协议制造房间变化，验证 {@link SyncBridgeClient} 的快照、增量、播报去重、
 * HTTP 查询 / 控播、断线重连与 close 后无线程残留。
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class SyncBridgeClientIntegrationTest {

    private static final String IDLE_REQUESTER = "服务器歌单";

    @TempDir
    Path tmp;

    private SyncServerProcess server;
    private HttpClient playerHttp;
    private final List<AutoCloseable> cleanup = new ArrayList<>();
    private final List<JsonObject> announced = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = new SyncServerProcess(tmp);
        server.start();
        playerHttp = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            try {
                cleanup.get(i).close();
            } catch (Exception ignored) {
                // 尽量清理。
            }
        }
        if (playerHttp != null) {
            playerHttp.shutdownNow();
            playerHttp.awaitTermination(Duration.ofSeconds(3));
        }
        if (server != null) server.close();
    }

    // =========================================================================

    @Test
    void snapshotInitializesCachesWithoutAnnouncing() throws Exception {
        SimulatedPlayer alice = player("Alice");
        alice.requestOk("ROOM_JOIN", SimulatedPlayer.obj("roomCode", "SERVER"));

        SyncBridgeClient client = newClient(SyncServerProcess.TOKEN, announced::add);
        assertFalse(client.connected());
        assertNull(client.channel(), "未连接时空缓存返回 null");
        client.start();
        client.start(); // 幂等
        await("连接并收到快照", client::connected);

        JsonObject ch = client.channel();
        assertNotNull(ch);
        assertTrue(ch.get("enabled").getAsBoolean());
        assertEquals("server-channel", path(ch, "roomId"));
        assertEquals("SERVER", path(ch, "roomCode"));
        assertEquals("PLAYING", path(ch, "status"));
        assertEquals("idle-1", path(ch, "currentTrack.trackId"));
        assertEquals(1, ch.get("memberCount").getAsInt());

        JsonObject l = client.listening(alice.uuid());
        assertNotNull(l, "快照中的玩家应立即可查");
        assertEquals(alice.uuid32(), path(l, "uuid"));
        assertEquals("Alice", path(l, "username"));
        assertEquals("SERVER", path(l, "roomCode"));
        assertTrue(l.get("isOfficial").getAsBoolean());
        assertEquals("idle-1", path(l, "currentTrack.trackId"));
        assertNull(client.listening(UUID.randomUUID()));
        assertNull(client.listening(null));

        // 返回的是副本：修改不影响缓存。
        ch.addProperty("status", "HACKED");
        l.addProperty("username", "Mallory");
        assertEquals("PLAYING", path(client.channel(), "status"));
        assertEquals("Alice", path(client.listening(alice.uuid()), "username"));

        Thread.sleep(300);
        assertTrue(announced.isEmpty(), "快照本身不播报: " + announced);

        // 去重键来自快照：切到下一首才播报，且只播报一次。
        JsonObject res = client.control("skip", "Console").get(5, TimeUnit.SECONDS);
        assertEquals("idle-2", path(res, "currentTrack.trackId"));
        await("播报 idle-2", () -> announced.size() == 1);
        assertEquals("idle-2", path(announced.get(0), "currentTrack.trackId"));
        assertEquals(IDLE_REQUESTER, path(announced.get(0), "addedByName"));
        Thread.sleep(200);
        assertEquals(1, announced.size());
    }

    @Test
    void liveEventsControlAndRoomQueries() throws Exception {
        SyncBridgeClient client = newClient(SyncServerProcess.TOKEN, announced::add);
        client.start();
        await("连接", client::connected);
        assertEquals("STOPPED", path(client.channel(), "status"));
        assertNull(path(client.channel(), "currentTrack"));

        // 模拟玩家进频道：兜底歌单起播 → 实时播报。
        SimulatedPlayer alice = player("Alice");
        alice.requestOk("ROOM_JOIN", SimulatedPlayer.obj("roomCode", "SERVER"));
        await("播报 idle-1", () -> announced.size() == 1);
        JsonObject first = announced.get(0);
        assertEquals("idle-1", path(first, "currentTrack.trackId"));
        assertEquals("PLAYING", path(first, "status"));
        assertTrue(first.get("isIdle").getAsBoolean());
        assertEquals(IDLE_REQUESTER, path(first, "addedByName"));
        await("Alice 正在听", () -> "idle-1".equals(path(client.listening(alice.uuid()), "currentTrack.trackId")));

        // pause / resume 同一首不播报。
        JsonObject paused = client.control("pause", "Console").get(5, TimeUnit.SECONDS);
        assertTrue(paused.get("ok").getAsBoolean());
        assertEquals("PAUSED", path(paused, "status"));
        await("频道缓存 PAUSED", () -> "PAUSED".equals(path(client.channel(), "status")));
        await("Alice 缓存 PAUSED", () -> "PAUSED".equals(path(client.listening(alice.uuid()), "status")));
        JsonObject resumed = client.control("resume", null).get(5, TimeUnit.SECONDS);
        assertEquals("PLAYING", path(resumed, "status"));
        await("频道缓存 PLAYING", () -> "PLAYING".equals(path(client.channel(), "status")));

        // 点歌只改 queueLength，不播报。
        alice.requestOk("QUEUE_ADD", SimulatedPlayer.obj("track", SimulatedPlayer.track("pick-1", "Player Pick")));
        await("queueLength=1", () -> intPath(client.channel(), "queueLength") == 1);
        assertEquals(1, announced.size());

        // 控播 skip：玩家点歌优先，播报带点歌人。
        JsonObject skipped = client.control("skip", "Console").get(5, TimeUnit.SECONDS);
        assertEquals("pick-1", path(skipped, "currentTrack.trackId"));
        await("播报 pick-1", () -> announced.size() == 2);
        assertEquals("pick-1", path(announced.get(1), "currentTrack.trackId"));
        assertEquals("Player Pick", path(announced.get(1), "currentTrack.title"));
        assertEquals("Alice", path(announced.get(1), "addedByName"));
        assertFalse(announced.get(1).get("isIdle").getAsBoolean());

        client.control("skip", null).get(5, TimeUnit.SECONDS);
        await("播报 idle-2", () -> announced.size() == 3);
        assertEquals("idle-2", path(announced.get(2), "currentTrack.trackId"));

        // 好友房玩家：只更新 listening，不影响频道播报。
        SimulatedPlayer bob = player("Bob");
        JsonObject initial = new JsonObject();
        initial.add("currentTrack", SimulatedPlayer.track("bob-song", "<red>Bob Song"));
        initial.addProperty("positionMs", 0);
        initial.addProperty("status", "PLAYING");
        JsonObject create = SimulatedPlayer.obj("name", "好友小屋");
        create.add("initial", initial);
        JsonObject snap = bob.requestOk("ROOM_CREATE", create);
        String bobRoomCode = path(snap, "d.roomCode");
        String bobRoomId = path(snap, "d.roomId");
        assertNotNull(bobRoomCode);
        await("Bob 正在听好友房", () -> "bob-song".equals(path(client.listening(bob.uuid()), "currentTrack.trackId")));
        JsonObject bl = client.listening(bob.uuid());
        assertEquals("好友小屋", path(bl, "roomName"));
        assertEquals("FRIENDS", path(bl, "visibility"));
        assertFalse(bl.get("isOfficial").getAsBoolean());
        assertEquals("<red>Bob Song", PlaceholderValues.get(client, bob.uuid(), "playing", "—"));
        assertEquals("YuiSync", PlaceholderValues.get(client, bob.uuid(), "artist", "—"));
        assertEquals("好友小屋", PlaceholderValues.get(client, bob.uuid(), "room", "—"));
        assertEquals("false", PlaceholderValues.get(client, bob.uuid(), "in_official", "—"));
        assertEquals("true", PlaceholderValues.get(client, alice.uuid(), "in_official", "—"));
        assertEquals("1", PlaceholderValues.get(client, null, "channel_listeners", "—"));

        // 房间查询：房间码大小写不敏感 / roomId / 不存在返回 null。
        JsonObject room = client.room(bobRoomCode.toLowerCase()).get(5, TimeUnit.SECONDS);
        assertNotNull(room);
        assertEquals(bobRoomId, path(room, "roomId"));
        assertEquals("好友小屋", path(room, "name"));
        assertEquals(1, room.get("memberCount").getAsInt());
        assertEquals(bobRoomCode, path(client.room(bobRoomId).get(5, TimeUnit.SECONDS), "roomCode"));
        JsonObject official = client.room("server").get(5, TimeUnit.SECONDS);
        assertEquals("server-channel", path(official, "roomId"));
        assertTrue(official.get("isOfficial").getAsBoolean());
        assertNull(client.room("NOPE99").get(5, TimeUnit.SECONDS));
        assertNull(client.room("x".repeat(80)).get(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalArgumentException.class, failure(client.room("  ")));
        assertInstanceOf(IllegalArgumentException.class, failure(client.control("stop", null)));
        assertInstanceOf(IllegalArgumentException.class, failure(client.control(null, null)));
        assertFalse(room.toString().contains("http"), "桥接视图不含任何链接");

        // 离开房间 / 断线：listening 立即清空。
        bob.requestOk("ROOM_LEAVE", new JsonObject());
        await("Bob 离开后为 null", () -> client.listening(bob.uuid()) == null);
        alice.close();
        await("Alice 断线后为 null", () -> client.listening(alice.uuid()) == null);
        assertEquals("—", PlaceholderValues.get(client, alice.uuid(), "playing", "—"));
        await("断线占位不计入频道在线人数", () -> "0".equals(PlaceholderValues.get(client, null, "channel_listeners", "—")));

        Thread.sleep(200);
        assertEquals(List.of("idle-1", "pick-1", "idle-2"), trackIds(announced));
        assertTrue(client.connected());
    }

    @Test
    void reconnectsAfterServerRestartWithFreshCaches() throws Exception {
        SyncBridgeClient client = newClient(SyncServerProcess.TOKEN, announced::add);
        var snapshots = new CopyOnWriteArrayList<SyncBridgeClient>();
        client.start(snapshots::add);
        await("首次连接", () -> client.connected() && snapshots.size() == 1);
        SimulatedPlayer alice = player("Alice");
        alice.requestOk("ROOM_JOIN", SimulatedPlayer.obj("roomCode", "SERVER"));
        await("播报 idle-1", () -> announced.size() == 1);
        await("Alice 缓存", () -> client.listening(alice.uuid()) != null);

        // 同步服宕机：缓存整体失效，HTTP 调用失败而不是挂起。
        server.stop();
        await("断线", () -> !client.connected());
        assertNull(client.channel());
        assertNull(client.listening(alice.uuid()));
        assertNotNull(failure(client.control("skip", null)));

        Thread.sleep(800); // 经历数轮重连失败
        assertTrue(bridgeThreads().size() <= 2, "重连不应累积线程: " + bridgeThreads());

        // 同端口重启：自动重连并以新快照重建缓存。
        server.start();
        await("自动重连", () -> client.connected() && snapshots.size() == 2);
        assertEquals(List.of(client, client), snapshots);
        JsonObject ch = client.channel();
        assertEquals("STOPPED", path(ch, "status"));
        assertEquals(0, intPath(ch, "memberCount"));
        assertNull(client.listening(alice.uuid()), "旧会话玩家不应残留");

        SimulatedPlayer carol = player("Carol");
        carol.requestOk("ROOM_JOIN", SimulatedPlayer.obj("roomCode", "SERVER"));
        await("重连后实时事件照常播报", () -> announced.size() == 2);
        assertEquals("idle-1", path(announced.get(1), "currentTrack.trackId"));
        await("Carol 缓存", () -> client.listening(carol.uuid()) != null);
        assertEquals("PLAYING", path(client.control("resume", null).get(5, TimeUnit.SECONDS), "status"));
        assertTrue(bridgeThreads().size() <= 2, "线程数应保持有界: " + bridgeThreads());

        // 重连等待期间 close：不留线程。
        server.stop();
        await("再次断线", () -> !client.connected());
        long t0 = System.nanoTime();
        client.close();
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 5000, "close 不应长时间阻塞");
        awaitNoBridgeThreads();
        assertEquals(2, announced.size());
    }

    @Test
    void filePlaylistUsesAuthenticatedBridgeAndCanChangeMode() throws Exception {
        SyncBridgeClient client = newClient(SyncServerProcess.TOKEN, announced::add);
        client.start();
        await("连接", client::connected);
        IdlePlaylist playlist = client.idlePlaylist().get(5, TimeUnit.SECONDS);
        assertTrue(playlist.enabled());
        assertEquals("插件桥接集成测试兜底歌单", playlist.name());
        assertEquals(3, playlist.trackCount());
        assertNull(playlist.url());
        assertFalse(playlist.shuffle());
        assertTrue(client.shuffleIdlePlaylist(true).get(5, TimeUnit.SECONDS).shuffle());
        assertTrue(client.idlePlaylist().get(5, TimeUnit.SECONDS).shuffle());
        assertEquals(playlist, client.refreshIdlePlaylist(false).get(5, TimeUnit.SECONDS));
    }

    @Test
    void wrongTokenNeverConnectsAndHttpFailsWith401() throws Exception {
        SyncBridgeClient client = newClient("definitely-not-the-bridge-token", announced::add);
        client.start();
        Thread.sleep(1000);
        assertFalse(client.connected());
        assertNull(client.channel());

        Throwable ctl = failure(client.control("pause", "Console"));
        SyncBridgeClient.BridgeHttpException http = assertInstanceOf(SyncBridgeClient.BridgeHttpException.class, ctl);
        assertEquals(401, http.status());
        assertEquals("UNAUTHORIZED", http.errorCode());
        assertEquals(401, assertInstanceOf(SyncBridgeClient.BridgeHttpException.class, failure(client.room("SERVER"))).status());
        assertEquals(401, assertInstanceOf(SyncBridgeClient.BridgeHttpException.class, failure(client.idlePlaylist())).status());
        assertEquals(401, assertInstanceOf(SyncBridgeClient.BridgeHttpException.class, failure(client.shuffleIdlePlaylist(true))).status());

        client.close();
        awaitNoBridgeThreads();
        assertTrue(announced.isEmpty());
    }

    @Test
    void closeReleasesAllThreadsAndIsIdempotent() throws Exception {
        awaitNoBridgeThreads();
        int baselineSelectors = selectorThreads();

        // 从未 start 的实例 close 也无残留。
        newClient(SyncServerProcess.TOKEN, announced::add).close();

        SimulatedPlayer alice = player("Alice");
        alice.requestOk("ROOM_JOIN", SimulatedPlayer.obj("roomCode", "SERVER"));
        SyncBridgeClient client = newClient(SyncServerProcess.TOKEN, announced::add);
        client.start();
        await("连接", client::connected);
        assertFalse(bridgeThreads().isEmpty());
        assertEquals("SERVER", path(client.room("SERVER").get(5, TimeUnit.SECONDS), "roomCode"));
        assertEquals("PAUSED", path(client.control("pause", "Console").get(5, TimeUnit.SECONDS), "status"));
        assertEquals("PLAYING", path(client.control("resume", "Console").get(5, TimeUnit.SECONDS), "status"));
        await("Alice 缓存", () -> client.listening(alice.uuid()) != null);

        client.close();
        client.close(); // 幂等
        assertFalse(client.connected());
        assertNull(client.channel());
        assertNull(client.listening(alice.uuid()));
        assertInstanceOf(IllegalStateException.class, failure(client.room("SERVER")));
        assertInstanceOf(IllegalStateException.class, failure(client.idlePlaylist()));
        assertInstanceOf(IllegalStateException.class, failure(client.control("skip", null)));
        assertThrows(IllegalStateException.class, client::start);

        awaitNoBridgeThreads();
        await("HttpClient 选择器线程已退出", () -> selectorThreads() <= baselineSelectors);
        assertTrue(announced.isEmpty(), "全程没有新曲目: " + announced);
    }

    @Test
    void closeFromCallbackDoesNotDeadlock() throws Exception {
        AtomicReference<SyncBridgeClient> ref = new AtomicReference<>();
        CompletableFuture<Void> closedInCallback = new CompletableFuture<>();
        SyncBridgeClient client = newClient(SyncServerProcess.TOKEN, ev -> {
            announced.add(ev);
            ref.get().close();
            closedInCallback.complete(null);
        });
        ref.set(client);
        client.start();
        await("连接", client::connected);

        SimulatedPlayer alice = player("Alice");
        alice.requestOk("ROOM_JOIN", SimulatedPlayer.obj("roomCode", "SERVER"));
        closedInCallback.get(5, TimeUnit.SECONDS);
        assertFalse(client.connected());
        assertNull(client.channel());
        awaitNoBridgeThreads();
        assertEquals(1, announced.size());
    }

    // =========================================================================
    // 辅助

    private SyncBridgeClient newClient(String token, Consumer<JsonObject> onChannel) {
        SyncBridgeClient c = new SyncBridgeClient(server.baseUri(), token, onChannel,
                Duration.ofMillis(100), Duration.ofMillis(400), Duration.ofMillis(500));
        cleanup.add(c);
        return c;
    }

    private SimulatedPlayer player(String name) throws Exception {
        SimulatedPlayer p = SimulatedPlayer.login(playerHttp, server, name);
        cleanup.add(p);
        return p;
    }

    private static void await(String what, BooleanSupplier cond) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("等待超时: " + what);
            Thread.sleep(20);
        }
    }

    private static void awaitNoBridgeThreads() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!bridgeThreads().isEmpty()) {
            if (System.nanoTime() > deadline) fail("残留桥接线程: " + bridgeThreads());
            Thread.sleep(20);
        }
    }

    private static List<String> bridgeThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(n -> n.startsWith(SyncBridgeClient.THREAD_NAME_PREFIX))
                .sorted()
                .collect(Collectors.toList());
    }

    private static int selectorThreads() {
        return (int) Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().endsWith("-SelectorManager"))
                .count();
    }

    /** 取 future 的失败原因（剥掉 ExecutionException / CompletionException）。 */
    private static Throwable failure(CompletableFuture<?> f) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        Throwable c = e.getCause();
        while (c instanceof CompletionException && c.getCause() != null) c = c.getCause();
        return c;
    }

    private static List<String> trackIds(List<JsonObject> events) {
        return events.stream().map(e -> path(e, "currentTrack.trackId")).collect(Collectors.toList());
    }

    /** 按点分路径取字符串；任一段缺失或为 JSON null 时返回 null。 */
    private static String path(JsonObject o, String dotted) {
        JsonElement e = element(o, dotted);
        return e == null ? null : e.getAsString();
    }

    private static int intPath(JsonObject o, String dotted) {
        JsonElement e = element(o, dotted);
        return e == null ? -1 : e.getAsInt();
    }

    private static JsonElement element(JsonObject o, String dotted) {
        JsonElement cur = o;
        for (String key : dotted.split("\\.")) {
            if (cur == null || !cur.isJsonObject()) return null;
            cur = cur.getAsJsonObject().get(key);
        }
        return cur == null || cur.isJsonNull() ? null : cur;
    }
}
