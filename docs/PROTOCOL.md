# 多人同步协议规范（v1 草案）

> 协议版本：`1`（所有非破坏性新增字段保持向后兼容，未知字段忽略；破坏性变更递增主版本号）。  
> 传输方式：HTTPS（认证握手）+ WSS（WebSocket UTF-8 JSON 帧）。

---

## 1. 身份认证流程（HTTPS）

### 1.1 获取挑战
`POST /api/v1/auth/challenge`
```json
// Request
{ "username": "Chryui" }

// Response 200
{
  "challengeId": "ch_01J...",
  "serverId": "a9f3c2...",   // 40 字符随机 hex，60 秒有效
  "expiresAtMs": 1796750060000
}
```

### 1.2 客户端调用 Mojang `joinServer` 并换取会话令牌
客户端先用 MC 内置会话执行 `sessionService.joinServer(uuid, accessToken, serverId)`，再请求：

`POST /api/v1/auth/verify`
```json
// Request
{ "challengeId": "ch_01J...", "username": "Chryui" }

// Response 200
{
  "token": "ys_...",
  "expiresAtMs": 1796836400000,
  "user": { "uuid": "8667ba71b85a4004af54457a9734eed7", "username": "Chryui" }
}
```
> 服务端调用 Mojang `hasJoined` 验证通过后签发短期令牌；`challengeId` 一次性使用即销毁。

---

## 2. WebSocket 帧统一信封

所有 C2S / S2C 消息共用同一信封格式：

```json
{
  "v": 1,
  "op": "ROOM_TIMELINE_UPDATE",
  "reqId": "c-104",          // 可选：客户端请求关联 ID，用于 ACK 与幂等去重
  "ts": 1796750012345,       // 发送方毫秒时间戳
  "d": { ... }               // 负载数据
}
```

建立连接：`wss://<host>/ws?v=1`，首帧发送 `AUTH`（携带 `token`），服务端返回 `AUTH_OK`（附带 `serverTimeMs`、`user` 与当前在线好友摘要）。

---

## 3. 时钟偏移估算（NTP 风格）

- 客户端在 `AUTH_OK` 后立即连续发 3 次 `TIME_PING`（间隔 500ms）完成冷启动校准，此后每 30 秒发 1 次。
- `C2S TIME_PING`: `{ "t0": 1796750000100 }`
- `S2C TIME_PONG`: `{ "t0": 1796750000100, "t1": 1796750000142, "t2": 1796750000143 }`
- 客户端收到本地时刻 `t3`：
  - `rtt = (t3 - t0) - (t2 - t1)`
  - `offset = ((t1 - t0) + (t2 - t3)) / 2`（即 `estimatedServerNow = localNow + offset`）
- 客户端保留最近 8 个样本，取 **RTT 最小的 3 个样本的 `offset` 中位数** 作为当前 `clockOffsetMs`，有效过滤偶发网络尖刺。

---

## 4. 核心事件清单

### 4.1 房间管理（C2S → S2C）
| C2S Op | 说明 | 服务端广播 / 响应 |
|---|---|---|
| `ROOM_CREATE` | 创建在线房间（支持携带本地私人房间当前曲目/进度/队列无缝升级） | `ROOM_SNAPSHOT`（含 6 位 `roomCode`） |
| `ROOM_JOIN` | 通过 `roomId` 或 `roomCode` 加入（官方频道默认 `roomCode: "SERVER"`，见 §4.4） | 加入者收 `ROOM_SNAPSHOT`；其余成员收 `ROOM_MEMBER_JOIN` |
| `ROOM_LEAVE` | 主动离开房间 | 其余成员收 `ROOM_MEMBER_LEAVE`；若房主离开则同时广播 `ROOM_HOST_CHANGED` |
| `ROOM_UPDATE_SETTINGS` | 修改房间名、可见性（`FRIENDS`/`PUBLIC`）或三项权限（官方频道：仅管理员，且不可改为非 `PUBLIC`、不可开启 `membersCanControl`） | `ROOM_SETTINGS_UPDATED { roomId, name, visibility, permissions, maxQueuePerMember }` |
| `ROOM_INVITE_SEND` | 向好友发房间邀请 | 目标好友收 `INVITE_RECEIVED` |

