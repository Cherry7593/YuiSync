package cn.zenoxs.yuisync.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.regex.Pattern;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

/** url 为空表示不接管来源；null 表示配置有误，不能退化为刷新当前来源。 */
record IdlePlaylistConfig(String url, boolean shuffle, boolean autoSync) {
    private static final Pattern LINK = Pattern.compile(
            "(?i)https?://(?:(?:www|y)\\.)?music\\.163\\.com/(?:#/|m/)?playlist\\?([^#\\s\\\\]+)");
    static final String DEFAULT_URL = "https://music.163.com/playlist?id=13581860857";
    static final String INVALID_SOURCE = "请输入有效的网易云歌单链接或ID";

    static IdlePlaylistConfig parse(FileConfiguration config, List<String> warnings) {
        String raw = config.getString("idle-playlist.url", DEFAULT_URL).trim();
        String url = raw.isEmpty() ? "" : normalize(raw);
        if (url == null) warnings.add("idle-playlist.url 无效，不自动同步服务器空闲歌单");
        return new IdlePlaylistConfig(url, config.getBoolean("idle-playlist.shuffle", false),
                config.getBoolean("idle-playlist.auto-sync-on-connect", true));
    }

    boolean shouldSync() {
        return autoSync && url != null && !url.isEmpty();
    }

    /** 只提取受支持路径的唯一数字 ID，不转发分享参数，也不请求输入的 URL。 */
    static String normalize(String raw) {
        String id = raw.trim();
        var link = LINK.matcher(id);
        if (link.matches()) {
            String query = link.group(1);
            id = null;
            for (String param : query.split("&")) {
                if (!param.startsWith("id=")) continue;
                if (id != null) return null;
                id = param.substring(3);
            }
        }
        if (id == null || !id.matches("[1-9][0-9]{0,15}") || Long.parseLong(id) > 9_007_199_254_740_991L) return null;
        return "https://music.163.com/playlist?id=" + id;
    }

    static YamlConfiguration load(Path file) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file.toFile()); // 不使用出错时静默返回空配置的 loadConfiguration
        return yaml;
    }

    /** 仅在后台单写者调用。基于最新文件修改单个键，避免覆盖管理员尚未重载的其他编辑。 */
    static void save(Path file, String newUrl, Boolean newShuffle) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = load(file);
        if (newUrl != null) yaml.set("idle-playlist.url", newUrl);
        if (newShuffle != null) yaml.set("idle-playlist.shuffle", newShuffle);
        Path tmp = Files.createTempFile(file.toAbsolutePath().getParent(), ".config-", ".tmp");
        try {
            Files.writeString(tmp, yaml.saveToString());
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    IdlePlaylistConfig updated(String newUrl, Boolean newShuffle) {
        return new IdlePlaylistConfig(newUrl == null ? url : newUrl, newShuffle == null ? shuffle : newShuffle, autoSync);
    }
}
