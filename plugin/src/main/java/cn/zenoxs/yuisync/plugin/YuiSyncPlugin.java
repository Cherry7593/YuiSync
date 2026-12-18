package cn.zenoxs.yuisync.plugin;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.kyori.adventure.text.Component;
import org.bstats.bukkit.Metrics;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

/**
 * YuiSync Paper/Folia 插件：官方频道播报、/yuisync 与 /yuisyncadmin 命令、可选 PAPI、Mod 握手。
 *
 * <p>线程约定：网络 I/O 全在 {@link SyncBridgeClient} 自有线程；凡是给玩家发消息 / 插件消息都走实体调度器，
 * 控制台与在线玩家遍历走全局区域调度器。
 */
public final class YuiSyncPlugin extends JavaPlugin implements Listener, PluginMessageListener {
    public static final String CHANNEL = "yuisync:bridge";
    /** 桥接未连上 / 频道未启用时 SERVER_HELLO 使用的默认官方频道标识（与同步服默认值一致）。 */
    static final String DEFAULT_CHANNEL_ROOM_ID = "server-channel";
    static final String DEFAULT_CHANNEL_ROOM_CODE = "SERVER";
    static final String MUTE_FILE = "muted-players.json";
    private static final long HELLO_DELAY_TICKS = 40L;

    /** 已发来 CLIENT_HELLO 的玩家（跨 /yuisyncadmin reload 保留，退出时清理）。 */
    private final Set<UUID> modPlayers = ConcurrentHashMap.newKeySet();
    /** 玩家 → 最近一次分享的 nanoTime。 */
    private final Cooldowns shares = new Cooldowns(System::nanoTime);
    private volatile PlayerTasks playerTasks;
    private boolean stopping, reloading; // configLock 保护
    private volatile IdlePlaylistManager idlePlaylists;
    /** 正在后台关闭的旧桥接（reload 时异步关，onDisable 兜底同步关）。 */
    private final Set<SyncBridgeClient> retiringBridges = ConcurrentHashMap.newKeySet();
    /** 上次官方频道播报的 nanoTime；0 表示从未播报。 */
    private final AtomicLong lastChannelBroadcast = new AtomicLong();
    private final Object configLock = new Object();

    private volatile BridgeConfig config;
    private volatile Messages messages = new Messages(Map.of());
    private volatile SyncBridgeClient bridge;
    private volatile MuteStore muteStore;
    /** PAPI 扩展句柄；以 Object 持有，避免未装 PAPI 时加载其类型。 */
    private Object placeholderHandle;
    private Metrics metrics;

    @Override
    public void onEnable() {
        synchronized (configLock) { stopping = reloading = false; }
        playerTasks = new PlayerTasks(this);
        idlePlaylists = new IdlePlaylistManager(getDataFolder().toPath().resolve("config.yml"), getLogger());
        try {
            muteStore = new MuteStore(getDataFolder().toPath().resolve(MUTE_FILE));
        } catch (IOException e) {
            getLogger().warning("无法加载 " + MUTE_FILE + "，静音功能不可用: " + e.getMessage());
        }

        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
        getServer().getPluginManager().registerEvents(this, this);

        registerCommand("yuisync", new YuiSyncCommand(this, false));
        registerCommand("yuisyncadmin", new YuiSyncCommand(this, true));

        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            try {
                placeholderHandle = YuiSyncPlaceholderExpansion.hook(this);
                if (placeholderHandle == null) getLogger().warning("PlaceholderAPI 扩展注册失败");
            } catch (LinkageError | RuntimeException e) {
                getLogger().warning("PlaceholderAPI 扩展注册失败: " + e);
            }
        }

        try {
            metrics = new Metrics(this, 36133);
        } catch (LinkageError | RuntimeException e) {
            getLogger().warning("初始化 bStats 失败: " + e);
        }

