# YuiSync

> 以音乐为媒介的现代化、轻量化、开源 Minecraft 音乐社交 Mod。

**YuiSync 不是功能堆砌的音乐播放器，而是让玩家跨服、跨世界自然陪伴彼此、一起听歌的社交工具。**

## 核心特性

- **统一房间模型**：个人听歌本质是本地单人房间，邀请好友或分享房间即可无缝转为在线多人房间。
- **跨服一起听**：核心同步运行在独立同步服上，不依赖 MC 游戏服务端插件，不同子服与单人世界之间均可毫秒级同步听歌。
- **常驻官方频道与秩序规则**：支持配置永不解散的「服务器频道」、空闲兜底电台（无损兼容旧 `mpsync-idle.json`）、投票切歌与每人排队上限。
- **批量点歌与私人漫游**：支持单曲点歌、歌单/搜索结果全选或多选批量入队、粘贴网易云歌单链接，以及自建房/本地房「私人漫游」自动续歌。
- **可选 MC 服务端联动插件**：服主可装独立 Paper / Folia 插件（`plugin/`），支持进服自动推送同步服地址（临时生效、不覆盖玩家本地配置）、聊天栏切歌/分享播报与一键进房、个人静音、PlaceholderAPI 变量与管理员管控指令。
- **极简低占用、零 Kotlin 前置**：纯 Java 客户端（仅依赖 Fabric API，内置 MP3 解码与二维码绘制，无需额外安装 FFmpeg 或 Kotlin），同步服单容器 Docker 一键自建。
- **专注网易云音乐**：音频由客户端各自凭合法授权直连播放，同步服不转发音频、不保存账号凭据。

## 仓库结构

```text
YuiSync/
├── README.md
├── LICENSE                   # Apache License 2.0
├── NOTICE
├── client/                   # Fabric 客户端 Mod（Stonecutter 多版本：MC 1.21.11 / 26.1.2 / 26.2 / 26.3）
├── server/                   # 独立 TypeScript WebSocket 同步服务端 + Docker
├── plugin/                   # 可选 Paper / Folia 26.3 服务端联动插件
└── docs/                     # 调研、产品设计、架构、协议、ADR 与测试方案
```

## 快速开始

### 玩家（客户端 Mod）

1. 在 [Releases](https://github.com/Cherry7593/YuiSync/releases) 下载对应 Minecraft 版本的 `yuisync-<version>-<mc>.jar`（当前支持 Fabric `1.21.11`、`26.1.2`、`26.2` 与 `26.3`）。
2. 确保已安装 **Fabric API**，将 `.jar` 放入 `.minecraft/mods/` 目录后启动游戏。
3. 游戏内默认按 **`K`** 打开 YuiSync 界面（可在游戏按键设置中修改）。客户端默认内置公共免费体验同步服 `https://sync.zenoxs.cn`（开箱即用，也可随时在设置中改为自建同步服；若加入安装了 YuiSync 插件的服务器会自动临时切换至该服专属同步服）。

### 服主（自建同步服 & 可选 MC 插件）

- **部署同步服务端**：详见 [server/README.md](server/README.md)，支持 `docker compose up -d` 一键部署，可通过环境变量开启常驻官方频道、空闲兜底电台与插件桥接令牌。
- **安装可选服务端插件**：将 `YuiSync-<version>.jar` 放入 Paper / Folia `plugins/` 目录并配置 `config.yml`，详见 [plugin/README.md](plugin/README.md)。

## 本地构建与测试

环境要求：**Node.js 24**、**JDK 25**（`client` 1.21.11 模块使用 Java 21 兼容字节码）。

```bash
# 1. 同步服务端
cd server && npm ci && npm run typecheck && npm run build && npm test

# 2. MC 服务端插件
cd ../plugin && ./gradlew test build

# 3. Fabric 多版本客户端（自动拉起 ../server/dist/index.js 跑端到端同步测试）
cd ../client && ./gradlew :core:test build
```

## 许可证

本项目采用 **Apache License 2.0** 开源，详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。

Minecraft 是 Mojang AB 的商标。本项目与 Mojang AB 及网易云音乐无任何隶属、合作或背书关系。
