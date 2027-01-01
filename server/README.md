# YuiSync 同步服务端（阶段三原型 + 阶段四社交）

Node.js 24 + TypeScript（strict）+ Fastify + `ws` + SQLite（Node 内置 `node:sqlite`，WAL）。
只同步 `trackId`、展示元数据与权威时间轴；**默认不接收、不存储、不转发任何网易云 Cookie 或音频直链**（ADR-002；直链仅有一项默认关闭的例外，见下文「同房共享音源」，Cookie 没有例外）。

协议设计以仓库根 `docs/PROTOCOL.md` 为准，本文件只记录原型的实现细节与补充约定。

## 快速开始

```bash
cd server
npm install
npm run typecheck
npm run build
npm test                 # node:test，真实启动本地 HTTP + WS 端口
npm run dev              # 以 YUISYNC_DEV_AUTH=true 启动，默认只监听 127.0.0.1（仅本地联调）
```

Docker：

```bash
cp .env.example .env     # 按需修改
docker compose up -d --build   # 或 docker-compose
curl localhost:8787/healthz
```

compose 默认只把端口发布到本机回环；公网部署请在前面放 HTTPS/WSS 反向代理并设 `YUISYNC_TRUST_PROXY=true`，局域网双机联调可设 `YUISYNC_BIND=0.0.0.0`。会话令牌绑定签发模式，dev 令牌在正式模式下无效。

配置项见 `.env.example`。访问 Mojang 需要代理时设置 `NODE_USE_ENV_PROXY=1` + `HTTPS_PROXY`，或把 `YUISYNC_MOJANG_SESSION_URL` 指向自建反代。

## 目录

| 路径 | 职责 |
|---|---|
| `src/auth/` | 一次性挑战（40 位 hex `serverId`，60s）、Mojang `hasJoined` 校验（超时 + 重试，可注入 fetcher）、dev-auth、会话令牌（库内仅存 SHA-256） |
| `src/protocol.ts` | 信封、操作码、共享模型、输入白名单校验与禁止负载扫描 |
| `src/room/` | `Room`（纯状态机）+ `RoomManager`（成员/权限/广播/定时器/官方频道/投票切歌；通过 `RoomHooks` 接入社交层）+ `idle-playlist.ts`（兜底歌单加载器与循环游标） |
| `src/social/` | `SocialStore`（好友/申请/拉黑/隐私 SQLite 访问）、`InviteStore`（内存邀请，带过期）、`SocialService`（业务规则 + Presence 推送 + 房间访问控制） |
| `src/ws/gateway.ts` | `/ws?v=1` 网关：AUTH、TIME_PING、reqId 幂等、心跳、派发；upgrade 路由把 `/bridge/ws` 转交桥接 |
| `src/bridge/` | MC 插件桥接：令牌校验与失败限流（`auth.ts`）、只读视图（`views.ts`）、HTTP 接口（`routes.ts`）、`/bridge/ws` 增量推送（`gateway.ts`，实现 `RoomChangeObserver`） |
| `src/test-audio/` | 程序合成 WAV 测试音频（Range / 206） |
| `test/` | 真实行为与集成测试 |

## HTTP 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/healthz` | 健康检查 |
| POST | `/api/v1/auth/challenge` | `{ username }` → `{ challengeId, serverId, expiresAtMs }` |
| POST | `/api/v1/auth/verify` | `{ challengeId, username }` → `{ token, expiresAtMs, user }`；挑战无论成败一次性销毁。401 拒绝 / 502 Mojang 不可用 |
| GET | `/api/v1/rooms/public` | 公开房间只读列表（匿名）：`roomId`、名称、房主名、人数、状态、当前曲目、`isOfficial`、`idlePlaying`；启用官方频道时它永远排第一位（0 人也返回） |
| GET | `/api/v1/lobby` | 大厅首屏聚合，需 `Authorization: Bearer <token>`，结构同 WS `LOBBY_SNAPSHOT`；无效令牌 401 |
| GET | `/api/v1/bridge/status` | MC 插件桥接（需桥接令牌，见下文「MC 服务端插件桥接」） |
| GET | `/api/v1/bridge/rooms/:roomIdOrCode` | 同上：按 roomId / 房间码查房间摘要 |
| POST | `/api/v1/bridge/channel/control` | 同上：管理员级控制官方频道 |
| GET / POST | `/api/v1/bridge/channel/idle-playlist` | 同上：查询 / 设置 / 刷新官方频道空闲歌单或切换播放模式 |
| GET | `/api/v1/test-audio` | 测试曲目清单（可直接作为 `TrackRef`，`source: "test"`） |
| GET/HEAD | `/api/v1/test-audio/:trackId` | `tone-a` / `tone-b` / `tone-c`，默认 120s，`?durationSec=1..600`。16-bit PCM 单声道 22050Hz WAV；每 500ms 换一个音符，每整秒开头 30ms 高音标记，便于对比同步误差。支持单段 `Range`（206 / 416）与 `If-Range` |

