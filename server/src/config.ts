import { validateRoomName } from './protocol.js';

/**
 * 服务端运行配置：全部来自环境变量，测试可直接构造对象覆盖。
 */
export interface ServerConfig {
  host: string;
  port: number;
  logLevel: string;
  /** 部署在反向代理之后时开启，以 X-Forwarded-For 识别客户端 IP。默认 false。 */
  trustProxy: boolean;
  /** SQLite 文件路径；":memory:" 表示内存库（测试用）。 */
  dbPath: string;
  /** 显式开启后跳过 Mojang hasJoined，按用户名生成确定性 dev UUID。默认 false。 */
  devAuth: boolean;
  mojang: {
    /** hasJoined 基础 URL，可指向自建反代。 */
    sessionUrl: string;
    timeoutMs: number;
    /** 网络错误 / 5xx / 429 时的额外重试次数。 */
    retries: number;
  };
  challengeTtlMs: number;
  tokenTtlMs: number;
  /** WS 连接建立后必须在该时间内完成 AUTH。 */
  authTimeoutMs: number;
  /** WS 心跳间隔；超过一个间隔未收到 pong 视为断线。 */
  heartbeatIntervalMs: number;
  /** 成员断线后保留占位的宽限期。 */
  reconnectGraceMs: number;
  /** 房间无成员后回收前的宽限期。 */
  emptyRoomGraceMs: number;
  maxRoomMembers: number;
  maxQueueLength: number;
  /** 房间邀请有效期。 */
  inviteTtlMs: number;
  /** 公开房间名基础敏感词（小写匹配）。 */
  blockedWords: string[];
  /** 常驻官方频道（服务器公共电台）。 */
  channel: ChannelConfig;
  /** 普通 PUBLIC 房非房主成员同时可排队的待播条数；0 表示不限。 */
  publicMaxQueuePerMember: number;
  /** 投票切歌通过比例（在线人数 × ratio 向上取整，至少 1 票），合法区间 0.1–1.0。 */
  voteSkipRatio: number;
  /** 投票窗口：首票后超过该时长未达标则清零。 */
  voteSkipWindowMs: number;
  /**
   * MC 服务端插件桥接令牌（`YUISYNC_BRIDGE_TOKEN`）。空字符串表示桥接关闭：
   * `/api/v1/bridge/*` 回 503、`/bridge/ws` 拒绝升级。
   */
  bridgeToken: string;
  /** 非公开房内共享当前曲目的限时音频直链（`YUISYNC_ALLOW_STREAM_SHARE`）。默认 false，见 ADR-002。 */
  allowStreamShare: boolean;
  rateLimit: {
    /** 每 IP 每分钟认证请求数（challenge + verify）。 */
    authPerMinute: number;
    /** 每用户每分钟建房次数。 */
    roomCreatePerMinute: number;
    /** 每用户每分钟点歌次数。 */
    queueAddPerMinute: number;
    /** 每用户每分钟好友申请次数。 */
    friendRequestPerMinute: number;
    /** 每用户每分钟房间邀请次数。 */
    inviteSendPerMinute: number;
  };
}

export interface ChannelConfig {
  /** 默认 false；开启后启动即注册常驻官方频道。 */
  enabled: boolean;
  roomId: string;
  /** 大写 4–12 位字母数字。 */
  roomCode: string;
  name: string;
  maxMembers: number;
  /** 非管理员同时可排队的待播条数；0 表示不限。 */
  maxQueuePerMember: number;
  /** 空闲兜底歌单 JSON 路径（YuiSync 原生或旧 mpsync-idle.json 格式）；未设置不启用。 */
  idlePlaylistPath?: string;
  /** 覆盖歌单文件里的 shuffle；未设置时按文件决定（默认 false）。 */
  idleShuffle?: boolean;
  /** 兜底曲目的「点歌人」展示名。 */
  idleRequesterName: string;
  /** 官方频道管理员（32 位无连字符小写 UUID，与会话内 UUID 同口径）。 */
  adminUuids: string[];
}