### 4.2 播放与队列控制（权威时间轴）
| C2S Op | 权限校验 | 说明 |
|---|---|---|
| `QUEUE_ADD` | 房主或 `membersCanAddQueue` | 添加 `TrackRef` 到队列；若当前空闲则自动切入播放并推进 `stateVersion`。受每人待播上限约束（§4.5），超限回 `ERROR { code: "MEMBER_QUEUE_LIMIT", limit }` |
| `QUEUE_ADD_BATCH` | 房主或 `membersCanAddQueue` | 原子批量入队 `{ tracks: TrackRef[], roomId?, autoRefill? }`（携带 `roomId` 且与当前房间不符时回 `STALE_STATE`，防止切房后投错房间）（1..`maxQueueLength` 首）。先全量校验，任一曲目非法或含违禁字段则整批拒绝；再按剩余容量顺序入队，超出部分跳过（队列已满时回 `QUEUE_FULL`）。空闲房间自动起播第一首。整批入队只递增一次 `queueVersion`（若触发不可播切歌，出队另计），广播一次 `ROOM_QUEUE_UPDATE`，只消耗一次点歌限流配额，支持 `reqId` 幂等。ACK 附带 `{ itemIds, addedCount, skippedCount }`；受每人待播上限时按 `min(房间剩余容量, 个人剩余额度)` 截断，因个人上限截断时另附 `{ limitReason: "MEMBER_QUEUE_LIMIT", memberLimit }`，个人额度为 0 时回 `MEMBER_QUEUE_LIMIT`。旧服务端回 `UNKNOWN_OP` 时客户端自动降级为逐首 `QUEUE_ADD`；客户端按每帧最多 25 首且不超过 48KB 分片发送（远离 64KB 帧上限），每片携带 `roomId` |
| `QUEUE_REMOVE` | 有控播权者（房主 / `membersCanControl` / 官方频道管理员）或点歌人本人 | 从队列移除指定 `itemId`（普通成员可撤回自己点、尚未开播的歌，不能删别人的）；移除当前曲目等价于切歌 |
| `QUEUE_PIN` | 房主 / 官方频道管理员 | 置顶 `{ itemId, roomId? }`：把待播歌曲移到队首。详见 §4.7 |
| `PLAYBACK_PLAY` / `PLAYBACK_PAUSE` | 房主或 `membersCanControl` | 切换播放/暂停，服务端冻结或重启 `anchorServerTimeMs` |
| `PLAYBACK_SEEK` | 房主或 `membersCanControl` | 指定 `positionMs`，服务端校验范围 `[0, durationMs]` 并广播新时间轴 |
| `PLAYBACK_SKIP` | 房主或 `membersCanControl` | 切至队列下一首（无下一首则进入 `STOPPED`）。播控操作均可携带 `expectedStateVersion`（过期回 `STALE_STATE`）与 `roomId`（与当前房间不符回 `STALE_STATE`） |
| `PLAYBACK_VOTE_SKIP` | 任意成员 | 投票切当前曲目 `{ itemId?, roomId? }`（`itemId` 与当前曲目不符回 `STALE_STATE`）。详见 §4.6 |
| `PLAYBACK_SET_LOOP` | 房主 / 官方频道管理员 | 开关单曲循环 `{ enabled, itemId?, roomId? }`。详见 §4.7 |
| `MEMBER_HEALTH_REPORT` | 任意成员 | 上报 `{ roomId, itemId, health }`，切歌、恢复房间或状态变化时发送；忽略过期项，旧客户端缺少 `itemId` 时只更新展示 |

播放中至少有一人在线，且每位在线成员均对当前 `itemId` 上报 `UNAVAILABLE_COPYRIGHT` 或 `UNAVAILABLE_VIP` 时，服务端切到待播队首或官方频道兜底曲目，广播正常队列与时间轴更新。断线占位不计入；没有下一首时等待补队。连续自动跳过最多 5 首，当前项收到 `READY` 或玩家手动切歌、点歌时重置；私人漫游补队标记 `autoRefill: true`，不重置。

### 4.3 服务端增量同步与周期校验（S2C）
- **`ROOM_TIMELINE_UPDATE`**：任何播放状态变更（切歌/暂停/恢复/Seek）立即推送：
  ```json
  {
    "roomId": "rm_01J...",
    "timeline": {
      "stateVersion": 18,
      "status": "PLAYING",
      "currentItem": { "itemId": "q_9", "track": { "source": "netease", "trackId": "186016", "title": "...", "artists": ["..."], "durationMs": 245000 } },
      "anchorServerTimeMs": 1796750020000,
      "anchorPositionMs": 42150,
      "singleLoop": false
    }
  }
  ```
