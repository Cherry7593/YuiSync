# 阶段一：技术调研报告

> 调研日期：2026-12-09  
> 说明：本文严格区分 **已验证事实（直接查证代码/仓库/本地环境）**、**设计假设（基于工程经验待阶段三验证）** 与 **未解决风险**。

---

## 1. 参考项目架构、许可证与历史 PR 复盘

### 1.1 许可证核查（已验证事实）

| 仓库 | 许可证 | 关键条款与对 YuiSync 的影响 |
|---|---|---|
| `zihe114514/MuoniumPlayer-multiversion` | **Apache License 2.0** | 宽松商用/开源许可；若复用代码须保留原版权与 `NOTICE` 声明。本项目不 Fork、不直接继承其整体架构，仅作技术参考。 |
| `zihe114514/mpsync` | **Apache License 2.0** | 同上。 |

### 1.2 参考架构分析（已验证事实）

1. **`MuoniumPlayer-multiversion`**
   - **定位与规模**：7 棵 MC 版本树（1.20.1 / 1.21.1 / 1.21.10 / 1.21.11 / 26.1.2 / 26.2 / 26.3）× 多加载器，共 14 个独立 Gradle 构建；核心模块涵盖多音源（网易云/QQ/酷狗/Spotify/Apple/YouTube/B站/自定义 Rhino JS 脚本）、ViPER 音效、空间声学、3D 歌词、自动运镜（Cine）、ONNX 节拍分析与 Automix 无缝混音。
   - **渲染依赖重**：引入 Skija（各平台原生库按需伴生下载）+ 自维护 OneConfig 分支 `MuoniumConfig` + 约 12MB 的外部前置 `muonium-compose-bundle`。
   - **音频链路复杂**：混用 JSyn + JLayer/JOrbis/JAAD + 外部 FFmpeg 辅助解码。
2. **`mpsync`**
   - **传输绑定游戏服**：基于 Minecraft Plugin Channel（`mpsync:c2s` / `mpsync:s2c`，varint 长度前缀 + UTF-8 JSON），**强依赖游戏服务端安装插件**，无法跨服或在单人世界与好友一起听。
   - **音频分发存在合规隐患**：由点歌客户端用自身登录态解析出音频 CDN 直链并上传给服务端，再由服务端把直链下发给同房间所有成员。此模式实质上共享了点歌者的会员/登录解析结果，不符合 YuiSync 的合规底线。

### 1.3 历史 PR 暴露的真实工程问题（已验证事实）

以下问题全部来自对两仓库 GitHub PR 历史的直接查证，YuiSync 将在架构阶段直接规避：

| 来源 PR | 暴露的问题 | YuiSync 的预防设计 |
|---|---|---|
| `MuoniumPlayer #52` | 整首下载完才开始解码播放，导致首次出声慢（数秒级） | 从第一天起即采用**边下边播（HTTP 流式缓冲 ~600ms 即出声）**，流式读取与本地落盘缓存复用同一 HTTP 请求，仅完整响应才提交至缓存目录 |
| `MuoniumPlayer #53`、`mpsync #12` | 预下载与 Automix 强耦合，关闭无缝切歌或队列缺少预热提示时下一首不会提前缓存 | 独立 `PrefetchScheduler`：只要队列有下一首，即无条件低优先级预取（仅拉取元数据与本机合法音频），与切歌动画解耦 |
| `MuoniumPlayer #54`、`mpsync #13` | 关闭无缝切歌后，切歌逻辑仍按 `automixLeadMs`（1.2s / 4s）提前截断当前曲尾 | 首版不做无缝混音；切歌严格以解码器真 EOF（`isFinished`）或服务端权威切歌事件为准 |
| `MuoniumPlayer #48` | 从游戏切入房间界面时鼠标左键残留按压误触发进度条 `seek` | 进度条拖动严格检测组件区域内的**左键上升沿（mouseDown inside bounds）** |
| `MuoniumPlayer #35` | 自定义界面关闭后导致中文输入法修复 Mod（ImBlocker）失效 | UI 严格基于原版 Fabric `Screen` + `EditBox` 焦点生命周期，不篡改原版键盘/IME 状态 |
| `MuoniumPlayer #31`、`#40` | OneConfig 冲突、Skija/Gnetum 渲染共存崩溃、配置首次不落盘 | 零 OneConfig/Skija/Compose 依赖；使用原生 `GuiGraphics` 渲染；配置加载即落盘原子写 |
| `mpsync #5` | 房间内无人能播放的歌曲导致服务端每 30 秒反复询问刷屏 | 客户端明确上报每曲可播状态（`READY` / `UNAVAILABLE_VIP` / `UNAVAILABLE_COPYRIGHT` / `ERROR`），单人不可播仅本地静音降级提示，不阻塞房间 |

