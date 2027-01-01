/**
 * YuiSync 同步协议 v1：信封、操作码、共享数据模型与输入校验。
 * 与 docs/PROTOCOL.md、docs/ARCHITECTURE.md §4.2 保持一致。
 */

export const PROTOCOL_VERSION = 1;

export interface Envelope<D = unknown> {
  v: number;
  op: string;
  reqId?: string;
  ts: number;
  d: D;
}

export const C2S = {
  AUTH: 'AUTH',
  TIME_PING: 'TIME_PING',
  ROOM_CREATE: 'ROOM_CREATE',
  ROOM_JOIN: 'ROOM_JOIN',
  ROOM_LEAVE: 'ROOM_LEAVE',
  ROOM_RESUME: 'ROOM_RESUME',
  ROOM_UPDATE_SETTINGS: 'ROOM_UPDATE_SETTINGS',
  QUEUE_ADD: 'QUEUE_ADD',
  QUEUE_ADD_BATCH: 'QUEUE_ADD_BATCH',
  QUEUE_REMOVE: 'QUEUE_REMOVE',
  /** 把待播歌曲移到队首（下一首播放）。 */
  QUEUE_PIN: 'QUEUE_PIN',
  PLAYBACK_PLAY: 'PLAYBACK_PLAY',
  PLAYBACK_PAUSE: 'PLAYBACK_PAUSE',
  PLAYBACK_SEEK: 'PLAYBACK_SEEK',
  PLAYBACK_SKIP: 'PLAYBACK_SKIP',
  /** 成员投票切当前曲目（公共频道 / 公开房秩序）。 */
  PLAYBACK_VOTE_SKIP: 'PLAYBACK_VOTE_SKIP',
  /** 开关当前曲目的单曲循环。 */
  PLAYBACK_SET_LOOP: 'PLAYBACK_SET_LOOP',
  MEMBER_HEALTH_REPORT: 'MEMBER_HEALTH_REPORT',
  /** 同房限时共享音源（仅 `YUISYNC_ALLOW_STREAM_SHARE=true`）：无权限成员请求 / 被询问的成员上报。 */
  STREAM_SHARE_REQUEST: 'STREAM_SHARE_REQUEST',
  STREAM_SHARE_OFFER: 'STREAM_SHARE_OFFER',
  // ---- 阶段四：社交 ----
  FRIEND_LIST: 'FRIEND_LIST',
  FRIEND_REQUEST_SEND: 'FRIEND_REQUEST_SEND',
  FRIEND_REQUEST_ACCEPT: 'FRIEND_REQUEST_ACCEPT',
  FRIEND_REQUEST_REJECT: 'FRIEND_REQUEST_REJECT',
  FRIEND_REMOVE: 'FRIEND_REMOVE',
  USER_BLOCK: 'USER_BLOCK',
  USER_UNBLOCK: 'USER_UNBLOCK',
  PRIVACY_UPDATE: 'PRIVACY_UPDATE',
  ROOM_INVITE_SEND: 'ROOM_INVITE_SEND',
  LOBBY_SNAPSHOT: 'LOBBY_SNAPSHOT',
} as const;