- **自然播完推进**：服务端根据 `durationMs - anchorPositionMs` 设定定时器，到点自动切至队列下一首（开启单曲循环时重播本曲，见 §4.7）并递增 `stateVersion`（避免依赖客户端上报自然结束造成不同步或重复切歌）。
- **周期校验**：客户端每 3 秒用本地已校准时钟计算 `expectedPos = anchorPositionMs + (estimatedServerNow - anchorServerTimeMs)`，与音频解码器真实输出位置对比：
  - `< 80ms`：忽略；
  - `80–350ms`：连续 2 次同向超限则做单次平滑重定位；
  - `> 350ms`：立即对齐。
- **乱序与过期保护**：客户端严格丢弃 `stateVersion < currentStateVersion` 的旧时间轴事件。
- **`ROOM_VOTE_SKIP_UPDATE`**：`{ roomId, voteSkip: VoteSkipState | null }`，投票发起 / 票数或阈值变化 / 通过 / 超时 / 切歌作废时推送（`null` 表示当前没有进行中的投票）。

### 4.4 常驻官方频道与空闲兜底电台（可选，服务端 `YUISYNC_CHANNEL_ENABLED=true`）

新增字段均为可选，协议仍为 `v: 1`，旧客户端忽略即可。

- **数据模型扩展**：
  ```ts
  interface QueueItem      { /* ...原字段 */ isIdle?: boolean }           // 兜底歌单曲目，addedByUuid = "system:idle"
  interface RoomMemberView { /* ...原字段 */ isAdmin?: boolean }          // 官方频道管理员
  interface VoteSkipState  { itemId: string; voters: string[]; required: number; expiresAtMs: number }
  interface RoomSnapshot   { /* ...原字段 */ isOfficial?: boolean; maxQueuePerMember?: number; voteSkip?: VoteSkipState | null }
  // LOBBY_SNAPSHOT.publicRooms[] 与 GET /api/v1/rooms/public 的条目：
  { /* ...原字段 */ isOfficial?: boolean; idlePlaying?: boolean }
  ```
- **常驻**：服务启动即存在（默认 `roomId: "server-channel"`、`roomCode: "SERVER"`），`visibility` 恒为 `PUBLIC`，`hostUuid` 恒为 `""`（没有房主，成员进出不触发 `ROOM_HOST_CHANGED`）；空房永不回收；大厅 `publicRooms` 与公开列表**永远把它放在第一位**（0 人也返回）；任何已认证玩家都可进入（不受好友 / 拉黑访问控制），人数上限独立配置。
- **权限**：成员可点歌（`membersCanAddQueue: true`），不可直接控播；`PLAYBACK_*` / 删除他人待播 / `ROOM_UPDATE_SETTINGS` 仅限管理员（服务端 `YUISYNC_ADMIN_UUIDS`），其余成员用 `PLAYBACK_VOTE_SKIP`。
- **空闲兜底**：频道有成员（含断线宽限期内）且 `STOPPED`、队列为空时，服务端自动载入兜底歌单下一首（`isIdle: true`、`addedByName` 为配置的展示名）并广播 `ROOM_TIMELINE_UPDATE`。曲目播完或被切掉时：玩家待播队列非空则优先播玩家的歌；队列为空且仍有成员则接着播兜底歌单；频道已完全没人则停在 `STOPPED`（不空转；若此时处于管理员暂停状态则立即回到 `STOPPED`），下一位玩家进入时再起播。兜底曲目正在播放时玩家点歌进入待播，不打断当前曲目。
- **安全**：兜底歌单由服务端从文件加载，每条曲目都经过与 C2S 相同的 `TrackRef` 白名单重建与禁止内容扫描（ADR-002）：含音频直链 / 凭据 / 禁止字段的条目整条丢弃，非 https 图片封面只丢封面。客户端仍用自己的网易云账号按 `trackId` 拉流。

### 4.5 每人待播上限（`MEMBER_QUEUE_LIMIT`）

