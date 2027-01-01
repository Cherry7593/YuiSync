# YuiSync 客户端（阶段三 B 同步原型 + 阶段四 A 网易云 / 解码 / 配置 / 社交）

纯 Java、零 Kotlin 前置。Gradle + Stonecutter 同时产出 **Minecraft 1.21.11（Java 21）** 与 **26.1.2 / 26.2 / 26.3（Java 25，26.3 为主开发树 `vcsVersion`）** 四个 Fabric Mod。
协议与模块边界以仓库根 `docs/PROTOCOL.md`、`docs/ARCHITECTURE.md` 与 `server/README.md` 为准。

## 快速开始

```bash
cd client
./gradlew :core:test   # 单测 + 真实双客户端联调（自动启动 ../server/dist/index.js，dev-auth + 随机端口）
./gradlew build        # 同时产出两个版本的 Mod jar
```

产物：

- `mod/versions/1.21.11/build/libs/yuisync-0.1.5-1.21.11.jar`
- `mod/versions/26.1.2/build/libs/yuisync-0.1.5-26.1.2.jar`
- `mod/versions/26.2/build/libs/yuisync-0.1.5-26.2.jar`
- `mod/versions/26.3/build/libs/yuisync-0.1.5-26.3.jar`

联调测试需要本机 Node 24；`server/dist` 不存在时会自动执行 `npm run build`（无 `node_modules` 时先 `npm ci`）。
网易云相关测试全部对接本地 Mock（真实解密 weapi / eapi 负载），不访问真实网易云。

Mod 内嵌（Jar-in-Jar）：`yuisync-core`、`fr.delthas:javamp3:1.0.1`（MIT，纯 Java MP3 解码）、`com.google.zxing:core:3.5.3`（Apache-2.0，二维码编码）。Gson 由 Minecraft 提供。

## 目录

| 路径 | 职责 |
|---|---|
| `core/` | 版本中立核心库（Java 21 字节码，零 Minecraft 依赖，Jar-in-Jar 内嵌进 Mod） |
| `core/.../sync/` | `SyncConnection`（JDK `HttpClient` + `WebSocket`，reqId 关联与超时、`1s→2s→4s→8s` 退避重连）、`AuthApi`（challenge → `MojangJoinHook` → verify）、`ClockSync`（8 样本取 RTT 最小 3 个的 offset 中位数） |
| `core/.../audio/` | `AudioEngine`（独立音频线程状态机）、`AudioOutput`（`JavaSoundOutput` / `MockAudioOutput`）、`AudioStreamDecoder` / `MusicSourceProvider`（阶段四接 Lavaplayer + 网易云）、`HttpWavSource`（边下边播 + Range Seek）、`AudioCache`（完整才原子提交的 LRU，默认 500MB）、`DriftController` |
| `core/.../audio/mp3/` | MP3 帧读取器（ID3v2 / Xing·Info·VBRI / 重同步 / 帧序号）+ `Mp3StreamDecoder`：Seek 时自适应预滚重建 bit reservoir，与整段解码逐样本一致；CBR 走 Range，VBR 顺序跳帧 |
| `core/.../audio/` 容器 | `HttpAudioSource` + `AudioContainer`（`WavContainer` / `Mp3Container`）共用边下边播、Range、卡死看门狗与「完整才提交」LRU 缓存 |
| `core/.../netease/` | 社区 Web/EAPI 方案：`NeteaseCrypto`、`NeteaseApi`（可注入 HttpClient / baseUrl）、`NeteaseClient`（扫码 / 账号 / 搜索 / 详情 / 歌词 / 歌单 / 取流）、`QrLoginFlow` + `QrMatrix`、`CredentialStore`（`0600`）、`FavoritesStore`（我的收藏）、`CoverCache`、`NeteaseMusicSource` |
| `core/.../lyrics/` | `LrcParser`（多时间戳 / offset / 翻译合并）+ `LyricTimeline.lineAt` |
| `core/.../config/` | `YuiSyncConfig`（`config/yuisync.json`，首次加载即原子落盘） |
| `core/.../sync/social/` | `SocialApi`（好友 / 申请 / 拉黑 / 隐私 / 邀请 / 大厅）+ 推送 `SocialListener` |
| `core/.../room/` | 统一 `RoomSnapshot`、`RoomTransport` 契约（`LocalRoomTransport` / `OnlineRoomTransport`）、`RoomController`、`PlaybackCoordinator` |
| `core/.../bridge/` | `yuisync:bridge` Plugin Messaging：`ServerBridgeProtocol`（原始 UTF-8 JSON 编解码、16 KiB 上限、推送地址安全校验与归一化）、`ServerBridgeState`（本服会话临时同步服地址状态机，不落盘） |
| `core/.../YuiSyncClient` | 门面：组装连接、房间与音频，所有操作返回 `CompletableFuture` |
| `mod/` | 极薄 Fabric 层：`/yuisync` 客户端指令、Mojang `joinServer` 桥接、`yuisync:bridge` 双向 payload（`BridgePacket` / `ServerBridgeNetworking`）、`CLIENT_STOPPING` 清理；版本差异用 Stonecutter 条件注释（如聊天提示 API） |