## WebSocket 约定（对 PROTOCOL.md 的补充）

- 连接 `ws://<host>/ws?v=1`，10 秒内必须发送 `AUTH { token }`；失败以关闭码 `4401` 断开。同一用户新连接顶替旧连接（旧连接关闭码 `4002`，不触发断线宽限）。
- `AUTH_OK { serverTimeMs, user, friendsOnline: FriendView[], currentRoomId }`：`friendsOnline` 为当前在线好友摘要；`currentRoomId` 非空时客户端应发 `ROOM_RESUME`。
- `TIME_PING { t0 }` → `TIME_PONG { t0, t1, t2 }`（`t1` 收帧时刻，`t2` 发帧前时刻）。
- **请求响应**：带 `reqId` 的请求，`ROOM_CREATE` / `ROOM_JOIN` / `ROOM_RESUME` 回 `ROOM_SNAPSHOT`，`FRIEND_LIST` / `LOBBY_SNAPSHOT` 回同名帧，其他房间操作回 `ACK { op, stateVersion, queueVersion, ... }`、社交操作回 `ACK { op, ...结果 }`，失败回 `ERROR { code, message, op }`，均携带同一 `reqId`。广播事件不带 `reqId`。
- **幂等**：同一连接内重复的 `reqId` 直接重放首次响应、不重复执行（每连接缓存最近 64 个）。客户端重连后状态追赶统一走 `ROOM_RESUME` 快照。
- **版本号**：`timeline.stateVersion` 仅在时间轴变化（切歌/播放/暂停/Seek/自然播完/开关单曲循环）时单调递增；队列变化递增独立的 `queueVersion`，通过 `ROOM_QUEUE_UPDATE { queueVersion, queue }` 全量下发。
- **乐观并发**：播放控制可选携带 `expectedStateVersion`，不匹配返回 `STALE_STATE`（防止两人同时切歌连跳两首）。
- **队列语义**：`queue` 只含待播项，当前曲目在 `timeline.currentItem`。`QUEUE_REMOVE` 移除当前曲目等价于切歌（房主 / 点歌人 / 有控制权者）；移除待播项：有控制权者可删任意条，普通成员只能撤回自己点的。
- **建房升级**：`ROOM_CREATE { name?, visibility?: FRIENDS|PUBLIC, permissions?, initial?: { currentTrack, positionMs, status: PLAYING|PAUSED, queue: TrackRef[], singleLoop?: boolean } }`。
- **成员在线态**：`RoomMember` 额外带 `presence: ONLINE | RECONNECTING`。断线后 30s 宽限内保留占位且不换房主；超时移除（`ROOM_MEMBER_LEAVE.reason = TIMEOUT`），房主按「在线成员中最早加入者」顺位转移（`ROOM_HOST_CHANGED`）。房间无成员后 60s 回收，期间凭房间码回来可接管。
- **禁止负载**：所有操作（含 `AUTH` / `TIME_PING`）先整帧扫描（唯一例外是开启同房共享音源后的 `STREAM_SHARE_OFFER`，改走更严格的字段白名单），任意层级出现 `cookie` / `MUSIC_U` / `url` / `streamUrl` 等字段，或值中出现 `MUSIC_U=`、音频文件直链，以 `FORBIDDEN_PAYLOAD` 拒绝；房间名、歌名、歌手名在去除控制字符后不允许包含任何链接；`TrackRef` 白名单重建，未知字段丢弃，`coverUrl` 仅允许 https 图片地址。
- **同房共享音源**：`YUISYNC_ALLOW_STREAM_SHARE` 默认 `false`。设为 `true` 后，非公开房内可播放当前网易云曲目的成员可向缺 VIP 的同房成员提供限时直链（`src/room/stream-share.ts`，仅存内存，不写日志）；公开房与官方频道始终禁用。启用可能违反网易云服务条款，由服主自行承担，边界见 ADR-002，消息见 `docs/PROTOCOL.md` §4.8。
- **连接顶替**：被新连接顶替的旧连接在关闭握手期间发来的帧一律丢弃。