- 受限对象：官方频道的非管理员（服务端 `YUISYNC_CHANNEL_MAX_QUEUE_PER_MEMBER`，默认 3）、普通 `PUBLIC` 房的非房主（`YUISYNC_PUBLIC_MAX_QUEUE_PER_MEMBER`，默认 5）。`FRIENDS` 房、房主、官方频道管理员不受此限（仍受房间总队列上限）。`0` 表示不限。
- 统计口径：只算 `queue` 中 `addedByUuid` 为自己的**待播**条数，正在播放的 `currentItem` 不计入。
- `RoomSnapshot.maxQueuePerMember` / `ROOM_SETTINGS_UPDATED.maxQueuePerMember` 公示房间层面的上限（`0` = 不限）；客户端可结合自己是否房主 / 管理员提示剩余额度。
- 超限：`ERROR { code: "MEMBER_QUEUE_LIMIT", message: "你在当前房间最多同时排队 N 首，等播完一首再点吧", op, limit: N }`。

### 4.6 投票切歌（`PLAYBACK_VOTE_SKIP`）

- 任意房间可用；当前必须有曲目处于 `PLAYING` / `PAUSED`，否则 `NOTHING_TO_PLAY`。投票人必须是 `ONLINE` 成员：断线重连后需先 `ROOM_RESUME`，否则回 `STALE_STATE`。投票只针对当前 `currentItem.itemId`。
- 所需票数 `required = max(1, ceil(onlineCount × ratio))`，`onlineCount` 为 `presence === "ONLINE"` 的成员数（至少按 1 算），`ratio` 默认 0.5（如 2 人 1 票、3 人 2 票、4 人 2 票）。
- 首票发起投票并开启窗口（默认 30s）；窗口到期未达标则清零并广播 `ROOM_VOTE_SKIP_UPDATE { voteSkip: null }`。
- ACK：`{ voted: true, alreadyVoted, passed, count, required, stateVersion, queueVersion }`。同一玩家对同一首重复投票幂等（`alreadyVoted: true`，不重复计票、不广播）。
- 达标：立即清零投票并切到下一首（官方频道会回落兜底歌单），广播 `ROOM_VOTE_SKIP_UPDATE { voteSkip: null }`、`ROOM_TIMELINE_UPDATE`（队列变化时还有 `ROOM_QUEUE_UPDATE`），ACK `passed: true`。
- 任何切歌（自然播完、`PLAYBACK_SKIP`、移除当前曲目、停播）立即作废当前投票。
- 成员离开或掉线（`RECONNECTING`）时移除其票并按新在线人数重算 `required`：已有票数达标则自动通过；投票人全部离开则清零；否则广播更新后的 `voteSkip`。成员加入 / 重连同样重算阈值。

### 4.7 单曲循环与置顶（`PLAYBACK_SET_LOOP` / `QUEUE_PIN`）

- **权限**：普通房间仅房主，官方频道仅管理员；`membersCanControl` 不放开这两项。越权回 `PERMISSION_DENIED`。私人房间由客户端 `LocalRoomTransport` 按同一规则在本机执行，不依赖同步服。
- **状态**：循环状态是时间轴的可选字段 `PlaybackTimeline.singleLoop?: boolean`（缺失按 `false`），随 `ROOM_SNAPSHOT` 与 `ROOM_TIMELINE_UPDATE` 下发。开关时锚点不变，只递增 `stateVersion`；客户端不应因此重新加载音频。
- **自然播完**：`singleLoop` 为 `true` 时重播同一个 `currentItem`（`itemId` 不变，`anchorPositionMs` 归零，`stateVersion` 递增），待播队列不变，进行中的投票保留到原定窗口结束。两次重播至少间隔 1 秒，避免极短曲目造成高频广播。
- **自动关闭**：循环只绑定开启时的 `currentItem`。手动切歌、投票通过、移除当前曲目、全员不可播自动跳过、切到兜底歌单或停播，都会照常离开本曲并把 `singleLoop` 置为 `false`；暂停、继续、Seek、房主转移与断线重连保留。官方频道没人时不循环，播完即停。
- **`PLAYBACK_SET_LOOP`**：ACK 附带 `{ singleLoop }`，重复设置为空操作。开启时没有当前曲目回 `NOTHING_TO_PLAY`，`itemId` 与当前曲目不符回 `STALE_STATE`；关闭总是成功。`enabled` 不是布尔值回 `INVALID_PAYLOAD`。
- **`QUEUE_PIN`**：移动后递增一次 `queueVersion` 并广播 `ROOM_QUEUE_UPDATE`，时间轴不变。已在队首时为空操作；`itemId` 不在待播队列（不存在、空队列或正在播放）回 `ITEM_NOT_FOUND`。
- 两者携带的 `roomId` 与当前房间不符时回 `STALE_STATE`。
- **建房升级**：`ROOM_CREATE.initial` 可带 `singleLoop?: boolean`，与当前曲目一起延续；降级到私人房间时同样保留。
- **兼容**：协议仍为 `v: 1`。旧客户端忽略 `singleLoop`，重播时按普通时间轴更新对齐；旧同步服回 `UNKNOWN_OP`，客户端提示「当前同步服暂不支持此操作」，房间与播放不受影响。

