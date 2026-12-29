# YuiSync 降熵与性能验收 · 2026-12-30

**结论：独立审查发现的 3 项 P2 和 2 项 P3 已逐项处理，修复后同一提交离线全量 404/404 通过，失败、错误、跳过均为 0。** 同步服、插件、客户端核心及四个既有 Fabric 目标均构建成功。业务源码净增 60 行，测试净增 664 行。未推送、合并或部署。

- 分支：`refactor/entropy-perf-20261230`，仅操作隔离工作树。
- 基线：`c8cea06f44e5d9da5cb8b691c40145eee150b4d4`。
- 首轮受测提交：`d9e1c0a4c6b6f94a0456081c28eb31478761d85e`，398/398 通过；`b6ee6e8` 仅增加首版报告。
- 修复后受测提交：`086f1b5dd6646fe58d753393055c48de21d0023d`，相对基线 23 个代码和测试提交、1 个首版报告提交。其后单独更新本报告。
- 范围：共听时的进退房、断线降级、社交视图、队列、投票、音频和桥接。没有增加产品功能、外部依赖、配置键、数据库迁移或线协议字段；未改协议版本、限流阈值、房间权限策略、邀请 TTL、投票窗口与通过比例。
- 仅用本地依赖、回环服务、模拟身份及媒体、内存或临时目录中的测试数据；没有连接生产环境、真实上游或业务数据库，没有读取实际登录资料。

## 变更规模

按 `git diff --numstat c8cea06..086f1b5` 汇总，排除报告，测试按路径中的 `/test/` 识别。正负数是实际新增、删除行数，非累计提交行数。

| 范围 | 文件 | 新增 | 删除 | 净增 |
|---|---:|---:|---:|---:|
| server 源码 | 14 | 345 | 422 | -77 |
| plugin 源码 | 3 | 135 | 138 | -3 |
| client 源码 | 23 | 570 | 430 | +140 |
| **源码** | **40** | **1050** | **990** | **+60** |
| server 测试 | 7 | 150 | 4 | +146 |
| plugin 测试 | 1 | 36 | 0 | +36 |
| client 测试 | 15 | 493 | 11 | +482 |
| **测试** | **23** | **679** | **15** | **+664** |
| **代码与测试合计** | **63** | **1729** | **1005** | **+724** |

审查后增量（`b6ee6e8..086f1b5`）：17 个文件，+297 / -66，净 +231，其中源码 +60、测试 +171。相对基线连同本报告共 64 个文件，+1893 / -1005，净 +888。

## 分批改进与回归

下表为各批定向检查的主要覆盖点和通过时的墙钟耗时（退出码均为 0）；最终验收命令另列。定向联调采用本机启动的临时同步服，不是真实服务。