---

## 2. 目标 Minecraft 版本与本地环境（已验证事实）

- **本地研发工具链**：OpenJDK `21.0.12`（及 TSL 生态使用的 Java 25）、Node.js `v24.21.0`、Docker `29.8.2`（无 Go）。
- **TSL 服务器现役版本**：根据 `TSLmod/gradle/minecraft-targets.tsv` 与项目记忆库，TSL 主服与测服均运行于 **Minecraft 26.3（Java 25）**，`TSLmod` 与 `MuoniumPlayer` 主开发树亦以 **26.3** 为主（Fabric Loom `1.17+`，26.x 官方 Jar 已去混淆，无需 Yarn/Mojmap 重映射，构建极简）。
- **需维护者拍板的冲突点**：
  - 需求文档第 7 节提到「优先考虑 Minecraft 1.21.11，具体版本需结合实际目标服务器及依赖兼容性确认」，同时第 11 节阶段五要求「使用 TSL Minecraft 服务器作为首批真实测试环境」。
  - **推荐**：首版直接以 **Minecraft 26.3 + Fabric（Java 25）** 开发，确保能零摩擦直接上 TSL 真实服务器联调；若希望首版面向更广泛的 1.21.11 公开玩家群体，则需确认 TSL 测服兼容方案或阶段五测试方式。

---

## 3. 核心技术方案调研

### 3.1 Java 流式音频解码与播放

| 方案 | 优点 | 缺点 | 结论 |
|---|---|---|---|
| **Lavaplayer (`dev.arbjerg:lavaplayer` / 社区活跃维护分支)** + **JavaSound `SourceDataLine`** | 纯 Java 支持 HTTP 流式播放与精确 Range Seek；原生解码 MP3 / FLAC / AAC(M4A) / OGG / WAV；零外部 FFmpeg 安装；Apache 2.0 许可；PCM 帧输出天然适配独立音频线程 | 需封装音频输出循环与音量/失焦增益控制 | **推荐主方案** |
| JSyn + JLayer + 外部 FFmpeg（MuoniumPlayer 路线） | 支持复杂实时 DSP / 音效管线 | 依赖重、FFmpeg 需按平台下载二进制、与 YuiSync 极简定位冲突 | 不采用 |
| LWJGL OpenAL（MC 内置） | 无需额外音频输出库 | 与 MC 自身 SoundEngine 共享 OpenAL 上下文，切资源包/重载声音时易被中断 | 备选（仅在 JavaSound 某平台异常时评估） |

- **设计假设（待阶段三实测验证）**：`Lavaplayer` 的流式容器解码 + `SourceDataLine` 40–60ms 缓冲能在良好网络下实现 `< 1s` 首帧出声，且 `seek` 响应 `< 150ms`，CPU 占用 `< 2%`。

### 3.2 网易云音乐接入与合规评估

- **登录方式**：采用网易云标准 **二维码扫码登录**（获取 `unikey` -> 游戏内渲染二维码纹理 -> 轮询扫码状态 -> 本地保存 `MUSIC_U` Cookie）。支持未登录游客态播放免费曲目，但不绕过任何会员或版权限制。
- **音频获取与合规红线**：
  - 客户端直连网易云接口获取搜索结果、元数据、封面、歌词及本机可用播放地址。
  - 同步服务端**仅流转** `trackId`（如 `ncm:186016`）、歌曲基础展示信息（标题/歌手/时长/封面 URL）及播放时间轴，绝不接收或转发 `MUSIC_U` 与音频直链。
  - 若某成员无 VIP 或遇地区版权限制，客户端返回试听片段或无权限码时，**不自动播放残缺试听版冒充完整版**，而是清晰展示「当前歌曲需要网易云 VIP / 暂无版权，已静音同步房间进度」，房间内其他有权限成员照常播放。
- **未解决风险（重大，须向维护者明确提示）**：
  - 网易云音乐未向第三方桌面/游戏客户端提供公开稳定 OpenAPI，社区方案依赖 Web/EAPI 加密接口，存在**风控拦截（如 `-460 Cheating`）、签名变更、限流**风险。
  - **缓解措施**：所有网易云通信收敛在单一 `NeteaseMusicSource` 适配器中；阶段三最小原型先使用可控 HTTP 测试音频源隔离验证同步与播放引擎，再接入网易云适配器。

### 3.3 Minecraft 玩家身份认证（零微软密码）