export const S2C = {
  AUTH_OK: 'AUTH_OK',
  TIME_PONG: 'TIME_PONG',
  ACK: 'ACK',
  ERROR: 'ERROR',
  ROOM_SNAPSHOT: 'ROOM_SNAPSHOT',
  ROOM_MEMBER_JOIN: 'ROOM_MEMBER_JOIN',
  ROOM_MEMBER_LEAVE: 'ROOM_MEMBER_LEAVE',
  ROOM_MEMBER_UPDATE: 'ROOM_MEMBER_UPDATE',
  ROOM_HOST_CHANGED: 'ROOM_HOST_CHANGED',
  ROOM_SETTINGS_UPDATED: 'ROOM_SETTINGS_UPDATED',
  ROOM_TIMELINE_UPDATE: 'ROOM_TIMELINE_UPDATE',
  ROOM_QUEUE_UPDATE: 'ROOM_QUEUE_UPDATE',
  /** 投票切歌状态变化：`{ roomId, voteSkip: VoteSkipState | null }`。 */
  ROOM_VOTE_SKIP_UPDATE: 'ROOM_VOTE_SKIP_UPDATE',
  /** 询问一名正常播放的成员：`{ roomId, itemId, refresh }`。 */
  STREAM_SHARE_NEEDED: 'STREAM_SHARE_NEEDED',
  /** 只发给请求者：`{ roomId, itemId, shareId, streamUrl, expiresInMs }`。 */
  STREAM_SHARE_GRANT: 'STREAM_SHARE_GRANT',
  /** 提供者已离房：`{ roomId, itemId, shareId }`。 */
  STREAM_SHARE_REVOKED: 'STREAM_SHARE_REVOKED',
  // ---- 阶段四：社交 ----
  FRIEND_LIST: 'FRIEND_LIST',
  FRIEND_REQUEST_RECEIVED: 'FRIEND_REQUEST_RECEIVED',
  FRIEND_UPDATED: 'FRIEND_UPDATED',
  FRIEND_REMOVED: 'FRIEND_REMOVED',
  FRIEND_PRESENCE_UPDATE: 'FRIEND_PRESENCE_UPDATE',
  INVITE_RECEIVED: 'INVITE_RECEIVED',
  LOBBY_SNAPSHOT: 'LOBBY_SNAPSHOT',
} as const;

export type ErrorCode =
  | 'BAD_FRAME'
  | 'UNSUPPORTED_VERSION'
  | 'UNKNOWN_OP'
  | 'NOT_AUTHENTICATED'
  | 'AUTH_FAILED'
  | 'INVALID_PAYLOAD'
  | 'FORBIDDEN_PAYLOAD'
  | 'RATE_LIMITED'
  | 'NOT_IN_ROOM'
  | 'ROOM_NOT_FOUND'
  | 'ROOM_FULL'
  | 'NOT_MEMBER'
  | 'PERMISSION_DENIED'
  | 'QUEUE_FULL'
  | 'MEMBER_QUEUE_LIMIT'
  | 'ITEM_NOT_FOUND'
  | 'NOTHING_TO_PLAY'
  | 'STALE_STATE'
  | 'INTERNAL'
  | 'USER_NOT_FOUND'
  | 'INVALID_TARGET'
  | 'ALREADY_FRIENDS'
  | 'NOT_FRIENDS'
  | 'REQUEST_EXISTS'
  | 'REQUEST_NOT_FOUND'
  | 'REQUEST_NOT_ALLOWED'
  | 'BLOCKED'
  | 'FORBIDDEN_ROOM'
  | 'ALREADY_IN_ROOM';

export class ProtocolError extends Error {
  constructor(
    readonly code: ErrorCode,
    message: string,
    /** 附加到 ERROR 负载的结构化细节（如 `limit`），不得覆盖 code / message / op。 */
    readonly details?: Record<string, unknown>,
  ) {
    super(message);
    this.name = 'ProtocolError';
  }
}

// ---------- 共享数据模型 ----------

export type RoomVisibility = 'PRIVATE' | 'FRIENDS' | 'PUBLIC';
export type PlaybackStatus = 'STOPPED' | 'PLAYING' | 'PAUSED';
export type PlaybackHealth = 'READY' | 'BUFFERING' | 'UNAVAILABLE_VIP' | 'UNAVAILABLE_COPYRIGHT' | 'ERROR';
export type MemberPresence = 'ONLINE' | 'RECONNECTING';

export interface RoomPermissions {
  membersCanAddQueue: boolean;
  membersCanControl: boolean;
}

export interface TrackRef {
  source: 'netease' | 'test';
  trackId: string;
  title: string;
  artists: string[];
  durationMs: number;
  coverUrl?: string;
}

/** 公开房间列表和桥接共用显式白名单，不透传封面或后续新增的 TrackRef 字段。 */
export type PublicTrack = Pick<TrackRef, 'source' | 'trackId' | 'title' | 'artists' | 'durationMs'>;

export function trackView(track?: TrackRef | null): PublicTrack | null {
  if (!track) return null;
  const { source, trackId, title, artists, durationMs } = track;
  return { source, trackId, title, artists: [...artists], durationMs };
}

