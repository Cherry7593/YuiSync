package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/** MC 外层已有包长和通道标识，本层不写 VarInt、writeUTF 长度或结束符。 */
final class BridgePayload {
    static final int PROTOCOL_VERSION = 1;
    private BridgePayload() {}

    static byte[] hello(String publicUrl, String roomId, String roomCode) {
        JsonObject data = new JsonObject();
        data.addProperty("serverUrl", publicUrl);
        data.addProperty("officialRoomId", roomId);
        data.addProperty("officialRoomCode", roomCode);
        data.addProperty("autoConnect", true);
        return encode("SERVER_HELLO", data);
    }

    static byte[] join(String roomId, String roomCode) {
        JsonObject data = new JsonObject();
        data.addProperty("roomId", roomId);
        data.addProperty("roomCode", roomCode);
        return encode("OPEN_JOIN_ROOM", data);
    }

    private static byte[] encode(String op, JsonObject data) {
        JsonObject frame = new JsonObject();
        frame.addProperty("v", PROTOCOL_VERSION);
        frame.addProperty("op", op);
        frame.add("d", data);
        return frame.toString().getBytes(StandardCharsets.UTF_8);
    }

    static boolean isClientHello(byte[] payload) {
        if (payload == null || payload.length == 0 || payload.length > 1024) return false;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            JsonObject frame = JsonParser.parseString(text).getAsJsonObject();
            JsonElement v = frame.get("v");
            if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber() || !"1".equals(v.getAsString())) return false;
            if (!"CLIENT_HELLO".equals(TrackText.str(frame, "op", ""))) return false;
            JsonObject data = TrackText.obj(frame, "d");
            JsonElement version = data == null ? null : data.get("version");
            return version != null && version.isJsonPrimitive() && version.getAsJsonPrimitive().isString()
                    && !version.getAsString().isBlank() && version.getAsString().length() <= 64;
        } catch (CharacterCodingException | RuntimeException e) {
            return false;
        }
    }
}