## 线程模型

| 线程 | 职责 |
|---|---|
| Minecraft 主线程 | 只解析指令、投递异步操作、在回调里显示聊天提示；不做任何网络 / 磁盘 / 解码 |
| `yuisync-sync` | WebSocket 收发、对时、请求超时与重连；房间快照在此线程按序应用 |
| `yuisync-room` | 房间状态单线程事件循环、时间轴 → 音频对齐、每 3 秒漂移校准 |
| `yuisync-audio` | 拉流、解码、写设备（非阻塞写，命令随时可响应） |
| `yuisync-prefetch` | 低优先级整首预缓存 |
| `yuisync-netease` / `yuisync-cover` | 网易云接口、扫码轮询与封面下载（Mod 侧） |
| `yuisync-stall-watchdog` | 网络流单次读取卡死 15 秒即中断，避免音频线程被永久阻塞 |

## 同步策略要点

- `expectedPos = anchorPositionMs + (estimatedServerNow - anchorServerTimeMs)`，`estimatedServerNow = 本机单调时钟 + clockOffset`。
- 切歌 / Seek / 播放暂停立即对齐；起播前做**缓冲追赶补偿**（打开与首包缓冲期间时间轴已前进的部分直接跳过）。
- 周期校准：`< 80ms` 不动；`80–350ms` 连续 2 次同向才平滑重定位（落后跳读 / 超前插静音，不重开流）；`> 350ms` 立即对齐。暂停态偏离锚点 `> 20ms` 即精确重定位。
- 严格丢弃 `stateVersion` / `queueVersion` 不新于当前的过期帧；重连后自动 `ROOM_RESUME`；断线超过 30 秒或原房间已失效时降级为本地私人房间继续播放。
- 自然结束以解码器真 EOF + 设备缓冲播完为准；网络截断按错误处理，不伪装为 EOF。

## 网易云合规要点

- 凭据只存本机 `config/yuisync-netease.secret`（POSIX `0600`，原子写），绝不写日志、绝不发同步服；`toString` 一律隐藏值。
- 每次打开曲目都先用本机登录态（未登录为游客）解析地址：`freeTrialInfo != null`（试听片段）、空地址 → `UNAVAILABLE_VIP`；无版权 → `UNAVAILABLE_COPYRIGHT`。
  本地静音、房间进度照走、上报 `MEMBER_HEALTH_REPORT`，同一首只提示一次、不反复重试；切到可播歌曲自动恢复。
- 自建同步服显式开启同房共享音源（默认关闭，仅非公开房）时，缺 VIP 的成员可用同房成员提供的限时直链收听当前曲目；直链与音频都不落盘、不写日志，拉流不带 Cookie、不跟随重定向（`docs/PROTOCOL.md` §4.8）。
- 只请求 MP3（`level=exhigh`, `encodeType=mp3`）；返回其他容器（如 FLAC）时明确报「暂不支持的音频格式」，状态 ERROR（「歌曲加载失败，等待下一首」）。
- 发给同步服的 `TrackRef` 只含 ID 与展示元数据；歌名 / 歌手名中的链接被剔除，封面只保留 https 图片地址。

## 我的收藏