| 提交 | 变更、边界与验证重点 | 耗时 |
|---|---|---:|
| `45509b6` | 抽出 `server/src/ws/transport.ts`，统一帧编解码、心跳、认证超时、回收；玩家与桥接各持连接集合，保留各自鉴权、错误和二进制帧处理策略。 | 5.9 s |
| `ec467d8` | 认证路由共用限流前置处理；单首和整批点歌共用一次扣额入口。桶按窗口回收，挑战只清过期前缀，消费仍核对期限。覆盖 10,001 个键和未回满桶。 | 4.4 s |
| `1516ec6` | 每次房间广播首次投递才编码；两个收件人共用一帧，下一次广播重新编码。好友推送按查看者分区去重，离线、拉黑、删好友时独立失效。 | 4.4 s |
| `40015bc` | 合并公房可见性过滤及排序、HTTP 公房和桥接曲目白名单、管理角色判断；利用成员加入顺序单遍选房主，仍优先在线。 | 11.9 s |
| `c1c6429` | 投票、快照和成员变化核对票的截止时间。用可控时钟模拟回调迟到，防止过期票和新票合并或因降阈值通过。 | 11.8 s |
| `316b68e` | 房间双向迁移共用 `InitialState.from`；降级用旧房间所属连接的时钟。验证断线后的进度、队列、循环，以及建房或进房后立即离房。 | 43.8 s |
| `33fd03a` | `PendingRequests` 管理超时、响应与断线清理。取消结果不破坏权威快照的应用次序；迟到、重复响应不落入广播。消费完再请求下一帧，事件线程关闭不自等。 | 11.0 s |
| `26ba519` | 插件按连接原子替换 `BridgeSnapshot`，增量不跨快照，旧连接不能续新连接心跳。未分片路径免累积缓冲，读端仍取副本。 | 14.9 s |
| `37c0f76` | 音频队尾合并相邻同类 Load 或 Seek，不跨其他指令；关闭拒绝新设备查询、结清积压请求，允许音频回调关闭自身。 | 11.2 s |
| `116e091` | 配置初载和 setter 共用逐字段规范化，初载只序列化一次。覆盖非有限值、边界、写回及重载。 | 7.0 s |
| `da5cb3c` | 按连接绑定社交监听器，丢弃旧回调并重置加载与忙碌状态。复用好友排序快照；邀请按同步服时钟到期，续期替换旧邀请，删好友撤销邀请。含 26.3 编译。 | 10.7 s |
| `ad263b8` | 收藏按钮复用已解析 ID，保留各处 ASCII 数字长度限制；复用文本正则，歌手清洗、截断、限量一次遍历。覆盖清洗后前十位、非法 ID、坏文件保护。 | 14.5 s |
| `4f1624d` | 邀请按收件人分桶；只对闲置数据回收做摊销，进房判断实时查有效期。覆盖双向撤销、同房多邀请、续期、消费和房间回收。 | 4.8 s |
| `6f48252` | 旧服回退单点前检查切房纪元，与切房请求互斥入队，不持锁等网络。即使离开后回到同一房间，旧批次也不能续投。 | 16.8 s |
| `a6f784b` | 界面、控播、点歌和个人额度共用快照管理角色；官方频道忽略矛盾的成员控播标志，按现有服务端规则只认管理员。 | 12.5 s |
| `ca33d4f` | 统一回环歌单夹具各路径的返回值，解决附加 TypeScript 检查发现的 TS7030；7 项夹具测试通过。 | 1.7 s |
| `ed72d47` | 离房由适配层发出离开边界和空闲快照，控制器不再二次清空。验证连续离房、点歌后控制器与实际队列一致。 | 15.7 s |
| `d9e1c0a` | 在缓冲回调中连续提交加载、暂停和定位，验证只打开初曲与末曲，末曲停在 5 秒处且保持暂停。 | 10.8 s |

### 失败复现与复验

- 旧服回退：`BatchQueueSyncTest.legacyServerWithoutBatchOpFallsBackToSingleAdds` 修复前退出 1（12.8 s），本该拒绝的旧批次被接受。修复后同场景返回 `STALE_STATE`，正常降级与队满部分成功仍通过。
- 私人离房：`LocalRoomTransportTest.leaveThenImmediateAddResetsOnceAndKeepsTheNewTrack` 修复前退出 1（9.4 s），观察到 `old → idle → left → idle → new`。修复后为 `old → left → idle → new`，并断言适配层与控制器快照一致。
- 附加 TypeScript 检查首次退出 2（1.4 s），仅 `server/test/idle-bridge.test.ts` 的回环响应未统一返回。修复后重查退出 0（1.3 s）。未降低编译或测试要求。

### 独立审查与修复

首次调用因缺少可读差异而失败，不计为实审。补齐证据并获授权后，GPT reviewer 对 `c8cea06..b6ee6e8` 的 56 个文件、4,650 行完整 diff 及相关调用链做了一轮只读实审，未报告 P1。范围包括客户端音频、配置、元数据与收藏、房间与社交、同步请求，插件桥接与服务端网关、鉴权、房间、投票、邀请、广播，及测试和报告。以下是作者修复和复验结果，不是第二轮独立审查。

| 级别与来源 | 提交 | 复现与修复后断言 | 定向通过耗时（退出 0） |
|---|---|---|---:|
| P3 本轮引入 | `e1ce6bb` | 玩家和桥接 WS 暂停读端、不完成关闭握手时，原连接计数均滞留在 1。心跳恢复清除 CLOSING 连接的存活标记，仅 OPEN 发 ping；两端均回到 0。 | 4.8 s |
| P3 覆盖缺口 | `77eedde` | 仅检查最终播放位置无法证明积压减少。直接断言缓冲回调中连续指令只剩 Load、Pause、Seek 三条；设备切换两侧的 Seek 不跨界合并。 | 18.2 s |
| P2 既有 | `64239cf` | 让旧漫游请求在适配层离房后、漫游收到通知前返回，原本新点的 3 号歌被旧的 1 号抢先。现携带拉取起点快照，在本地重置锁内校验代次再入队；重置或降级后拒绝，同代播放变化不误拒。 | 22.2 s |
| P2 本轮引入 | `7784df8` | 同一同步回调中入房、离房并点歌，原观察到 `old`。现私人房间立即离开，在线撤销按连接顺序入队。无效建房、按码或 ID 加入失败及建房成功四种路径均为 `left → idle → new`，不重复清空。 | 15.0 s |
| P2 既有 | `086f1b5` | 首次查无房间的响应晚于离房时，原兼容回退会成功入房。命令和桥接共用同一入房意图；离房、后续建房或解绑连接后旧回退返回 `STALE_STATE`。验证大厅归属、正常双向回退与非 `ROOM_NOT_FOUND` 不重试。 | 23.4 s |

