# 架构决策记录（ADR）

记录所有关键技术选型的背景、决定、被放弃的替代方案及已知代价，方便后续维护者与 AI Agent 接手。

---

## ADR-001：独立同步服务端 + 跨服 WebSocket，不依赖 MC 服务端插件
- **决定**：客户端 Mod 直连独立的 `YuiSync` WebSocket 同步服务端，无需 Minecraft 游戏服安装插件。
- **替代方案**：参考 `mpsync` 使用 Minecraft Plugin Channel。
- **理由**：Plugin Channel 无法跨服、无法在单人世界一起听，且要求每个游戏服服主安装维护插件，背离「装上即用、跨服陪伴」定位。
- **代价**：需要维护一个轻量独立同步服务（通过 Docker 单容器把社区自建门槛降到最低）。

## ADR-002：服务端不转发音频直链、不保存网易云凭据
- **决定**：同步服务端只同步 `trackId`、展示元数据与权威时间轴；各客户端用本机网易云登录态合法获取音频；无权限成员本地静音同步，不影响可播成员。私人房间或在线成员全部确认当前项不可播时，限次自动跳过；不共享音源或账号权益。
- **替代方案**：点歌者上传解析后的 CDN 直链，由服务端分发给全房（`mpsync` 方式）。
- **理由**：严格遵守版权与平台合规底线，杜绝会员直链共享与 Cookie 泄露风险。
- **代价**：当房间内有人无 VIP 时，该成员无法听到 VIP 曲目（通过清晰温和的状态提示缓解，不阻塞房间）。

## ADR-003：玩家身份采用 Mojang Session `joinServer` / `hasJoined` 校验
- **决定**：复用 MC 客户端内置会话向 Mojang 发起零密码握手证明，同步服务端向 `sessionserver.mojang.com` 校验获得权威 UUID。
- **替代方案**：客户端直接上报用户名/UUID（易伪造）；自建账密系统（增加注册门槛）；要求微软 OAuth 登录（体验差且敏感）。
- **理由**：零额外登录步骤、零密码收集、身份不可伪造。
- **代价**：服务端认证时需能访问 Mojang Session Server（提供代理环境变量配置与本地 `--dev-auth` 开发开关）。

## ADR-004：客户端音频采用 Lavaplayer + JavaSound 独立线程流式播放
- **决定**：使用纯 Java 的 Lavaplayer 负责 HTTP 流式拉流、Range Seek 与 MP3/FLAC/M4A 解码，经独立线程写入 JavaSound `SourceDataLine`。
- **替代方案**：JSyn + 外部 FFmpeg 二进制（MuoniumPlayer 方式）；LWJGL OpenAL。
- **理由**：用户免装 FFmpeg，支持边下边播与精确 Seek，且完全脱离 Minecraft 主线程与 OpenAL 声音引擎生命周期。
- **代价**：需在阶段三实测验证 Windows / macOS / Linux 下 JavaSound 延迟与设备切换表现，保留切换 OpenAL 的抽象边界。

## ADR-005：客户端 UI 采用原生 Fabric `GuiGraphics`，不引入 Skija / Compose
- **决定**：基于原版 `Screen`、`EditBox` 与 `GuiGraphics` 构建轻量组件层。
- **替代方案**：Skija 原生库 + Compose Multiplatform（MuoniumPlayer 方式）。
- **理由**：避免原生库按平台下载失败、12MB 前置 Mod、OneConfig/Gnetum 冲突及 ImBlocker 输入法失效问题；首版仅 3 界面 + 极简 HUD，原生渲染完全足够且极轻量。
- **代价**：圆角抗锯齿与复杂阴影能力不如 Skia（通过简洁克制的现代扁平美学化解）。

## ADR-006：同步服务端采用 Node.js 24 + TypeScript + Fastify + `ws` + SQLite (WAL)
- **决定**：单进程 TypeScript 服务端 + 嵌入式 SQLite，提供单容器 Docker 部署。
- **替代方案**：Go（本机未装，技术栈割裂）；Java Ktor/Netty（内存基线偏高）；引入 PostgreSQL + Redis（社区自建门槛过高）。
- **理由**：与 TSL 现有 Web/工具生态同栈，开发效率高，内存低，零外部依赖即可一键跑起。
- **代价**：单机垂直扩展模型（但单机可轻松支撑数千并发房间，已远超首版与社区自建需求）。

## ADR-007：首版目标 Minecraft 版本（已拍板）
- **状态**：`ACCEPTED`（2026-12-09 维护者拍板）
- **决定**：首版仅支持 **Fabric**，通过 **Stonecutter** 同时维护 **Minecraft 1.21.11（Java 21）** 与 **Minecraft 26.3（Java 25，主开发树）** 两个版本；核心音频、同步、房间与网易云逻辑放版本中立核心层，仅极薄的 MC/Fabric 适配层按版本条件编译。
- **理由**：`26.3` 直接对接 TSL 现役服务器做阶段五真实联调，`1.21.11` 覆盖更广泛的公开玩家群体；相比 14 构建的多加载器矩阵，双版本 Fabric Stonecutter 维护成本极低。
- **代价**：两版本分别对应 Java 21（映射版）与 Java 25（去混淆版），需在 `client/` 构建脚本里保持最薄的 MC 适配边界。

