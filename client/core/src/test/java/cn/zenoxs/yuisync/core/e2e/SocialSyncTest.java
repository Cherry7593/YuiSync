package cn.zenoxs.yuisync.core.e2e;

import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.audio.MockAudioOutput;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.sync.social.SocialListener;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendList;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendRequestResult;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.FriendView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.InviteResult;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.InviteView;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Lobby;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.Privacy;
import cn.zenoxs.yuisync.core.sync.social.SocialModels.RequestView;
import cn.zenoxs.yuisync.core.testutil.Await;
import cn.zenoxs.yuisync.core.testutil.ServerProcess;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端 ↔ 真实阶段四 B 服务端社交联调：加好友（申请 / 同意 / 推送）、在线与「正在听」推送、
 * FRIENDS 房间访问控制、房间邀请与凭邀请入房、隐私、删除好友、下线推送。
 */
@Timeout(120)
class SocialSyncTest {
    @TempDir
    Path tmp;

    private static final class Recorder implements SocialListener {
        final List<RequestView> requests = new CopyOnWriteArrayList<>();
        final List<FriendView> updated = new CopyOnWriteArrayList<>();
        final List<FriendView> presence = new CopyOnWriteArrayList<>();
        final List<String> removed = new CopyOnWriteArrayList<>();
        final List<InviteView> invites = new CopyOnWriteArrayList<>();

        @Override
        public void onFriendRequestReceived(RequestView r) {
            requests.add(r);
        }

        @Override
        public void onFriendUpdated(FriendView f) {
            updated.add(f);
        }

        @Override
        public void onFriendPresence(FriendView f) {
            presence.add(f);
        }

        @Override
        public void onFriendRemoved(String uuid) {
            removed.add(uuid);
        }

        @Override
        public void onInviteReceived(InviteView i) {
            invites.add(i);
        }
    }

    private YuiSyncClient client(ServerProcess s, String name, List<String> notices) {
        return YuiSyncClient.builder().httpUrl(s.httpUrl()).username(name).joinHook(MojangJoinHook.DEV_SKIP)
                .audioOutput(MockAudioOutput::new).cacheDir(tmp.resolve(name)).notices(notices::add).build();
    }

    private static String code(ExecutionException e) {
        return e.getCause() instanceof SyncException se ? se.code() : String.valueOf(e.getCause());
    }