export interface QueueItem {
  itemId: string;
  track: TrackRef;
  addedByUuid: string;
  addedByName: string;
  addedAtMs: number;
  /** 官方频道空闲兜底歌单自动播放的曲目（`addedByUuid` 为 `system:idle`）。 */
  isIdle?: boolean;
}

/** 当前曲目的投票切歌进度。 */
export interface VoteSkipState {
  itemId: string;
  voters: string[];
  required: number;
  expiresAtMs: number;
}

export interface PlaybackTimeline {
  stateVersion: number;
  status: PlaybackStatus;
  currentItem: QueueItem | null;
  anchorServerTimeMs: number;
  anchorPositionMs: number;
  /** 当前曲目自然播完后重播；只对 `currentItem` 有效，换歌或停播即为 false。 */
  singleLoop?: boolean;
}

export interface RoomMemberView {
  uuid: string;
  username: string;
  isHost: boolean;
  playbackHealth: PlaybackHealth;
  presence: MemberPresence;
  joinedAtMs: number;
  /** 官方频道管理员（`YUISYNC_ADMIN_UUIDS`）。 */
  isAdmin?: boolean;
  /** 正通过同房成员共享音源播放当前曲目；仅为真时出现。 */
  sharedStream?: boolean;
}

export interface RoomSnapshot {
  roomId: string;
  roomCode: string;
  name: string;
  visibility: RoomVisibility;
  permissions: RoomPermissions;
  hostUuid: string;
  members: RoomMemberView[];
  queue: QueueItem[];
  queueVersion: number;
  timeline: PlaybackTimeline;
  serverTimeMs: number;
  /** 服务器常驻官方频道。 */
  isOfficial?: boolean;
  /** 非豁免成员同时可排队的待播条数上限；0 / 省略表示不限。 */
  maxQueuePerMember?: number;
  voteSkip?: VoteSkipState | null;
  /** 本房间当前是否支持共享音源；服务端未开启该功能时不下发。 */
  streamShare?: boolean;
}

// ---------- 校验 ----------

const HEALTH_VALUES: readonly PlaybackHealth[] = [
  'READY',
  'BUFFERING',
  'UNAVAILABLE_VIP',
  'UNAVAILABLE_COPYRIGHT',
  'ERROR',
];
const TRACK_ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const MAX_DURATION_MS = 6 * 3600_000;
const IMAGE_PATH_RE = /\.(jpe?g|png|webp|gif)$/i;