定向复验：服务端在 `server/` 执行 `npm run pretest && node --test --test-concurrency=3 build-test/test/ws-time.test.js build-test/test/bridge.test.js`（37/37，耗时取最终提交复跑）。客户端在 `client/` 使用 `./gradlew --offline --no-daemon --max-workers=2 :core:test`，各类以 `--tests '*类名'` 过滤：

- 音频：`AudioEngineTest`、`JavaSoundDevicesTest`。
- 漫游：`LocalRoomTransportTest`、`PersonalFmControllerTest`、`UnavailableSkipTest`、`OfficialChannelSyncTest`，另跑 `:mod:26.3:compileJava`。
- 入房撤销：`LoopPinSyncTest`、`LocalRoomTransportTest`、`BatchQueueSyncTest`。
- 兼容回退：`LoopPinSyncTest`、`ServerBridge*Test`、`OfficialChannelSyncTest`，另跑 `:mod:26.3:compileJava`。

全量复验通过后，逐字节核对审查 diff、路径清单与对应 Git 输出一致，删除临时审查目录及临时 lint 脚本。没有提交审查材料。

## 最终验收（`086f1b5`）

Node 24.21.0、npm 11.19.0、JDK 25、Gradle 9.8.1。准备阶段在 `server/` 执行 `npm ci --offline --ignore-scripts --no-audit --no-fund`，退出 0（0.7 s）。下表每行从仓库根目录独立执行，耗时含并发闸门等待；Java 两组均强制重跑，测试数取 JUnit XML，Node 取测试运行器汇总。

| 命令 | 退出码 | 耗时 | 结果 |
|---|---:|---:|---|
| `git diff --check c8cea06..HEAD` | 0 | <0.1 s | 无空白错误 |
| `cd server && build-gate npm run typecheck` | 0 | 0.6 s | 含测试的严格类型检查 |
| `cd server && build-gate ./node_modules/.bin/tsc -p tsconfig.json --noEmit --noImplicitReturns --allowUnreachableCode false --allowUnusedLabels false` | 0 | 1.4 s | 附加返回路径、不可达代码和标签检查 |
| `cd server && build-gate npm run build` | 0 | 1.4 s | 生成 dist/index.js |
| `cd server && build-gate npm test` | 0 | 13.4 s | 183/183，39 组 |
| `cd plugin && build-gate ./gradlew --offline --no-daemon --max-workers=2 -I ../client/build/entropy-lint.init.gradle --rerun-tasks test build` | 0 | 14.8 s | 25/25，5 个测试类，8 个任务执行 |
| `cd client && build-gate ./gradlew --offline --no-daemon --max-workers=2 -I build/entropy-lint.init.gradle --rerun-tasks :core:test build` | 0 | 36.5 s | 196/196，33 个测试类，31 个任务执行 |
| `python3 -`（标准库 zipfile、struct、pathlib） | 0 | 0.2 s | 检查 6 个 JAR 的 CRC、描述文件和类文件版本，确认服务端入口存在 |

**Lint 口径：** 仓库没有独立 npm lint 脚本、ESLint 或 Checkstyle 规则；`npm run lint --if-present` 无脚本可运行，不计为通过。实际执行上表 TypeScript 附加静态检查、`git diff --check` 和 Java 编译器 lint。复现 Java 命令前在工作树内临时创建 `client/build/entropy-lint.init.gradle`，内容如下；保留 core 已配置的排除项，未改构建文件。临时脚本验收后删除。

```groovy
allprojects {
    tasks.withType(JavaCompile).configureEach {
        if (!options.compilerArgs.contains('-Xlint:all')) options.compilerArgs.add('-Xlint:all')
    }
}
```

**未消除的警告：** 插件有 4 条 javac 警告：既有 Paper `permissionMessage` 弃用、`BridgeConfig.Invalid` 无 serialVersionUID、测试进程 close 可抛 InterruptedException（两处）；另有 Gradle 10 兼容性提醒。客户端 26.3 编译有 2 条 JOML 1.10.9 类文件注解版本警告。均非本次改动行，不视为零警告。