    @Test
    void friendsPresenceInvitesAndFriendsOnlyRooms() throws Exception {
        List<String> na = new CopyOnWriteArrayList<>();
        List<String> nb = new CopyOnWriteArrayList<>();
        List<String> nc = new CopyOnWriteArrayList<>();
        try (ServerProcess server = ServerProcess.start();
             YuiSyncClient a = client(server, "Alice", na);
             YuiSyncClient b = client(server, "Bob", nb);
             YuiSyncClient c = client(server, "Carol", nc)) {
            a.connect().get(15, TimeUnit.SECONDS);
            b.connect().get(15, TimeUnit.SECONDS);
            c.connect().get(15, TimeUnit.SECONDS);
            Recorder ra = new Recorder();
            Recorder rb = new Recorder();
            Recorder rc = new Recorder();
            a.social().addListener(ra);
            b.social().addListener(rb);
            c.social().addListener(rc);

            // ---- Bob 向 Alice 申请，Alice 同意 ----
            FriendRequestResult sent = b.social().sendFriendRequest("alice").get(5, TimeUnit.SECONDS);
            assertEquals("SENT", sent.result());
            Await.until("Alice 收到好友申请", 5000, () -> !ra.requests.isEmpty());
            assertEquals("Bob", ra.requests.get(0).fromName());
            FriendView bobForAlice = a.social().acceptFriendRequest(ra.requests.get(0).requestId()).get(5, TimeUnit.SECONDS);
            assertEquals("Bob", bobForAlice.username());
            Await.until("Bob 收到 FRIEND_UPDATED", 5000, () -> rb.updated.stream().anyMatch(f -> f.username().equals("Alice")));
            ExecutionException dup = assertThrows(ExecutionException.class,
                    () -> b.social().sendFriendRequest("Alice").get(5, TimeUnit.SECONDS));
            assertEquals("ALREADY_FRIENDS", code(dup));

            // ---- Carol 与 Bob 互发申请 → 自动互加 ----
            assertEquals("SENT", c.social().sendFriendRequest("Bob").get(5, TimeUnit.SECONDS).result());
            FriendRequestResult mutual = b.social().sendFriendRequest("Carol").get(5, TimeUnit.SECONDS);
            assertTrue(mutual.becameFriends(), "对方已向我申请时自动互加");
            Await.until("Carol 收到 FRIEND_UPDATED", 5000, () -> rc.updated.stream().anyMatch(f -> f.username().equals("Bob")));

            FriendList bobs = b.social().friendList().get(5, TimeUnit.SECONDS);
            assertEquals(List.of("Alice", "Carol"), bobs.friends().stream().map(FriendView::username).sorted().toList());
            assertTrue(bobs.friends().stream().allMatch(FriendView::online));

            // ---- Alice 建 FRIENDS 房：好友 Bob 收到「正在听」推送 ----
            RoomSnapshot room = a.createRoom("好友房", "FRIENDS").get(5, TimeUnit.SECONDS);
            Await.until("Bob 看到 Alice 的房间", 5000, () -> b.social().friends().stream().anyMatch(f ->
                    f.username().equals("Alice") && f.roomSummary() != null && room.roomId().equals(f.roomSummary().roomId())));
            FriendView alice = b.social().friends().stream().filter(f -> f.username().equals("Alice")).findFirst().orElseThrow();
            assertEquals("好友房", alice.roomSummary().roomName());
            assertTrue(alice.roomSummary().joinable());

            // ---- 非房主好友的 Carol 凭房间码进不去 ----
            ExecutionException forbidden = assertThrows(ExecutionException.class,
                    () -> c.joinRoom(room.roomCode()).get(5, TimeUnit.SECONDS));
            assertEquals("FORBIDDEN_ROOM", code(forbidden));
            assertFalse(c.rooms().inOnlineRoom());

            // ---- 房主好友 Bob 可以进；Bob 邀请自己的好友 Carol ----
            b.joinRoom(room.roomCode()).get(5, TimeUnit.SECONDS);
            Await.until("Alice 收到 Bob 入房", 5000, () -> na.contains("Bob 加入了房间"));
            InviteResult inv = b.social().inviteToRoom("Carol").get(5, TimeUnit.SECONDS);
            assertTrue(inv.delivered(), "Carol 在线，应已推送");
            Await.until("Carol 收到邀请", 5000, () -> !rc.invites.isEmpty());
            InviteView invite = rc.invites.get(0);
            assertEquals(room.roomId(), invite.roomId());
            assertEquals("Bob", invite.fromName());
            assertEquals(1, c.social().pendingInvites().size());
            InviteResult renewed = b.social().inviteToRoom("Carol").get(5, TimeUnit.SECONDS);
            Await.until("续期邀请替换旧邀请", 5000, () -> c.social().pendingInvites().stream()
                    .anyMatch(i -> i.inviteId().equals(renewed.inviteId())));
            assertEquals(1, c.social().pendingInvites().size());
            Lobby lobby = c.social().lobby().get(5, TimeUnit.SECONDS);
            assertTrue(lobby.invites().stream().anyMatch(i -> i.roomId().equals(room.roomId())), "大厅快照里也能看到邀请");

            RoomSnapshot joined = c.joinRoomById(invite.roomId()).get(5, TimeUnit.SECONDS);
            assertEquals(3, joined.members().size());
            assertTrue(c.rooms().inOnlineRoom());
            Await.until("Alice 收到 Carol 入房", 5000, () -> na.contains("Carol 加入了房间"));
            assertEquals(room.roomId(), c.social().lobby().get(5, TimeUnit.SECONDS).currentRoomId());

            // ---- 隐私：Alice 关闭分享后，Bob 看到的摘要被收回 ----
            Privacy p = a.social().updatePrivacy(null, false).get(5, TimeUnit.SECONDS);
            assertFalse(p.shareListeningStatus());
            assertTrue(p.allowFriendRequests());

            // ---- 删除好友：Bob 收到 FRIEND_REMOVED ----
            a.social().removeFriend("Bob").get(5, TimeUnit.SECONDS);
            Await.until("Bob 收到 FRIEND_REMOVED", 5000, () -> rb.removed.contains(a.connection().session().uuid()));
            assertTrue(b.social().friends().stream().noneMatch(f -> f.username().equals("Alice")));

            // ---- Carol 下线：好友 Bob 收到离线推送 ----
            c.disconnect();
            Await.until("Bob 收到 Carol 下线推送", 10_000, () -> rb.presence.stream()
                    .anyMatch(f -> f.username().equals("Carol") && !f.online()));
            FriendView carol = b.social().friends().stream().filter(f -> f.username().equals("Carol")).findFirst().orElseThrow();
            assertFalse(carol.online());
            assertNotNull(carol.uuid());
            System.out.println("社交联调通过：好友申请 / 互加 / 推送 / FRIENDS 房访问控制 / 邀请入房 / 隐私 / 删除 / 下线");
        }
    }
}
