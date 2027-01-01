package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BridgeSnapshotTest {
    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    @Test void deltasDoNotSurviveSnapshotReplacement() {
        UUID player = UUID.fromString("00000000-0000-0000-0000-000000000abc");
        var first = new BridgeSnapshot(json("""
                {"listeningPlayers":[{"uuid":"00000000000000000000000000000ABC","username":"A"}]}
                """));
        assertEquals("A", first.listening(player).get("username").getAsString());
        first.updatePlayers(json("""
                {"updates":[{"uuid":"00000000000000000000000000000abc","listening":null}]}
                """));
        assertNull(first.listening(player));
        var track = json("""
                {"status":"PLAYING","currentTrack":{"source":"test","trackId":"a"}}
                """);
        JsonObject announced = first.updateChannel(track);
        announced.remove("currentTrack");
        assertTrue(first.channel().has("currentTrack"));
        assertNull(first.updateChannel(track));
        var next = new BridgeSnapshot(new JsonObject());
        assertNull(next.channel());
        assertNotNull(next.updateChannel(track));
    }
}