const CHANNEL_CODE_RE = /^[A-Z0-9]{4,12}$/;
const CHANNEL_ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const UUID_RE = /^[0-9a-f]{32}$/;

/** 规范化 Minecraft UUID：去连字符、转小写；非法返回 null。 */
export function normalizeUuid(raw: string): string | null {
  const uuid = raw.trim().replace(/-/g, '').toLowerCase();
  return UUID_RE.test(uuid) ? uuid : null;
}

function envFloat(value: string | undefined, fallback: number, min: number, max: number): number {
  if (value === undefined || value.trim() === '') return fallback;
  const n = Number(value.trim());
  if (!Number.isFinite(n) || n < min || n > max) {
    throw new Error(`无效的数值环境变量值: ${value}（合法区间 ${min}–${max}）`);
  }
  return n;
}

function envOptionalBool(value: string | undefined): boolean | undefined {
  if (value === undefined || value.trim() === '') return undefined;
  return envBool(value, false);
}

// 配置的频道名与点歌人也会出现在公开广播中，和玩家输入走相同的展示文本白名单。
function displayName(raw: string | undefined, fallback: string): string {
  return validateRoomName(raw?.trim() || fallback, []);
}

function loadChannelConfig(env: NodeJS.ProcessEnv): ChannelConfig {
  const roomId = (env.YUISYNC_CHANNEL_ID ?? '').trim() || 'server-channel';
  if (!CHANNEL_ID_RE.test(roomId)) throw new Error(`无效的 YUISYNC_CHANNEL_ID: ${roomId}`);
  const roomCode = ((env.YUISYNC_CHANNEL_CODE ?? '').trim() || 'SERVER').toUpperCase();
  if (!CHANNEL_CODE_RE.test(roomCode)) {
    throw new Error(`无效的 YUISYNC_CHANNEL_CODE: ${roomCode}（需 4–12 位字母数字）`);
  }
  const name = displayName(env.YUISYNC_CHANNEL_NAME, '服务器频道');
  const idleRequesterName = displayName(env.YUISYNC_CHANNEL_IDLE_REQUESTER, '服务器歌单');
  const adminUuids: string[] = [];
  for (const raw of (env.YUISYNC_ADMIN_UUIDS ?? '').split(',')) {
    if (raw.trim() === '') continue;
    const uuid = normalizeUuid(raw);
    if (!uuid) throw new Error(`无效的 YUISYNC_ADMIN_UUIDS 条目: ${raw.trim()}`);
    if (!adminUuids.includes(uuid)) adminUuids.push(uuid);
  }
  const channel: ChannelConfig = {
    enabled: envBool(env.YUISYNC_CHANNEL_ENABLED, false),
    roomId,
    roomCode,
    name,
    maxMembers: envInt(env.YUISYNC_CHANNEL_MAX_MEMBERS, 200, 1),
    maxQueuePerMember: envInt(env.YUISYNC_CHANNEL_MAX_QUEUE_PER_MEMBER, 3, 0),
    idleRequesterName,
    adminUuids,
  };
  const idlePath = (env.YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH ?? '').trim();
  if (idlePath) channel.idlePlaylistPath = idlePath;
  const idleShuffle = envOptionalBool(env.YUISYNC_CHANNEL_IDLE_SHUFFLE);
  if (idleShuffle !== undefined) channel.idleShuffle = idleShuffle;
  return channel;
}

function loadBridgeToken(env: NodeJS.ProcessEnv): string {
  const token = (env.YUISYNC_BRIDGE_TOKEN ?? '').trim();
  if (token.length > 256) throw new Error('YUISYNC_BRIDGE_TOKEN 不能超过 256 个字符');
  if (/[\s\u0000-\u001f\u007f]/.test(token)) throw new Error('YUISYNC_BRIDGE_TOKEN 不能包含空白或控制字符');
  return token;
}

function envBool(value: string | undefined, fallback: boolean): boolean {
  if (value === undefined || value.trim() === '') return fallback;
  return ['1', 'true', 'yes', 'on'].includes(value.trim().toLowerCase());
}

