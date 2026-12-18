package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.MemoryPcmSource;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.ServerHello;
import cn.zenoxs.yuisync.core.model.PlaybackStatus;
import cn.zenoxs.yuisync.core.model.QueueItem;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.NeteaseTrack;
import cn.zenoxs.yuisync.core.netease.PersonalFmController;
import cn.zenoxs.yuisync.core.room.VoteSkipResult;
import cn.zenoxs.yuisync.core.room.BatchAddResult;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Lobby;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RoomSummary;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 1B 真实服务端联调：常驻官方频道（含兜底歌单）、个人待播上限、投票切歌、管理员权限。
 *
 * <p>全部走真实 node 进程（由当前 {@code server/src} 即时编译到临时目录，见 {@link ServerProcess}），
 * 频道与临时歌单由环境变量真实启用，并通过快照中的兜底曲目断言确实启用——任何一步不满足都是失败而不是跳过。
 * 临时歌单文件写在 JUnit {@code @TempDir}，不写 {@code server/}。
 */
@Timeout(120)
class OfficialChannelSyncTest {
    private static final String CHANNEL_CODE = "RADIO1";
    private static final String ADMIN = "RadioAdmin";
    private static final int CHANNEL_LIMIT = 2;
    private static final int PUBLIC_LIMIT = 3;
    private static final String IDLE_REQUESTER = "测试歌单";

    @TempDir
    Path tmp;

    private Path idleFile;

    @BeforeEach
    void writeIdlePlaylist() throws IOException {
        // YuiSync 原生格式；三首长曲目（10 分钟），测试期间不会自然播完。
        idleFile = tmp.resolve("idle-playlist.json");
        Files.writeString(idleFile, """
                {
                  "enabled": true,
                  "shuffle": false,
                  "name": "联调兜底歌单",
                  "tracks": [
                    {"source": "test", "trackId": "idle0", "title": "兜底曲目零", "artists": ["电台"], "durationMs": 600000},
                    {"source": "test", "trackId": "idle1", "title": "兜底曲目一", "artists": ["电台"], "durationMs": 600000},
                    {"source": "test", "trackId": "idle2", "title": "兜底曲目二", "artists": ["电台"], "durationMs": 600000}
                  ]
                }
                """);
    }

    private ServerProcess startServer() throws Exception {
        return ServerProcess.start(Map.of(
                "YUISYNC_CHANNEL_ENABLED", "true",
                "YUISYNC_CHANNEL_CODE", CHANNEL_CODE,
                "YUISYNC_CHANNEL_NAME", "联调电台",
                "YUISYNC_CHANNEL_MAX_QUEUE_PER_MEMBER", String.valueOf(CHANNEL_LIMIT),
                "YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH", idleFile.toString(),
                "YUISYNC_CHANNEL_IDLE_REQUESTER", IDLE_REQUESTER,
                "YUISYNC_ADMIN_UUIDS", ServerProcess.devUuid(ADMIN),
                "YUISYNC_PUBLIC_MAX_QUEUE_PER_MEMBER", String.valueOf(PUBLIC_LIMIT),
                "YUISYNC_VOTE_SKIP_RATIO", "0.5",
                "YUISYNC_VOTE_SKIP_WINDOW_MS", "3000"));
    }

    private YuiSyncClient client(ServerProcess s, String name) throws Exception {
        YuiSyncClient c = YuiSyncClient.builder().httpUrl(s.httpUrl()).username(name).joinHook(MojangJoinHook.DEV_SKIP)
                .musicSource("fixture", MemoryPcmSource.playable())
                .audioOutput(MockAudioOutput::new).cacheDir(tmp.resolve("cache-" + name)).build();
        c.connect().get(15, TimeUnit.SECONDS);
        return c;
    }

