package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.model.RoomPermissions;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
import cn.zenoxs.yuisync.core.ui.RoomView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 房间设置区联调（真实服务端）：快照带可见性与权限；房主切换「成员可点歌 / 成员可控播 / 可见性」后全员快照同步，
 * 界面权限（置灰）随之变化；非房主修改被拒绝。
 */
@Timeout(60)
class RoomSettingsSyncTest {
    @TempDir
    Path tmp;

    private YuiSyncClient client(ServerProcess s, String name) {
        List<String> notices = new CopyOnWriteArrayList<>();
        return YuiSyncClient.builder().httpUrl(s.httpUrl()).username(name).joinHook(MojangJoinHook.DEV_SKIP)
                .audioOutput(MockAudioOutput::new).cacheDir(tmp.resolve(name)).notices(notices::add).build();
    }

    @Test
    void hostTogglesPermissionsAndVisibilityForEveryone() throws Exception {
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient host = client(server, "Host");
             YuiSyncClient guest = client(server, "Guest")) {
            host.connect().get(15, TimeUnit.SECONDS);
            guest.connect().get(15, TimeUnit.SECONDS);
            RoomSnapshot created = host.createRoom("设置测试", "PUBLIC").get(5, TimeUnit.SECONDS);
            assertEquals("PUBLIC", created.visibility());
            assertEquals(RoomPermissions.DEFAULT, created.permissions());
            RoomSnapshot joined = guest.joinRoom(created.roomCode()).get(5, TimeUnit.SECONDS);
            assertEquals("PUBLIC", joined.visibility());

            String guestUuid = guest.selfUuid();
            assertTrue(RoomView.isHost(host.rooms().snapshot(), host.selfUuid()));
            assertFalse(RoomView.canControl(guest.rooms().snapshot(), guestUuid), "默认成员不可控播（播控置灰）");
            assertTrue(RoomView.canQueue(guest.rooms().snapshot(), guestUuid));

            // 权限按字段打补丁：连续两次只改各自字段，后一次不会用旧快照把前一次覆盖回去。
            host.updateRoomSettings(null, null, RoomPermissions.Patch.queue(false)).get(5, TimeUnit.SECONDS);
            host.updateRoomSettings(null, "FRIENDS", RoomPermissions.Patch.control(true)).get(5, TimeUnit.SECONDS);
            Await.until("成员收到设置更新", 5000, () -> "FRIENDS".equals(guest.rooms().snapshot().visibility())
                    && guest.rooms().snapshot().permissions().membersCanControl());
            Await.until("房主自己的快照也更新", 5000, () -> "FRIENDS".equals(host.rooms().snapshot().visibility()));
            assertTrue(RoomView.canControl(guest.rooms().snapshot(), guestUuid));
            assertFalse(RoomView.canQueue(guest.rooms().snapshot(), guestUuid));
            assertEquals("好友可见", RoomView.visibilityTag(guest.rooms().snapshot().visibility()));

            ExecutionException denied = assertThrows(ExecutionException.class,
                    () -> guest.updateRoomSettings(null, "PUBLIC", null).get(5, TimeUnit.SECONDS));
            SyncException se = assertInstanceOf(SyncException.class, denied.getCause());
            assertEquals("PERMISSION_DENIED", se.code());

            guest.leaveRoom().get(5, TimeUnit.SECONDS);
            assertFalse(guest.rooms().inOnlineRoom());
            ExecutionException local = assertThrows(ExecutionException.class,
                    () -> guest.updateRoomSettings(null, "PUBLIC", null).get(5, TimeUnit.SECONDS));
            SyncException notInRoom = assertInstanceOf(SyncException.class, local.getCause(), "私人房间没有在线设置");
            assertEquals("NOT_IN_ROOM", notInRoom.code());
        }
    }

    /** 「保存并重连」到同一同步服：服务端仍在宽限期内并恢复了房间，客户端应跟随回到该房间，而不是停在私人房间当幽灵成员。 */
    @Test
    void reconnectingToSameServerFollowsResumedRoom() throws Exception {
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient host = client(server, "Rejoin");
             YuiSyncClient guest = client(server, "Stay")) {
            host.connect().get(15, TimeUnit.SECONDS);
            guest.connect().get(15, TimeUnit.SECONDS);
            RoomSnapshot room = host.createRoom("重连测试", "PUBLIC").get(5, TimeUnit.SECONDS);
            guest.joinRoom(room.roomCode()).get(5, TimeUnit.SECONDS);
            host.connect(server.httpUrl(), MojangJoinHook.DEV_SKIP).get(15, TimeUnit.SECONDS);
            Await.until("重连后回到原房间", 10_000, () -> host.rooms().inOnlineRoom()
                    && room.roomId().equals(host.rooms().snapshot().roomId()));
            assertEquals(2, host.rooms().snapshot().members().size());
        }
    }

    /** 私人房间正在放歌时升级为在线房间：同一首歌无缝续播、引擎状态不变，也要主动上报「同步中」而不是停在「缓冲中」。 */
    @Test
    void upgradedPrivateRoomReportsReadyWithoutTrackChange() throws Exception {
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient host = client(server, "Solo")) {
            host.connect().get(15, TimeUnit.SECONDS);
            host.addTestTrack("tone-a").get(5, TimeUnit.SECONDS);
            Await.until("私人房间开始播放", 10_000,
                    () -> host.engine().state() == cn.zenoxs.yuisync.core.audio.PlaybackState.PLAYING);
            RoomSnapshot online = host.createRoom(null, "FRIENDS").get(5, TimeUnit.SECONDS);
            assertEquals("tone-a", online.currentItem().track().trackId(), "携带当前曲目升级");
            Await.until("房主状态变为同步中", 5000, () -> host.rooms().snapshot().members().stream()
                    .anyMatch(m -> m.host() && "同步中".equals(RoomView.memberStatus(m))));
        }
    }
}