### 4.8 同房限时共享音源（可选，服务端 `YUISYNC_ALLOW_STREAM_SHARE=true`，默认关闭）

> 状态：服务端与客户端均已实现。旧客户端忽略新字段与消息；旧服务端或未开启时，客户端沿用静音同步与原有文案。
>
> ADR-002 的唯一例外。未开启时不下发任何新字段，`STREAM_SHARE_REQUEST` 回 `UNKNOWN_OP`，携带直链的 `STREAM_SHARE_OFFER` 照旧回 `FORBIDDEN_PAYLOAD`。

- **适用范围**：仅非公开、非官方频道的在线房间，且当前曲目 `track.source` 为 `netease`。`ROOM_SNAPSHOT.streamShare?: boolean` 与 `ROOM_SETTINGS_UPDATED.streamShare?: boolean` 告知本房间当前是否可用，缺失按 `false`。
- **按需询问**：无权限成员先上报 `UNAVAILABLE_VIP` 再请求；服务端一次只询问一名正常播放当前曲目的成员，5 秒无应答换下一名，拿到一条后供后续请求者复用。

| 消息 | 方向 | 负载 | 说明 |
|---|---|---|---|
| `STREAM_SHARE_REQUEST` | C2S | `{ roomId?, itemId, staleShareId? }` | 请求者须已对该 `itemId` 上报 `UNAVAILABLE_VIP`（无版权不适用）。ACK 附 `status`：`READY`（已推送）/ `PENDING`（正在询问）/ `NONE`（暂无人可提供，之后有人就绪会补问）。直链失效时带上 `staleShareId` 触发重取。等待期间改报其他健康状态或断线即失去资格，需重新请求。限流为令牌桶：每人容量 20，每分钟回满 |
| `STREAM_SHARE_NEEDED` | S2C | `{ roomId, itemId, refresh }` | 只发给被询问的成员；`refresh: true` 要求绕过本机缓存重新解析。不认识或无法提供时忽略即可 |
| `STREAM_SHARE_OFFER` | C2S | `{ roomId, itemId, streamUrl, expiresInMs }` | 只接受本轮被询问、且最近以本机权限正常播放当前曲目的成员（短暂缓冲不影响；断线恢复后须重新上报 `READY`），无人等待时回 `STALE_STATE`；字段必须完全一致，多余字段（含 Cookie、`freeTrialInfo`）一律 `FORBIDDEN_PAYLOAD`。ACK 附 `accepted` |
| `STREAM_SHARE_GRANT` | S2C | `{ roomId, itemId, shareId, streamUrl, expiresInMs }` | 只发给请求者；直链不出现在 ACK 中 |
| `STREAM_SHARE_REVOKED` | S2C | `{ roomId, itemId, shareId }` | 提供者离房或房间转为公开，持有该 `shareId` 的成员须立即停用。没有送达确认，换发或切歌前每次 `ROOM_RESUME` 都会重发，客户端忽略与当前持有不符的 `shareId` |

