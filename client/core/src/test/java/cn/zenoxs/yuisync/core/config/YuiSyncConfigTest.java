package cn.zenoxs.yuisync.core.config;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YuiSyncConfigTest {
    @TempDir
    Path tmp;

    @Test
    void firstLoadWritesCompleteDefaultsAtomically() throws Exception {
        Path f = tmp.resolve("config/yuisync.json");
        YuiSyncConfig c = YuiSyncConfig.load(f);
        assertTrue(Files.isRegularFile(f), "首次加载必须立即落盘");
        JsonObject o = JsonParser.parseString(Files.readString(f)).getAsJsonObject();
        assertEquals(Set.of("serverUrl", "audioDevice", "autoJoinOfficial", "volume", "duckOnUnfocus", "duckRatio", "cacheLimitMb", "theme", "hudEnabled",
                "hudAnchor", "hudScale", "hudOpacity"), o.keySet());
        assertEquals(YuiSyncConfig.DEFAULT_SERVER_URL, c.serverUrl());
        assertEquals("", c.audioDevice());
        assertFalse(c.autoJoinOfficial());
        assertEquals(80, c.volume());
        assertTrue(c.duckOnUnfocus());
        assertEquals(0.3, c.duckRatio(), 1e-9);
        assertEquals(500, c.cacheLimitMb());
        assertEquals(500L * 1024 * 1024, c.cacheLimitBytes());
        assertEquals(YuiSyncConfig.Theme.DARK, c.theme());
        assertTrue(c.hudEnabled());
        assertEquals(YuiSyncConfig.HudAnchor.TOP_RIGHT, c.hudAnchor());
        try (var s = Files.list(f.getParent())) {
            assertEquals(1, s.count(), "不得残留临时文件");
        }
    }

    @Test
    void legacyConfigKeepsSystemOutputAndOptInSettingsRoundTrip() throws Exception {
        Path f = tmp.resolve("yuisync.json");
        Files.writeString(f, "{\"volume\": 45}");
        YuiSyncConfig c = YuiSyncConfig.load(f);
        assertEquals(45, c.volume());
        assertEquals("", c.audioDevice());
        assertFalse(c.autoJoinOfficial());
        JsonObject upgraded = JsonParser.parseString(Files.readString(f)).getAsJsonObject();
        assertEquals("", upgraded.get("audioDevice").getAsString());
        assertFalse(upgraded.get("autoJoinOfficial").getAsBoolean());

        c.setAudioDevice("  BlackHole 2ch\t");
        c.setAutoJoinOfficial(true);
        c.save();
        assertEquals("BlackHole 2ch", JsonParser.parseString(Files.readString(f))
                .getAsJsonObject().get("audioDevice").getAsString());
        YuiSyncConfig again = YuiSyncConfig.load(f);
        assertTrue(again.autoJoinOfficial());
        assertEquals("BlackHole 2ch", again.audioDevice());
        again.setAudioDevice("  ");
        again.setAutoJoinOfficial(false);
        again.save();
        assertEquals("", YuiSyncConfig.load(f).audioDevice());
        assertFalse(YuiSyncConfig.load(f).autoJoinOfficial());

        Files.writeString(f, "{\"audioDevice\":\"  Mac mini  \"}");
        assertEquals("Mac mini", YuiSyncConfig.load(f).audioDevice());
        Files.writeString(f, "{\"audioDevice\":null}");
        assertEquals("", YuiSyncConfig.load(f).audioDevice());
    }

    @Test
    void normalizesPartialAndOutOfRangeValuesAndPersistsChanges() throws Exception {
        Path f = tmp.resolve("yuisync.json");
        Files.writeString(f, "{\"volume\": 250, \"duckRatio\": -1, \"theme\": \"light\", \"hudAnchor\": \"nowhere\", \"hudScale\": 9}");
        YuiSyncConfig c = YuiSyncConfig.load(f);
        assertEquals(100, c.volume());
        assertEquals(0.0, c.duckRatio(), 1e-9);
        assertEquals(YuiSyncConfig.Theme.LIGHT, c.theme());
        assertEquals(YuiSyncConfig.HudAnchor.TOP_RIGHT, c.hudAnchor());
        assertEquals(1.4, c.hudScale(), 1e-9, "HUD 缩放收敛到设置页可调范围 0.7–1.4");
        c.setHudOpacity(0.05);
        assertEquals(0.3, c.hudOpacity(), 1e-9, "HUD 透明度不低于 30%");
        c.setHudScale(0.1);
        assertEquals(0.7, c.hudScale(), 1e-9);
        assertTrue(Files.readString(f).contains("\"cacheLimitMb\": 500"), "缺失项补全后写回");

        c.setVolume(35);
        c.setDuckOnUnfocus(false);
        c.setServerUrl("  https://sync.example.com  ");
        c.save();
        YuiSyncConfig again = YuiSyncConfig.load(f);
        assertEquals(35, again.volume());
        assertFalse(again.duckOnUnfocus());
        assertEquals("https://sync.example.com", again.serverUrl());
        assertEquals(1f, again.duckFactor(false), "关闭失焦降音时恒为 1");

        again.setServerUrl("");
        again.save();
        assertEquals("", YuiSyncConfig.load(f).serverUrl(), "手动清空同步服后应保留为空以支持离线使用");
    }

    @Test
    void sliderBoundsAndNonFiniteValuesSurviveReload() throws Exception {
        Path file = tmp.resolve("settings.json");
        YuiSyncConfig config = YuiSyncConfig.load(file);
        config.setAudioDevice("  Desk  ");
        config.setVolume(-1);
        config.setCacheLimitMb(Integer.MAX_VALUE);
        config.setDuckRatio(Double.NaN);
        config.setHudScale(Double.POSITIVE_INFINITY);
        config.setHudOpacity(Double.NEGATIVE_INFINITY);
        config.save();
        YuiSyncConfig loaded = YuiSyncConfig.load(file);
        assertEquals("Desk", loaded.audioDevice());
        assertEquals(0, loaded.volume());
        assertEquals(YuiSyncConfig.CACHE_MAX_MB, loaded.cacheLimitMb());
        assertEquals(0.3, loaded.duckRatio());
        assertEquals(1.0, loaded.hudScale());
        assertEquals(0.85, loaded.hudOpacity());
    }

    @Test
    void corruptFileIsBackedUpAndReplacedByDefaults() throws Exception {
        Path f = tmp.resolve("yuisync.json");
        Files.writeString(f, "{ 这不是 json");
        YuiSyncConfig c = YuiSyncConfig.load(f);
        assertEquals(80, c.volume());
        assertTrue(Files.exists(tmp.resolve("yuisync.json.bak")));
        assertEquals(0.3f, c.duckFactor(false), 1e-6);
        assertEquals(1f, c.duckFactor(true), 1e-6);
    }
}
