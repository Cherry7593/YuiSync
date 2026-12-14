package cn.zenoxs.yuisync.plugin;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * PlaceholderAPI：{@code %yuisync_<param>%}。只读桥接内存缓存，线程安全、O(1)、无 I/O。
 *
 * <ul>
 *   <li>{@code playing} / {@code artist} / {@code room}：玩家正在听的曲目标题 / 歌手（" / " 拼接）/ 房间名；无内容时为 empty-text</li>
 *   <li>{@code in_official}：玩家是否在官方频道（true / false）</li>
 *   <li>{@code channel_track} / {@code channel_artist}：官方频道当前曲目；无内容时为 empty-text</li>
 *   <li>{@code channel_listeners}：官方频道在线人数（整数，默认 0）</li>
 * </ul>
 *
 * <p>PlaceholderAPI 是可选前置：插件主类只通过 {@link #hook} / {@link #unhook} 以 {@code Object} 持有本类实例，
 * 未安装 PAPI 时本类永不加载。
 */
final class YuiSyncPlaceholderExpansion extends PlaceholderExpansion {
    private final YuiSyncPlugin plugin;

    private YuiSyncPlaceholderExpansion(YuiSyncPlugin plugin) {
        this.plugin = plugin;
    }

    /** 注册扩展；成功返回句柄（供 {@link #unhook}），失败返回 null。仅在 PAPI 已启用时调用。 */
    static Object hook(YuiSyncPlugin plugin) {
        YuiSyncPlaceholderExpansion e = new YuiSyncPlaceholderExpansion(plugin);
        return e.register() ? e : null;
    }

    static void unhook(Object handle) {
        if (!(handle instanceof YuiSyncPlaceholderExpansion e)) return;
        // PAPI 的 isRegistered() 用 equals 判断，unregister() 按标识删除；不能误删新实例。
        var manager = e.getPlaceholderAPI().getLocalExpansionManager();
        if (manager.findExpansionByIdentifier(e.getIdentifier()).orElse(null) == e && !e.unregister()) {
            e.plugin.getLogger().warning("注销 PlaceholderAPI 扩展失败: " + e.getIdentifier());
        }
    }

    @Override
    public @NotNull String getIdentifier() {
        return "yuisync";
    }

    @Override
    public @NotNull String getAuthor() {
        return "Chryui";
    }

    @Override
    public @NotNull String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public @Nullable String onRequest(OfflinePlayer player, @NotNull String params) {
        BridgeConfig cfg = plugin.bridgeConfig();
        String empty = cfg == null ? "" : cfg.emptyText();
        return PlaceholderValues.get(plugin.bridge(), player == null ? null : player.getUniqueId(), params, empty);
    }
}