- **直链约束**：只接受 `https://m<1-4 位数字><0-3 位小写字母>.music.126.net/….mp3`，长度 ≤ 2048；拒绝其他主机（含图片 CDN）、IP、端口、userinfo、fragment、控制字符，以及（含百分号编码后的）`MUSIC_U` / `MUSIC_A` / `__csrf` / `cookie`。网易云接口常返回 `http://`，同一 CDN 路径支持 https，由提供者在本机升级后再发送；服务端不接受 `http:`。
- **有效期**：`expiresInMs` 为 ≥ 10000 的整数，服务端最多保留 20 分钟；`STREAM_SHARE_GRANT` 中为剩余时间，可能略低于 10000。
- **生命周期**：只在内存中绑定 `(roomId, itemId)`，不落盘、不写日志，不进入快照、公开房间列表、大厅或桥接视图。切歌、停播、提供者离房、房间回收、转为 `PUBLIC` 时立即清空；暂停、Seek 与单曲循环重播保留。
- **健康上报**：靠共享音源播放的成员发送 `MEMBER_HEALTH_REPORT { health: "READY", sharedStream: true }`，成员视图相应出现 `sharedStream: true`；这类成员不会被询问。
- 其余所有操作与桥接通道的禁止内容扫描不变。
- **客户端约束**：
  - 每次打开曲目都先用本机权限，只有缺 VIP 时才用共享直链；收到后按同一白名单再校验一次。
  - 拉流使用独立 HTTP 客户端：不带 Cookie，不跟随任何重定向。直链与音频字节都只在内存中，不写磁盘缓存与日志。
  - 直链连续失效最多重取 2 次，仍失败则静音同步并提示；切歌、重新登录，或用某条直链实际播放（不含暂停）超过 1 分钟后重新计数。比曲目时长早 3 秒以上结束按失效处理。
  - 切歌、停播、离房、收到撤销或 `streamShare` 变为 `false` 时立即清空，并中止在途请求与读取。断线宽限期内保留，恢复后重新上报；重连但恢复房间失败时收发都停用，直到拿到完整房间快照。
  - 被询问时，只有正用本机权限播放该曲的成员才应答；解析失败、试听片段或地址不合规时静默忽略。

---

## 5. 断线重连与异常处理

1. **短时断线（≤ 30 秒）**：服务端保留该成员占位（状态标为 `RECONNECTING`），不立刻转移房主；客户端指数退避重连（`1s → 2s → 4s → 8s`），重连后发送 `ROOM_RESUME { roomId, lastStateVersion }`，服务端下发最新 `ROOM_SNAPSHOT` 实现无缝追赶。
2. **房主超时离线（> 30 秒）**：服务端按最早加入时间顺位转移房主并广播 `ROOM_HOST_CHANGED`；若房间已无成员，60 秒后回收房间。
3. **同步服不可用**：客户端提示「同步服务离线，已切换至本地私人房间」，保留当前队列与个人播放，后台低频探活恢复。

---

## 6. MC 服务端桥接协议（`/api/v1/bridge/*` 与 `/bridge/ws`）

> 仅面向可信 MC 游戏服务端插件（如 `plugin/`），绝不向游戏服务端或插件下发网易云 `MUSIC_U` Cookie、登录凭据或音频直链，仅提供公开展示元数据与房间/频道状态。

### 6.1 鉴权与安全边界
- **令牌校验**：服务端配置 `YUISYNC_BRIDGE_TOKEN` 后启用；请求需携带 `Authorization: Bearer <token>`（服务端对两侧做 SHA-256 后使用 `timingSafeEqual` 比较）。未配置令牌返回 `503 BRIDGE_DISABLED`；令牌无效返回 `401 UNAUTHORIZED`；同 IP 鉴权失败达到每分钟上限返回 `429 RATE_LIMITED`。
- **禁止内容过滤**：所有请求体与 WS 负载均经过 `findForbiddenContent` 扫描，包含禁止字段时 HTTP 回 `400 FORBIDDEN_PAYLOAD`，WS 回 `ERROR`。桥接令牌是服务端管理员凭据，不是玩家会话；房间查询和游戏内分享不授予入房权限。

### 6.2 HTTP 接口
| 方法与路径 | 说明 |
|---|---|
| `GET /api/v1/bridge/status` | 返回 `BridgeStatus`：`{ officialChannel: BridgeChannelView, listeningPlayers: PlayerListeningView[] }` |
| `GET /api/v1/bridge/rooms/:roomIdOrCode` | 查询指定房间 `BridgeRoomView`（不存在返回 `404 ROOM_NOT_FOUND`） |
| `POST /api/v1/bridge/channel/control` | 控制官方频道，请求体 `{ action: "skip" \| "pause" \| "resume", actorName?: string }`（`actorName` ≤ 64 字符）；成功返回 `{ ok: true, action, stateVersion, status, currentTrack }` |
| `GET /api/v1/bridge/channel/idle-playlist` | 读取官方频道空闲歌单摘要，不访问网易云 |
| `POST /api/v1/bridge/channel/idle-playlist` | 更新空闲歌单，成功返回同一摘要，见下文 |

