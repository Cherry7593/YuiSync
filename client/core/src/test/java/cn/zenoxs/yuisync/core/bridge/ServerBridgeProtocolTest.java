package cn.zenoxs.yuisync.core.bridge;

import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.Frame;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.OpenJoinRoom;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol.ServerHello;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerBridgeProtocolTest {
    /** 与 plugin/ 的 PluginBehaviorTest 中 CLIENT_HELLO 金样逐字节一致。 */
    private static final String CLIENT_HELLO_GOLDEN = "{\"v\":1,\"op\":\"CLIENT_HELLO\",\"d\":{\"version\":\"0.1.4\"}}";

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** 逐字复刻插件 BridgePayload.hello / join 的 Gson 输出（JsonObject.toString，字段顺序一致）。 */
    private static byte[] pluginHello(String url, String roomId, String roomCode) {
        JsonObject d = new JsonObject();
        d.addProperty("serverUrl", url);
        d.addProperty("officialRoomId", roomId);
        d.addProperty("officialRoomCode", roomCode);
        d.addProperty("autoConnect", true);
        return pluginFrame("SERVER_HELLO", d);
    }

    private static byte[] pluginJoin(String roomId, String roomCode) {
        JsonObject d = new JsonObject();
        d.addProperty("roomId", roomId);
        d.addProperty("roomCode", roomCode);
        return pluginFrame("OPEN_JOIN_ROOM", d);
    }

    private static byte[] pluginFrame(String op, JsonObject d) {
        JsonObject f = new JsonObject();
        f.addProperty("v", 1);
        f.addProperty("op", op);
        f.add("d", d);
        return utf8(f.toString());
    }

    private static Optional<Frame> hello(String url) {
        return ServerBridgeProtocol.decode(pluginHello(url, "server-channel", "SERVER"));
    }

    // ======================= 字节格式 =======================

    @Test
    void clientHelloIsRawUtf8JsonWithoutLengthPrefix() {
        byte[] b = ServerBridgeProtocol.clientHello("0.1.4");
        assertArrayEquals(utf8(CLIENT_HELLO_GOLDEN), b);
        assertEquals('{', b[0], "首字节必须是 JSON 的 '{'，不能是 VarInt / 两字节长度前缀");
        assertEquals('}', b[b.length - 1], "末尾不能有结束符");
        assertEquals("yuisync:bridge", ServerBridgeProtocol.CHANNEL);
    }

    @Test
    void clientHelloRejectsInvalidVersion() {
        assertThrows(IllegalArgumentException.class, () -> ServerBridgeProtocol.clientHello(""));
        assertThrows(IllegalArgumentException.class, () -> ServerBridgeProtocol.clientHello(null));
        assertThrows(IllegalArgumentException.class, () -> ServerBridgeProtocol.clientHello("x".repeat(65)));
    }

    @Test
    void reportedVersionStripsBuildMetadata() {
        assertEquals("0.1.4", ServerBridgeProtocol.reportedVersion("0.1.4+mc26.3"));
        assertEquals("0.1.4", ServerBridgeProtocol.reportedVersion("0.1.4+mc1.21.11"));
        assertEquals("0.1.4", ServerBridgeProtocol.reportedVersion(" 0.1.4 "));
        assertEquals("unknown", ServerBridgeProtocol.reportedVersion(""));
        assertEquals("unknown", ServerBridgeProtocol.reportedVersion(null));
        assertEquals("unknown", ServerBridgeProtocol.reportedVersion("9".repeat(80)));
        // 结果总能通过 clientHello 校验
        ServerBridgeProtocol.clientHello(ServerBridgeProtocol.reportedVersion("+"));
    }

    @Test
    void decodesPluginServerHelloBytes() {
        // 插件实际字节：{"v":1,"op":"SERVER_HELLO","d":{"serverUrl":...,"autoConnect":true}}
        byte[] raw = utf8("{\"v\":1,\"op\":\"SERVER_HELLO\",\"d\":{\"serverUrl\":\"https://Sync.Example.com/\","
                + "\"officialRoomId\":\"server-channel\",\"officialRoomCode\":\"SERVER\",\"autoConnect\":true}}");
        assertArrayEquals(raw, pluginHello("https://Sync.Example.com/", "server-channel", "SERVER"));
        ServerHello h = assertInstanceOf(ServerHello.class, ServerBridgeProtocol.decode(raw).orElseThrow());
        assertEquals("https://sync.example.com", h.serverUrl());
        assertEquals("server-channel", h.officialRoomId());
        assertEquals("SERVER", h.officialRoomCode());
        assertTrue(h.autoConnect());
    }

    @Test
    void decodesPluginOpenJoinRoomBytes() {
        OpenJoinRoom j = assertInstanceOf(OpenJoinRoom.class,
                ServerBridgeProtocol.decode(pluginJoin("rm_0123456789abcdef01234567", "ABCD23")).orElseThrow());
        assertEquals("rm_0123456789abcdef01234567", j.roomId());
        assertEquals("ABCD23", j.roomCode());
    }

    @Test
    void rejectsLengthPrefixedFrames() {
        byte[] json = pluginJoin("rm_01", "ABCD");
        // 两字节长度前缀（DataOutput.writeUTF 风格）
        byte[] twoByte = new byte[json.length + 2];
        twoByte[0] = (byte) (json.length >> 8);
        twoByte[1] = (byte) json.length;
        System.arraycopy(json, 0, twoByte, 2, json.length);
        assertTrue(ServerBridgeProtocol.decode(twoByte).isEmpty());
        // VarInt 长度前缀（FriendlyByteBuf.writeUtf 风格）
        ByteArrayOutputStream varint = new ByteArrayOutputStream();
        int n = json.length;
        while ((n & ~0x7F) != 0) {
            varint.write((n & 0x7F) | 0x80);
            n >>>= 7;
        }
        varint.write(n);
        varint.writeBytes(json);
        assertTrue(ServerBridgeProtocol.decode(varint.toByteArray()).isEmpty());
        // 末尾带 NUL 结束符
        byte[] nul = new byte[json.length + 1];
        System.arraycopy(json, 0, nul, 0, json.length);
        assertTrue(ServerBridgeProtocol.decode(nul).isEmpty());
    }

    @Test
    void enforcesSixteenKibLimit() {
        String head = "{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}";
        int pad = ServerBridgeProtocol.MAX_FRAME_BYTES - head.length() - 1;
        byte[] atLimit = utf8(head + " ".repeat(pad) + "}");
        assertEquals(16 * 1024, atLimit.length);
        assertTrue(ServerBridgeProtocol.decode(atLimit).isPresent());
        byte[] over = utf8(head + " ".repeat(pad + 1) + "}");
        assertEquals(16 * 1024 + 1, over.length);
        assertTrue(ServerBridgeProtocol.decode(over).isEmpty());
    }

    @Test
    void rejectsMalformedInput() {
        String[] bad = {
                "",
                "null",
                "[]",
                "\"SERVER_HELLO\"",
                "{",
                "{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}} trailing",
                "{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}}{}",
                "{v:1,op:\"OPEN_JOIN_ROOM\",d:{roomCode:\"ABCD\"}}",
                "{'v':1,'op':'OPEN_JOIN_ROOM','d':{'roomCode':'ABCD'}}",
                "{\"v\":1,\"op\":OPEN_JOIN_ROOM,\"d\":{\"roomCode\":\"ABCD\"}}",
                "/*x*/{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}}",
                "{\"v\":2,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}}",
                "{\"v\":\"1\",\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}}",
                "{\"v\":1.0,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}}",
                "{\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}}",
                "{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\"}",
                "{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":[]}",
                "{\"v\":1,\"op\":\"open_join_room\",\"d\":{\"roomCode\":\"ABCD\"}}",
                "{\"v\":1,\"op\":\"CLIENT_HELLO\",\"d\":{\"version\":\"0.1.4\"}}",
                "{\"v\":1,\"op\":\"WHATEVER\",\"d\":{}}",
                "{\"v\":1,\"op\":1,\"d\":{}}",
        };
        for (String s : bad) assertTrue(ServerBridgeProtocol.decode(utf8(s)).isEmpty(), s);
        assertTrue(ServerBridgeProtocol.decode(null).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(new byte[0]).isEmpty());
        // 非法 UTF-8（孤立续字节 / 截断多字节序列 / 过长编码）
        byte[] json = pluginJoin("rm_01", "ABCD");
        byte[] invalid = json.clone();
        invalid[20] = (byte) 0x80;
        assertTrue(ServerBridgeProtocol.decode(invalid).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(new byte[]{'{', (byte) 0xE4, (byte) 0xB8, '}'}).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(new byte[]{'{', (byte) 0xC0, (byte) 0xBB, '}'}).isEmpty());
    }

    @Test
    void randomGarbageNeverThrows() {
        Random r = new Random(42);
        for (int i = 0; i < 2000; i++) {
            byte[] b = new byte[r.nextInt(200)];
            r.nextBytes(b);
            if (b.length > 0 && r.nextBoolean()) b[0] = '{';
            assertTrue(ServerBridgeProtocol.decode(b).isEmpty());
        }
        // 深层嵌套也只会被安全忽略
        String deep = "[".repeat(8000) + "]".repeat(8000);
        assertTrue(ServerBridgeProtocol.decode(utf8(deep)).isEmpty());
    }

    // ======================= SERVER_HELLO 地址校验 =======================

    @Test
    void acceptsSafeServerUrls() {
        assertEquals("https://sync.example.com", ((ServerHello) hello("https://sync.example.com").orElseThrow()).serverUrl());
        assertEquals("https://sync.example.com:8443/yuisync",
                ((ServerHello) hello("HTTPS://Sync.Example.com:8443/yuisync/").orElseThrow()).serverUrl());
        assertEquals("http://127.0.0.1:8787", ((ServerHello) hello("http://127.0.0.1:8787").orElseThrow()).serverUrl());
        assertEquals("http://localhost:8787", ((ServerHello) hello("http://LOCALHOST:8787/").orElseThrow()).serverUrl());
        assertEquals("https://sync.example.com", ((ServerHello) hello("https://sync.example.com:443").orElseThrow()).serverUrl());
    }

    @Test
    void rejectsUnsafeServerUrls() {
        String[] bad = {
                "http://sync.example.com",
                "http://192.168.1.2:8787",
                "http://127.0.0.2",
                "http://localhost.evil.com",
                "javascript:alert(1)",
                "file:///etc/passwd",
                "ftp://sync.example.com",
                "ws://sync.example.com",
                "https://user:pass@sync.example.com",
                "https://user@sync.example.com",
                "http://user:pass@localhost:8787",
                "https://",
                "https:///path",
                "//sync.example.com",
                "sync.example.com",
                "https://sync.example.com/a b",
                "https://sync.example.com/\nx",
                "https://sync.example.com/\u0000",
                " https://sync.example.com",
                "https://sync.example.com?x=1",
                "https://sync.example.com#frag",
                "https://sync.example.com:0",
                "https://sync.example.com:70000",
                "https://sync.example.com/" + "a".repeat(512),
                "",
        };
        for (String u : bad) assertTrue(hello(u).isEmpty(), u);
        assertNull(ServerBridgeProtocol.validateServerUrl(null));
        // serverUrl 不是字符串
        assertTrue(ServerBridgeProtocol.decode(utf8("{\"v\":1,\"op\":\"SERVER_HELLO\",\"d\":{\"serverUrl\":1}}")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(utf8("{\"v\":1,\"op\":\"SERVER_HELLO\",\"d\":{}}")).isEmpty());
    }

    @Test
    void urlLengthBoundary() {
        String base = "https://sync.example.com/";
        String ok = base + "a".repeat(ServerBridgeProtocol.MAX_URL_LENGTH - base.length());
        assertEquals(512, ok.length());
        assertTrue(hello(ok).isPresent());
        assertTrue(hello(ok + "a").isEmpty());
    }

    @Test
    void serverHelloOptionalFieldsAreSanitized() {
        String raw = "{\"v\":1,\"op\":\"SERVER_HELLO\",\"d\":{\"serverUrl\":\"https://s.example.com\","
                + "\"officialRoomId\":\"bad id!\",\"officialRoomCode\":\"" + "A".repeat(65) + "\",\"autoConnect\":\"true\"}}";
        ServerHello h = (ServerHello) ServerBridgeProtocol.decode(utf8(raw)).orElseThrow();
        assertNull(h.officialRoomId());
        assertNull(h.officialRoomCode());
        assertFalse(h.autoConnect(), "autoConnect 必须是 JSON 布尔值");
        ServerHello missing = (ServerHello) ServerBridgeProtocol.decode(
                utf8("{\"v\":1,\"op\":\"SERVER_HELLO\",\"d\":{\"serverUrl\":\"https://s.example.com\"}}")).orElseThrow();
        assertFalse(missing.autoConnect());
    }

    // ======================= OPEN_JOIN_ROOM =======================

    @Test
    void openJoinRoomRequiresAtLeastOneValidField() {
        assertEquals(new OpenJoinRoom("rm_01", null), ServerBridgeProtocol.decode(pluginJoin("rm_01", "")).orElseThrow());
        assertEquals(new OpenJoinRoom(null, "ABCD"), ServerBridgeProtocol.decode(pluginJoin("", "ABCD")).orElseThrow());
        assertEquals(new OpenJoinRoom("server-channel", "SERVER"),
                ServerBridgeProtocol.decode(pluginJoin(" server-channel ", "SERVER")).orElseThrow());
        assertEquals(new OpenJoinRoom(null, "ABCD"),
                ServerBridgeProtocol.decode(utf8("{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomCode\":\"ABCD\"}}")).orElseThrow());
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("", "")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("  ", " ")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(utf8("{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{}}")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(utf8("{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomId\":5}}")).isEmpty());
        // 有值却不是字符串：整帧可疑，丢弃
        assertTrue(ServerBridgeProtocol.decode(utf8("{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomId\":123,\"roomCode\":\"ABCD\"}}")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(utf8("{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomId\":{},\"roomCode\":\"ABCD\"}}")).isEmpty());
        assertEquals(new OpenJoinRoom(null, "ABCD"), ServerBridgeProtocol.decode(
                utf8("{\"v\":1,\"op\":\"OPEN_JOIN_ROOM\",\"d\":{\"roomId\":null,\"roomCode\":\"ABCD\"}}")).orElseThrow());
    }

    @Test
    void openJoinRoomBoundaries() {
        String id64 = "r".repeat(64);
        assertEquals(id64, ((OpenJoinRoom) ServerBridgeProtocol.decode(pluginJoin(id64, "")).orElseThrow()).roomId());
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("r".repeat(65), "")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("", "A".repeat(65))).isEmpty());
        // 一个字段合法、另一个字段非法：整帧可疑，丢弃
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("rm_01", "AB/CD")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("rm 01", "ABCD")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("房间", "")).isEmpty());
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("rm_01\n", "")).isPresent(), "首尾空白被去掉");
        assertTrue(ServerBridgeProtocol.decode(pluginJoin("rm_\u000101", "")).isEmpty());
    }

    @Test
    void roomCodeHeuristicForLocalJoin() {
        assertTrue(ServerBridgeProtocol.looksLikeRoomCode("SERVER"));
        assertTrue(ServerBridgeProtocol.looksLikeRoomCode("abcd23"));
        assertFalse(ServerBridgeProtocol.looksLikeRoomCode("server-channel"));
        assertFalse(ServerBridgeProtocol.looksLikeRoomCode("rm_0123456789abcdef01234567"));
        assertFalse(ServerBridgeProtocol.looksLikeRoomCode("abc"));
        assertFalse(ServerBridgeProtocol.looksLikeRoomCode(null));
    }

    // ======================= 地址归一化 =======================

    @Test
    void normalizesUrlsForComparison() {
        assertEquals("https://sync.example.com", ServerBridgeProtocol.normalizeUrl("HTTPS://Sync.Example.COM/"));
        assertEquals("https://sync.example.com", ServerBridgeProtocol.normalizeUrl(" https://sync.example.com:443// "));
        assertEquals("http://localhost:8787/api", ServerBridgeProtocol.normalizeUrl("http://localhost:8787/api/"));
        assertNull(ServerBridgeProtocol.normalizeUrl(null));
        assertNull(ServerBridgeProtocol.normalizeUrl("  "));
        assertTrue(ServerBridgeProtocol.sameTarget("https://sync.example.com", "https://SYNC.example.com/"));
        assertTrue(ServerBridgeProtocol.sameTarget("http://localhost:80", "http://localhost"));
        assertFalse(ServerBridgeProtocol.sameTarget("https://sync.example.com", "http://sync.example.com"));
        assertFalse(ServerBridgeProtocol.sameTarget("https://sync.example.com", "https://sync.example.com:8443"));
        assertFalse(ServerBridgeProtocol.sameTarget("https://sync.example.com/a", "https://sync.example.com/b"));
        assertFalse(ServerBridgeProtocol.sameTarget(null, null));
        assertFalse(ServerBridgeProtocol.sameTarget("", "https://sync.example.com"));
        assertEquals("sync.example.com", ServerBridgeProtocol.displayHost("https://Sync.Example.com/"));
        assertEquals("127.0.0.1:8787", ServerBridgeProtocol.displayHost("http://127.0.0.1:8787"));
    }
}
