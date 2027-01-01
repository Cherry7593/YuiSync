package cn.zenoxs.yuisync.core.sync.social;

import cn.zenoxs.yuisync.core.sync.MojangJoinHook;
import cn.zenoxs.yuisync.core.sync.Protocol;
import cn.zenoxs.yuisync.core.sync.SyncConnection;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class SocialApiTest {
    @Test
    void viewsFollowConnectionClockPresenceAndRemoval() {
        AtomicLong now = new AtomicLong(100);
        try (var conn = new SyncConnection(URI.create("http://127.0.0.1"), "Bob", MojangJoinHook.DEV_SKIP,
                now::get, SyncConnection.Options.defaults())) {
            SocialApi api = new SocialApi(conn);
            JsonObject friend = new JsonObject();
            friend.addProperty("uuid", "a");
            friend.addProperty("username", "Alice");
            friend.addProperty("online", true);
            api.onEvent(Protocol.FRIEND_PRESENCE_UPDATE, friend);
            var first = api.friends();
            assertSame(first, api.friends());
            friend.addProperty("online", false);
            api.onEvent(Protocol.FRIEND_PRESENCE_UPDATE, friend);
            assertTrue(first.getFirst().online());
            assertFalse(api.friends().getFirst().online());

            JsonObject invite = new JsonObject();
            invite.addProperty("roomId", "room");
            invite.addProperty("expiresAtMs", 101);
            for (String id : new String[]{"a", "b"}) {
                invite.addProperty("fromUuid", id);
                invite.addProperty("inviteId", id);
                api.onEvent(Protocol.INVITE_RECEIVED, invite);
            }
            assertEquals(2, api.pendingInvites().size());
            api.onEvent(Protocol.FRIEND_REMOVED, friend);
            assertTrue(api.friends().isEmpty());
            assertEquals("b", api.pendingInvites().getFirst().fromUuid());
            now.incrementAndGet();
            assertTrue(api.pendingInvites().isEmpty());
        }
    }
}