## 公共频道 / 兜底电台 / 公共秩序

协议细节见 `docs/PROTOCOL.md` §4.4–§4.6，设计取舍见 ADR-010。全部用环境变量配置（完整说明见 `.env.example`）：

| 变量 | 默认 | 说明 |
|---|---|---|
| `YUISYNC_CHANNEL_ENABLED` | `false` | 启用常驻官方频道 |
| `YUISYNC_CHANNEL_ID` / `YUISYNC_CHANNEL_CODE` / `YUISYNC_CHANNEL_NAME` | `server-channel` / `SERVER` / `服务器频道` | 房间码为大写 4–12 位字母数字 |
| `YUISYNC_CHANNEL_MAX_MEMBERS` | `200` | 频道人数上限（独立于 `YUISYNC_MAX_ROOM_MEMBERS`） |
| `YUISYNC_CHANNEL_MAX_QUEUE_PER_MEMBER` | `3` | 非管理员同时排队条数，`0` 不限 |
| `YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH` | 空 | 兜底歌单 JSON 路径；未热更新且路径为空时不启用 |
| `YUISYNC_CHANNEL_IDLE_SHUFFLE` | 空 | 覆盖歌单文件的 `shuffle`；空则按文件（默认顺序） |
| `YUISYNC_CHANNEL_IDLE_REQUESTER` | `服务器歌单` | 兜底曲目显示的「点歌人」 |
| `YUISYNC_ADMIN_UUIDS` | 空 | 频道管理员，逗号分隔的 Minecraft UUID（带不带连字符均可，内部规范为 32 位小写） |
| `YUISYNC_PUBLIC_MAX_QUEUE_PER_MEMBER` | `5` | 普通公开房非房主同时排队条数，`0` 不限；好友房不受限 |
| `YUISYNC_VOTE_SKIP_RATIO` | `0.5` | 投票切歌通过比例（0.1–1.0） |
| `YUISYNC_VOTE_SKIP_WINDOW_MS` | `30000` | 投票窗口（≥ 3000） |

非法值（如房间码格式、不合法 UUID、越界比例）启动即报错退出。

### 官方频道行为

- 启动即注册，`isOfficial: true`、`visibility: PUBLIC`、`hostUuid: ""`；永不因空房回收，成员进出不抢房主；不受好友 / 拉黑访问控制；大厅与公开列表永远置顶。
- 普通成员可点歌、撤回自己的待播、投票切歌；控播、删他人待播、改频道名 / 点歌权限只归管理员（不可改为非 `PUBLIC`，不可开启 `membersCanControl`）。
- 空闲兜底：有人且空闲时自动播歌单下一首（`isIdle: true`、`addedByUuid: "system:idle"`）；玩家待播优先（不打断正在播的兜底曲）；完全没人时当前曲播完即停（暂停中则立即停），不空转，下一位玩家进来再起播。断线宽限期内的成员算「有人」。

### 从网易云热更新空闲歌单