        reload(null); // 首次生成配置和后续重载共用后台单写线程
    }

    private void registerCommand(String name, YuiSyncCommand handler) {
        PluginCommand cmd = getCommand(name);
        if (cmd == null) {
            getLogger().severe("plugin.yml 未声明命令 /" + name);
            return;
        }
        cmd.setExecutor(handler);
        cmd.setTabCompleter(handler);
    }

    @Override
    public void onDisable() {
        synchronized (configLock) { stopping = true; }
        if (metrics != null) {
            try {
                metrics.shutdown();
            } catch (LinkageError | RuntimeException e) {
                getLogger().warning("关闭 bStats 失败: " + e);
            } finally {
                metrics = null;
            }
        }
        if (idlePlaylists != null) idlePlaylists.close();
        PlayerTasks tasks = playerTasks;
        if (tasks != null) tasks.close();
        Object handle = placeholderHandle;
        placeholderHandle = null;
        if (handle != null) {
            try {
                YuiSyncPlaceholderExpansion.unhook(handle);
            } catch (LinkageError | RuntimeException e) {
                getLogger().warning("注销 PlaceholderAPI 扩展失败: " + e);
            }
        }

        getServer().getMessenger().unregisterIncomingPluginChannel(this);
        getServer().getMessenger().unregisterOutgoingPluginChannel(this);
        HandlerList.unregisterAll((Plugin) this);

        Bukkit.getGlobalRegionScheduler().cancelTasks(this);
        Bukkit.getAsyncScheduler().cancelTasks(this);

        SyncBridgeClient b;
        synchronized (configLock) {
            b = bridge;
            bridge = null;
            config = null;
        }
        closeQuietly(b);
        for (SyncBridgeClient old : retiringBridges) closeQuietly(old);
        retiringBridges.clear();

        MuteStore store = muteStore;
        muteStore = null;
        if (store != null) {
            try {
                store.close();
            } catch (RuntimeException e) {
                getLogger().warning("保存 " + MUTE_FILE + " 失败: " + e.getMessage());
            }
        }
        shares.clear();
        modPlayers.clear();
        lastChannelBroadcast.set(0);
    }

    // ---- 配置 / 热加载 ----

    /** 重新读取 config.yml 并应用；保留 Mod 玩家集合，给在线玩家重发握手。 */
    void reload(CommandSender sender) {
        synchronized (configLock) {
            if (stopping || reloading) return;
            reloading = true;
            idlePlaylists.reload(sender == null ? this::saveDefaultConfig : null, cfg -> {
                if (!isEnabled()) return;
                Bukkit.getGlobalRegionScheduler().run(this, task -> {
                    try {
                        synchronized (configLock) { if (stopping) return; }
                        if (cfg == null) {
                            if (sender != null) send(sender, Component.text("无法重载 config.yml，保留现有配置"));
                            return;
                        }
                        applyConfig(cfg);
                        resendHelloToOnlinePlayers();
                        if (sender != null) send(sender, messages.render("reload"));
                    } finally {
                        synchronized (configLock) { reloading = false; }
                    }
                });
            });
        }
    }

    private void applyConfig(BridgeConfig cfg) {
        for (String w : cfg.warnings()) getLogger().warning(w);
        SyncBridgeClient retired = null;
        synchronized (configLock) {
            if (stopping) return;
            config = cfg;
            messages = new Messages(cfg.messages());
            PluginCommand admin = getCommand("yuisyncadmin");
            if (admin != null) admin.permissionMessage(messages.render("denied"));
            retired = bridge;
            if (retired != null) retiringBridges.add(retired);
            bridge = cfg.bridgeEnabled() ? startBridge(cfg) : null;
        }
        if (retired != null) retireAsync(retired);
    }

    private SyncBridgeClient startBridge(BridgeConfig target) {
        SyncBridgeClient client = null;
        try {
            client = new SyncBridgeClient(target.internalUri(), target.bridgeToken(), ch -> {
                if (config == target) onChannel(ch);
            });
            idlePlaylists.bind(client, target.idlePlaylist());
            client.start(idlePlaylists::connected);
            return client;
        } catch (RuntimeException e) {
            idlePlaylists.bind(null, target.idlePlaylist());
            if (client != null) {
                retiringBridges.add(client);
                retireAsync(client);
            }
            getLogger().severe("启动同步服桥接失败: " + e.getMessage());
            return null;
        }
    }

    /** 关闭会阻塞数秒，放到异步调度器；onDisable 会兜底关闭未完成的。 */
    private void retireAsync(SyncBridgeClient old) {
        try {
            Bukkit.getAsyncScheduler().runNow(this, t -> {
                closeQuietly(old);
                retiringBridges.remove(old);
            });
        } catch (RuntimeException e) {
            closeQuietly(old);
            retiringBridges.remove(old);
        }
    }

    private void closeQuietly(SyncBridgeClient b) {
        if (b == null) return;
        try {
            synchronized (b) { b.close(); } // 禁用时也等待已经开始的后台关闭操作
        } catch (RuntimeException e) {
            getLogger().warning("关闭同步服桥接失败: " + e.getMessage());
        }
    }

    // ---- 访问器（命令 / PAPI 使用，均为无 I/O 的内存读取） ----

    SyncBridgeClient bridge() {
        return bridge;
    }

    /** 桥接已连上（已收快照）时返回客户端，否则 null。 */
    SyncBridgeClient onlineBridge() {
        SyncBridgeClient b = bridge;
        return b != null && b.connected() ? b : null;
    }

    IdlePlaylistManager idlePlaylists() {
        return idlePlaylists;
    }

    Messages messages() {
        return messages;
    }

    MuteStore muteStore() {
        return muteStore;
    }

    BridgeConfig bridgeConfig() {
        return config;
    }

    boolean hasMod(UUID id) {
        return modPlayers.contains(id);
    }

    /** 当前在线且已握手的 Mod 玩家数。 */
    int onlineModCount() {
        return modPlayers.size();
    }

    boolean isMuted(UUID id) {
        MuteStore s = muteStore;
        return s != null && s.muted(id);
    }

    /**
     * 尝试占用玩家的分享冷却。成功返回 0；冷却中返回剩余秒数（向上取整，至少 1）。
     */
    long acquireShareCooldown(UUID id, long cooldownSeconds) {
        return shares.remainingOrAcquire(id, cooldownSeconds);
    }

    // ---- 播报 ----

    /** 桥接线程回调：已按曲目变化且 PLAYING 过滤。 */
    private void onChannel(JsonObject ch) {
        BridgeConfig cfg = config;
        if (cfg == null || ch == null || !cfg.broadcastEnabled()) return;
        JsonObject track = TrackText.obj(ch, "currentTrack");
        if (track == null) return;
        if (TrackText.bool(ch, "isIdle") && !cfg.includeIdleTracks()) return;
        if (!tryAcquireChannelCooldown(cfg.channelCooldownSeconds())) return;
        Component line = messages.render("channel",
                "title", TrackText.title(track),
                "artist", TrackText.artists(track),
                "room_id", TrackText.str(ch, "roomId", DEFAULT_CHANNEL_ROOM_ID));
        broadcastToUnmuted(line);
    }

    private boolean tryAcquireChannelCooldown(long seconds) {
        long now = System.nanoTime();
        long window = TimeUnit.SECONDS.toNanos(seconds);
        while (true) {
            long last = lastChannelBroadcast.get();
            if (last != 0 && now - last < window) return false;
            if (lastChannelBroadcast.compareAndSet(last, now == 0 ? 1 : now)) return true;
        }
    }

    /** 发给全部未静音在线玩家；任意线程可调。 */
    void broadcastToUnmuted(Component c) {
        if (!isEnabled()) return;
        try {
            Bukkit.getGlobalRegionScheduler().run(this, t -> {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    runFor(p, () -> {
                        if (!isMuted(p.getUniqueId())) p.sendMessage(c);
                    });
                }
            });
        } catch (RuntimeException e) {
            // 插件正在停用：丢弃。
        }
    }

    /** 向任意 sender 发送：玩家走实体调度器，其余走全局调度器。任意线程可调。 */
    void send(CommandSender to, Component c) {
        if (to instanceof Player p) {
            runFor(p, () -> p.sendMessage(c));
            return;
        }
        if (!isEnabled()) return;
        try {
            Bukkit.getGlobalRegionScheduler().run(this, t -> to.sendMessage(c));
        } catch (RuntimeException e) {
            // 插件正在停用：丢弃。
        }
    }

    /** 在玩家所属区域线程上执行；玩家已下线 / 插件已停用时丢弃。任意线程可调。 */
    void runFor(Player p, Runnable action) {
        if (!isEnabled()) return;
        try {
            playerTasks.schedule(p, 1L, false, action);
        } catch (RuntimeException e) {
            // 插件正在停用：丢弃。
        }
    }

    // ---- Mod 握手 ----

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        scheduleHello(e.getPlayer(), HELLO_DELAY_TICKS);
    }

    private void resendHelloToOnlinePlayers() {
        try {
            Bukkit.getGlobalRegionScheduler().run(this, t -> {
                for (Player p : Bukkit.getOnlinePlayers()) scheduleHello(p, 1L);
            });
        } catch (RuntimeException e) {
            // 插件正在停用：忽略。
        }
    }

    /** 延迟推送 SERVER_HELLO；同一玩家只保留最新一个待执行任务。 */
    private void scheduleHello(Player p, long delayTicks) {
        BridgeConfig cfg = config;
        if (cfg == null || !cfg.shouldPushHello() || !isEnabled()) return;
        playerTasks.schedule(p, delayTicks, true, () -> pushHello(p));
    }

    /** 实体线程上执行：只要开启自动推送且公网地址有效，不论是否装 Mod / 桥接是否连上都推送。 */
    private void pushHello(Player p) {
        BridgeConfig cfg = config;
        if (cfg == null || !cfg.shouldPushHello() || !p.isOnline()) return;
        SyncBridgeClient b = onlineBridge();
        JsonObject ch = b == null ? null : b.channel();
        String roomId = TrackText.orElse(TrackText.str(ch, "roomId", ""), DEFAULT_CHANNEL_ROOM_ID);
        String roomCode = TrackText.orElse(TrackText.str(ch, "roomCode", ""), DEFAULT_CHANNEL_ROOM_CODE);
        p.sendPluginMessage(this, CHANNEL, BridgePayload.hello(cfg.publicUrl(), roomId, roomCode));
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel) || !BridgePayload.isClientHello(message)) return;
        modPlayers.add(player.getUniqueId());
    }

    /** 实体线程上调用：让已装 Mod 的玩家进入指定房间。 */
    void sendJoin(Player p, String roomId, String roomCode) {
        p.sendPluginMessage(this, CHANNEL, BridgePayload.join(roomId, roomCode));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        modPlayers.remove(id);
        shares.forget(id);
        playerTasks.forget(id);
    }
}
