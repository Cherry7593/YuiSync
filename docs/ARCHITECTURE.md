# 系统架构与数据模型

## 1. 总体架构

YuiSync 分为两个独立可交付部分，外加可选的游戏服务端联动插件（阶段 2A 独立开源插件 `plugin/`）：

- **客户端 Mod（Fabric）**：独立连接同步服务端，负责音频流式解码与玩家交互。
- **独立同步服务（`server/`）**：负责 Mojang 鉴权、房间权威时间轴与社交状态。
- **游戏服务端插件（`plugin/`，Paper / Folia 26.3，YuiSync 0.1.4）**：可选挂载于可信 MC 游戏服务端，通过桥接 HTTP/WS（`/api/v1/bridge/*`、`/bridge/ws?v=1`）读取公开状态与控制官方频道，并通过 Plugin Messaging（`yuisync:bridge`）向客户端下发同步服地址与进房指令。单人游玩或无插件服务器仍可直接使用同步服。

```mermaid
flowchart LR
    subgraph ClientA["Minecraft 客户端 A (Fabric Mod)"]
        UI_A["UI & HUD (原生 GuiGraphics)"]
        Room_A["统一 RoomController"]
        Audio_A["AudioEngine (Lavaplayer + JavaSound)"]
        NCM_A["NeteaseMusicSource (本机凭据)"]
        Cache_A["LRU 磁盘缓存"]
        Sync_A["SyncClient (WebSocket + NTP)"]
        UI_A <--> Room_A
        Room_A <--> Audio_A
        Room_A <--> Sync_A
        Audio_A --> NCM_A
        Audio_A <--> Cache_A
    end

    subgraph SyncServer["独立音乐同步服务 (Node 24 + TS + Fastify + ws + SQLite)"]
        Auth["Mojang hasJoined 鉴权"]
        Rooms["RoomManager (内存权威状态)"]
        Social["Friend / Presence / Block 服务"]
        DB["SQLite (WAL 持久化)"]
        Auth --> DB
        Social --> DB
        Rooms --> Social
    end

    subgraph External["外部服务"]
        Mojang["Mojang Session Server"]
        Netease["网易云音乐 CDN / 接口"]
    end

    Sync_A <-->|"WSS (仅同步歌曲ID/时间轴/房间事件)"| SyncServer
    Auth <-->|"hasJoined"| Mojang
    NCM_A <-->|"本机合法授权拉流"| Netease
```

> **核心隔离原则**：音频流量与网易云凭据永远只在「客户端 ↔ 网易云」之间直连；同步服务端只处理轻量 JSON 信令与房间时间轴。

---

## 2. 客户端模块边界与线程所有权

| 模块 | 职责 | 线程所有权 | 禁止事项 |
|---|---|---|---|
| `ui` | 房间大厅、音乐房间、极简设置、游戏内 HUD | **Minecraft 主线程（Render/Tick）** | 禁止做任何网络请求、文件 I/O、音频解码 |
| `room` | 统一 `RoomState` 快照、操作派发、`LocalRoomTransport` / `OnlineRoomTransport` 切换 | 状态由单线程事件循环更新，向 UI 暴露不可变快照（`AtomicReference<RoomSnapshot>`） | 禁止直接操作 `SourceDataLine` 或 `GuiGraphics` |
| `audio` | 播放状态机（`IDLE → BUFFERING → PLAYING / PAUSED / UNAVAILABLE / ERROR`）、流式拉流解码、精确 Seek、音量与失焦压低、下一首预缓存 | **独立音频线程 + 低优先级 `prefetch` 线程池** | 禁止依赖 MC 主线程；禁止无限创建线程 |
| `music` | `MusicSourceProvider` 接口及 `NeteaseMusicSource` 实现（扫码登录、搜索、元信息、歌词、歌单链接解析与补全、合法直链解析）；`PersonalFmController` 私人漫游（订阅 `RoomController` 只读快照监听，队列见底经批量点歌自动续歌） | 独立网络 I/O 线程池 | 禁止把 `MUSIC_U` 暴露给 `sync` 模块；直链默认同样禁止，唯一出口是 `MusicSourceProvider.shareable`（ADR-002 例外，收发由 `room` 的 `StreamShareController` 负责） |
| `sync` | Mojang 握手鉴权、WebSocket 长连接、断线指数退避重连、NTP 时钟偏移采样、偏差计算 | 独立网络 I/O 线程 | 禁止在断线时阻塞或破坏本地私人房间播放 |
| `cache` | 音频文件缓存（完整写入原子 rename + 容量上限 LRU 清理）、封面纹理 LRU 缓存 | 后台 I/O 线程（纹理上传在渲染线程） | 禁止把截断/损坏的流写入正式缓存 |
| `bridge` | `yuisync:bridge` 协议编解码与安全校验（`ServerBridgeProtocol`）、本服会话临时同步服地址状态机（`ServerBridgeState`）；Mod 侧 `ServerBridgeNetworking` 注册双向 payload 并驱动连接 / 一键进房 | 纯逻辑；payload 处理在 MC 主线程，连接与入房异步执行 | 禁止把服务器推送地址写入 `yuisync.json`；禁止信任未经校验的地址（仅 `https://` 或本地 `http://127.0.0.1` / `localhost`） |

---

## 3. 同步服务端模块边界（`server/`）