/** 禁止出现在任何 C2S 负载中的字段名（小写比较）——凭据与音频直链一律拒收。 */
const FORBIDDEN_KEYS = new Set([
  'cookie',
  'cookies',
  'music_u',
  '__csrf',
  'url',
  'streamurl',
  'audiourl',
  'mediaurl',
  'playurl',
  'cdnurl',
  'src',
]);
const FORBIDDEN_VALUE_RE = /MUSIC_U\s*=|https?:\/\/[^\s"'<>]*\.(mp3|flac|m4a|aac|ogg|wav|ape|opus)(?![a-z0-9])/i;
/** 展示文本（房间名、歌名、歌手）中一律不允许出现 URL，避免把直链藏进元数据广播。 */
const URL_IN_TEXT_RE = /[a-z][a-z0-9+.-]*:\/\/|www\./i;

/**
 * 递归扫描负载，发现凭据或音频直链返回描述字符串，否则返回 null。
 * 服务端绝不接收、存储或转发网易云 Cookie；音频直链默认同样拒收，唯一例外是显式开启共享后的
 * `STREAM_SHARE_OFFER`，它不走这里而由 room/stream-share.ts 做更严格的字段级校验（ADR-002）。
 */
export function findForbiddenContent(value: unknown, path = 'd', depth = 0): string | null {
  if (depth > 8) return `${path}: 嵌套过深`;
  if (typeof value === 'string') {
    return FORBIDDEN_VALUE_RE.test(value) ? `${path}: 疑似凭据或音频直链` : null;
  }
  if (Array.isArray(value)) {
    for (let i = 0; i < value.length; i++) {
      const hit = findForbiddenContent(value[i], `${path}[${i}]`, depth + 1);
      if (hit) return hit;
    }
    return null;
  }
  if (value !== null && typeof value === 'object') {
    for (const [k, v] of Object.entries(value)) {
      if (FORBIDDEN_KEYS.has(k.toLowerCase())) return `${path}.${k}: 禁止字段`;
      const hit = findForbiddenContent(v, `${path}.${k}`, depth + 1);
      if (hit) return hit;
    }
  }
  return null;
}

export function parseEnvelope(raw: string): Envelope {
  let msg: unknown;
  try {
    msg = JSON.parse(raw);
  } catch {
    throw new ProtocolError('BAD_FRAME', '帧不是合法 JSON');
  }
  if (!isObject(msg) || typeof msg.op !== 'string' || msg.op.length > 64) {
    throw new ProtocolError('BAD_FRAME', '缺少 op');
  }
  if (msg.v !== PROTOCOL_VERSION) {
    throw new ProtocolError('UNSUPPORTED_VERSION', `仅支持协议版本 ${PROTOCOL_VERSION}`);
  }
  if (msg.reqId !== undefined && (typeof msg.reqId !== 'string' || msg.reqId.length === 0 || msg.reqId.length > 64)) {
    throw new ProtocolError('BAD_FRAME', 'reqId 不合法');
  }
  const env: Envelope = {
    v: PROTOCOL_VERSION,
    op: msg.op,
    ts: typeof msg.ts === 'number' ? msg.ts : 0,
    d: msg.d ?? {},
  };
  if (typeof msg.reqId === 'string') env.reqId = msg.reqId;
  return env;
}

export function isObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

function cleanText(v: unknown, field: string, maxLen: number, allowEmpty = false): string {
  if (typeof v !== 'string') throw new ProtocolError('INVALID_PAYLOAD', `${field} 必须是字符串`);
  // 去掉控制字符并压缩首尾空白。
  const s = v.replace(/[\u0000-\u001f\u007f]/g, '').trim();
  if ((!allowEmpty && s.length === 0) || s.length > maxLen) {
    throw new ProtocolError('INVALID_PAYLOAD', `${field} 长度不合法`);
  }
  // 在规范化之后检查，防止用控制字符拆开 URL 绕过整帧扫描。
  if (URL_IN_TEXT_RE.test(s) || FORBIDDEN_VALUE_RE.test(s)) {
    throw new ProtocolError('FORBIDDEN_PAYLOAD', `${field} 不允许包含链接或凭据`);
  }
  return s;
}

/** 白名单重建 TrackRef：未知字段一律丢弃，coverUrl 仅允许 https 图片地址。 */
export function validateTrack(v: unknown): TrackRef {
  if (!isObject(v)) throw new ProtocolError('INVALID_PAYLOAD', 'track 必须是对象');
  if (v.source !== 'netease' && v.source !== 'test') {
    throw new ProtocolError('INVALID_PAYLOAD', 'track.source 仅支持 netease / test');
  }
  if (typeof v.trackId !== 'string' || !TRACK_ID_RE.test(v.trackId)) {
    throw new ProtocolError('INVALID_PAYLOAD', 'track.trackId 不合法');
  }
  if (
    typeof v.durationMs !== 'number' ||
    !Number.isInteger(v.durationMs) ||
    v.durationMs <= 0 ||
    v.durationMs > MAX_DURATION_MS
  ) {
    throw new ProtocolError('INVALID_PAYLOAD', 'track.durationMs 不合法');
  }
  if (!Array.isArray(v.artists) || v.artists.length > 10) {
    throw new ProtocolError('INVALID_PAYLOAD', 'track.artists 不合法');
  }
  const track: TrackRef = {
    source: v.source,
    trackId: v.trackId,
    title: cleanText(v.title, 'track.title', 200),
    artists: v.artists.map((a, i) => cleanText(a, `track.artists[${i}]`, 100)),
    durationMs: v.durationMs,
  };
  if (v.coverUrl !== undefined) {
    track.coverUrl = validateCoverUrl(v.coverUrl);
  }
  return track;
}

function validateCoverUrl(v: unknown): string {
  if (typeof v !== 'string' || v.length > 512) {
    throw new ProtocolError('INVALID_PAYLOAD', 'track.coverUrl 不合法');
  }
  let u: URL;
  try {
    u = new URL(v);
  } catch {
    throw new ProtocolError('INVALID_PAYLOAD', 'track.coverUrl 不合法');
  }
  if (u.protocol !== 'https:' || !IMAGE_PATH_RE.test(u.pathname) || u.username || u.password) {
    throw new ProtocolError('FORBIDDEN_PAYLOAD', 'track.coverUrl 只允许 https 图片地址');
  }
  return u.toString();
}

export function validateRoomName(v: unknown, blockedWords: readonly string[]): string {
  const name = cleanText(v, 'name', 32);
  const lower = name.toLowerCase();
  if (blockedWords.some((w) => lower.includes(w))) {
    throw new ProtocolError('INVALID_PAYLOAD', '房间名包含不允许的词');
  }
  return name;
}

export function validateVisibility(v: unknown): RoomVisibility {
  if (v === 'FRIENDS' || v === 'PUBLIC') return v;
  throw new ProtocolError('INVALID_PAYLOAD', '在线房间可见性仅支持 FRIENDS / PUBLIC');
}

export function validatePermissionsPatch(v: unknown): Partial<RoomPermissions> {
  if (!isObject(v)) throw new ProtocolError('INVALID_PAYLOAD', 'permissions 必须是对象');
  const out: Partial<RoomPermissions> = {};
  for (const key of ['membersCanAddQueue', 'membersCanControl'] as const) {
    if (v[key] === undefined) continue;
    if (typeof v[key] !== 'boolean') throw new ProtocolError('INVALID_PAYLOAD', `permissions.${key} 必须是布尔值`);
    out[key] = v[key];
  }
  return out;
}

export function validateHealth(v: unknown): PlaybackHealth {
  if (typeof v === 'string' && (HEALTH_VALUES as readonly string[]).includes(v)) return v as PlaybackHealth;
  throw new ProtocolError('INVALID_PAYLOAD', 'health 不合法');
}

export function validatePositionMs(v: unknown): number {
  if (typeof v !== 'number' || !Number.isFinite(v) || v < 0) {
    throw new ProtocolError('INVALID_PAYLOAD', 'positionMs 不合法');
  }
  return Math.floor(v);
}

/** Minecraft Java 版用户名规则。 */
export const USERNAME_RE = /^[A-Za-z0-9_]{1,16}$/;
const UUID_RE = /^[0-9a-f]{32}$/;

/** 解析目标用户：`targetUuid`（32 位无连字符小写 hex）或 `username` 二选一。 */
export function validateTarget(d: unknown): { uuid: string } | { username: string } {
  const p = isObject(d) ? d : {};
  if (typeof p.targetUuid === 'string') {
    const uuid = p.targetUuid.replace(/-/g, '').toLowerCase();
    if (!UUID_RE.test(uuid)) throw new ProtocolError('INVALID_PAYLOAD', 'targetUuid 不合法');
    return { uuid };
  }
  if (typeof p.username === 'string') {
    if (!USERNAME_RE.test(p.username)) throw new ProtocolError('INVALID_PAYLOAD', 'username 不合法');
    return { username: p.username };
  }
  throw new ProtocolError('INVALID_PAYLOAD', '需要 targetUuid 或 username');
}

export function optionalBoolean(v: unknown, field: string): boolean | undefined {
  if (v === undefined) return undefined;
  if (typeof v !== 'boolean') throw new ProtocolError('INVALID_PAYLOAD', `${field} 必须是布尔值`);
  return v;
}

export function optionalString(v: unknown, field: string, maxLen = 64): string | undefined {
  if (v === undefined || v === null) return undefined;
  if (typeof v !== 'string' || v.length === 0 || v.length > maxLen) {
    throw new ProtocolError('INVALID_PAYLOAD', `${field} 不合法`);
  }
  return v;
}
