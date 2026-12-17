package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentIteratorType;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PluginBehaviorTest {
    private final Messages messages = new Messages(Map.of());

    @Test void rawWireContract() {
        String url = "https://sync.example.com";
        String hello = new String(BridgePayload.hello(url, "server-channel", "SERVER"), StandardCharsets.UTF_8);
        assertEquals("{\"v\":1,\"op\":\"SERVER_HELLO\",\"d\":{\"serverUrl\":\"https://sync.example.com\",\"officialRoomId\":\"server-channel\",\"officialRoomCode\":\"SERVER\",\"autoConnect\":true}}", hello);
        JsonObject join = JsonParser.parseString(new String(BridgePayload.join("rm_01", "ABCD"), StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("OPEN_JOIN_ROOM", join.get("op").getAsString());
        assertEquals("ABCD", join.getAsJsonObject("d").get("roomCode").getAsString());
        String client = "{\"v\":1,\"op\":\"CLIENT_HELLO\",\"d\":{\"version\":\"0.1.4\"}}";
        assertTrue(BridgePayload.isClientHello(client.getBytes(StandardCharsets.UTF_8)));
        for (String bad : List.of("\u0000" + client, client.replace("\"v\":1", "\"v\":2"), client.replace("0.1.4", ""), hello, "[]", "{}")) {
            assertFalse(BridgePayload.isClientHello(bad.getBytes(StandardCharsets.UTF_8)));
        }
        assertFalse(BridgePayload.isClientHello(new byte[1025]));
    }

    @Test void dynamicTextIsLiteralAndClicksWork() {
        String title = "<red>未解析</red>", artist = "<click:run_command:'/bad'>A</click>";
        Component line = messages.render("channel", "title", title, "artist", artist, "room_id", "server-channel");
        assertEquals("≡ YuiSync » 官方频道正在播放 " + title + " - " + artist + " [加入一起听] [静音]", plain(line));
        assertEquals(List.of(ClickEvent.runCommand("/yuisync join server-channel"), ClickEvent.runCommand("/yuisync mute")), clicks(line));
        Component share = messages.render("share", "player", "Listener", "room_name", title, "room_id", "rm_01");
        assertEquals(List.of(ClickEvent.runCommand("/yuisync join rm_01")), clicks(share));
        boolean hasHover = false;
        for (Component node : share.iterable(ComponentIteratorType.DEPTH_FIRST)) {
            if (node.hoverEvent() != null && node.hoverEvent().value() instanceof Component hover) {
                assertEquals("点击加入「" + title + "」一起听", plain(hover));
                hasHover = true;
            }
        }
        assertTrue(hasHover);
        String url = "https://download.example.com";
        assertEquals(List.of(ClickEvent.openUrl(url)), clicks(messages.render("download", "download_url", url)));
        assertEquals(title, plain(new Messages(Map.of("join", "<room_name>")).render("join", "room_name", title)));
    }

    private String plain(Component c) { return PlainTextComponentSerializer.plainText().serialize(c); }
    private List<ClickEvent<?>> clicks(Component c) {
        var list = new ArrayList<ClickEvent<?>>();
        for (Component n : c.iterable(ComponentIteratorType.DEPTH_FIRST)) if (n.clickEvent() != null) list.add(n.clickEvent());
        return list;
    }

    @Test void independentCooldownsAndCeiling() {
        AtomicLong now = new AtomicLong(123);
        Cooldowns cd = new Cooldowns(now::get);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        assertEquals(0, cd.remainingOrAcquire(a, 30));
        assertEquals(30, cd.remainingOrAcquire(a, 30));
        now.addAndGet(29_999_999_999L);
        assertEquals(1, cd.remainingOrAcquire(a, 30));
        assertEquals(0, cd.remainingOrAcquire(b, 30));
        now.incrementAndGet();
        assertEquals(0, cd.remainingOrAcquire(a, 30));
        cd.forget(b);
        assertEquals(0, cd.remainingOrAcquire(b, 30));
    }

    @Test void muteFlushReopenAndMalformedFile(@TempDir Path dir) throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        Path file = dir.resolve("muted-players.json");
        try (MuteStore store = new MuteStore(file)) {
            assertTrue(store.toggle(a));
            assertTrue(store.toggle(b));
            assertFalse(store.toggle(a));
        }
        try (MuteStore store = new MuteStore(file)) {
            assertFalse(store.muted(a));
            assertTrue(store.muted(b));
        }
        try (var paths = Files.list(dir)) { assertEquals(List.of(file), paths.toList()); }
        Files.writeString(file, "bad data");
        assertThrows(java.io.IOException.class, () -> new MuteStore(file));
        assertEquals("bad data", Files.readString(file));
    }

    @Test void onlyPublishClientSafeUrlAndNeverRenderToken() throws Exception {
        var cfg = new org.bukkit.configuration.file.YamlConfiguration();
        cfg.set("sync-server.public-url", "https://sync.example.com");
        cfg.set("sync-server.bridge-token", "test-only");
        BridgeConfig parsed = BridgeConfig.parse(cfg);
        assertEquals(parsed.publicUrl(), parsed.internalUri().toString());
        assertTrue(parsed.shouldPushHello());
        assertTrue(parsed.bridgeEnabled());
        assertFalse(parsed.toString().contains("test-only"));
        cfg.set("sync-server.internal-url", "http://127.0.0.1:8787");
        cfg.set("sync-server.public-url", "http://not-loopback.example.com");
        parsed = BridgeConfig.parse(cfg);
        assertFalse(parsed.shouldPushHello());
        assertTrue(parsed.bridgeEnabled());
        cfg.set("sync-server.public-url", "http://localhost:8787");
        cfg.set("sync-server.bridge-token", "");
        parsed = BridgeConfig.parse(cfg);
        assertTrue(parsed.shouldPushHello());
        assertFalse(parsed.bridgeEnabled());
        for (String raw : List.of("https://user@sync.example.com", "https://sync.example.com/?token=foo", "https://sync.example.com/#fragment", "file:///tmp/invalid")) {
            assertThrows(BridgeConfig.Invalid.class, () -> BridgeConfig.validatePublic(raw, "public-url"));
        }
    }

    @Test void idleDefaultsAndCanonicalPlaylistSources() throws Exception {
        var cfg = new org.bukkit.configuration.file.YamlConfiguration();
        var defaults = new IdlePlaylistConfig("https://music.163.com/playlist?id=13581860857", false, true);
        assertEquals(defaults, BridgeConfig.parse(cfg).idlePlaylist());
        BridgeConfig bundled = BridgeConfig.parse(IdlePlaylistConfig.load(Path.of("src/main/resources/config.yml")));
        assertEquals(defaults, bundled.idlePlaylist());
        assertTrue(defaults.shouldSync());
        for (String key : List.of("idle-loading", "idle-updated", "idle-skipped", "idle-shuffle", "idle-status",
                "idle-disabled", "idle-error", "idle-usage")) {
            assertTrue(bundled.messages().containsKey(key));
            assertEquals(plain(messages.render(key)), plain(new Messages(bundled.messages()).render(key)));
        }
        cfg.set("idle-playlist.url", "  ");
        assertFalse(BridgeConfig.parse(cfg).idlePlaylist().shouldSync());
        cfg.set("idle-playlist.url", "https://example.com/playlist?id=123");
        BridgeConfig invalid = BridgeConfig.parse(cfg);
        assertFalse(invalid.idlePlaylist().shouldSync());
        assertTrue(invalid.warnings().stream().anyMatch(w -> w.contains("idle-playlist.url")));
        for (String source : List.of("1", "http://music.163.com/playlist?id=1", "https://music.163.com/#/playlist?id=1&uid=42",
                "https://y.music.163.com/m/playlist?id=1", "https://music.163.com/m/playlist?share=abc&id=1&from=foo")) {
            assertEquals("https://music.163.com/playlist?id=1", IdlePlaylistConfig.normalize(source));
        }
        assertEquals("https://music.163.com/playlist?id=9007199254740991", IdlePlaylistConfig.normalize("9007199254740991"));
        for (String source : List.of("", "0", "01", "-2", "1.2", "1e3", "9007199254740992", "10000000000000000",
                "https://music.163.com.evil/playlist?id=1", "https://bad@music.163.com/playlist?id=1",
                "https://music.163.com:443/playlist?id=1", "https://music.163.com/playlist?id=1&id=2",
                "https://music.163.com/#/song?id=1", "https://music.163.com/playlist?uid=1", "ftp://music.163.com/playlist?id=1")) {
            assertNull(IdlePlaylistConfig.normalize(source), source);
        }
    }

    @Test void foliaGuard() throws Exception {
        Pattern scheduler = Pattern.compile("(?:([\\w$]+)\\s*)?\\.\\s*getScheduler\\s*\\(\\s*\\)");
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                var matches = scheduler.matcher(Files.readString(file));
                while (matches.find()) assertTrue(List.of("p", "player", "entity").contains(String.valueOf(matches.group(1))), file + ": " + matches.group());
            }
        }
        assertTrue(Files.readString(Path.of("src/main/resources/plugin.yml")).contains("folia-supported: true"));
    }
}