- **推荐方案：Mojang Official Session Handshake（`joinServer` + `hasJoined`）**（与 Essential、Simple Voice Chat、Lunar 等主流开源/商业 Mod 同原理）。
- **已验证机制**：
  1. 客户端向同步服务端请求登录挑战，服务端生成一次性高熵 `serverId`（SHA-1 hex，60s 过期）。
  2. 客户端调用 MC 内置 `MinecraftSessionService.joinServer(profileId, accessToken, serverId)`（复用游戏已持有的内存会话，YuiSync 全程不触碰微软账号密码）。
  3. 客户端将 `{ username, serverId }` 提交给同步服务端。
  4. 同步服务端向 `https://sessionserver.mojang.com/session/minecraft/hasJoined?username=<name>&serverId=<serverId>` 发起服务端校验。
  5. 校验通过后，服务端获得 Mojang 权威 `UUID` 与当前玩家名，签发短期会话 Token（JWT / 透明随机 Token）用于 WebSocket 鉴权。
- **离线/开发测试兜底**：仅当服务端显式开启 `YUISYNC_DEV_AUTH=true`（默认关闭，生产镜像禁用）时允许本地测试账号免 Mojang 校验，便于阶段三本地双开客户端联调。
- **未解决风险**：国内部分网络环境访问 `sessionserver.mojang.com` 可能偶发抖动；服务端需配置合理超时重试（如 5s × 2）并支持标准 `HTTPS_PROXY` 环境变量供自建服主按需配置。

### 3.4 多人同步机制

- **权威时间轴**：服务端是房间播放状态的唯一真相源（Single Source of Truth），用三元组 `(anchorServerTimeMs, anchorPositionMs, playbackRate)` + 单调递增 `stateVersion` 描述播放进度。
- **时钟同步**：客户端连接后及每 30 秒执行 NTP 风格 4 时间戳采样（`t0, t1, t2, t3`），维护最近 8 次样本中 RTT 最低的 3 次中位数作为 `clockOffsetMs`，有效抵消网络抖动。
- **偏差分级校准（设计假设，待阶段三实测调优）**：
  - `|drift| < 80ms`：不干预，人耳无感知；
  - `80ms <= |drift| <= 350ms`：连续 2 次采样（间隔 1.5s）仍超阈值时执行一次干净重定位（避免瞬时抖动引起反复卡顿）；
  - `|drift| > 350ms` 或状态版本跳变（切歌/手动拖动/中途加入）：立即计算目标位置 `targetPos = anchorPos + (serverNow - anchorServerTime) + decodeLeadCompensationMs` 并硬对齐。
- **缓冲追赶**：切歌或中途加入时，客户端记录请求起播时的 `serverNow`，待缓冲就绪真正出声前重新计算最新 `targetPos` 再起播，避免「缓冲耗时 800ms 导致全程慢 800ms」。

### 3.5 Fabric UI 渲染方案

- **推荐方案：纯 Fabric 原生 `Screen` + 轻量自研组件层（基于 `GuiGraphics`）**。
- **理由**：
  - 仅需 3 个核心界面（房间大厅、音乐房间、极简设置）+ 1 个游戏内 HUD，无需引入 Skija 原生库或 12MB Compose 运行时；
  - 天然兼容 Windows / macOS / Linux、各光影 Mod 与中文输入法（ImBlocker）；
  - 使用代码绘制圆角矩形/细线边框 + 动态纹理加载专辑封面（LRU 限制显存占用），整包体积可控制在 5MB 以内。

### 3.6 独立同步服务端技术选型

| 候选项 | 优势 | 劣势 | 结论 |
|---|---|---|---|
| **Node.js 24 + TypeScript + Fastify + `ws` + SQLite (WAL)** | 与 TSL 生态（`TSLweb`/`YuiDays`）同技术栈，维护成本极低；单进程单文件数据库，Docker 镜像小（<120MB），内存占用 <80MB，社区自建零外部 DB 配置；原生支持 JSON/WS 协议 | 单机垂直扩展（但数千并发房间已远超社区需求） | **推荐** |
| Go + Gorilla/Coder WS + SQLite | 极致低内存、单二进制 | 本机未装 Go；与现有 TS/Java 栈割裂 | 备选 |
| Java (Ktor/Netty) | 可与客户端共享协议 DTO | 内存基线较高（JVM 200MB+），对低配自建小鸡不友好 | 不推荐 |

---

## 4. 总结：待确认事项与主要风险

1. **目标 Minecraft 版本**：建议首版锁定 **MC 26.3 Fabric（Java 25）** 以直接对接 TSL 真实服务器测试，或确认是否坚持 **1.21.11（Java 21）**。
2. **网易云接口合规与风控风险**：无官方第三方开放 API，需接受未来接口随上游变动维护的现实，且严格遵守「不绕过 VIP/版权、不共享凭据」。
3. **Lavaplayer + JavaSound 实机性能**：作为阶段三首要验证目标，若在 macOS/Windows 游戏实测中出现起播慢或音频设备抢占问题，及时评估切换 LWJGL OpenAL 或独立解码器。
