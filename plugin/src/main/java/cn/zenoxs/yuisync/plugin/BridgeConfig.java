package cn.zenoxs.yuisync.plugin;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

/**
 * config.yml 的不可变快照与校验。各项独立校验：某一项无效只禁用对应功能，并记入 {@link #warnings()}。
 *
 * @param publicUrl          下发给客户端的同步服公网地址；未配置或无效时为 null（不推送 SERVER_HELLO）
 * @param internalUri        插件连接同步服的地址（留空复用 publicUrl）；无效时为 null
 * @param bridgeToken        桥接令牌；为空则不连桥接
 * @param autoPushServerUrl  玩家进服后是否自动推送 SERVER_HELLO
 * @param idlePlaylist       空闲歌单来源和自动同步策略
 * @param broadcastEnabled   是否开启频道切歌 / 分享播报
 * @param includeIdleTracks  是否播报兜底歌单曲目
 * @param channelCooldownSeconds 频道播报全局冷却（秒）
 * @param shareCooldownSeconds   玩家分享个人冷却（秒）
 * @param downloadUrl        未安装客户端时的引导链接（无效时回退默认值）
 * @param emptyText          PlaceholderAPI 无内容时返回的文本
 * @param messages           消息模板（MiniMessage）
 * @param warnings           校验过程中产生的告警，供插件打印
 */
