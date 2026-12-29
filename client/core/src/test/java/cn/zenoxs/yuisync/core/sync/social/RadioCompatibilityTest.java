package cn.zenoxs.yuisync.core.sync.social;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.Protocol;
import cn.zenoxs.yuisync.core.ui.RoomView;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 缺少阶段 1B 可选字段的旧版 v1 服务端仍按普通房间展示。 */
class RadioCompatibilityTest {
    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    @Test
    void legacyRoomKeepsOriginalPermissionsAndHasNoRadioOrVoteState() {
        RoomSnapshot s = Protocol.parseSnapshot(json("""
                {"roomId":"r1","hostUuid":"host","members":[{"uuid":"guest","isHost":false}],
                 "timeline":{"status":"STOPPED"},"queue":[{"itemId":"q1","addedByUuid":"guest",
                 "track":{"source":"test","trackId":"tone-a","title":"A","durationMs":60000}}]}
                """));
        assertFalse(s.isOfficial());
        assertFalse(s.members().getFirst().isAdmin());
        assertFalse(s.queue().getFirst().isIdle());
        assertEquals(0, s.maxQueuePerMember());
        assertNull(s.voteSkip());
        assertFalse(s.timeline().singleLoop());
        assertNull(RoomView.queueLimitHint(s, "guest"));
        assertTrue(s.canControl("host"));
        assertFalse(s.canControl("guest"));
    }

    @Test
    void officialRoomIgnoresContradictoryMemberControlFlag() {
        var s = Protocol.parseSnapshot(json("""
                {"roomId":"r2","isOfficial":true,"maxQueuePerMember":2,
                 "permissions":{"membersCanControl":true,"membersCanAddQueue":false},
                 "members":[{"uuid":"guest"},{"uuid":"admin","isAdmin":true}],
                 "timeline":{"status":"STOPPED"},"queue":[]}
                """));
        assertFalse(RoomView.canManage(s, "guest"));
        assertFalse(RoomView.canControl(s, "guest"));
        assertFalse(RoomView.canQueue(s, "guest"));
        assertEquals(2, s.queueLimitFor("guest"));
        assertTrue(RoomView.canManage(s, "admin"));
        assertTrue(RoomView.canControl(s, "admin"));
        assertTrue(RoomView.canQueue(s, "admin"));
        assertEquals(0, s.queueLimitFor("admin"));
    }

    @Test
    void legacyLobbyAndPartialBatchKeepOldDisplay() {
        var summary = SocialApi.parseLobby(json("""
                {"publicRooms":[{"roomId":"r1","visibility":"PUBLIC","joinable":true}]}
                """)).publicRooms().getFirst();
        assertFalse(summary.isOfficial());
        assertFalse(summary.idlePlaying());
        assertTrue(summary.joinable());
        var result = Protocol.parseBatchAddResult(json("{\"addedCount\":2,\"skippedCount\":1}"));
        assertNull(result.limitReason());
        assertEquals(0, result.memberLimit());
        assertEquals(Messages.batchQueued(2, 1), Messages.batchQueued(result));
    }
}