- **不可播自动跳过**：私人房间由 `LocalRoomTransport` 核对当前队列项后推进，连续跳过 10 首或无下一首则停播并保留待播队列，成功播放或手动切歌、点歌重置。在线房间由 `RoomManager` 按当前队列项汇总在线成员上报，只有全员不可播才推进，连续最多 5 首。

- **单曲循环**：状态放在 `PlaybackTimeline.singleLoop`，与当前队列项绑定，由时间轴更新统一维护（换歌即关闭），私人房间与在线房间规则一致。细则见 `docs/PROTOCOL.md` §4.7。

- **单进程单容器架构**：Fastify HTTP（健康检查、认证挑战、公开房间只读列表）+ `ws` WebSocket 网关 + 内存 `RoomManager` + SQLite（`WAL` 模式持久化用户、好友、屏蔽关系与审计/限流基线）。
- **无状态与有状态划分**：
  - **持久化到 SQLite**：`users`、`friendships`、`friend_requests`、`blocks`、`sessions`（短期令牌）。
  - **常驻内存**：活跃 `Room` 对象、在线连接 `PresenceMap`、房间权威时间轴定时器（仅在房主转移/切歌/空房宽限期回收时触发，不跑高频轮询）。
- **安全与限流**：
  - 按 IP / 用户维度对登录、建房、点歌、好友请求做令牌桶限流；
  - 公开房间名称做长度与基础敏感词过滤；
  - 单房间人数上限（默认 50，环境变量可配）与队列上限（默认 100）；
  - 公开房 / 官方频道按人限制同时排队的待播条数（`MEMBER_QUEUE_LIMIT`），配合投票切歌维护公共房间秩序。
- **常驻官方频道（可选，`YUISYNC_CHANNEL_ENABLED`）**：`RoomManager` 启动即注册一个 `isOfficial` 的 PUBLIC 房间，复用同一套 `Room` 状态机（不另起一套「电台」逻辑）：无房主、永不回收、大厅置顶；控播只归 `YUISYNC_ADMIN_UUIDS`，普通成员点歌 + 投票切歌。空闲时由 `room/idle-playlist.ts` 加载的兜底歌单自动接播（兼容旧 `mpsync-idle.json`），玩家队列优先，房间没人时停播不空转。见 ADR-010。

---

## 4. 核心数据模型

### 4.1 持久化表结构（SQLite）

```sql
-- 玩家主表（以 Mojang 权威 UUID 为主键）
CREATE TABLE users (
  uuid TEXT PRIMARY KEY,          -- 无连字符 32 位小写 UUID
  username TEXT NOT NULL,
  last_seen_at INTEGER NOT NULL,
  created_at INTEGER NOT NULL
);

-- 双向好友关系（user_a < user_b 规范化存储防重复）
CREATE TABLE friendships (
  user_a TEXT NOT NULL,
  user_b TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (user_a, user_b)
);

-- 好友申请
CREATE TABLE friend_requests (
  id TEXT PRIMARY KEY,
  from_uuid TEXT NOT NULL,
  to_uuid TEXT NOT NULL,
  status TEXT NOT NULL,           -- PENDING / ACCEPTED / REJECTED
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);

-- 拉黑屏蔽（单向）
CREATE TABLE blocks (
  blocker_uuid TEXT NOT NULL,
  blocked_uuid TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (blocker_uuid, blocked_uuid)
);
```

### 4.2 内存核心模型（客户端与服务端共享概念）

```ts
type RoomVisibility = 'PRIVATE' | 'FRIENDS' | 'PUBLIC';

interface RoomPermissions {
  membersCanAddQueue: boolean;    // 默认 true
  membersCanControl: boolean;     // 默认 false
}

interface TrackRef {
  source: 'netease' | 'test';     // test 仅用于阶段三原型与自动化测试
  trackId: string;                // 如 "186016"
  title: string;
  artists: string[];
  durationMs: number;
  coverUrl?: string;
}

interface QueueItem {
  itemId: string;                 // 唯一队列项 ID
  track: TrackRef;
  addedByUuid: string;
  addedByName: string;
  addedAtMs: number;
  isIdle?: boolean;               // 官方频道兜底歌单曲目（addedByUuid = "system:idle"）
}

interface VoteSkipState {          // 当前曲目的投票切歌进度
  itemId: string;
  voters: string[];
  required: number;               // max(1, ceil(在线人数 × YUISYNC_VOTE_SKIP_RATIO))
  expiresAtMs: number;
}

interface PlaybackTimeline {
  stateVersion: number;           // 服务端单调递增版本号
  status: 'STOPPED' | 'PLAYING' | 'PAUSED';
  currentItem: QueueItem | null;
  anchorServerTimeMs: number;     // 服务端 UTC 毫秒时间戳
  anchorPositionMs: number;       // 该时间戳对应的曲目播放位置
  singleLoop?: boolean;           // 当前曲目播完后重播，换歌或停播即为 false
}

interface RoomMember {
  uuid: string;
  username: string;
  isHost: boolean;
  playbackHealth: 'READY' | 'BUFFERING' | 'UNAVAILABLE_VIP' | 'UNAVAILABLE_COPYRIGHT' | 'ERROR';
  joinedAtMs: number;
  isAdmin?: boolean;              // 官方频道管理员
  sharedStream?: boolean;         // 正通过同房共享音源播放（默认关闭，见 PROTOCOL §4.8）
}
```