展示模型（HTTP 和 WS 复用，UUID 为 32 位小写无横杠）：

```text
BridgeTrack      = { source, trackId, title, artists, durationMs }
BridgeChannelView = { enabled, roomId, roomCode, name, memberCount, status, currentTrack, isIdle, queueLength }
PlayerListeningView = { uuid, username, roomId, roomCode, roomName, visibility, isOfficial, status, currentTrack }
BridgeRoomView   = { roomId, roomCode, name, visibility, isOfficial, memberCount, maxMembers, status, currentTrack }
```

`currentTrack` 是 `BridgeTrack` 或 `null`；`memberCount` 只计在线成员；`queueLength` 不含正在播放的曲目。频道未启用时保留全部字段：标识/名称和曲目为 `null`，状态 `STOPPED`，计数为 0。roomId 与房间码均不区分大小写。控制未启用的频道返回 404，非法动作返回 400，无曲可恢复返回 409。显式控播可从兜底歌单选曲；无人时自然播完不循环。

#### 官方频道空闲歌单

沿用桥接 Bearer 鉴权，限本同步服的官方频道。POST 只接受下列 JSON 对象之一，禁止字段 `url` 不开放；`source` 是网易云公开歌单链接或数字 ID **字符串**，不是音频地址。

```jsonc
{ "action": "set", "source": "https://music.163.com/playlist?id=13581860857", "shuffle": false }
{ "action": "refresh" }
{ "action": "shuffle", "shuffle": true }
```

- `set` 拉取指定歌单；`refresh` 重拉当前歌单或重读环境变量指定的文件。两者均可省略布尔值 `shuffle` 以沿用当前模式，首次按服务端配置（默认顺序）。`shuffle` 操作必须指定布尔值，不重拉。
- GET 与 POST 成功均返回 `{ enabled, name, trackCount, skipped, shuffle, source, sourceId, sourceUrl, updatedAt }`。来源 `"netease"` 返回字符串 ID 和不含分享参数的标准 HTTPS 歌单链接；`"file"` 不暴露路径，ID 和链接为 `null`。时间为 Unix 毫秒（本地文件首次加载或上次更新）；未启用歌单时 `enabled: false`，名称为空，计数为 0，模式为 false，来源字段与时间均为 `null`。计数按最近一次加载统计：`trackCount` 为保留条目数，`skipped` 包括灰歌、缺失及校验失败的条目。
- 频道关闭返回 `404 CHANNEL_DISABLED`。失败返回 `{ error, message }`：400 参数或来源非法，409 `IDLE_BUSY`（已有更新在途）或 `IDLE_UNAVAILABLE`（无可用来源），422 `IDLE_TOO_LARGE` 或 `IDLE_EMPTY`（后者附 `skipped`），502 拉取失败，504 超时，500 持久化失败。失败不替换原歌单。
- 不新增 WS 帧。有人且停止时立即按现有队列优先规则起播；播放中或暂停时不切歌。发生播放变化时仍经原频道事件推送。

### 6.3 WebSocket 增量推送通道（`/bridge/ws?v=1`）
- 独立于玩家 `/ws`，不占玩家连接数、不触发顶号。入站请求上限 16 KiB，仅支持 UTF-8 JSON 文本帧，信封与玩家通道一致（`{ v: 1, op, reqId?, ts, d }`）。
- **认证**：可在升级请求头携带 `Authorization: Bearer <token>` 预认证，或在建连后超时前发送首帧 `BRIDGE_AUTH { token }`。认证成功后服务端立即下发全量 `BRIDGE_SNAPSHOT`。
- **C2S / S2C 操作码**：
  - `BRIDGE_AUTH`（C2S）：`{ token }`
  - `BRIDGE_SNAPSHOT`（C2S 请求重拉 / S2C 全量快照）：负载结构同 `GET /api/v1/bridge/status`
  - `BRIDGE_CHANNEL_TRACK`（S2C 增量）：官方频道视图或当前曲目变化时推送 `BridgeChannelTrackEvent`（`BridgeChannelView` + `addedByName`）
  - `BRIDGE_PLAYER_LISTENING`（S2C 增量）：玩家正在听状态变化时推送 `{ updates: Array<{ uuid, listening: PlayerListeningView | null }> }`（断线宽限期内成员不计入在线收听）
  - `ERROR`（S2C）：标准错误信封