**产物：** `server/dist/index.js`；`plugin/build/libs/YuiSync-0.1.7.jar`；`client/core/build/libs/yuisync-core-0.1.8.jar`；`client/mod/versions/<目标>/build/libs/yuisync-0.1.8-<目标>.jar`。核心和 1.21.11 为 Java 21 字节码，26.1.2、26.2、26.3 为 Java 25 字节码。没有改版本号或发布制品。

## 性能证据与限制

1. **广播编码**：`server/test/room.test.ts` 使用两个已连接收件人和计数 getter，验证每轮只读取一次负载，下一轮能收到不同内容。好友摘要仍逐查看者计算，不共用房间广播缓存。
2. **离线对照**：沿用首轮 `c8cea06..d9e1c0a` 的测量；已核对两个被测文件在 `d9e1c0a..086f1b5` 无差异，未重新计时。同一 Node 进程从两个 Git 版本读出纯内存逻辑，先预热，再交替顺序各测五轮，报告每轮总耗时的中位数。11,000 个不同键依次扣一次令牌：55.588 → 1.191 ms；2,000 名收件人各一条邀请、逐人列出：62.562 → 0.249 ms。固定时钟，不含跨窗清扫，不含网络与持久化；这些是针对退化路径的合成样本，不代表线上吞吐提升。
3. **回环双客户端**：`DualClientSyncTest` 修复后稳态 325 个样本，游标差 P50 5.49 ms、P95 和最大值均 6.03 ms。若纳入主动 Seek、断线期间单边跳转等过渡，431 个样本的 P95 为 28,806.98 ms，最大 57,765.12 ms；这是两个播放位置之差，不是耗时或网络延迟。未用单次稳态样本推断公网表现。

<details>
<summary>离线对照复现：在 server/ 执行 node --input-type=module，以下脚本经标准输入传入（退出 0，1.2 s）</summary>

```js
import ts from 'typescript';
import {execFileSync} from 'node:child_process';
import assert from 'node:assert/strict';
const revisions = ['c8cea06', 'd9e1c0a'];
async function source(ref, file) {
  const code = execFileSync('git', ['show', ref + ':server/src/' + file + '.ts'], {encoding:'utf8'});
  const js = ts.transpileModule(code, {compilerOptions:{target:ts.ScriptTarget.ES2023, module:ts.ModuleKind.ESNext}}).outputText;
  return import('data:text/javascript;base64,' + Buffer.from(js).toString('base64'));
}
const runs = [];
for (const ref of revisions) {
  const {RateLimiter} = await source(ref, 'util/rate-limiter');
  const {InviteStore} = await source(ref, 'social/invites');
  const now = () => 1000;
  const store = new InviteStore(60000, now);
  for (let i=0; i<2000; i++) store.create('r', {uuid:'a',username:'A'}, String(i));
  runs.push([
    () => {
      const r = new RateLimiter(2, 60000, now);
      for (let i=0; i<11000; i++) assert.ok(r.tryConsume(String(i)));
    },
    () => {
      for (let i=0; i<2000; i++) assert.equal(store.listFor(String(i)).length, 1);
    }
  ]);
}
for (const test of [0,1]) {
  const samples = [[],[]];
  for (let pass=0; pass<=5; pass++) for (const i of [pass%2,1-pass%2]) {
    const start=performance.now();
    runs[i][test]();
    if (pass) samples[i].push(+(performance.now()-start).toFixed(3));
  }
  console.log(['buckets','inboxes'][test], samples, 'medians', samples.map(a => a.toSorted((a,b)=>a-b)[2]));
}
```

</details>

## 留给 Cherry 的决策与未核验项

- 维持现状：玩家 WS 是否也采用慢消费者断开、接收消息上限和配额如何设定、是否引入跨请求缓存或额外索引，均需真实负载、兼容性和隐私依据。未调整阈值，未改变房间、官方频道或音乐权益策略。
- 兼容范围为现有客户端、插件和服务端的线协议、配置与持久化格式，不承诺仓外对内部类的源码/二进制兼容。例：移除了仓内无调用的 `YuiSyncConfig.file()`、`SyncConnection.timeSource()`，`SocialApi.friends()` 现在提供只读快照，`RoomController.refillQueue` 和 `PersonalFmController.RoomOps.addTracks` 的漫游目标由 ID 改为起点快照。若计划把核心作为第三方 SDK 发布，需先确认受支持的 API 清单。
- 未验证真实 Mojang/网易云、生产或私服端点、持久运行与公网压测、真实声卡、游戏内切服界面及 Paper/Folia 实机热重载。切服旧回调丢弃有编译和代码检查，核心社交有回环覆盖，但没有模拟完整 Minecraft 主线程界面。实机验证、外部依赖升级及发布须另行授权。