    private static List<TrackRef> tracks(String prefix, int n) {
        List<TrackRef> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new TrackRef("test", prefix + i, "点歌 " + prefix + i, List.of("YuiSync"), 120_000));
        return out;
    }

    private static String errorCode(CompletableFuture<?> f) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        return assertInstanceOf(SyncException.class, e.getCause()).code();
    }

    private static RoomSnapshot snap(YuiSyncClient c) {
        return c.rooms().snapshot();
    }

    private static String currentTrackId(YuiSyncClient c) {
        QueueItem cur = snap(c).currentItem();
        return cur == null ? null : cur.track().trackId();
    }

    // ---- 新客户端权限 API 的唯一调用点：签名变动时只需改这两行 ----

    private static boolean canControl(RoomSnapshot s, String selfUuid) {
        return s.canControl(selfUuid);
    }

    private static boolean canRemove(RoomSnapshot s, QueueItem item, String selfUuid) {
        return s.canRemoveQueueItem(selfUuid, item);
    }

    private static RoomSummary officialSummary(Lobby lobby) {
        assertFalse(lobby.publicRooms().isEmpty(), "大厅公开房间列表不应为空（官方频道 0 人也必须返回）");
        return lobby.publicRooms().get(0);
    }

    // ======================= 官方频道 + 兜底歌单 + 大厅 =======================

    @Test
    void officialAutoJoinUsesRoomIdAndRespectsResumeAndManualLeave() throws Exception {
        List<String> notices = new CopyOnWriteArrayList<>();
        try (ServerProcess server = ServerProcess.start(Map.of(
                     "YUISYNC_CHANNEL_ENABLED", "true", "YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH", idleFile.toString(),
                     "YUISYNC_RECONNECT_GRACE_MS", "0"));
             YuiSyncClient c = YuiSyncClient.builder().httpUrl(server.httpUrl()).username("Radio")
                     .musicSource("fixture", MemoryPcmSource.playable()).audioOutput(MockAudioOutput::new)
                     .notices(notices::add).cacheDir(tmp.resolve("radio-cache")).build()) {
            c.bridge().onJoinServer();
            c.bridge().onConnectStarted(server.httpUrl(), false);
            c.connect().get(15, TimeUnit.SECONDS);
            String id = officialSummary(c.social().lobby().get(5, TimeUnit.SECONDS)).roomId();
            ServerHello hello = new ServerHello(server.httpUrl(), id, null, true);
            c.bridge().onServerHello(hello, true, 0);
            c.tryJoinOfficial(true);
            Await.until("按 ID 自动入房并同步兜底曲目", 5000, () -> notices.contains(Messages.Bridge.AUTO_JOINED)
                    && snap(c).isOfficial() && c.engine().state() == PlaybackState.PLAYING);
            assertEquals("idle0", currentTrackId(c));
            c.simulateNetworkDrop();
            Await.until("重连恢复完成", 10000, () -> c.onlineTransport().readyGeneration() == 2);
            assertNull(c.onlineTransport().snapshot(), "宽限期为 0，ROOM_RESUME 应已失去成员资格");
            c.tryJoinOfficial(true);
            Await.until("恢复失败后按 ID 重新入房", 5000,
                    () -> notices.stream().filter(Messages.Bridge.AUTO_JOINED::equals).count() == 2);
            assertEquals(id, snap(c).roomId());
            c.leaveRoom().get(5, TimeUnit.SECONDS);
            c.simulateNetworkDrop();
            Await.until("离开后重连", 10000, () -> c.onlineTransport().readyGeneration() == 3);
            c.tryJoinOfficial(true);
            assertEquals(0, officialSummary(c.social().lobby().get(5, TimeUnit.SECONDS)).memberCount());
            assertEquals(2, notices.stream().filter(Messages.Bridge.AUTO_JOINED::equals).count());
            c.bridge().onLeaveServer(server.httpUrl());
            c.bridge().onJoinServer();
            c.bridge().onServerHello(hello, true, 10000);
            c.tryJoinOfficial(true);
            c.leaveRoom().get(5, TimeUnit.SECONDS);
            assertEquals(0, officialSummary(c.social().lobby().get(5, TimeUnit.SECONDS)).memberCount(),
                    "在自动加入请求后立即离开，也应按顺序离开在线房间");
            c.bridge().onLeaveServer(server.httpUrl());
            c.bridge().onJoinServer();
            c.bridge().onServerHello(hello, true, 20000);
            c.tryJoinOfficial(true);
            Await.until("下一次进服可以再次自动加入", 5000, () -> snap(c).isOfficial());
        }
    }

    @Test
    void channelPinnedInLobbyAndIdlePlaylistStartsWhenFirstListenerJoins() throws Exception {
        try (ServerProcess server = startServer();
             YuiSyncClient alice = client(server, "Alice");
             YuiSyncClient bob = client(server, "Bob");
             YuiSyncClient carol = client(server, "Carol")) {
            // 没人时：官方频道仍然置顶出现，STOPPED，未播兜底。
            RoomSummary empty = officialSummary(alice.social().lobby().get(5, TimeUnit.SECONDS));
            assertTrue(empty.isOfficial());
            assertTrue(empty.joinable());
            assertEquals("联调电台", empty.roomName());
            assertEquals(0, empty.memberCount());
            assertEquals("STOPPED", empty.status());
            assertFalse(empty.idlePlaying());
            assertNull(empty.currentTrack());

            // Bob 开一个人数更多的普通公开房，官方频道依旧排在第一位。
            RoomSnapshot bobRoom = bob.createRoom("普通公开房", "PUBLIC").get(5, TimeUnit.SECONDS);
            carol.joinRoom(bobRoom.roomCode()).get(5, TimeUnit.SECONDS);

            // 与 Mod 相同的快照订阅；假推荐源不访问网易云，点歌和切歌仍走真实客户端。
            List<String> notices = new CopyOnWriteArrayList<>();
            PersonalFmController fm = new PersonalFmController(new PersonalFmController.FmSource() {
                public List<NeteaseTrack> fetch() { return List.of(); }
                public void trash(long id) { throw new AssertionError(); }
            }, new PersonalFmController.RoomOps() {
                public CompletableFuture<BatchAddResult> addTracks(String id, List<TrackRef> tracks) {
                    return alice.addTracks(tracks, id);
                }
                public CompletableFuture<Void> skip(String id, long version) { return alice.skip(id, version); }
            }, Runnable::run, notices::add, System::currentTimeMillis);
            alice.rooms().addSnapshotListener(s -> fm.onRoomSnapshot(s, alice.selfUuid()));
            assertTrue(fm.start(snap(alice), alice.selfUuid()));

            // Alice 加入频道：首位听众进入即起播兜底第一首（快照里就带着）。
            RoomSnapshot joined = alice.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            assertTrue(joined.isOfficial());
            assertFalse(fm.active());
            assertEquals(List.of(Messages.FM_STARTED, Messages.FM_DISABLED_OFFICIAL), notices);
            assertFalse(fm.start(joined, alice.selfUuid()));
            assertEquals(Messages.FM_DISABLED_OFFICIAL, notices.getLast());
            assertEquals("PUBLIC", joined.visibility());
            assertEquals(CHANNEL_LIMIT, joined.maxQueuePerMember());
            assertTrue(joined.hostUuid() == null || joined.hostUuid().isEmpty(), "官方频道没有房主");
            assertNull(joined.voteSkip(), "没人投票时 voteSkip 为空");
            assertEquals(PlaybackStatus.PLAYING, joined.timeline().status());
            QueueItem idle = joined.currentItem();
            assertNotNull(idle);
            assertEquals("idle0", idle.track().trackId());
            assertTrue(idle.isIdle(), "兜底曲目必须带 isIdle 标记");
            assertEquals(IDLE_REQUESTER, idle.addedByName());
            assertTrue(joined.queue().isEmpty());

            Lobby lobby = carol.social().lobby().get(5, TimeUnit.SECONDS);
            RoomSummary official = officialSummary(lobby);
            assertTrue(official.isOfficial(), "官方频道永远排第一，即使成员比普通房少");
            assertEquals(1, official.memberCount());
            assertEquals("PLAYING", official.status());
            assertTrue(official.idlePlaying(), "正在播兜底歌单 → idlePlaying");
            assertEquals("idle0", official.currentTrack().trackId());
            RoomSummary normal = lobby.publicRooms().get(1);
            assertEquals(bobRoom.roomId(), normal.roomId());
            assertFalse(normal.isOfficial());
            assertFalse(normal.idlePlaying());
            assertEquals(2, normal.memberCount());

            // 玩家点歌进入待播队列，不会打断正在播的兜底曲目。
            alice.addTrack(tracks("p", 1).get(0)).get(5, TimeUnit.SECONDS);
            Await.until("队列同步", 5000, () -> snap(alice).queue().size() == 1);
            assertEquals("idle0", currentTrackId(alice), "点歌不会打断当前兜底曲目");
        }
    }

    // ======================= 管理员 / 普通成员权限 =======================

    @Test
    void membersCannotControlButAdminCanAndPermissionHelpersAgree() throws Exception {
        try (ServerProcess server = startServer();
             YuiSyncClient admin = client(server, ADMIN);
             YuiSyncClient alice = client(server, "Alice")) {
            assertEquals(ServerProcess.devUuid(ADMIN), admin.selfUuid(), "dev-auth UUID 应与服务端 devUuid 一致");
            alice.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            admin.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            Await.until("两人互相可见", 5000, () -> snap(alice).members().size() == 2 && snap(admin).members().size() == 2);
            String aliceUuid = alice.selfUuid();
            String adminUuid = admin.selfUuid();

            assertFalse(canControl(snap(alice), aliceUuid), "普通成员不能控播官方频道");
            assertTrue(canControl(snap(admin), adminUuid), "管理员可控播");
            assertEquals("PERMISSION_DENIED", errorCode(alice.skip()));
            assertEquals("PERMISSION_DENIED", errorCode(alice.pause()));
            assertEquals("PERMISSION_DENIED", errorCode(alice.updateRoomSettings("篡改名", null, null)));

            // 兜底曲目（点歌人 system:idle）：普通成员不能移除，管理员可以。
            QueueItem idle = snap(alice).currentItem();
            assertTrue(idle.isIdle());
            assertFalse(canRemove(snap(alice), idle, aliceUuid));
            assertTrue(canRemove(snap(admin), idle, adminUuid));
            assertEquals("PERMISSION_DENIED", errorCode(alice.removeFromQueue(idle.itemId())));

            // 官方频道设置约束：不可改成非公开，不可开放成员控播。
            assertEquals("PERMISSION_DENIED", errorCode(admin.updateRoomSettings(null, "FRIENDS", null)));
            assertEquals("INVALID_PAYLOAD", errorCode(admin.updateRoomSettings(null, null, RoomPermissions.Patch.control(true))));
            admin.updateRoomSettings("新电台名", null, null).get(5, TimeUnit.SECONDS);
            Await.until("改名广播给所有人", 5000, () -> "新电台名".equals(snap(alice).name()));

            // 管理员暂停 / 播放 / 切歌（切歌 → 兜底歌单下一首）。
            long v0 = snap(admin).timeline().stateVersion();
            admin.pause().get(5, TimeUnit.SECONDS);
            Await.until("全员看到暂停", 5000, () -> snap(alice).timeline().status() == PlaybackStatus.PAUSED);
            admin.play().get(5, TimeUnit.SECONDS);
            Await.until("全员看到恢复", 5000, () -> snap(alice).timeline().status() == PlaybackStatus.PLAYING);
            admin.skip().get(5, TimeUnit.SECONDS);
            Await.until("切到兜底第二首", 5000, () -> "idle1".equals(currentTrackId(alice)));
            assertTrue(snap(alice).currentItem().isIdle());
            assertTrue(snap(alice).timeline().stateVersion() > v0);
        }
    }

    // ======================= 个人待播上限 =======================

    @Test
    void channelMemberQueueLimitSingleBatchRemoveAndAdminExemption() throws Exception {
        try (ServerProcess server = startServer();
             YuiSyncClient admin = client(server, ADMIN);
             YuiSyncClient alice = client(server, "Alice");
             YuiSyncClient bob = client(server, "Bob")) {
            alice.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            bob.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            admin.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            assertEquals(CHANNEL_LIMIT, snap(alice).maxQueuePerMember());
            assertEquals("idle0", currentTrackId(alice));
            String aliceUuid = alice.selfUuid();

            // 单曲：上限 2，第 3 首被拒；兜底曲目占着当前位置，不占额度。
            List<TrackRef> a = tracks("a", 3);
            alice.addTrack(a.get(0)).get(5, TimeUnit.SECONDS);
            alice.addTrack(a.get(1)).get(5, TimeUnit.SECONDS);
            var failure = assertThrows(ExecutionException.class, () -> alice.addTrack(a.get(2)).get(5, TimeUnit.SECONDS));
            SyncException limit = assertInstanceOf(SyncException.class, failure.getCause());
            assertEquals("MEMBER_QUEUE_LIMIT", limit.code());
            assertEquals(CHANNEL_LIMIT, limit.limit());
            assertEquals(Messages.memberQueueLimit(CHANNEL_LIMIT), SyncException.describe(failure));
            // 批量：已到上限整批被拒（不是部分成功）。
            assertEquals("MEMBER_QUEUE_LIMIT", errorCode(alice.addTracks(tracks("a2-", 4))));

            // Bob 批量 5 首：只收 2 首，原因是个人上限而不是队列已满。
            BatchAddResult r = bob.addTracks(tracks("b", 5)).get(5, TimeUnit.SECONDS);
            assertEquals(2, r.addedCount());
            assertEquals(3, r.skippedCount());
            assertEquals("MEMBER_QUEUE_LIMIT", r.limitReason());
            assertEquals(CHANNEL_LIMIT, r.memberLimit());
            // 玩家文案：个人上限提示（Messages 统一出口）。
            assertEquals(Messages.BATCH_QUEUED_MEMBER_LIMIT.formatted(2, CHANNEL_LIMIT, 3), Messages.batchQueued(r));

            Await.until("队列 4 首同步", 5000, () -> snap(bob).queue().size() == 4 && snap(alice).queue().size() == 4);
            RoomSnapshot s = snap(bob);
            assertEquals(List.of("a0", "a1", "b0", "b1"), s.queue().stream().map(q -> q.track().trackId()).toList());
            assertTrue(s.queue().stream().noneMatch(QueueItem::isIdle));

            // 撤回自己的待播；不能动别人的；管理员可删任意待播。
            QueueItem aliceFirst = s.queue().get(0);
            QueueItem bobFirst = s.queue().get(2);
            assertTrue(canRemove(s, aliceFirst, aliceUuid));
            assertFalse(canRemove(s, bobFirst, aliceUuid));
            assertTrue(canRemove(snap(admin), bobFirst, admin.selfUuid()));
            assertEquals("PERMISSION_DENIED", errorCode(alice.removeFromQueue(bobFirst.itemId())));
            alice.removeFromQueue(aliceFirst.itemId()).get(5, TimeUnit.SECONDS);
            Await.until("撤回后队列 3 首", 5000, () -> snap(bob).queue().size() == 3);
            // 额度释放后又能点一首。
            alice.addTrack(a.get(2)).get(5, TimeUnit.SECONDS);
            assertEquals("MEMBER_QUEUE_LIMIT", errorCode(alice.addTrack(tracks("a9-", 1).get(0))));
            admin.removeFromQueue(bobFirst.itemId()).get(5, TimeUnit.SECONDS);
            Await.until("管理员删除生效", 5000, () -> snap(alice).queue().stream().noneMatch(q -> q.itemId().equals(bobFirst.itemId())));

            // 管理员不受个人上限约束，也没有 limitReason。
            BatchAddResult adminBatch = admin.addTracks(tracks("m", 6)).get(5, TimeUnit.SECONDS);
            assertEquals(6, adminBatch.addedCount());
            assertEquals(0, adminBatch.skippedCount());
            assertNull(adminBatch.limitReason());
        }
    }

    // ======================= 投票切歌（官方频道） =======================

    @Test
    void voteSkipLifecycleOnOfficialChannel() throws Exception {
        try (ServerProcess server = startServer();
             YuiSyncClient alice = client(server, "Alice");
             YuiSyncClient bob = client(server, "Bob");
             YuiSyncClient carol = client(server, "Carol")) {
            alice.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            bob.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            carol.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            Await.until("三人互见", 5000, () -> snap(alice).members().size() == 3 && snap(carol).members().size() == 3);
            assertEquals("idle0", currentTrackId(carol));
            String firstItemId = snap(alice).currentItem().itemId();

            // 1) 首票：3 人 × 0.5 → 需要 2 票；全员快照同步看到进度。
            var first = alice.voteSkip().get(5, TimeUnit.SECONDS);
            assertEquals(new VoteSkipResult(true, false, false, 1, 2), first);
            assertEquals(Messages.Room.VOTE_SKIP_CAST.formatted(1, 2), Messages.voteSkipResult(first));
            Await.until("全员看到 1/2 票", 5000, () -> snap(carol).voteSkip() != null && snap(bob).voteSkip() != null);
            var vote = snap(carol).voteSkip();
            assertEquals(firstItemId, vote.itemId());
            assertEquals(2, vote.required());
            assertEquals(List.of(alice.selfUuid()), vote.voters());
            assertEquals("idle0", currentTrackId(carol), "票数不够不切歌");

            // 2) 重复投票幂等：不报错、不多算票。
            var duplicate = alice.voteSkip().get(5, TimeUnit.SECONDS);
            assertEquals(new VoteSkipResult(true, true, false, 1, 2), duplicate);
            assertEquals(Messages.Room.VOTE_SKIP_ALREADY.formatted(1, 2), Messages.voteSkipResult(duplicate));
            assertEquals(1, snap(carol).voteSkip().voters().size());

            // 3) 第二票达标 → 立即切到兜底第二首，投票清零。
            var passed = bob.voteSkip().get(5, TimeUnit.SECONDS);
            assertEquals(new VoteSkipResult(true, false, true, 2, 2), passed);
            assertEquals(Messages.Room.VOTE_SKIP_PASSED, Messages.voteSkipResult(passed));
            Await.until("全员切到 idle1", 5000, () -> "idle1".equals(currentTrackId(alice))
                    && "idle1".equals(currentTrackId(bob)) && "idle1".equals(currentTrackId(carol)));
            Await.until("投票清零", 5000, () -> snap(alice).voteSkip() == null && snap(carol).voteSkip() == null);
            assertTrue(snap(carol).currentItem().isIdle());

            // 4) 窗口到期（3s）未达标 → 投票清零，曲目不变。
            carol.voteSkip().get(5, TimeUnit.SECONDS);
            Await.until("Carol 的票出现", 5000, () -> snap(alice).voteSkip() != null);
            Await.until("窗口到期后清零", 8000, () -> snap(alice).voteSkip() == null && snap(bob).voteSkip() == null);
            assertEquals("idle1", currentTrackId(alice));

            // 5) 投票人离开：required 按在线人数重算，剩余票数达标自动通过（3 人→2 人 需 1 票）。
            alice.voteSkip().get(5, TimeUnit.SECONDS);
            Await.until("Alice 的票出现", 5000, () -> snap(bob).voteSkip() != null);
            carol.leaveRoom().get(5, TimeUnit.SECONDS);
            Await.until("成员离开后阈值重算并自动通过 → idle2", 5000, () -> "idle2".equals(currentTrackId(alice))
                    && "idle2".equals(currentTrackId(bob)));
            Await.until("通过后投票清零", 5000, () -> snap(alice).voteSkip() == null);
        }
    }

    @Test
    void voteSkipSwitchesFromIdleToPlayerQueueFirst() throws Exception {
        try (ServerProcess server = startServer();
             YuiSyncClient alice = client(server, "Alice");
             YuiSyncClient bob = client(server, "Bob")) {
            alice.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            bob.joinRoom(CHANNEL_CODE).get(5, TimeUnit.SECONDS);
            bob.addTrack(tracks("q", 1).get(0)).get(5, TimeUnit.SECONDS);
            Await.until("队列同步", 5000, () -> snap(alice).queue().size() == 1);

            // 2 人 × 0.5 → 1 票即过：玩家点的歌优先于兜底歌单。
            alice.voteSkip().get(5, TimeUnit.SECONDS);
            Await.until("切到玩家点的歌", 5000, () -> "q0".equals(currentTrackId(bob)));
            assertFalse(snap(bob).currentItem().isIdle());
            assertTrue(snap(bob).queue().isEmpty());
            Lobby lobby = alice.social().lobby().get(5, TimeUnit.SECONDS);
            assertFalse(officialSummary(lobby).idlePlaying(), "播玩家点歌时 idlePlaying=false");
        }
    }

    // ======================= 普通 PUBLIC / FRIENDS 房 =======================

    @Test
    void ordinaryPublicRoomHasMemberLimitHostExemptionVoteSkipAndFriendsHasNone() throws Exception {
        try (ServerProcess server = startServer();
             YuiSyncClient host = client(server, "Host");
             YuiSyncClient guest = client(server, "Guest")) {
            RoomSnapshot created = host.createRoom("普通公开房", "PUBLIC").get(5, TimeUnit.SECONDS);
            assertFalse(created.isOfficial());
            assertEquals(PUBLIC_LIMIT, created.maxQueuePerMember());
            assertNull(created.voteSkip());
            // 没有正在播放的歌曲：投票被拒。
            assertEquals("NOTHING_TO_PLAY", errorCode(host.voteSkip()));

            RoomSnapshot joined = guest.joinRoom(created.roomCode()).get(5, TimeUnit.SECONDS);
            assertFalse(joined.isOfficial());
            assertEquals(PUBLIC_LIMIT, joined.maxQueuePerMember());
            String hostUuid = host.selfUuid();
            String guestUuid = guest.selfUuid();
            assertTrue(canControl(snap(host), hostUuid));
            assertFalse(canControl(snap(guest), guestUuid));

            // 空闲房间整批：第一首直接起播不占额度 → 5 首收 4 首（1 播放 + 3 待播），因个人上限跳过 1 首。
            BatchAddResult r = guest.addTracks(tracks("g", 5)).get(5, TimeUnit.SECONDS);
            assertEquals(PUBLIC_LIMIT + 1, r.addedCount());
            assertEquals(1, r.skippedCount());
            assertEquals("MEMBER_QUEUE_LIMIT", r.limitReason());
            assertEquals(PUBLIC_LIMIT, r.memberLimit());
            Await.until("队列同步", 5000, () -> snap(host).queue().size() == PUBLIC_LIMIT);
            assertEquals("g0", currentTrackId(host));
            assertEquals("MEMBER_QUEUE_LIMIT", errorCode(guest.addTrack(tracks("g9-", 1).get(0))));

            // 房主不受上限：再塞 5 首无 limitReason。
            BatchAddResult hostBatch = host.addTracks(tracks("h", 5)).get(5, TimeUnit.SECONDS);
            assertEquals(5, hostBatch.addedCount());
            assertNull(hostBatch.limitReason());

            // 普通公开房的投票切歌：2 人 → 1 票通过，切到下一首待播。
            String before = snap(guest).currentItem().itemId();
            guest.voteSkip().get(5, TimeUnit.SECONDS);
            Await.until("投票通过切歌", 5000, () -> !before.equals(snap(host).currentItem().itemId())
                    && "g1".equals(currentTrackId(guest)));

            // Guest 此时待播 3 首（g2、g3 + 新点一首）已到上限。
            guest.addTrack(tracks("g10-", 1).get(0)).get(5, TimeUnit.SECONDS);
            assertEquals("MEMBER_QUEUE_LIMIT", errorCode(guest.addTrack(tracks("g11-", 1).get(0))));

            // 房主把房间改成 FRIENDS：个人上限取消（maxQueuePerMember → 0），Guest 可以继续点歌。
            host.updateRoomSettings(null, "FRIENDS", null).get(5, TimeUnit.SECONDS);
            Await.until("上限随可见性取消", 5000, () -> snap(guest).maxQueuePerMember() == 0 && snap(host).maxQueuePerMember() == 0);
            guest.addTrack(tracks("g11-", 1).get(0)).get(5, TimeUnit.SECONDS);
        }
    }
}