---

## 7. Plugin Messaging 通道（`yuisync:bridge`）

用于 MC 游戏服务端插件与已安装客户端 Mod 之间的轻量信令交互：
- **编码格式**：原始 **UTF-8 JSON** 字节流，**无**自定义长度前缀、**不使用** `writeUtf` / `readUtf`（外层 MC 数据包已自带包边界，不重复写入长度；阶段 2B 的 Fabric `StreamCodec` 直接读 `readableBytes()` 个字节并按 UTF-8 解码；发送也只写 JSON 字节，不是“两字节长度 + JSON”）。
- **实现依据**：Paper 26.3 的 [CraftPlayer.sendPluginMessage](https://github.com/PaperMC/Paper/blob/b27c01f70d506c88d9d8d8add031e8bb8f87e693/paper-server/src/main/java/org/bukkit/craftbukkit/entity/CraftPlayer.java) 仅向已声明监听该通道的客户端发包；[DiscardedPayload codec](https://github.com/PaperMC/Paper/blob/b27c01f70d506c88d9d8d8add031e8bb8f87e693/paper-server/patches/sources/net/minecraft/network/protocol/common/custom/DiscardedPayload.java.patch) 直接调用 `buf.writeBytes(data)`，反向直接读剩余字节。2B 应先注册双向 play payload 与接收器，让 Paper 看见客户端监听的通道；不要等收到服务端地址才发 `CLIENT_HELLO`（服主可能关闭自动推送）。收到重新握手的 `SERVER_HELLO` 时可重报版本。
- **统一信封**：`{ "v": 1, "op": "<OP>", "d": { ... } }`

| 方向 | `op` | `d` 负载 | 说明 |
|---|---|---|---|
| S2C | `SERVER_HELLO` | `{ "serverUrl": "...", "officialRoomId": "...", "officialRoomCode": "...", "autoConnect": true }` | 玩家进服且配置 `auto-push-server-url` 时下发同步服地址与官方频道信息 |
| C2S | `CLIENT_HELLO` | `{ "version": "0.1.4" }` | 客户端上报版本握手 |
| S2C | `OPEN_JOIN_ROOM` | `{ "roomId": "...", "roomCode": "..." }` | 玩家执行 `/yuisync join <idOrCode>` 或点击聊天栏分享卡片时下发，通知客户端打开/加入指定房间 |

**客户端（0.1.4）实现约束**：
- **校验**：单帧上限 16 KiB；严格 UTF-8 + 严格 JSON（RFC 8259），`v` 必须为数字 `1`；空载荷、超长、非法编码、未知 `op` 一律静默丢弃。
- **`SERVER_HELLO.serverUrl`**：仅接受 `https://` 远程地址或本地开发 `http://127.0.0.1` / `http://localhost`；长度 ≤ 512、须有合法 host、无控制字符、无 userinfo、无 query / fragment，否则整帧丢弃。`officialRoomId` / `officialRoomCode` 不合规时只置空，不影响整帧；`autoConnect` 必须是 JSON 布尔值。
- **`OPEN_JOIN_ROOM`**：`roomId` / `roomCode` 为 1–64 位 `[A-Za-z0-9_-]`，至少一个非空；任一字段有值但不合规则整帧丢弃。客户端优先按 `roomId` 加入，`ROOM_NOT_FOUND` 时回落房间码。
- **临时地址**：推送地址只在本次进服期间生效，绝不写入 `yuisync.json`；地址归一化（scheme / host 小写、去默认端口与尾部 `/`）后与当前连接相同且连接可用时不重连；玩家在本服会话中手动「保存并重连」后不再被同服重发的 `SERVER_HELLO` 覆盖；退服时若正使用临时地址，则恢复本地配置地址（本地为空则断开在线连接）。
- **握手**：进服（`JOIN`，或服务端稍后声明通道时）即发送一次 `CLIENT_HELLO`；收到 `SERVER_HELLO` 时若本次进服尚未握手或距上次握手 ≥ 3 秒则重报。`version` 取自 Fabric Mod 元数据并去掉 `+` 之后的构建信息。
- **指令**：客户端不注册 `/yuisync share` 与 `/yuisync mute`；未知子命令在多人服中原样转发服务端。本服已检测到插件时 `/yuisync join <idOrCode>` 也转发服务端，由服务端校验后下发 `OPEN_JOIN_ROOM`。