function envInt(value: string | undefined, fallback: number, min = 0): number {
  if (value === undefined || value.trim() === '') return fallback;
  const n = Number.parseInt(value, 10);
  if (!Number.isFinite(n) || n < min) {
    throw new Error(`无效的整数环境变量值: ${value}`);
  }
  return n;
}

export function loadConfig(env: NodeJS.ProcessEnv = process.env): ServerConfig {
  const devAuth = envBool(env.YUISYNC_DEV_AUTH, false);
  return {
    // dev-auth 未显式指定 HOST 时只绑定回环，避免局域网内被冒充身份。
    host: env.HOST ?? (devAuth ? '127.0.0.1' : '0.0.0.0'),
    port: envInt(env.PORT, 8787),
    logLevel: env.LOG_LEVEL ?? 'info',
    trustProxy: envBool(env.YUISYNC_TRUST_PROXY, false),
    dbPath: env.YUISYNC_DB_PATH ?? './data/yuisync.db',
    devAuth,
    mojang: {
      sessionUrl:
        env.YUISYNC_MOJANG_SESSION_URL ?? 'https://sessionserver.mojang.com/session/minecraft/hasJoined',
      timeoutMs: envInt(env.YUISYNC_MOJANG_TIMEOUT_MS, 5000, 100),
      retries: envInt(env.YUISYNC_MOJANG_RETRIES, 2),
    },
    challengeTtlMs: envInt(env.YUISYNC_CHALLENGE_TTL_MS, 60_000, 1000),
    tokenTtlMs: envInt(env.YUISYNC_TOKEN_TTL_MS, 24 * 3600_000, 1000),
    authTimeoutMs: envInt(env.YUISYNC_WS_AUTH_TIMEOUT_MS, 10_000, 100),
    heartbeatIntervalMs: envInt(env.YUISYNC_WS_HEARTBEAT_MS, 15_000, 100),
    reconnectGraceMs: envInt(env.YUISYNC_RECONNECT_GRACE_MS, 30_000, 0),
    emptyRoomGraceMs: envInt(env.YUISYNC_EMPTY_ROOM_GRACE_MS, 60_000, 0),
    maxRoomMembers: envInt(env.YUISYNC_MAX_ROOM_MEMBERS, 50, 1),
    maxQueueLength: envInt(env.YUISYNC_MAX_QUEUE, 100, 1),
    inviteTtlMs: envInt(env.YUISYNC_INVITE_TTL_MS, 5 * 60_000, 1000),
    blockedWords: (env.YUISYNC_BLOCKED_WORDS ?? '')
      .split(',')
      .map((w) => w.trim().toLowerCase())
      .filter((w) => w.length > 0),
    channel: loadChannelConfig(env),
    publicMaxQueuePerMember: envInt(env.YUISYNC_PUBLIC_MAX_QUEUE_PER_MEMBER, 5, 0),
    voteSkipRatio: envFloat(env.YUISYNC_VOTE_SKIP_RATIO, 0.5, 0.1, 1.0),
    voteSkipWindowMs: envInt(env.YUISYNC_VOTE_SKIP_WINDOW_MS, 30_000, 3000),
    bridgeToken: loadBridgeToken(env),
    allowStreamShare: envBool(env.YUISYNC_ALLOW_STREAM_SHARE, false),
    rateLimit: {
      authPerMinute: envInt(env.YUISYNC_RL_AUTH_PER_MIN, 30, 1),
      roomCreatePerMinute: envInt(env.YUISYNC_RL_ROOM_CREATE_PER_MIN, 10, 1),
      queueAddPerMinute: envInt(env.YUISYNC_RL_QUEUE_ADD_PER_MIN, 60, 1),
      friendRequestPerMinute: envInt(env.YUISYNC_RL_FRIEND_REQUEST_PER_MIN, 10, 1),
      inviteSendPerMinute: envInt(env.YUISYNC_RL_INVITE_PER_MIN, 20, 1),
    },
  };
}
