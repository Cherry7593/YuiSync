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
| `idle-playlist.url` | 网易云公开歌单链接或数字 ID。默认 `https://music.163.com/playlist?id=13581860857`；设为 `""` 不自动覆盖同步服歌单 |
| `idle-playlist.shuffle` | 空闲歌单随机播放，默认 `false`（顺序播放） |
| `idle-playlist.auto-sync-on-connect` | 桥接首次连接、重连及 `/ysa reload` 重建连接后自动比较并同步，默认 `true` |
| `broadcast.enabled` | 是否开启游戏内聊天栏切歌/分享广播 |
| `broadcast.include-idle-tracks` | 是否广播官方频道空闲兜底歌单曲目 |
| `broadcast.channel-cooldown-seconds` | 官方频道切歌广播冷却时间（秒） |
| `broadcast.share-cooldown-seconds` | 玩家 `/yuisync share` 分享冷却时间（秒） |
| `client.download-url` | 未安装客户端时提示的引导链接 |
| `placeholders.empty-text` | 无播放内容时 PlaceholderAPI 返回的默认占位文本 |
| `messages` | 插件提示与广播消息模板 |

- **无令牌模式**：保留公网地址推送，不连桥接。公网不应通过明文 HTTP 传桥接令牌；内网地址留空时复用公网地址。桥接令牌能读全服听歌状态并控播，只给可信游戏服，不分发给玩家。分享房间不会绕过同步服的好友、邀请和拉黑校验。
- **热加载**：配置变更用 `/ysa reload`；更换 JAR 时用 YuiReloader 执行插件禁用再启用。禁用会丢弃旧连接的迟到结果，注销 PAPI 与通道、取消调度、关停网络连接并等待已开始的配置与静音写盘。重新启用会向在线玩家重发地址握手（需配置开启）。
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
| `/ysa idle status` | 查看同步服实际使用的歌单名、曲数、播放模式和来源（网易云标准链接或本地文件） |
| `/ysa idle set <网易云歌单链接或ID>` | 使用配置的播放模式拉取并替换空闲歌单；成功后异步回写 `idle-playlist.url` |
| `/ysa idle reload` | 按 `config.yml` 的来源和模式强制重拉；URL 留空时请求同步服刷新当前来源 |
| `/ysa idle shuffle <on\|off>` | 只切换随机 / 顺序播放，不重拉歌单；成功后异步回写 `idle-playlist.shuffle` |
| `/yuisyncadmin reload`（`/ysa reload`） | **热加载**：重新读取 `config.yml`，并重建桥接连接，保留在线玩家的 Mod 识别结果 |
| `/yuisyncadmin version`（`/ysa version`） | 查看当前插件版本（`0.1.4`） |

### 空闲歌单管理

玩家管理员和控制台均可使用 `/ysa idle`，不要求安装客户端。比如 `/ysa idle set 13581860857`、`/ysa idle shuffle on`。接受 `http(s)://music.163.com/playlist?id=…`、`/#/playlist?id=…`、`/m/playlist?id=…`（也支持 `y.music.163.com`、`www.music.163.com`）和纯数字 ID（1–16 位、不以 0 开头、最大 `9007199254740991`）。插件只向已配置的同步服发送标准 HTTPS 歌单链接，不转发分享参数；由同步服拉取公开歌单，不需要也不要填写网易云登录凭据。

- **升级与多服共用**：旧配置缺少整个 `idle-playlist` 段也会使用上述默认值。若需保留同步服本地文件或已有歌单，请在升级前在 `idle-playlist:` 下写 `url: ""`，或关闭自动同步。多个游戏服共用同步服时建议只让一个服自动同步。
- **自动同步**：在收到已鉴权的桥接快照后异步查询摘要。来源不同才设置歌单，同源仅模式不同只切换模式，完全一致不更新。歌单内容变动但 ID 不变时用 `/ysa idle reload`。`broadcast.include-idle-tracks` 只管播报，不控制播放或同步。
- **失败处理**：同步服需要支持 `GET/POST /api/v1/bridge/channel/idle-playlist`。更新超时为 65 秒，反向代理需留足时间。`/ysa reload` 异步等待已受理的操作完成。回写通过同目录临时文件原子替换，请使用可写数据目录，避免单文件挂载或符号链接。请求失败不改本地配置；若同步服已更新但写盘失败，检查 `config.yml` 格式和目录权限，用 `/ysa idle status` 核对远端状态后再重试。命令提示可通过 `messages.idle-*` 覆盖，动态值为 MiniMessage 纯文本占位符，留空恢复内置文案。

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