record BridgeConfig(
        String publicUrl,
        URI internalUri,
        String bridgeToken,
        boolean autoPushServerUrl,
        IdlePlaylistConfig idlePlaylist,
        boolean broadcastEnabled,
        boolean includeIdleTracks,
        long channelCooldownSeconds,
        long shareCooldownSeconds,
        String downloadUrl,
        String emptyText,
        Map<String, String> messages,
        List<String> warnings) {

    static final String DEFAULT_DOWNLOAD_URL = "https://github.com";

    @Override public String toString() {
        return "BridgeConfig[bridgeEnabled=" + bridgeEnabled() + ", autoPush=" + autoPushServerUrl + "]";
    }

    static final class Invalid extends Exception {
        Invalid(String message) {
            super(message);
        }
    }

    /** 公网地址有效且开启自动推送时，进服才推送 SERVER_HELLO。 */
    boolean shouldPushHello() {
        return autoPushServerUrl && publicUrl != null;
    }

    /** 令牌非空且连接地址有效时才连桥接。 */
    boolean bridgeEnabled() {
        return internalUri != null && !bridgeToken.isEmpty();
    }

    static BridgeConfig parse(FileConfiguration c) {
        List<String> warnings = new ArrayList<>();

        String publicRaw = c.getString("sync-server.public-url", "").trim();
        String publicUrl = null;
        URI publicUri = null;
        if (publicRaw.isEmpty()) {
            warnings.add("sync-server.public-url 未配置，不会向客户端推送同步服地址");
        } else {
            try {
                publicUri = validatePublic(publicRaw, "sync-server.public-url");
                publicUrl = publicUri.toString();
            } catch (Invalid e) {
                warnings.add(e.getMessage());
            }
        }

        String internalRaw = c.getString("sync-server.internal-url", "").trim();
        URI internalUri = null;
        if (internalRaw.isEmpty()) {
            internalUri = publicUri;
        } else {
            try {
                internalUri = validateInternal(internalRaw, "sync-server.internal-url");
            } catch (Invalid e) {
                warnings.add(e.getMessage());
            }
        }

        String token = c.getString("sync-server.bridge-token", "").trim();
        if (token.isEmpty()) {
            warnings.add("sync-server.bridge-token 为空，不连接同步服桥接");
        } else if (token.chars().anyMatch(ch -> ch <= 0x20 || ch > 0x7e)) {
            warnings.add("sync-server.bridge-token 需要可打印 ASCII 且不含空白，不连接同步服桥接");
            token = "";
        } else if (internalUri == null) {
            warnings.add("同步服连接地址无效（internal-url / public-url），不连接同步服桥接");
        }

        boolean autoPush = c.getBoolean("sync-server.auto-push-server-url", true);
        boolean broadcast = c.getBoolean("broadcast.enabled", true);
        boolean idle = c.getBoolean("broadcast.include-idle-tracks", false);
        long channelCd = Math.max(0, c.getLong("broadcast.channel-cooldown-seconds", 10));
        long shareCd = Math.max(0, c.getLong("broadcast.share-cooldown-seconds", 30));

        String downloadRaw = c.getString("client.download-url", DEFAULT_DOWNLOAD_URL).trim();
        String downloadUrl = DEFAULT_DOWNLOAD_URL;
        if (!downloadRaw.isEmpty()) {
            try {
                downloadUrl = validatePublic(downloadRaw, "client.download-url").toString();
            } catch (Invalid e) {
                warnings.add(e.getMessage() + "，回退为 " + DEFAULT_DOWNLOAD_URL);
            }
        }

        String emptyText = c.getString("placeholders.empty-text", "");
        if (emptyText == null) emptyText = "";

        return new BridgeConfig(publicUrl, internalUri, token, autoPush, IdlePlaylistConfig.parse(c, warnings), broadcast, idle,
                channelCd, shareCd, downloadUrl, emptyText, readMessages(c), List.copyOf(warnings));
    }

    /** 读取 messages 段（含 jar 内默认值里有、用户文件里缺的键）。 */
    private static Map<String, String> readMessages(FileConfiguration c) {
        Map<String, String> msgs = new LinkedHashMap<>();
        ConfigurationSection s = c.getConfigurationSection("messages");
        if (s == null) return Map.of();
        Set<String> keys = new LinkedHashSet<>();
        ConfigurationSection defaults = s.getDefaultSection();
        if (defaults != null) keys.addAll(defaults.getKeys(false));
        keys.addAll(s.getKeys(false));
        for (String k : keys) {
            String v = s.getString(k);
            if (v != null) msgs.put(k, v);
        }
        return Map.copyOf(msgs);
    }

    /** 公开地址：https 任意主机，或 http 仅限 localhost / 127.0.0.1；不得含用户信息、查询串或片段。 */
    static URI validatePublic(String raw, String field) throws Invalid {
        URI u = parseBase(raw, field);
        String scheme = u.getScheme().toLowerCase(Locale.ROOT);
        String host = u.getHost().toLowerCase(Locale.ROOT);
        if (scheme.equals("https")) return u;
        if (scheme.equals("http") && (host.equals("localhost") || host.equals("127.0.0.1"))) return u;
        throw new Invalid(field + " 必须是 https，或 localhost / 127.0.0.1 的 http");
    }

    /** 内网连接地址：http / https 任意主机（运维内网可用 http）；同样不得含用户信息、查询串或片段。 */
    static URI validateInternal(String raw, String field) throws Invalid {
        URI u = parseBase(raw, field);
        String scheme = u.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("https") || scheme.equals("http")) return u;
        throw new Invalid(field + " 必须是 http(s) URL");
    }

    private static URI parseBase(String raw, String field) throws Invalid {
        URI u;
        try {
            u = new URI(raw);
        } catch (URISyntaxException e) {
            throw new Invalid(field + " 不是合法 URL");
        }
        if (u.getScheme() == null) throw new Invalid(field + " 缺少协议（http/https）");
        if (u.getHost() == null || u.getHost().isEmpty()) throw new Invalid(field + " 缺少主机名");
        if (u.getRawUserInfo() != null) throw new Invalid(field + " 不允许包含用户信息 / 凭证");
        if (u.getRawQuery() != null) throw new Invalid(field + " 不允许包含查询串");
        if (u.getRawFragment() != null) throw new Invalid(field + " 不允许包含片段（#）");
        return u;
    }
}
