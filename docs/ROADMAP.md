# 六阶段研发路线图

## 阶段一：技术调研（已完成）
- [x] 复盘 `MuoniumPlayer-multiversion` 与 `mpsync` 许可证、架构及历史 PR 坑点
- [x] 确定音频引擎、网易云合规边界、Mojang 零密码认证、UI 渲染与同步服务端选型
- [x] 产出 `docs/RESEARCH.md`（区分已验证事实、设计假设与未解决风险）

## 阶段二：产品与架构设计（已完成）
- [x] 产出 `docs/PRODUCT.md`（统一 Room 模型、v0.1 范围、核心流程）
- [x] 产出 `docs/ARCHITECTURE.md`（架构图、模块边界、线程所有权、数据模型）
- [x] 产出 `docs/PROTOCOL.md`（v1 同步协议、NTP 时钟同步、断线恢复）
- [x] 产出 `docs/DESIGN.md`（UI 信息架构、视觉规范与低保真原型）
- [x] 产出 `docs/DECISIONS.md` 与 `docs/TESTING.md`
- [x] **里程碑检查点**：维护者已拍板首版支持 **Fabric 1.21.11 + 26.3**（Stonecutter）并采用社区网易云方案

## 阶段三：最小技术原型（已完成）
**目标**：暂不追求完整 UI，先用合法可控的本地测试音频验证「跨世界双客户端 + 独立同步服 + 流式播放 + 100ms 同步」核心链路。
- [x] 搭建 `server/` 最小骨架（Fastify + `ws` + `node:sqlite` + Mojang `hasJoined` + `--dev-auth` + 内存 Room + NTP 时间同步 + Range 测试音频，55/55 测试通过）
- [x] 搭建 `client/` Fabric 双版本（1.21.11 + 26.3 Stonecutter 纯 Java）最小骨架（`AudioEngine` + `SyncClient` + `/yuisync` 测试指令）
- [x] 双客户端联调验证播放、暂停、切歌、Seek、时钟偏移（+4321ms）、模拟延迟抖动（40±15ms）与断线重连
- [x] 实测稳态同步误差 P50/P95 约 4–5ms（远低于 100ms 目标），两版本 Jar（~133KB）构建成功

## 阶段四：MVP 开发（已完成）
- [x] **4B 独立同步服务端社交系统**：SQLite 持久化好友/申请/拉黑/隐私开关、在线态与「正在听什么」实时推送、房间邀请与 `FRIENDS` 真权限校验、`LOBBY_SNAPSHOT` 大厅聚合（72/72 测试通过，Docker 构建通过）
- [x] **4A 客户端网易云接入与多格式流式解码**：社区 Web/EAPI 方案、二维码扫码登录与 `0600` 凭据隔离、搜索/封面/歌词/个人歌单、VIP/版权合规降级、纯 Java MP3 流式边下边播与 Range Seek、配置落盘与失焦降音
- [x] **4C 原生 Fabric 三大核心界面与极简 HUD**：房间大厅（含好友/邀请/扫码弹窗）、统一音乐房间（私人/好友/公开无缝切换）、极简设置页、游戏内 HUD、默认 `M` 快捷键，双版本实机启动验证通过（1.21.11 & 26.3 均约 958 KB，85 项客户端测试全绿）

## 公共电台与秩序升级
- [x] **1B 客户端 0.1.3**：官方频道置顶与兜底曲目标记、投票切歌、个人待播上限提示、撤回自己的待播歌曲、官方频道禁用私人漫游。两版 Fabric Jar 构建通过，117 项客户端测试通过（含真实同步服联调）；尚未做游戏内人工验收。
- [x] **2A 独立服务端插件**：Paper / Folia 26.3 插件 `plugin/`（YuiSync 0.1.4），桥接同步服 HTTP / WS 与 `yuisync:bridge` Plugin Messaging。
- [x] **2B 客户端 0.1.4 `yuisync:bridge` 对接**：进服握手、服务器推送同步服地址临时生效（不覆盖本地配置）、聊天栏一键进房、`/yuisync share|mute` 透传服务端、房间页「分享到聊天」；三端版本统一 0.1.4，两版 Fabric Jar 构建通过、146 项客户端测试通过；尚未做游戏内人工验收。

## 阶段五：TSL 真实服务器实测（下一步）
- [ ] 组织 TSL 服务器多玩家跨网络环境实测（覆盖 `docs/TESTING.md` 全部场景）
- [ ] 采集并公开真实性能指标（起播 P50/P95、同步误差、CPU/内存、帧时间变化）
- [ ] 修复压测与长时运行暴露的问题

## 阶段六：开源发布
- [ ] 产出客户端 Fabric Mod 构建包、同步服务端 Docker 镜像与 `docker-compose.yml`
- [ ] 补齐用户文档、自建部署文档、开发者环境文档、协议文档、`LICENSE` 与 `NOTICE`
- [ ] 发布首个开源 Release，公开已知问题与 v0.2 规划