## ADR-008：网易云音乐采用社区 Web/EAPI 接入方案（已拍板）
- **状态**：`ACCEPTED`（2026-12-09 维护者拍板）
- **决定**：采用社区成熟的网易云 Web/EAPI 方案实现扫码登录、搜索、元信息、歌词与本机合法音频拉流，全部隔离在 `NeteaseMusicSource` 适配器中。
- **红线**：绝不绕过 VIP/版权/地区限制，绝不把 `MUSIC_U` 或音频直链上传同步服或共享给房间其他成员；阶段三先用可控本地测试音频隔离验证同步与播放引擎。

## ADR-009：批量点歌走原子 `QUEUE_ADD_BATCH`；私人漫游由客户端驱动（已拍板）
- **状态**：`ACCEPTED`（维护者拍板）
- **决定**：
  - 歌单 / 搜索结果「全部加入」「多选批量加入」使用新增 C2S `QUEUE_ADD_BATCH`：先全量校验（任一非法整批拒绝），再按剩余容量顺序入队，整批只广播一次队列、只消耗一次点歌限流配额；客户端按 25 首分片发送，旧服务端回 `UNKNOWN_OP` 时自动降级为逐首 `QUEUE_ADD`。
  - 私人漫游（网易云私人 FM）完全在点歌者本机运行：`PersonalFmController` 绑定开启时的房间，队列见底（≤ 1 首）自动拉推荐并经普通批量点歌入队；切房 / 退房静默停、失去点歌权限或连续 3 次拉取失败自动停。
- **理由**：批量入队原子化避免 N 次广播与半途失败；漫游推荐来自玩家自己的网易云账号口味，同步服只看到普通 `TrackRef`，不引入任何服务端推荐逻辑或凭据流转（不属于 PRODUCT「AI 推荐」范围）。
- **红线**：漫游与歌单链接解析均只在本机调用网易云接口，绝不上传 Cookie / 音频直链；VIP / 无版权曲目按 ADR-002 降级，自动补队不重置连续跳过上限。

## ADR-010：公共频道 / 兜底电台 / 投票切歌归属独立同步服；MC 游戏内联动另立开源插件（已拍板）
- **状态**：`ACCEPTED`（维护者拍板，用于替换 TSL 旧 `mpsync` 插件并为开源发布做服务端底座）
- **决定**：
  - 在独立同步服 `server/` 内提供可选的**常驻官方频道**（`YUISYNC_CHANNEL_ENABLED`，默认关闭）：与好友房 / 公开房共用同一套 `Room` 状态机与协议，只是 `isOfficial: true`——无房主、永不回收、大厅 `publicRooms` 永远置顶（0 人也返回）、不受好友 / 拉黑访问控制；控播与改设置只归 `YUISYNC_ADMIN_UUIDS` 管理员，普通成员点歌 + 投票切歌。
  - **空闲兜底电台**：官方频道有人且空闲时自动播放服务器兜底歌单（`addedByUuid: "system:idle"`、`isIdle: true`）；玩家待播队列始终优先；房间完全没人时当前曲目播完即停，不空转定时器，下一位玩家进入时再起播。加载器无损兼容 YuiSync 原生格式与旧 `mpsync-idle.json`，并对每条曲目做与 C2S 相同的白名单重建与禁止内容扫描。
  - **公共秩序**：新增 `PLAYBACK_VOTE_SKIP`（任意房间可用，阈值 `max(1, ceil(在线人数 × ratio))`，带过期窗口，成员离开 / 掉线即重算）与每人待播上限（官方频道非管理员、普通 PUBLIC 房非房主；`MEMBER_QUEUE_LIMIT`）；普通成员可撤回自己点的待播。
  - 后续 **MC 游戏内联动**（聊天栏一键进房、区域 BGM、服务器公告等）不塞进同步服，也不塞进客户端模组核心，而是作为独立开源插件 `plugin/` 落地，通过公开协议 / HTTP 接口与同步服对接，保持核心解耦与开源通用性。阶段 2A 已实现独立 Paper / Folia 26.3 插件（YuiSync 0.1.4），通过 `Authorization: Bearer` 对接同步服 `server/src/bridge`（HTTP `/api/v1/bridge/*` + WS `/bridge/ws?v=1`），并通过 `yuisync:bridge` Plugin Messaging（原始 UTF-8 JSON，无自定义长度前缀）与客户端联动。阶段 2B 客户端 0.1.4 完成对接：进服即上报 `CLIENT_HELLO`；`SERVER_HELLO` 推送的同步服地址只在本服会话临时生效、绝不落盘，玩家手动保存的地址优先，退服后恢复本地配置；`OPEN_JOIN_ROOM` 静默切房不弹界面；客户端不注册 `/yuisync share|mute`，未知子命令原样转发给服务端插件。
- **理由**：电台、投票与秩序本质是「房间状态机 + 权限」问题，放在权威时间轴所在的同步服里最简单、可测，且对所有 MC 服务器通用（ADR-001 不依赖 MC 服务端插件的原则不变）；游戏内联动依赖具体服务端实现（Paper / Velocity 等），单独成插件避免污染核心。
- **红线**：仓库只提供通用环境变量、兼容加载器与匿名示例 `server/idle-playlist.example.json`，绝不提交任何服务器私有歌单、密钥或个人账号数据；兜底歌单同样受 ADR-002 约束——非法 `trackId`、非白名单封面、疑似音频直链 / 凭据一律在加载时过滤，绝不广播。
- **被放弃的替代方案**：继续维护 TSL 私有 `mpsync` 服务端插件（与 YuiSync 协议割裂、无法开源复用）；为电台单独实现一套播放状态机（违背统一 Room 契约）。
