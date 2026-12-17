package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/**
 * 两个独立命令共用的执行器：
 * <ul>
 *   <li>{@code /yuisync join <idOrCode>|share|mute}：无权限要求，仅玩家可用。</li>
 *   <li>{@code /yuisyncadmin}（别名 {@code /ysa}）{@code skip|pause|resume|status|idle|reload|version}：
 *       需要 {@value #ADMIN_PERMISSION}，控制台与玩家均可用。</li>
 * </ul>
 * 参数错误时返回 false，由 Bukkit 显示 plugin.yml 中的 usage。
 */
final class YuiSyncCommand implements CommandExecutor, TabCompleter {
    static final String ADMIN_PERMISSION = "yuisync.admin";
    private static final List<String> PLAYER_SUBS = List.of("join", "share", "mute");
    private static final List<String> ADMIN_SUBS = List.of("skip", "pause", "resume", "status", "idle", "reload", "version");

    private final YuiSyncPlugin plugin;
    private final boolean admin;

    YuiSyncCommand(YuiSyncPlugin plugin, boolean admin) {
        this.plugin = plugin;
        this.admin = admin;
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] args) {
        return admin ? onAdmin(s, args) : onPlayer(s, args);
    }

    // =========================================================================
    // /yuisync

    private boolean onPlayer(CommandSender s, String[] args) {
        if (!(s instanceof Player p)) {
            plugin.send(s, plugin.messages().render("denied"));
            return true;
        }
        if (args.length == 0) return false;
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "join" -> {
                if (args.length != 2 || args[1].isBlank()) return false;
                join(p, args[1].trim());
            }
            case "share", "mute" -> {
                if (args.length != 1) return false;
                if (args[0].equalsIgnoreCase("share")) share(p); else mute(p);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void join(Player p, String target) {
        Messages m = plugin.messages();
        BridgeConfig cfg = plugin.bridgeConfig();
        if (!plugin.hasMod(p.getUniqueId())) {
            String url = cfg == null ? BridgeConfig.DEFAULT_DOWNLOAD_URL : cfg.downloadUrl();
            plugin.send(p, m.render("download", "download_url", url));
            return;
        }
        SyncBridgeClient b = plugin.onlineBridge();
        if (b == null) {
            plugin.send(p, m.render("offline"));
            return;
        }
        b.room(target).whenComplete((room, err) -> {
            Messages msgs = plugin.messages();
            if (err != null) {
                plugin.send(p, msgs.render("offline"));
                return;
            }
            if (room == null) {
                plugin.send(p, msgs.render("missing"));
                return;
            }
            String roomId = TrackText.str(room, "roomId", "");
            String roomCode = TrackText.str(room, "roomCode", "");
            String roomName = TrackText.str(room, "name", "");
            plugin.runFor(p, () -> {
                if (plugin.onlineBridge() != b) {
                    p.sendMessage(plugin.messages().render("offline"));
                    return;
                }
                plugin.sendJoin(p, roomId, roomCode);
                p.sendMessage(msgs.render("join", "room_name", roomName));
            });
        });
    }

    private void share(Player p) {
        Messages m = plugin.messages();
        BridgeConfig cfg = plugin.bridgeConfig();
        SyncBridgeClient b = plugin.onlineBridge();
        if (b == null || cfg == null) {
            plugin.send(p, m.render("offline"));
            return;
        }
        if (!cfg.broadcastEnabled()) {
            plugin.send(p, m.render("denied"));
            return;
        }
        JsonObject l = b.listening(p.getUniqueId());
        String roomId = TrackText.str(l, "roomId", "");
        if (roomId.isEmpty()) {
            plugin.send(p, m.render("no-room"));
            return;
        }
        long left = plugin.acquireShareCooldown(p.getUniqueId(), cfg.shareCooldownSeconds());
        if (left > 0) {
            plugin.send(p, m.render("cooldown", "seconds", Long.toString(left)));
            return;
        }
        plugin.broadcastToUnmuted(m.render("share",
                "player", p.getName(),
                "room_name", TrackText.str(l, "roomName", ""),
                "room_id", roomId));
    }

    private void mute(Player p) {
        Messages m = plugin.messages();
        MuteStore store = plugin.muteStore();
        if (store == null) {
            plugin.send(p, m.render("offline"));
            return;
        }
        boolean nowMuted = store.toggle(p.getUniqueId());
        plugin.send(p, m.render(nowMuted ? "muted" : "unmuted"));
    }

    // =========================================================================
    // /yuisyncadmin（/ysa）

    private boolean onAdmin(CommandSender s, String[] args) {
        boolean authorized = s.hasPermission(ADMIN_PERMISSION);
        if (args.length > 0 && args[0].equalsIgnoreCase("idle")) {
            IdleCommand.execute(authorized, args, plugin.onlineBridge(), plugin.idlePlaylists(), plugin.messages(),
                    line -> plugin.send(s, line));
            return true;
        }
        if (!authorized) {
            plugin.send(s, plugin.messages().render("denied"));
            return true;
        }
        if (args.length != 1) return false;
        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "skip", "pause", "resume" -> control(s, sub);
            case "status" -> status(s);
            case "reload" -> plugin.reload(s);
            case "version" -> version(s);
            default -> {
                return false;
            }
        }
        return true;
    }

    private void control(CommandSender s, String action) {
        SyncBridgeClient b = plugin.onlineBridge();
        if (b == null) {
            plugin.send(s, plugin.messages().render("offline"));
            return;
        }
        b.control(action, s.getName()).whenComplete((res, err) -> {
            Throwable cause = err instanceof java.util.concurrent.CompletionException ? err.getCause() : err;
            if (cause instanceof SyncBridgeClient.BridgeHttpException failure && failure.status() < 500) {
                plugin.send(s, plugin.messages().render("control-error", "reason", failure.getMessage()));
            } else plugin.send(s, plugin.messages().render(err == null ? action : "offline"));
        });
    }

    /** 管理诊断输出：纯文本组件，动态值不经 MiniMessage 解析。 */
    private void status(CommandSender s) {
        BridgeConfig cfg = plugin.bridgeConfig();
        SyncBridgeClient b = plugin.bridge();
        String bridgeState;
        if (cfg == null || !cfg.bridgeEnabled()) bridgeState = "未启用";
        else if (b != null && b.connected()) bridgeState = "已连接";
        else bridgeState = "未连接";
        String publicUrl = cfg == null || cfg.publicUrl() == null ? "未配置" : cfg.publicUrl();

        JsonObject ch = b != null && b.connected() ? b.channel() : null;
        JsonObject track = TrackText.obj(ch, "currentTrack");
        String trackText = track == null ? "无" : TrackText.title(track);
        String artists = TrackText.artists(track);
        if (!artists.isEmpty()) trackText = trackText + " - " + artists;

        Component out = Component.text()
                .append(line("YuiSync 状态", ""))
                .append(Component.newline()).append(line("桥接: ", bridgeState))
                .append(Component.newline()).append(line("同步服地址: ", publicUrl))
                .append(Component.newline()).append(line("官方频道曲目: ", trackText))
                .append(Component.newline()).append(line("官方频道在线: ", TrackText.count(ch, "memberCount")))
                .append(Component.newline()).append(line("本服在线 Mod 玩家: ", Integer.toString(plugin.onlineModCount())))
                .build();
        plugin.send(s, out);
    }

    private void version(CommandSender s) {
        plugin.send(s, Component.text()
                .append(line("YuiSync 插件版本: ", plugin.getPluginMeta().getVersion()))
                .append(Component.newline())
                .append(line("桥接协议版本: ", String.valueOf(BridgePayload.PROTOCOL_VERSION)))
                .build());
    }

    private static Component line(String label, String value) {
        return Component.text(label, NamedTextColor.GRAY).append(Component.text(value, NamedTextColor.WHITE));
    }

    // =========================================================================
    // Tab 补全

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] args) {
        if (args.length == 0) return List.of();
        List<String> subs;
        if (admin) {
            if (!s.hasPermission(ADMIN_PERMISSION)) return List.of();
            if (args.length == 1) subs = ADMIN_SUBS;
            else if (args[0].equalsIgnoreCase("idle")) subs = IdleCommand.completions(args);
            else return List.of();
        } else {
            if (!(s instanceof Player) || args.length != 1) return List.of();
            subs = PLAYER_SUBS;
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return subs.stream().filter(x -> x.startsWith(prefix)).toList();
    }
}
