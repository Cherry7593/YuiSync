package cn.zenoxs.yuisync.plugin;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;

/** /ysa idle 的参数与反馈。所有回复由调用者通过插件的 Folia 调度器投递。 */
record IdleCommand(String action, String url, Boolean shuffle) {
    private static final List<String> SUBS = List.of("status", "set", "reload", "shuffle");

    static List<String> completions(String[] args) {
        if (args.length == 2) return SUBS;
        if (args.length == 3 && args[1].equalsIgnoreCase("shuffle")) return List.of("on", "off");
        return List.of();
    }

    static void execute(boolean authorized, String[] args, SyncBridgeClient online, IdlePlaylistManager manager,
                        Messages messages, Consumer<Component> reply) {
        if (!authorized) {
            reply.accept(messages.render("denied"));
            return;
        }
        String action = args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "";
        IdleCommand cmd = switch (action) {
            case "status", "reload" -> args.length == 2 ? new IdleCommand(action, null, null) : null;
            case "set" -> args.length == 3 ? new IdleCommand(action, IdlePlaylistConfig.normalize(args[2]), null) : null;
            case "shuffle" -> args.length == 3 && (args[2].equalsIgnoreCase("on") || args[2].equalsIgnoreCase("off"))
                    ? new IdleCommand(action, null, args[2].equalsIgnoreCase("on")) : null;
            default -> null;
        };
        if (cmd == null) {
            reply.accept(messages.render("idle-usage"));
            return;
        }
        if (action.equals("set") && cmd.url == null) {
            reply.accept(messages.render("idle-error", "reason", IdlePlaylistConfig.INVALID_SOURCE));
            return;
        }
        if (online == null) {
            reply.accept(messages.render("idle-error", "reason", "音乐同步服务暂时离线，请稍后再试"));
            return;
        }
        if (action.equals("set") || action.equals("reload")) reply.accept(messages.render("idle-loading"));
        if (!manager.submit(online, cmd, (result, failure) -> reply.accept(failure == null
                ? cmd.success(messages, result) : messages.render("idle-error", "reason", failure)))) {
            reply.accept(messages.render("idle-error", "reason", "桥接连接已更换，请重试"));
        }
    }

    private Component success(Messages messages, IdlePlaylist result) {
        String mode = result.shuffle() ? "随机播放" : "顺序播放";
        if (action.equals("shuffle")) return messages.render("idle-shuffle", "mode", mode);
        if (!result.enabled()) return messages.render("idle-disabled");
        boolean status = action.equals("status");
        Component line = messages.render(status ? "idle-status" : "idle-updated",
                "name", result.name(), "count", Integer.toString(result.trackCount()), "mode", mode,
                "source", result.url() == null ? "本地文件" : result.url());
        if (!status && result.skipped() > 0) {
            line = line.append(messages.render("idle-skipped", "skipped", Integer.toString(result.skipped())));
        }
        return line;
    }
}
