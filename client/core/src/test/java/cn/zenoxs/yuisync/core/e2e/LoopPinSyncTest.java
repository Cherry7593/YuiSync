package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.AudioStreamDecoder;
import cn.zenoxs.yuisync.core.audio.MemoryPcmSource;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.audio.MusicSourceProvider;
import cn.zenoxs.yuisync.core.audio.PlaybackState;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.Protocol;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import cn.zenoxs.yuisync.core.ui.RoomView;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 单曲循环与置顶联调（真实服务端）：同步、重播、权限提示与旧同步服兼容。 */
@Timeout(90)
class LoopPinSyncTest {
    @TempDir
    Path tmp;

    /** 统计打开次数，用来确认开关循环不会重新加载音频。 */
    private static final class CountingSource implements MusicSourceProvider {
        private final MemoryPcmSource inner = MemoryPcmSource.playable();
        final AtomicInteger opens = new AtomicInteger();

        @Override
        public boolean supports(TrackRef track) {
            return true;
        }

        @Override
        public AudioStreamDecoder open(TrackRef track, long startMs) throws IOException, InterruptedException {
            opens.incrementAndGet();
            return inner.open(track, startMs);
        }
    }

    private YuiSyncClient client(ServerProcess s, String name, MusicSourceProvider source) throws Exception {
        YuiSyncClient c = YuiSyncClient.builder().httpUrl(s.httpUrl()).username(name).joinHook(MojangJoinHook.DEV_SKIP)
                .musicSource("fixture", source).audioOutput(MockAudioOutput::new).cacheDir(tmp.resolve(name)).build();
        c.connect().get(15, TimeUnit.SECONDS);
        return c;
    }

    private static TrackRef t(String id, long ms) {
        return new TrackRef("test", id, id, List.of("YuiSync"), ms);
    }

    private static RoomSnapshot snap(YuiSyncClient c) {
        return c.rooms().snapshot();
    }

    private static CompletableFuture<Void> loop(YuiSyncClient c, boolean on) {
        RoomSnapshot s = snap(c);
        return c.setSingleLoop(on, s.roomId(), s.currentItem().itemId());
    }

    private static CompletableFuture<Void> pin(YuiSyncClient c, int index) {
        RoomSnapshot s = snap(c);
        return c.pinInQueue(s.queue().get(index).itemId(), s.roomId());
    }