启用官方频道和桥接后，Paper/Folia 插件默认自动同步 [公开歌单 13581860857](https://music.163.com/playlist?id=13581860857)，按顺序播放。**保留现有文件或脚本管理的歌单时**，将插件 `idle-playlist.url` 设为 `""` 或关闭 `auto-sync-on-connect`。同步服不会在启动时主动访问网易云。一个同步服实例只有一个官方频道，共用该频道的插件也共用歌单；不同游戏服要独立管理，请分别配置同步服实例。

运维脚本可直接使用同一接口，例如（令牌通过环境注入，仅在可信内网或 HTTPS 使用）：

```sh
endpoint="http://127.0.0.1:8787/api/v1/bridge/channel/idle-playlist"
curl -fsS -H "Authorization: Bearer $YUISYNC_BRIDGE_TOKEN" "$endpoint"
curl -fsS -H "Authorization: Bearer $YUISYNC_BRIDGE_TOKEN" --json '{"action":"set","source":"13581860857","shuffle":false}' "$endpoint"
```

- 另可 POST `{"action":"shuffle","shuffle":true}`（不重拉）或 `{"action":"refresh"}`（重拉当前来源）。返回歌单名、模式、来源、更新时间及保留 / 跳过数量；详见 [桥接协议 §6.2](../docs/PROTOCOL.md#62-http-接口)。
- 仅提取数字 ID，支持网易云 `/playlist?id=…`、`/#/playlist?id=…`、`/m/playlist?id=…` 和额外分享参数。固定请求网易云公开元数据接口，不带 Cookie，不跟随跳转，不请求音频。按 `trackIds` 顺序每批最多 100 首，超过 5000 首整单拒绝；单请求 10 秒、总计 60 秒，每次响应上限 8 MiB。灰歌（`st < 0`）、缺失和不合规条目计入 `skipped`。客户端仍须自行取得合法播放权限。
- 成功后按 `YUISYNC_CHANNEL_ID` 将最近一次白名单元数据和模式写入同步服 SQLite，再热替换；不打断当前播放或暂停，不影响玩家队列。失败保留旧歌单。重启优先从数据库恢复，未更新或快照损坏时回退到环境变量文件。文件来源更新后如需读取文件变动，请主动 `refresh`，不会回写原文件。

### 兜底歌单文件

两种格式都能直接读取，无需转换：

```jsonc
// YuiSync 原生格式（见 idle-playlist.example.json）
{ "enabled": true, "shuffle": false, "name": "歌单名", "tracks": [ { "source": "netease", "trackId": "186016", "title": "歌名", "artists": ["歌手"], "durationMs": 223030, "coverUrl": "https://...jpg?param=300y300" } ] }

// 旧 mpsync 插件的 mpsync-idle.json：songId→trackId、name→title、artist 按 "," 拆分、duration→durationMs、cover→coverUrl；cursor 作为顺序模式的起点
{ "enabled": true, "shuffle": false, "name": "歌单名", "cursor": 0, "tracks": [ { "source": "netease", "songId": "186016", "name": "歌名", "artist": "歌手A, 歌手B", "album": "专辑", "cover": "https://...jpg?param=300y300", "duration": 223030 } ] }
```

- 每条曲目都走 `validateTrack` 白名单重建 + 禁止内容扫描：含音频直链 / 凭据 / `url` 等禁止字段、非法 `trackId`、标题藏链接的条目整条跳过；非 https 图片封面只丢封面；均记 warn 日志。
- 文件不存在 / 为空 / JSON 非法 / `enabled: false` / 没有有效曲目时只打日志并禁用兜底，不影响启动。
- 顺序模式循环播放；洗牌模式每轮 Fisher-Yates 重新洗牌，且新一轮首曲不等于上一轮末曲。游标只在内存中，重启后从文件的 `cursor`（或开头）重新开始。
- 私有歌单请保存为 `server/idle-playlist.json`（已在 `.gitignore` 中），不要提交到仓库；Docker 部署按 `docker-compose.yml` 注释只读挂载。

### WS 操作与推送

| Op | 负载 | 响应 / 推送 |
|---|---|---|
| `PLAYBACK_VOTE_SKIP`（C2S） | `{ itemId?, roomId? }` | `ACK { voted, alreadyVoted, passed, count, required, stateVersion, queueVersion }`；错误码 `NOTHING_TO_PLAY`、`STALE_STATE`（`itemId` 过期，或重连后尚未 `ROOM_RESUME`）、`NOT_IN_ROOM` |
| `ROOM_VOTE_SKIP_UPDATE`（S2C） | `{ roomId, voteSkip: { itemId, voters, required, expiresAtMs } \| null }` | 发起 / 计票变化 / 通过 / 超时 / 切歌作废 |
| `QUEUE_ADD` | — | 个人上限超限：`ERROR { code: "MEMBER_QUEUE_LIMIT", message, op, limit }` |
| `QUEUE_ADD_BATCH` | — | 因个人上限部分入队：`ACK { itemIds, addedCount, skippedCount, limitReason: "MEMBER_QUEUE_LIMIT", memberLimit, ... }`；额度为 0：`MEMBER_QUEUE_LIMIT` |

`RoomSnapshot` 新增可选 `isOfficial`、`maxQueuePerMember`（0 = 不限）、`voteSkip`；成员视图新增 `isAdmin`；`ROOM_SETTINGS_UPDATED` 新增 `maxQueuePerMember`；大厅 `publicRooms[]` 新增 `isOfficial`、`idlePlaying`。

## MC 服务端插件桥接

供 YuiSync Paper/Folia 插件读取「谁在听什么」并控制官方频道。只流转房间 / 曲目公开展示元数据，绝不含 Cookie、音频直链或封面 URL。

- **开关与鉴权**：`YUISYNC_BRIDGE_TOKEN` 为空（默认）时桥接关闭：HTTP 回 `503 BRIDGE_DISABLED`，WS 升级回 503。开启后 HTTP 与 WS 均校验 `Authorization: Bearer <token>`（SHA-256 + `timingSafeEqual`），错误 401；同一 IP 每分钟鉴权失败超过 `YUISYNC_RL_AUTH_PER_MIN` 次后，窗口内一律 429（含正确令牌）。
- **精简曲目** `BridgeTrack = { source, trackId, title, artists, durationMs }`（文本原样透传，MiniMessage 等转义由插件负责）。
- `GET /api/v1/bridge/status` → `{ officialChannel, listeningPlayers }`：
  - `officialChannel = { enabled, roomId, roomCode, name, memberCount, status, currentTrack: BridgeTrack | null, isIdle, queueLength }`；未启用频道时仍字段齐全：`enabled: false`、`roomId/roomCode/name: null`、`memberCount: 0`、`status: "STOPPED"`、`currentTrack: null`、`isIdle: false`、`queueLength: 0`。`memberCount` 仅计算在线成员，不计断线占位。
  - `listeningPlayers: PlayerListening[]`，`PlayerListening = { uuid, username, roomId, roomCode, roomName, visibility, isOfficial, status, currentTrack }`（`uuid` 32 位小写无连字符）。只包含在线成员；断线宽限期内的成员视为未在听，`ROOM_RESUME` 后恢复。
- `GET /api/v1/bridge/rooms/:roomIdOrCode`：roomId 或房间码（均不区分大小写）→ `{ roomId, roomCode, name, visibility, isOfficial, memberCount, maxMembers, status, currentTrack }`；不存在 `404 ROOM_NOT_FOUND`。
- `POST /api/v1/bridge/channel/control` `{ action: "skip" | "pause" | "resume", actorName?: string }` → `{ ok: true, action, stateVersion, status, currentTrack }`，并广播给频道内玩家。频道未启用 `404 CHANNEL_DISABLED`（优先于参数校验）；非法 action `400 INVALID_ACTION`；请求体含禁止字段 `400 FORBIDDEN_PAYLOAD`。`skip` 清空进行中的投票并切到下一首（玩家队列优先，其次兜底；无曲可切时空操作）；`pause` / `resume` 对已处于目标状态的频道是空操作；显式控制可在无人时选播一首（曲终不自动续播）；`resume` 在无曲可播时回 `409 NOTHING_TO_PLAY`。
- **`WS /bridge/ws?v=1`**：信封与玩家通道一致 `{ v: 1, op, reqId?, ts, d }`；不计入玩家连接、不触发顶号。
  - 鉴权：升级请求带 `Authorization` 头（错误直接 401 拒绝升级）；或建连后 `YUISYNC_WS_AUTH_TIMEOUT_MS` 内发首帧 `BRIDGE_AUTH { token }`，失败 / 超时 / 先发其他操作回 `ERROR` 并以 `4401` 关闭。
  - `BRIDGE_SNAPSHOT`：认证成功立即下发（首帧认证时带同一 `reqId`），结构同 `/api/v1/bridge/status`；也可随时发 `BRIDGE_SNAPSHOT {}` 重拉。
  - `BRIDGE_CHANNEL_TRACK`：官方频道视图任一字段变化（曲目 / 状态 / 人数 / 待播数 / 名称）时下发，负载 = `officialChannel` 全部字段 + `addedByName`（当前曲点歌人，兜底曲为兜底点歌人名，无曲 null）。是否播报由插件按 `trackId` 变化自行判断。
  - `BRIDGE_PLAYER_LISTENING { updates: Array<{ uuid, listening: PlayerListening | null }> }`：加入 / 离开 / 切房 / 断线 / 恢复、所在房间切歌 / 暂停 / 继续 / 改名 / 改可见性时下发。只推实际变化的玩家（Seek 等不改变视图的操作不推），同一操作内的多次变化合并为一帧（切房不会先推 null）。
  - 心跳复用 `YUISYNC_WS_HEARTBEAT_MS` 的 ping/pong，超时断开；关服时以 `1001` 关闭。

## 社交（阶段四 B）

### 数据与可见性规则

- 持久化：`friendships`（`user_a < user_b` 规范化）、`friend_requests`（`PENDING / ACCEPTED / REJECTED / CANCELLED`）、`blocks`（单向）、`users.allow_friend_requests` / `users.share_listening_status`（默认 1，旧库启动时自动 `ALTER TABLE` 迁移）。
- 目标玩家用 `targetUuid`（32 位无连字符，带连字符也接受）或 `username`（大小写不敏感）指定，对方必须至少登录过一次（`users` 表中存在），否则 `USER_NOT_FOUND`；对自己操作返回 `INVALID_TARGET`。
- 好友与拉黑互斥：拉黑会解除好友、把双方待处理申请置为 `CANCELLED`、删除双方之间的房间邀请。被拉黑方只收到普通的 `FRIEND_REMOVED`，不暴露拉黑。
- 「在线 / 正在听」只推给**在线好友**；查看者与该房间房主之间有任一方向拉黑时不暴露房间摘要；对方关闭 `shareListeningStatus` 时 `roomSummary` 恒为 `null`（仍显示是否在线）。
- 隐私开关只管「好友动态」：`PUBLIC` 房间本身是公开信息（房名 / 房主 / 当前曲目会出现在公开列表与大厅）。`FRIENDS` 房间的房主关闭分享时，查看者经**其他同房好友**看到的摘要中 `roomName` / `hostUuid` / `hostName` 为 `null`（客户端显示为「好友房间」），只保留该好友自己的听歌信息；查看者本人在房内时不打码。
- 邀请视图里的 `currentTrack` 只在邀请人**此刻**仍分享听歌状态时附带，否则为 `null`。
- 错误码不泄露拉黑：只有「我拉黑了对方」才返回 `BLOCKED`；被对方拉黑时与普通非好友 / 无权限同码同文案（`REQUEST_NOT_ALLOWED` / `NOT_FRIENDS` / `FORBIDDEN_ROOM`）。拉黑与解除拉黑后，服务端会把双方全部在线好友的摘要重推一遍，撤回或恢复经共同好友看到的房间。
- 房间访问：`PUBLIC` 房间任何**未被房主拉黑**的玩家可进；`FRIENDS` 房间仅允许房主本人、房主好友、持有该房间有效邀请者，其他人 `FORBIDDEN_ROOM`（房间码不再是 `FRIENDS` 房间的通行证）。访问控制以**当前房主**为准。
- 邀请：任何房间成员都可邀请**自己的好友**（目标不必是房主好友，邀请即授权）；默认有效 5 分钟（`YUISYNC_INVITE_TTL_MS`），只存内存；同一人对同一目标同一房间重复邀请会刷新为新邀请；加入后该目标对该房间的邀请全部消费；房间回收时邀请一并删除。离线目标的邀请保留，上线后通过 `LOBBY_SNAPSHOT` 看到。

### 视图结构

```ts
RoomSummary = { roomId, roomName: string | null, visibility, hostUuid: string | null, hostName: string | null, memberCount, status, currentTrack: TrackRef | null, joinable }
FriendView  = { uuid, username, online, roomSummary: RoomSummary | null, sinceMs? }
RequestView = { requestId, fromUuid, fromName, toUuid, toName, createdAtMs }
InviteView  = { inviteId, roomId, roomCode, roomName, visibility, fromUuid, fromName, currentTrack: TrackRef | null, memberCount, expiresAtMs }
```

`joinable` 是按**查看者**计算的（可见性 / 好友 / 邀请 / 拉黑 / 人数上限综合判断）；查看者已在该房间时为 `true`。

### C2S 操作

| Op | 负载 | 成功响应 | 主要错误码 |
|---|---|---|---|
| `FRIEND_LIST` | `{}` | `FRIEND_LIST { friends: FriendView[], incomingRequests, outgoingRequests: RequestView[], blocked: [{uuid, username, createdAtMs}], privacy }` | — |
| `FRIEND_REQUEST_SEND` | `{ targetUuid \| username }` | `ACK { result: 'SENT', request }` 或对方已向我申请时 `ACK { result: 'FRIENDS', friend }`（自动互加） | `USER_NOT_FOUND` `INVALID_TARGET` `ALREADY_FRIENDS` `REQUEST_EXISTS` `BLOCKED`（我拉黑了对方） `REQUEST_NOT_ALLOWED`（对方关闭申请或拉黑了我，不区分） `RATE_LIMITED` |
| `FRIEND_REQUEST_ACCEPT` | `{ requestId }` | `ACK { friend }` | `REQUEST_NOT_FOUND`（不存在 / 非发给我 / 已处理） |
| `FRIEND_REQUEST_REJECT` | `{ requestId }` | `ACK { requestId }`（不通知申请方） | `REQUEST_NOT_FOUND` |
| `FRIEND_REMOVE` | `{ targetUuid \| username }` | `ACK { uuid }` | `NOT_FRIENDS` |
| `USER_BLOCK` / `USER_UNBLOCK` | `{ targetUuid \| username }` | `ACK { uuid, ... }`（幂等；解除拉黑不恢复好友） | `USER_NOT_FOUND` `INVALID_TARGET` |
| `PRIVACY_UPDATE` | `{ allowFriendRequests?: boolean, shareListeningStatus?: boolean }` | `ACK { privacy }` | `INVALID_PAYLOAD` |
| `ROOM_INVITE_SEND` | `{ targetUuid \| username }` | `ACK { inviteId, expiresAtMs, delivered }`（`delivered` = 目标在线并已推送） | `NOT_IN_ROOM` `BLOCKED`（我拉黑了对方） `NOT_FRIENDS` `FORBIDDEN_ROOM`（房主与目标之间有拉黑） `ALREADY_IN_ROOM` `RATE_LIMITED` |
| `LOBBY_SNAPSHOT` | `{}` | `LOBBY_SNAPSHOT { currentRoomId, friendRooms: (RoomSummary & { friends: [{uuid, username}] })[], invites: InviteView[], publicRooms: RoomSummary[] }` | — |

- `friendRooms`：至少有一位（分享听歌状态的在线）好友所在、且查看者 `joinable` 的房间，按房间去重并列出其中的好友；`PUBLIC` 房间可能同时出现在 `friendRooms` 与 `publicRooms`。
- `publicRooms`：排除与查看者有拉黑关系的房主的房间。
- `ROOM_JOIN` 新增错误码 `FORBIDDEN_ROOM`。

### S2C 推送（不带 `reqId`）

| Op | 负载 | 触发 |
|---|---|---|
| `FRIEND_REQUEST_RECEIVED` | `{ request: RequestView }` | 收到新申请（在线时） |
| `FRIEND_UPDATED` | `{ friend: FriendView }` | 成为好友（同意 / 互发自动互加），双方都收到 |
| `FRIEND_REMOVED` | `{ uuid }` | 对方删除好友或拉黑了我 |
| `FRIEND_PRESENCE_UPDATE` | `{ uuid, username, online, roomSummary }` | 好友上线 / 下线、建房 / 入房 / 离房（含同房成员人数变化）、切歌（暂停与 Seek 不推）、改房间名或可见性、房主变更、改隐私设置（房主改隐私会重算同房全部成员）、拉黑 / 解除拉黑。按查看者去重：内容未变不重复推送 |
| `INVITE_RECEIVED` | `InviteView` | 收到房间邀请（在线时） |

### 限流

`YUISYNC_RL_FRIEND_REQUEST_PER_MIN`（默认 10）、`YUISYNC_RL_INVITE_PER_MIN`（默认 20），按用户计。社交操作同样经过禁止负载扫描与 `reqId` 幂等。

## 已知限制 / 后续

- 拉黑不会把已在房间内的被拉黑者踢出（只拦截之后的加入）。
- 拒绝好友申请、邀请过期不推送通知；客户端以 `FRIEND_LIST` / `LOBBY_SNAPSHOT` 为准刷新。
- 邀请只存内存（与房间同生命周期），服务重启后失效。
- 令牌吊销、多实例部署。
