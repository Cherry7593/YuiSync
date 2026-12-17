package cn.zenoxs.yuisync.plugin;

import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

import static java.util.Map.entry;

final class Messages {
    static final String PREFIX = "<#DDDDDD>≡ <#FFBB55><bold>YuiSync</bold> <#DDDDDD>» ";
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final Map<String, String> DEFAULTS = Map.ofEntries(
        entry("channel", "<prefix><#E2E8F0>官方频道正在播放 <#FFBB55><title><#9AA3A8> - <artist> <click:run_command:'/yuisync join <room_id>'><hover:show_text:'<#E2E8F0>点击立即加入官方频道一起听'><#6FDB8A>[加入一起听]</hover></click> <click:run_command:'/yuisync mute'><hover:show_text:'<#9AA3A8>点击关闭音乐播报提醒'><#9AA3A8>[静音]</hover></click>"),
        entry("share", "<prefix><#FFBB55><player> <#E2E8F0>邀请大家一起听歌：<#FFBB55><room_name> <click:run_command:'/yuisync join <room_id>'><hover:show_text:'<#E2E8F0>点击加入「<room_name>」一起听'><#6FDB8A>[加入一起听]</hover></click>"),
        entry("join", "<prefix><#6FDB8A>✔ <#E2E8F0>正在为你切入 <#FFBB55><room_name><#E2E8F0>，按 K 键可随时查看播放面板"),
        entry("download", "<prefix><#FFC53D>⚠ <#E2E8F0>你需要安装 YuiSync 客户端 Mod 才能一起听歌 <click:open_url:'<download_url>'><hover:show_text:'<#E2E8F0>点击打开下载页面'><#6FDB8A>[前往下载]</hover></click>"),
        entry("missing", "<prefix><#FF6B6B>✖ <#E2E8F0>没有找到这个听歌房间，可能已经关闭了"),
        entry("no-room", "<prefix><#FFC53D>⚠ <#E2E8F0>你目前不在任何在线听歌房间里，先按 K 键建个房吧"),
        entry("cooldown", "<prefix><#FFC53D>⚠ <#E2E8F0>分享太频繁啦，请 <seconds> 秒后再试"),
        entry("offline", "<prefix><#FFC53D>⚠ <#E2E8F0>音乐同步服务暂时离线，请稍后再试"),
        entry("muted", "<prefix><#9AA3A8>✔ 已关闭音乐播报提醒，随时可输入 /yuisync mute 重新开启"),
        entry("unmuted", "<prefix><#6FDB8A>✔ <#E2E8F0>已恢复音乐播报提醒"),
        entry("skip", "<prefix><#6FDB8A>✔ <#E2E8F0>已切到官方频道下一首"),
        entry("pause", "<prefix><#6FDB8A>✔ <#E2E8F0>已暂停官方频道播放"),
        entry("resume", "<prefix><#6FDB8A>✔ <#E2E8F0>已继续官方频道播放"),
        entry("reload", "<prefix><#6FDB8A>✔ <#E2E8F0>已重载配置并刷新同步服连接"),
        entry("idle-loading", "正在拉取并同步服务器空闲歌单，请稍候…"),
        entry("idle-updated", "已更新服务器空闲歌单为「<name>」（共 <count> 首，<mode>）"),
        entry("idle-skipped", "，已自动跳过 <skipped> 首不可播曲目"),
        entry("idle-shuffle", "已将服务器空闲歌单切换为<mode>"),
        entry("idle-status", "当前服务器空闲歌单：「<name>」｜ 共 <count> 首 ｜ <mode> ｜ 来源：<source>"),
        entry("idle-disabled", "当前服务器未启用空闲歌单"),
        entry("idle-error", "更新空闲歌单失败：<reason>"),
        entry("idle-usage", "用法：/ysa idle <status|set <网易云歌单链接或ID>|reload|shuffle <on|off>>"),
        entry("control-error", "<prefix><#FF6B6B>✖ <#E2E8F0><reason>"),
        entry("denied", "<prefix><#FF6B6B>✖ <#E2E8F0>你没有执行这项管理操作的权限")
    );
    private final Map<String, String> overrides;

    Messages(Map<String, String> overrides) { this.overrides = Map.copyOf(overrides); }

    Component render(String key, String... pairs) {
        String template = overrides.get(key);
        if (template == null || template.isBlank()) template = DEFAULTS.get(key);
        var tags = TagResolver.builder().resolver(Placeholder.parsed("prefix", PREFIX));
        for (int i = 0; i < pairs.length; i += 2) {
            String name = pairs[i], value = pairs[i + 1];
            tags.resolver(Placeholder.unparsed(name, value));
            // click 的引号参数是字面量，不会二次解析占位符。直接构造点击事件，不把值拼入模板。
            if (name.equals("room_id") || name.equals("download_url")) {
                tags.resolver(TagResolver.resolver("click", (args, ctx) -> {
                    String action = args.popOr("缺少点击动作").value();
                    String target = args.hasNext() ? args.pop().value() : "";
                    if (action.equals("run_command") && target.equals("/yuisync join <room_id>") && name.equals("room_id")) {
                        return value.matches("[a-zA-Z0-9_-]{1,64}") ? Tag.styling(ClickEvent.runCommand("/yuisync join " + value)) : Tag.styling();
                    }
                    if (action.equals("open_url") && target.equals("<download_url>") && name.equals("download_url")) {
                        return Tag.styling(ClickEvent.openUrl(value)); // BridgeConfig 已校验
                    }
                    args.reset();
                    return TagResolver.standard().resolve("click", args, ctx);
                }));
            }
        }
        return MM.deserialize(template, tags.build());
    }
}