    private static SyncException error(CompletableFuture<?> f) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        return assertInstanceOf(SyncException.class, e.getCause());
    }

    @Test
    void loopReplaysForEveryoneWithoutReloadingOnToggleAndPinSyncs() throws Exception {
        CountingSource source = new CountingSource();
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient host = client(server, "LoopHost", MemoryPcmSource.playable());
             YuiSyncClient guest = client(server, "LoopGuest", source)) {
            RoomSnapshot room = host.createRoom("循环", "PUBLIC").get(5, TimeUnit.SECONDS);
            guest.joinRoom(room.roomCode()).get(5, TimeUnit.SECONDS);
            host.addTracks(List.of(t("a", 4000), t("b", 60_000), t("c", 60_000), t("d", 60_000))).get(5, TimeUnit.SECONDS);
            Await.until("成员开始播放", 5000, () -> guest.engine().state() == PlaybackState.PLAYING);
            int opened = source.opens.get();
            String itemId = snap(guest).currentItem().itemId();

            loop(host, true).get(5, TimeUnit.SECONDS);
            Await.until("循环状态同步给成员", 3000, () -> snap(guest).timeline().singleLoop());
            assertEquals(Messages.Room.LOOP_ON, RoomView.loopLabel(snap(guest)));
            long on = snap(guest).timeline().stateVersion();
            pin(host, 2).get(5, TimeUnit.SECONDS);
            Await.until("置顶同步给成员", 3000, () -> "d".equals(snap(guest).queue().get(0).track().trackId()));
            assertEquals(List.of("d", "b", "c"), snap(guest).queue().stream().map(q -> q.track().trackId()).toList());
            assertEquals(on, snap(guest).timeline().stateVersion(), "置顶不影响时间轴");
            assertEquals(opened, source.opens.get(), "开关循环与置顶都不重新加载音频");

            Await.until("自然播完重播", 8000, () -> snap(guest).timeline().stateVersion() > on);
            assertEquals(itemId, snap(guest).currentItem().itemId());
            assertTrue(snap(guest).timeline().singleLoop());
            Await.until("成员音频从头重播", 5000, () -> guest.engine().state() == PlaybackState.PLAYING
                    && source.opens.get() > opened && guest.engine().positionMs() < 3000);

            host.skip().get(5, TimeUnit.SECONDS);
            Await.until("切歌播放置顶曲目", 5000, () -> "d".equals(snap(guest).currentItem().track().trackId()));
            assertFalse(snap(guest).timeline().singleLoop(), "手动切歌自动关闭循环");
            assertEquals(Messages.Room.LOOP_OFF, RoomView.loopLabel(snap(guest)));
        }
    }

    @Test
    void onlyHostMayLoopAndPinAndLocalLoopSurvivesUpgrade() throws Exception {
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient host = client(server, "PermHost", MemoryPcmSource.playable());
             YuiSyncClient guest = client(server, "PermGuest", MemoryPcmSource.playable())) {
            // 私人房间：自己即房主；升级为在线房间时循环一并携带。
            host.addTracks(List.of(t("a", 60_000), t("b", 60_000), t("c", 60_000))).get(5, TimeUnit.SECONDS);
            Await.until("本地起播", 3000, () -> snap(host).currentItem() != null && snap(host).queue().size() == 2);
            assertNull(RoomView.loopPinDenied(snap(host), null));
            loop(host, true).get(5, TimeUnit.SECONDS);
            pin(host, 1).get(5, TimeUnit.SECONDS);
            Await.until("本地生效", 3000, () -> snap(host).timeline().singleLoop()
                    && "c".equals(snap(host).queue().get(0).track().trackId()));
            RoomSnapshot room = host.createRoom("权限", "PUBLIC").get(5, TimeUnit.SECONDS);
            assertTrue(room.timeline().singleLoop());

            guest.joinRoom(room.roomCode()).get(5, TimeUnit.SECONDS);
            host.updateRoomSettings(null, null, RoomPermissions.Patch.control(true)).get(5, TimeUnit.SECONDS);
            Await.until("成员可控播", 3000, () -> snap(guest).canControl(guest.selfUuid()));
            assertNull(RoomView.loopPinDenied(snap(host), host.selfUuid()));
            assertEquals(Messages.Room.LOOP_PIN_HOST_ONLY, RoomView.loopPinDenied(snap(guest), guest.selfUuid()));
            for (SyncException e : List.of(error(loop(guest, false)), error(pin(guest, 1)))) {
                assertEquals("PERMISSION_DENIED", e.code());
                assertEquals(Messages.Room.LOOP_PIN_HOST_ONLY, e.getMessage());
            }
        }
    }

    @Test
    void detachKeepsElapsedPlaybackQueueAndLoop() throws Exception {
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient host = client(server, "Detach", MemoryPcmSource.playable())) {
            host.createRoom("断开", "PUBLIC").get(5, TimeUnit.SECONDS);
            host.addTracks(List.of(t("a", 60_000), t("b", 60_000))).get(5, TimeUnit.SECONDS);
            Await.until("起播", 3000, () -> snap(host).currentItem() != null);
            loop(host, true).get(5, TimeUnit.SECONDS);
            Await.until("播放已超过锚点", 3000, () -> host.rooms().expectedPositionMs() >= 350);
            host.disconnect();
            Await.until("降级到本地", 3000, () -> snap(host).local() && snap(host).currentItem() != null);
            assertTrue(snap(host).timeline().anchorPositionMs() >= 300, "不能退回起播锚点");
            assertTrue(snap(host).timeline().singleLoop());
            assertEquals("b", snap(host).queue().getFirst().track().trackId());
        }
    }

    private record EntryAndNext(CompletableFuture<RoomSnapshot> entry, CompletableFuture<Void> next) {}

    @Test
    void pendingEntryAndImmediateLeaveClearTheOriginalLocalRoomExactlyOnce() throws Exception {
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient guest = client(server, "Leaving", MemoryPcmSource.playable())) {
            var events = new CopyOnWriteArrayList<String>();
            guest.rooms().addSnapshotListener(s -> events.add(s == null ? "left" :
                    s.currentItem() == null ? "idle" : s.currentItem().track().trackId()));
            for (int mode = 0; mode < 4; mode++) {
                guest.addTracks(List.of(t("old", 60_000), t("queued", 60_000))).get(5, TimeUnit.SECONDS);
                Await.until("私人队列已就绪", 3000, () -> snap(guest).queue().size() == 1 && events.contains("old"));
                events.clear();
                int action = mode;
                // 在同步线程同一回调中入队，消除回环响应先于 leave 的调度偶然性。
                var pair = guest.connection().request(Protocol.LOBBY_SNAPSHOT, new JsonObject(), ignored -> {
                    var entry = switch (action) {
                        case 0 -> guest.createRoom("无效", "PRIVATE");
                        case 1 -> guest.joinRoom("MISSING");
                        case 2 -> guest.joinRoomById("missing-id");
                        default -> guest.createRoom("成功");
                    };
                    var leave = guest.leaveRoom();
                    guest.addTrack(t("new", 60_000));
                    return new EntryAndNext(entry, leave);
                }).get(5, TimeUnit.SECONDS);
                if (mode == 3) pair.entry().get(5, TimeUnit.SECONDS);
                else assertEquals(mode == 0 ? "INVALID_PAYLOAD" : "ROOM_NOT_FOUND", error(pair.entry()).code());
                pair.next().get(5, TimeUnit.SECONDS);
                assertEquals(List.of("left", "idle", "new"), events);
                assertTrue(snap(guest).local());
                assertNull(guest.onlineTransport().snapshot());
                assertEquals(snap(guest), guest.rooms().activeTransport().snapshot());
                assertTrue(snap(guest).queue().isEmpty());
                guest.leaveRoom().get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void fallbackDoesNotRejoinAfterLeaveOrReplaceANewerEntry() throws Exception {
        var channel = Map.of("YUISYNC_CHANNEL_ENABLED", "true", "YUISYNC_CHANNEL_ID", "radio",
                "YUISYNC_CHANNEL_CODE", "SERVER");
        try (ServerProcess server = ServerProcess.start(channel, List.of());
             YuiSyncClient guest = client(server, "Fallback", MemoryPcmSource.playable())) {
            for (boolean codeFirst : List.of(true, false)) {
                String id = codeFirst ? "radio" : "unknown-id";
                String code = codeFirst ? "radio" : "SERVER";
                // 两次请求先后入队后才允许读取响应，稳定覆盖首次 ROOM_NOT_FOUND 迟到。
                var pair = guest.connection().request(Protocol.LOBBY_SNAPSHOT, new JsonObject(), ignored -> {
                    var entry = guest.joinRoomWithFallback(id, code, codeFirst);
                    return new EntryAndNext(entry, guest.leaveRoom());
                }).get(5, TimeUnit.SECONDS);
                pair.next().get(5, TimeUnit.SECONDS);
                assertEquals("STALE_STATE", error(pair.entry()).code());
                assertNull(guest.social().lobby().get(5, TimeUnit.SECONDS).currentRoomId());
                assertTrue(snap(guest).local());

                // 没有更晚的操作时，两种方向的正常回退都必须保留。
                assertEquals("radio", guest.joinRoomWithFallback(id, code, codeFirst).get(5, TimeUnit.SECONDS).roomId());
                guest.leaveRoom().get(5, TimeUnit.SECONDS);
            }
            var old = guest.connection().request(Protocol.LOBBY_SNAPSHOT, new JsonObject(), ignored -> {
                var entry = guest.joinRoomWithFallback("radio", "radio", true);
                return new EntryAndNext(entry, guest.createRoom("新房").thenApply(s -> null));
            }).get(5, TimeUnit.SECONDS);
            old.next().get(5, TimeUnit.SECONDS);
            assertEquals("STALE_STATE", error(old.entry()).code());
            assertEquals("新房", snap(guest).name());
            assertEquals(snap(guest).roomId(), guest.social().lobby().get(5, TimeUnit.SECONDS).currentRoomId());
            guest.leaveRoom().get(5, TimeUnit.SECONDS);

            assertEquals("INVALID_PAYLOAD", error(guest.joinRoomWithFallback("radio", "x".repeat(17), true)).code());
            var detached = guest.connection().request(Protocol.LOBBY_SNAPSHOT, new JsonObject(), ignored -> {
                var entry = guest.joinRoomWithFallback("radio", "radio", true);
                guest.rooms().detachOnline(false);
                return entry;
            }).get(5, TimeUnit.SECONDS);
            assertEquals("STALE_STATE", error(detached).code());
            assertNull(guest.social().lobby().get(5, TimeUnit.SECONDS).currentRoomId());
        }
    }

    @Test
    void immediateLeaveQueuesBehindCreateAndJoinByCode() throws Exception {
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient host = client(server, "Owner", MemoryPcmSource.playable());
             YuiSyncClient guest = client(server, "Visitor", MemoryPcmSource.playable())) {
            var room = host.createRoom("一起听", "PUBLIC").get(5, TimeUnit.SECONDS);
            var create = guest.createRoom("临时房");
            guest.leaveRoom().get(5, TimeUnit.SECONDS);
            create.get(5, TimeUnit.SECONDS);
            assertTrue(snap(guest).local());
            assertNull(guest.onlineTransport().snapshot());
            var join = guest.joinRoom(room.roomCode());
            guest.leaveRoom().get(5, TimeUnit.SECONDS);
            join.get(5, TimeUnit.SECONDS);
            assertTrue(snap(guest).local());
            assertNull(guest.onlineTransport().snapshot());
            Await.until("服务端也已离房", 3000, () -> snap(host).members().size() == 1);
        }
    }

    @Test
    void officialChannelAllowsAdminOnly() throws Exception {
        try (ServerProcess server = ServerProcess.start(Map.of("YUISYNC_CHANNEL_ENABLED", "true",
                     "YUISYNC_ADMIN_UUIDS", ServerProcess.devUuid("LoopAdmin")));
             YuiSyncClient admin = client(server, "LoopAdmin", MemoryPcmSource.playable());
             YuiSyncClient member = client(server, "LoopMember", MemoryPcmSource.playable())) {
            admin.joinRoom("SERVER").get(5, TimeUnit.SECONDS);
            member.joinRoom("SERVER").get(5, TimeUnit.SECONDS);
            admin.addTracks(List.of(t("a", 60_000), t("b", 60_000), t("c", 60_000))).get(5, TimeUnit.SECONDS);
            Await.until("队列同步", 3000, () -> snap(member).queue().size() == 2 && snap(admin).queue().size() == 2);
            assertEquals(Messages.Room.LOOP_PIN_ADMIN_ONLY, RoomView.loopPinDenied(snap(member), member.selfUuid()));
            assertNull(RoomView.loopPinDenied(snap(admin), admin.selfUuid()));
            for (SyncException e : List.of(error(loop(member, true)), error(pin(member, 1)))) {
                assertEquals("PERMISSION_DENIED", e.code());
                assertEquals(Messages.Room.LOOP_PIN_ADMIN_ONLY, e.getMessage());
            }
            loop(admin, true).get(5, TimeUnit.SECONDS);
            pin(admin, 1).get(5, TimeUnit.SECONDS);
            Await.until("管理员操作同步", 3000, () -> snap(member).timeline().singleLoop()
                    && "c".equals(snap(member).queue().get(0).track().trackId()));
        }
    }

    @Test
    void legacyServerReportsUnsupportedAndKeepsRoomUsable() throws Exception {
        Path dist = ServerProcess.distDir();
        Path patch = tmp.resolve("legacy-loop.mjs");
        Files.writeString(patch, String.join("\n",
                "import { RoomManager } from '" + dist.resolve("room/room-manager.js").toUri() + "';",
                "import { ProtocolError } from '" + dist.resolve("protocol.js").toUri() + "';",
                "for (const m of ['setLoop', 'queuePin']) RoomManager.prototype[m] = function () {",
                "  throw new ProtocolError('UNKNOWN_OP', '未知操作');",
                "};", ""));
        try (ServerProcess server = ServerProcess.start(Map.of(), List.of("--import", patch.toUri().toString()));
             YuiSyncClient host = client(server, "OldHost", MemoryPcmSource.playable())) {
            host.createRoom("旧服", "PUBLIC").get(5, TimeUnit.SECONDS);
            host.addTracks(List.of(t("a", 60_000), t("b", 60_000), t("c", 60_000))).get(5, TimeUnit.SECONDS);
            Await.until("队列同步", 3000, () -> snap(host).queue().size() == 2);
            for (CompletableFuture<Void> f : List.of(loop(host, true), pin(host, 1))) {
                assertEquals(Messages.Room.LOOP_PIN_UNSUPPORTED, SyncException.describe(error(f)));
            }
            host.skip().get(5, TimeUnit.SECONDS);
            Await.until("其他操作照常", 3000, () -> "b".equals(snap(host).currentItem().track().trackId()));
        }
    }
}