- 房间播放区「收藏 / 取消收藏」当前网易云歌曲，与点歌、控播权限无关，不向同步服发送任何内容；中栏「我的收藏」可查看、按房间权限点歌、取消。
- 每个游戏账号一个文件：`config/yuisync-favorites/<玩家 UUID>.json`，按歌曲 ID 去重，只存 ID、歌名、歌手、时长与网易云封面图地址。
- 读写在 `yuisync-favorites` 单线程按序执行，每次修改先重读再原子替换，成功后界面才变化；文件损坏或版本更高时提示并原样保留，修好后重新打开「我的收藏」即可恢复。
- 本次运行中取流判定不可播的歌曲会提示「这首歌暂时无法播放」，条目保留，点歌仍按房间规则处理。

## 指令（4C 界面前的测试入口）

```
/yuisync connect <httpUrl> [dev]     连接同步服（dev：服务端开启 dev-auth 时跳过 Mojang 握手）
/yuisync create [name] | join <房间码|房间ID> | leave   本服装有 YuiSync 插件时 join 交给服务端处理
/yuisync login | logout              网易云扫码登录（聊天栏画出二维码）/ 退出
/yuisync search <关键词>             搜索网易云
/yuisync add <ncm:歌曲ID|tone-a|tone-b|tone-c>
/yuisync play | pause | seek <秒> | skip
/yuisync volume <0-100>              主音量（写入配置）
/yuisync device                      查看当前输出、回退状态和可用设备
/yuisync device BlackHole 2ch        按名称切换并保存（含空格，无需引号）
/yuisync device default              恢复跟随系统（也可用 auto）
/yuisync duck <on|off>               失焦降音开关（写入配置）
/yuisync status                      房间 / 状态 / 曲目 / stateVersion / 时钟偏移 / RTT / 期望与实际进度 / 当前误差
/yuisync share | mute                 由 MC 服务端插件处理（客户端不注册，原样转发）
```

## 服务端插件联动（`yuisync:bridge`，可选）

- 进服即上报 `CLIENT_HELLO`，服务端据此识别已装 Mod 的玩家。
- 服务器推送的同步服地址只在本服会话临时生效，不写入 `yuisync.json`；设置页会提示「当前使用本服推送地址：<host>」。玩家手动「保存并重连」后以玩家地址为准；退服后恢复本地配置。
- 聊天栏一键进房（`OPEN_JOIN_ROOM`）：未连接时先连接再进房；正在玩游戏时静默切房，不弹界面。
- 在线房间顶栏「分享到聊天」按钮（仅本服装有插件时显示）执行服务端 `/yuisync share`。

配置项（`config/yuisync.json`）：`serverUrl`、`volume`(0–100, 80)、`duckOnUnfocus`(true)、`duckRatio`(0.3)、`cacheLimitMb`(500)、
`theme`(DARK/LIGHT)、`hudEnabled`(true)、`hudAnchor`(TOP_RIGHT…)、`hudScale`(0.5–2.0)、`hudOpacity`(0.1–1.0)。

直播机可选配置（在 `config/yuisync.json` 中合并以下字段，重启客户端生效）：

```json
{
  "audioDevice": "BlackHole 2ch",
  "autoJoinOfficial": true
}
```

- `audioDevice` 默认 `""`（跟随系统）。仅影响 YuiSync 音乐，不改变游戏音效。指定输出不可用时保留配置并回退系统默认；设备恢复后可重新执行切换指令。未起播时按输出能力匹配，起播后以实际打开结果为准。
- `autoJoinOfficial` 默认 `false`。开启后，在插件下发有效 `officialRoomId` 且对应同步服就绪时直接按 ID 加入，不发送聊天指令。重连优先恢复房间，未恢复时再加入；手动离开、建房或切到其他房间后，本次进服不再自动加入。

## 已知限制

- 自动化联调使用无头计时输出（`MockAudioOutput`），衡量的是同步算法本身；真实声卡输出延迟与跨平台 JavaSound 表现需阶段五实机验证（ADR-004）。
- MP3 解码只支持 MPEG-1 Layer III（网易云主力格式）；MPEG-2/2.5、带 CRC 的帧与 FLAC 暂不支持（明确报错）。
- 聊天栏二维码只是 4C 前的临时展示，正式界面由 4C 用 `QrMatrix` 原生绘制。
- 网易云真实接口存在风控（如 `-460`）与签名变更风险，自动化测试只覆盖 Mock；真实账号需阶段五实机验证。
- MP3 夹具由 `tools/gen-mp3-fixtures.sh` 程序合成（需要 ffmpeg，仅重新生成时需要）。
