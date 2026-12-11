# YuiSync MC 服务端插件（Paper / Folia 26.3）

> 独立 Paper / Folia 26.3 服务端联动插件（版本 `0.1.4`，Apache-2.0），用于与 YuiSync 独立同步服桥接，提供进服自动推送同步服地址、游戏内切歌/分享广播、聊天栏一键进房、PlaceholderAPI 变量与管理员管控指令。

---

## 1. 运行环境

- **Java**：Java 25
- **服务端**：Paper 26.3 / Folia 26.3
- **可选前置**：PlaceholderAPI（启用后自动注册 `%yuisync_*%` 占位符）
- **同步服务端**：已启用 `YUISYNC_BRIDGE_TOKEN` 的 YuiSync `server/` 实例

---

## 2. 构建

在仓库根目录分别构建同步服务端与插件：

```bash
# 1. 构建同步服务端
cd server && npm ci && npm run build

# 2. 测试并构建插件
cd ../plugin && ./gradlew test build
```

使用 Node.js 24 与 JDK 25。产物：`plugin/build/libs/YuiSync-0.1.4.jar`；不打包 Paper、PlaceholderAPI 或 Kotlin。

---

## 3. 安装与配置

1. 将构建出的插件 JAR 放入 Paper / Folia 服务端的 `plugins/` 目录并启动一次生成配置。
2. 编辑 `plugins/YuiSync/config.yml`：

| 配置项 | 说明 |
|---|---|
| `sync-server.public-url` | 下发给客户端连接的同步服公网地址（如 `https://your-yuisync-server.example.com`，不要附加 `/ws`；本地允许 `http://127.0.0.1` 或 `http://localhost`） |
| `sync-server.internal-url` | 插件连接同步服的内网/本地地址（如 `http://127.0.0.1:8787`） |
| `sync-server.bridge-token` | 与同步服 `YUISYNC_BRIDGE_TOKEN` 一致的桥接令牌 |
| `sync-server.auto-push-server-url` | 玩家进服时是否通过 `yuisync:bridge` 自动推送 `SERVER_HELLO` |
| `broadcast.enabled` | 是否开启游戏内聊天栏切歌/分享广播 |
| `broadcast.include-idle-tracks` | 是否广播官方频道空闲兜底歌单曲目 |
| `broadcast.channel-cooldown-seconds` | 官方频道切歌广播冷却时间（秒） |
| `broadcast.share-cooldown-seconds` | 玩家 `/yuisync share` 分享冷却时间（秒） |
| `client.download-url` | 未安装客户端时提示的引导链接 |
| `placeholders.empty-text` | 无播放内容时 PlaceholderAPI 返回的默认占位文本 |
| `messages` | 插件提示与广播消息模板 |

- **无令牌模式**：保留公网地址推送，不连桥接。公网不应通过明文 HTTP 传桥接令牌；内网地址留空时复用公网地址。桥接令牌能读全服听歌状态并控播，只给可信游戏服，不分发给玩家。分享房间不会绕过同步服的好友、邀请和拉黑校验。
- **热加载**：配置变更用 `/ysa reload`；更换 JAR 时用 YuiReloader 执行插件禁用再启用。禁用会先注销 PAPI 与通道、取消调度、关停网络连接并等待静音写盘。重新启用会向在线玩家重发地址握手（需配置开启）。
- **静音持久化**：玩家通过 `/yuisync mute` 切换的广播静音状态保存在插件数据目录的 `muted-players.json` 中。

---

## 4. 命令与权限

主命令：`/yuisync`

### 玩家子命令
| 命令 | 说明 |
|---|---|
| `/yuisync join <idOrCode>` | 通过 `yuisync:bridge` 通知客户端加入指定房间（`OPEN_JOIN_ROOM`） |
| `/yuisync share` | 将当前所在房间分享到游戏内聊天栏（受 `share-cooldown-seconds` 冷却限制） |
| `/yuisync mute` | 切换是否接收 YuiSync 游戏内广播（持久化到 `muted-players.json`） |

### 管理员子命令（别名 `/ysa`）
需要权限 **`yuisync.admin`**（默认 `op`）：

| 命令 | 说明 |
|---|---|
| `/yuisyncadmin skip`（`/ysa skip`） | 跳过官方频道当前曲目 |
| `/yuisyncadmin pause`（`/ysa pause`） | 暂停官方频道播放 |
| `/yuisyncadmin resume`（`/ysa resume`） | 恢复官方频道播放 |
| `/yuisyncadmin status`（`/ysa status`） | 查看桥接连接与官方频道当前状态 |
| `/yuisyncadmin reload`（`/ysa reload`） | **热加载**：重新读取 `config.yml`，并重建桥接连接，保留在线玩家的 Mod 识别结果 |
| `/yuisyncadmin version`（`/ysa version`） | 查看当前插件版本（`0.1.4`） |

---

## 5. PlaceholderAPI 变量

安装 PlaceholderAPI 后可用以下 7 个变量（读取内存缓存；断线失效，重连快照恢复）：

| 变量 | 说明 |
|---|---|
| `%yuisync_playing%` | 玩家当前正在收听的曲目标题 |
| `%yuisync_artist%` | 玩家当前正在收听的曲目歌手 |
| `%yuisync_room%` | 玩家当前所在房间名称 |
| `%yuisync_in_official%` | 玩家是否在官方频道中 |
| `%yuisync_channel_track%` | 官方频道当前曲目标题 |
| `%yuisync_channel_artist%` | 官方频道当前曲目歌手 |
| `%yuisync_channel_listeners%` | 官方频道当前在线收听人数 |
