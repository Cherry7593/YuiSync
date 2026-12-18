package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.core.Messages;
import cn.zenoxs.yuisync.core.StatusReport;
import cn.zenoxs.yuisync.core.YuiSyncClient;
import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol;
import cn.zenoxs.yuisync.core.model.TrackRef;
import cn.zenoxs.yuisync.core.netease.NeteaseClient;
import cn.zenoxs.yuisync.core.netease.NeteaseTrack;
import cn.zenoxs.yuisync.core.room.RoomSnapshot;
import cn.zenoxs.yuisync.core.sync.SyncException;
import cn.zenoxs.yuisync.core.ui.Labels;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;

import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 原型指令 {@code /yuisync}（4C 前的测试入口）。所有网络与音频操作都是异步的，结果回到主线程再提示，指令本身立即返回。
 */
final class YuiSyncCommands {
    private YuiSyncCommands() {
    }

    // 直接使用 Brigadier 构造器：Fabric API 在 26.x 把 ClientCommandManager 更名为 ClientCommands，这样两版本无需条件编译。
    private static LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) {
        return LiteralArgumentBuilder.literal(name);
    }

    private static <T> RequiredArgumentBuilder<FabricClientCommandSource, T> argument(String name, ArgumentType<T> type) {
        return RequiredArgumentBuilder.argument(name, type);
    }

    static void register(CommandDispatcher<FabricClientCommandSource> d, YuiSyncSession session) {
        d.register(literal("yuisync")
                .executes(ctx -> help())
                .then(literal("connect")
                        .then(argument("args", StringArgumentType.greedyString())
                                .executes(ctx -> connect(session, StringArgumentType.getString(ctx, "args")))))
                .then(literal("create")
                        .executes(ctx -> create(session, null))
                        .then(argument("name", StringArgumentType.greedyString())
                                .executes(ctx -> create(session, StringArgumentType.getString(ctx, "name")))))
                .then(literal("join")
                        .then(argument("target", StringArgumentType.word())
                                .executes(ctx -> join(session, StringArgumentType.getString(ctx, "target")))))
                .then(literal("leave")
                        .executes(ctx -> run(() -> session.client().leaveRoom(), x -> Messages.LEFT_ROOM)))
                .then(literal("add")
                        // greedyString：歌单链接含 :/?&= 等字符，word() 无法解析。
                        .then(argument("track", StringArgumentType.greedyString())
                                .suggests((ctx, b) -> {
                                    for (String s : new String[]{"tone-a", "tone-b", "tone-c", "ncm:", "playlist:"}) b.suggest(s);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> add(session, StringArgumentType.getString(ctx, "track")))))
                .then(literal("search")
                        .then(argument("keyword", StringArgumentType.greedyString())
                                .executes(ctx -> search(session, StringArgumentType.getString(ctx, "keyword")))))
                .then(literal("login").executes(ctx -> {
                    session.startLogin();
                    return 1;
                }))
                .then(literal("logout").executes(ctx -> run(session::logout, x -> Messages.NETEASE_LOGGED_OUT)))
                .then(literal("play").executes(ctx -> run(() -> session.client().play(), x -> "继续播放")))
                .then(literal("pause").executes(ctx -> run(() -> session.client().pause(), x -> "已暂停")))
                .then(literal("seek")
                        .then(argument("seconds", DoubleArgumentType.doubleArg(0))
                                .executes(ctx -> {
                                    double sec = DoubleArgumentType.getDouble(ctx, "seconds");
                                    return run(() -> session.client().seek(Math.round(sec * 1000)),
                                            x -> String.format(Locale.ROOT, "已跳转到 %.1f 秒", sec));
                                })))
                .then(literal("skip").executes(ctx -> run(() -> session.client().skip(), x -> "已切到下一首")))
                .then(literal("voteskip").executes(ctx -> run(() -> session.client().voteSkip(), Messages::voteSkipResult)))
                .then(literal("volume")
                        .then(argument("percent", IntegerArgumentType.integer(0, 100))
                                .executes(ctx -> {
                                    int v = IntegerArgumentType.getInteger(ctx, "percent");
                                    session.setVolume(v);
                                    McBridge.chat("音量已设为 " + v + "%");
                                    return 1;
                                })))
                .then(literal("device")
                        .executes(ctx -> device(session, null))
                        .then(argument("name", StringArgumentType.greedyString())
                                .executes(ctx -> device(session, StringArgumentType.getString(ctx, "name").strip()))))
                .then(literal("duck")
                        .then(literal("on").executes(ctx -> duck(session, true)))
                        .then(literal("off").executes(ctx -> duck(session, false))))
                .then(literal("fm")
                        .then(literal("on").executes(ctx -> session.ncm().fmStart() ? 1 : 0))
                        .then(literal("off").executes(ctx -> {
                            session.ncm().fmStop();
                            return 1;
                        }))
                        .then(literal("next").executes(ctx -> fmNext(session)))
                        .then(literal("trash").executes(ctx -> {
                            if (!session.ncm().fmTrash(session.client().rooms().snapshot())) McBridge.chat(Labels.NOTHING_PLAYING, ChatFormatting.GRAY);
                            return 1;
                        })))
                .then(literal("status").executes(ctx -> status(session)))
                // 客户端不注册 share / mute：它们属于 MC 服务端插件。Fabric 对「已知根指令 + 未知子指令」会报错而不是
                // 透传，所以用兜底参数把未知子指令（含聊天栏点击的 [静音]）原样转发给服务端；字面子指令优先匹配，不受影响。
                .then(argument("serverArgs", StringArgumentType.greedyString())
                        .executes(ctx -> forwardToServer(StringArgumentType.getString(ctx, "serverArgs")))));
    }

    /** 本服装有 YuiSync 插件时交给服务端校验并下发 OPEN_JOIN_ROOM；否则本地入房（兼容房间码与 roomId）。 */
    private static int join(YuiSyncSession session, String target) {
        if (session.serverBridgeActive() && McBridge.sendServerCommand("yuisync join " + target)) return 1;
        return run(() -> joinLocal(session, target), s -> Messages.JOINED_ROOM);
    }

    private static CompletableFuture<RoomSnapshot> joinLocal(YuiSyncSession session, String raw) {
        String arg = raw.trim();
        YuiSyncClient c = session.client();
        boolean codeFirst = ServerBridgeProtocol.looksLikeRoomCode(arg);
        CompletableFuture<RoomSnapshot> first = codeFirst ? c.joinRoom(arg) : c.joinRoomById(arg);
        return first.exceptionallyCompose(e -> {
            if (!SyncException.hasCode(e, "ROOM_NOT_FOUND")) return CompletableFuture.failedFuture(e);
            return codeFirst ? c.joinRoomById(arg) : c.joinRoom(arg);
        });
    }

    /** 未知子指令（share / mute 等服务端插件指令）：多人服中原样转发，否则显示用法。 */
    private static int forwardToServer(String args) {
        if (McBridge.sendServerCommand("yuisync " + args)) return 1;
        return help();
    }

    private static int help() {
        McBridge.chat("用法：connect <地址> [dev] · create [名称] · join <房间码|房间ID> · leave · login · logout · search <关键词> · "
                + "add <ncm:歌曲ID|playlist:歌单ID|歌单链接|tone-a> · fm <on|off|next|trash> · play · pause · seek <秒> · skip · voteskip · volume <0-100> · device [default|auto|名称] · duck <on|off> · status",
                ChatFormatting.GRAY);
        return 1;
    }

    private static int connect(YuiSyncSession session, String args) {
        String[] parts = args.trim().split("\\s+");
        String url = parts[0];
        boolean dev = parts.length > 1 && parts[1].equalsIgnoreCase("dev");
        McBridge.chat("正在连接同步服 " + url + (dev ? "（开发模式，跳过 Mojang 校验）" : "") + "…", ChatFormatting.GRAY);
        return run(() -> session.connect(url, dev), x -> Messages.CONNECTED);
    }

    private static int create(YuiSyncSession session, String name) {
        return run(() -> session.client().createRoom(name),
                s -> "已创建房间 " + s.roomCode() + "（" + s.name() + "），好友可凭房间码加入");
    }

    private static int add(YuiSyncSession session, String raw) {
        String arg = raw.trim();
        OptionalLong playlist = NeteaseClient.parsePlaylistId(arg);
        if (playlist.isPresent()) return addPlaylist(session, playlist.getAsLong());
        if (arg.regionMatches(true, 0, "ncm:", 0, 4)) {
            long id;
            try {
                id = Long.parseLong(arg.substring(4));
            } catch (NumberFormatException e) {
                McBridge.chatError("歌曲 ID 应为数字，例如 ncm:186016");
                return 0;
            }
            return run(() -> session.async(() -> session.netease().songDetail(id)
                            .orElseThrow(() -> new SyncException("ITEM_NOT_FOUND", "没有找到这首歌")))
                    .thenCompose(t -> session.client().addTrack(t.ref())), x -> Messages.QUEUED);
        }
        return run(() -> session.client().addTestTrack(arg), t -> Messages.QUEUED);
    }

    /** 拉取歌单（前 100 首）并整批入队，回显加入数量。 */
    private static int addPlaylist(YuiSyncSession session, long id) {
        // 发起时绑定目标房间：歌单加载期间若已切房，整批拒绝而不是投进新房间。
        RoomSnapshot target = session.client().rooms().snapshot();
        String roomId = target == null ? null : target.roomId();
        session.async(() -> session.netease().playlistDetail(id)).whenComplete((d, e) -> {
            if (e != null) {
                McBridge.chatError(Messages.PLAYLIST_LOAD_FAILED);
                return;
            }
            List<TrackRef> refs = d.tracks().stream().map(NeteaseTrack::ref).toList();
            if (refs.isEmpty()) {
                McBridge.chat(Messages.PLAYLIST_EMPTY, ChatFormatting.GRAY);
                return;
            }
            session.client().addTracks(refs, roomId).whenComplete((r, err) -> {
                if (err != null) McBridge.chatError(queueError(err));
                else McBridge.chat(Messages.batchQueued(r),
                        r.addedCount() > 0 && r.skippedCount() == 0 ? ChatFormatting.GREEN : ChatFormatting.GOLD);
            });
        });
        return 1;
    }

    /** 队列已满用定稿文案，其余错误照常描述。 */
    private static String queueError(Throwable e) {
        return SyncException.hasCode(e, "QUEUE_FULL") ? Messages.QUEUE_FULL : SyncException.describe(e);
    }

    private static int fmNext(YuiSyncSession session) {
        session.ncm().fmRefresh().thenAccept(list -> {
            for (NeteaseTrack t : list) {
                List<String> ar = t.ref().artists();
                McBridge.chat("ncm:" + t.id() + "  " + t.ref().title() + (ar.isEmpty() ? "" : " - " + String.join(" / ", ar)),
                        ChatFormatting.WHITE);
            }
        });
        return 1;
    }

    private static int search(YuiSyncSession session, String keyword) {
        session.async(() -> session.netease().search(keyword, 8, 0)).whenComplete((list, e) -> {
            if (e != null) {
                McBridge.chatError(SyncException.describe(e));
                return;
            }
            if (list.isEmpty()) {
                McBridge.chat(Messages.NO_SEARCH_RESULT);
                return;
            }
            for (NeteaseTrack t : list) {
                List<String> ar = t.ref().artists();
                McBridge.chat("ncm:" + t.id() + "  " + t.ref().title() + (ar.isEmpty() ? "" : " - " + String.join(" / ", ar))
                        + (t.vipOnly() ? "  [VIP]" : ""), t.vipOnly() ? ChatFormatting.GOLD : ChatFormatting.WHITE);
            }
        });
        return 1;
    }

    private static int device(YuiSyncSession session, String name) {
        boolean reset = "default".equalsIgnoreCase(name) || "auto".equalsIgnoreCase(name);
        session.audioDevice(reset ? "" : name).whenComplete((status, error) -> {
            if (error != null) {
                McBridge.chatError(SyncException.describe(error));
                return;
            }
            String configured = status.configured();
            if (name == null) {
                String label = configured.isEmpty() ? Messages.DEVICE_SYSTEM : configured;
                McBridge.chat((status.fallback() ? Messages.DEVICE_FALLBACK : Messages.DEVICE_CURRENT).formatted(label));
                McBridge.chat(Messages.DEVICE_LIST + String.join("、", status.available()), ChatFormatting.GRAY);
            } else if (status.fallback()) {
                McBridge.chat(Messages.DEVICE_MISSING.formatted(configured), ChatFormatting.GOLD);
            } else {
                McBridge.chat(configured.isEmpty() ? Messages.DEVICE_RESET : Messages.DEVICE_SET.formatted(configured),
                        ChatFormatting.GREEN);
            }
        });
        return 1;
    }

    private static int duck(YuiSyncSession session, boolean on) {
        session.setDuck(on);
        McBridge.chat(on ? "失焦降音已开启" : "失焦降音已关闭");
        return 1;
    }

    private static int status(YuiSyncSession session) {
        StatusReport r = session.client().status();
        for (String line : r.lines()) McBridge.chat(line, ChatFormatting.WHITE);
        McBridge.chat(Labels.TAB_FM + "：" + (session.ncm().fm().active() ? Labels.FM_ACTIVE : "未开启"), ChatFormatting.WHITE);
        return 1;
    }

    /** 发起异步操作；成功 / 失败都回到主线程用简洁中文提示。 */
    private static <T> int run(Supplier<CompletableFuture<T>> op, Function<T, String> ok) {
        CompletableFuture<T> f;
        try {
            f = op.get();
        } catch (RuntimeException e) {
            McBridge.chatError(SyncException.describe(e));
            return 0;
        }
        f.whenComplete((v, e) -> {
            if (e != null) McBridge.chatError(SyncException.describe(e));
            else McBridge.chat(ok.apply(v), ChatFormatting.GREEN);
        });
        return 1;
    }
}
