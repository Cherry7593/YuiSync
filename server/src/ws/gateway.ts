import type { IncomingMessage, Server } from 'node:http';
import type { Duplex } from 'node:stream';
import { WebSocket, WebSocketServer, type RawData } from 'ws';
import type { SessionStore, SessionUser } from '../auth/sessions.js';
import {
  C2S,
  findForbiddenContent,
  isObject,
  parseEnvelope,
  PROTOCOL_VERSION,
  ProtocolError,
  S2C,
  type Envelope,
  type ErrorCode,
} from '../protocol.js';
import type { RoomManager } from '../room/room-manager.js';
import type { SocialService } from '../social/service.js';
import type { RateLimiter } from '../util/rate-limiter.js';

/** WebSocket 关闭码（应用私有区间 4000-4999）。 */
export const CLOSE_CODES = {
  AUTH_REQUIRED: 4401,
  REPLACED: 4002,
  SHUTDOWN: 1001,
} as const;

/** 其他 WS 通道（如 `/bridge/ws`）的升级处理器。 */
export type UpgradeHandler = (req: IncomingMessage, socket: Duplex, head: Buffer, url: URL) => void;

const MAX_FRAME_BYTES = 64 * 1024;
const REPLY_CACHE_SIZE = 64;

interface Connection {
  ws: WebSocket;
  user: SessionUser | null;
  alive: boolean;
  authTimer: NodeJS.Timeout | undefined;
  /**
   * 本连接最近 reqId → 已发送的响应帧，客户端重发同一 reqId 时幂等重放。
   * 按连接隔离：重连后客户端 reqId 计数器可能重置，跨连接共享会误命中旧响应；
   * 断线后的状态追赶统一走 ROOM_RESUME 快照。
   */
  replies: Map<string, string>;
}

export interface GatewayOptions {
  sessions: SessionStore;
  authTimeoutMs: number;
  heartbeatIntervalMs: number;
  roomCreateLimiter: RateLimiter;
  queueAddLimiter: RateLimiter;
  /** 记录非协议异常（不应发生的内部错误）。 */
  onInternalError?: (err: unknown, op: string) => void;
}

/**
 * `/ws?v=1` 网关：鉴权、帧解析、NTP 对时、按 reqId 幂等去重并把房间操作派发给 RoomManager。
 * 每个用户同时只保留一条活跃连接（新连接顶替旧连接）。
 */
export class WsGateway {
  private readonly wss = new WebSocketServer({ noServer: true, maxPayload: MAX_FRAME_BYTES });
  private readonly conns = new Set<Connection>();
  private readonly byUser = new Map<string, Connection>();
  private rooms: RoomManager | undefined;
  private social: SocialService | undefined;
  private heartbeat: NodeJS.Timeout | undefined;

  constructor(private readonly opts: GatewayOptions) {}

  bindRooms(rooms: RoomManager): void {
    this.rooms = rooms;
  }

  bindSocial(social: SocialService): void {
    this.social = social;
  }

  /** 用户当前是否有已认证的活跃连接。 */
  isOnline = (uuid: string): boolean => this.byUser.has(uuid);

  /** 供 RoomManager 投递 S2C 消息。 */
  sendTo = (uuid: string, op: string, d: unknown): void => {
    const conn = this.byUser.get(uuid);
    if (conn) this.sendRaw(conn, encode(op, d));
  };

  /**
   * 接管 HTTP upgrade：`/ws` 由本网关处理；`extraRoutes` 中的路径（如 `/bridge/ws`）转交对应处理器，
   * 这些连接不进入玩家连接集合；其余路径直接断开。
   */
  attach(server: Server, extraRoutes: ReadonlyMap<string, UpgradeHandler> = new Map()): void {
    server.on('upgrade', (req: IncomingMessage, socket: Duplex, head: Buffer) => {
      let url: URL;
      try {
        url = new URL(req.url ?? '/', 'http://localhost');
      } catch {
        socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
        return;
      }
      const extra = extraRoutes.get(url.pathname);
      if (extra) {
        extra(req, socket, head, url);
        return;
      }
      if (url.pathname !== '/ws') {
        socket.destroy();
        return;
      }
      if (url.searchParams.get('v') !== String(PROTOCOL_VERSION)) {
        socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
        return;
      }
      this.wss.handleUpgrade(req, socket, head, (ws) => this.onConnection(ws));
    });
    this.heartbeat = setInterval(() => {
      for (const conn of this.conns) {
        if (!conn.alive) {
          conn.ws.terminate();
          continue;
        }
        conn.alive = false;
        if (conn.ws.readyState === WebSocket.OPEN) conn.ws.ping();
      }
    }, this.opts.heartbeatIntervalMs);
  }

  get connectionCount(): number {
    return this.conns.size;
  }

  close(): void {
    if (this.heartbeat) clearInterval(this.heartbeat);
    for (const conn of this.conns) {
      if (conn.authTimer) clearTimeout(conn.authTimer);
      conn.ws.close(CLOSE_CODES.SHUTDOWN, 'server shutdown');
      conn.ws.terminate();
    }
    this.conns.clear();
    this.byUser.clear();
    this.wss.close();
  }

  // ---------------------------------------------------------------------------

  private onConnection(ws: WebSocket): void {
    const conn: Connection = { ws, user: null, alive: true, authTimer: undefined, replies: new Map() };
    conn.authTimer = setTimeout(() => {
      if (!conn.user) ws.close(CLOSE_CODES.AUTH_REQUIRED, 'auth timeout');
    }, this.opts.authTimeoutMs);
    this.conns.add(conn);

    ws.on('pong', () => {
      conn.alive = true;
    });
    ws.on('message', (data: RawData, isBinary: boolean) => {
      const receivedAt = Date.now();
      conn.alive = true;
      if (isBinary) {
        this.sendError(conn, 'BAD_FRAME', '仅支持 UTF-8 JSON 文本帧');
        return;
      }
      try {
        this.onMessage(conn, rawToString(data), receivedAt);
      } catch (err) {
        // 最后一道防线：任何意外异常只影响当前连接，不让进程崩溃。
        this.opts.onInternalError?.(err, 'MESSAGE');
        ws.terminate();
      }
    });
    ws.on('close', () => this.onClose(conn));
    ws.on('error', () => ws.terminate());
  }

  private onClose(conn: Connection): void {
    if (conn.authTimer) clearTimeout(conn.authTimer);
    this.conns.delete(conn);
    const user = conn.user;
    if (user && this.byUser.get(user.uuid) === conn) {
      this.byUser.delete(user.uuid);
      try {
        this.rooms?.onDisconnect(user.uuid);
        this.social?.onUserOffline(user.uuid);
      } catch (err) {
        this.opts.onInternalError?.(err, 'DISCONNECT');
      }
    }
  }

  private onMessage(conn: Connection, raw: string, receivedAt: number): void {
    // 关闭握手中的连接（含被新连接顶替的旧连接）不再处理任何在途帧。
    if (conn.ws.readyState !== WebSocket.OPEN) return;
    if (conn.user && this.byUser.get(conn.user.uuid) !== conn) return;

    let env: Envelope;
    try {
      env = parseEnvelope(raw);
    } catch (err) {
      if (err instanceof ProtocolError) this.sendError(conn, err.code, err.message);
      return;
    }

    if (env.reqId) {
      const cached = conn.replies.get(env.reqId);
      if (cached) {
        this.sendRaw(conn, cached);
        return;
      }
    }

    let reply: string;
    try {
      // 所有操作（含 AUTH / TIME_PING）先整帧扫描禁止内容。
      const forbidden = findForbiddenContent(env.d);
      if (forbidden) {
        throw new ProtocolError('FORBIDDEN_PAYLOAD', `负载包含禁止内容（凭据/音频直链不得上传）: ${forbidden}`);
      }
      if (!conn.user) {
        if (env.op !== C2S.AUTH) {
          this.sendError(conn, 'NOT_AUTHENTICATED', '请先发送 AUTH', env.reqId);
          conn.ws.close(CLOSE_CODES.AUTH_REQUIRED, 'auth required');
          return;
        }
        const ok = this.handleAuth(conn, env);
        if (!ok) return;
        reply = ok;
      } else if (env.op === C2S.TIME_PING) {
        const t0 = isObject(env.d) && typeof env.d.t0 === 'number' ? env.d.t0 : null;
        if (t0 === null) throw new ProtocolError('INVALID_PAYLOAD', 'TIME_PING 需要数值 t0');
        // 对时响应不缓存（重放旧 t1/t2 会污染样本）；t2 尽量贴近实际发送时刻。
        this.sendRaw(conn, encode(S2C.TIME_PONG, { t0, t1: receivedAt, t2: Date.now() }, env.reqId));
        return;
      } else {
        reply = this.dispatch(conn.user, env);
      }
    } catch (err) {
      if (err instanceof ProtocolError) {
        reply = encode(S2C.ERROR, { ...err.details, code: err.code, message: err.message, op: env.op }, env.reqId);
      } else {
        // 内部错误不能冒泡到 ws 事件回调（会使进程崩溃），记录后回 INTERNAL，且不缓存以便重试。
        this.opts.onInternalError?.(err, env.op);
        this.sendRaw(conn, encode(S2C.ERROR, { code: 'INTERNAL', message: '服务器内部错误', op: env.op }, env.reqId));
        if (!conn.user) conn.ws.close(CLOSE_CODES.AUTH_REQUIRED, 'auth error');
        return;
      }
    }
    if (env.reqId) rememberReply(conn.replies, env.reqId, reply);
    this.sendRaw(conn, reply);
  }

  /** 校验令牌并登记连接；成功返回 AUTH_OK 帧，失败已自行回错并关闭（返回 null）。 */
  private handleAuth(conn: Connection, env: Envelope): string | null {
    const token = isObject(env.d) && typeof env.d.token === 'string' ? env.d.token : '';
    const user = this.opts.sessions.verify(token);
    if (!user) {
      this.sendError(conn, 'AUTH_FAILED', '令牌无效或已过期', env.reqId);
      conn.ws.close(CLOSE_CODES.AUTH_REQUIRED, 'auth failed');
      return null;
    }
    if (conn.authTimer) clearTimeout(conn.authTimer);
    conn.authTimer = undefined;
    conn.user = user;

    const previous = this.byUser.get(user.uuid);
    this.byUser.set(user.uuid, conn);
    if (previous && previous !== conn) {
      // 被顶替的旧连接不触发断线宽限（byUser 已指向新连接），其在途帧也会被丢弃。
      previous.ws.close(CLOSE_CODES.REPLACED, 'replaced by new connection');
    }

    // 上线：通知在线好友，并取得在线好友摘要。社交层失败时降级为空列表，握手照常完成
    // （此时连接已登记，若回 INTERNAL 会留下「已登录但没收到 AUTH_OK」的半状态）。
    let friendsOnline: unknown[] = [];
    try {
      friendsOnline = this.social?.onUserOnline(user.uuid) ?? [];
    } catch (err) {
      this.opts.onInternalError?.(err, 'AUTH_PRESENCE');
    }
    return encode(
      S2C.AUTH_OK,
      {
        serverTimeMs: Date.now(),
        user,
        friendsOnline,
        currentRoomId: this.rooms?.roomOf(user.uuid)?.roomId ?? null,
      },
      env.reqId,
    );
  }

  private dispatch(user: SessionUser, env: Envelope): string {
    const rooms = this.rooms;
    const social = this.social;
    if (!rooms || !social) throw new Error('RoomManager / SocialService 未绑定');
    const { d, reqId } = env;
    const ack = (result: unknown) => encode(S2C.ACK, { op: env.op, ...(result as object) }, reqId);
    const snapshot = (s: unknown) => encode(S2C.ROOM_SNAPSHOT, s, reqId);

    switch (env.op) {
      case C2S.ROOM_CREATE:
        if (!this.opts.roomCreateLimiter.tryConsume(user.uuid)) {
          throw new ProtocolError('RATE_LIMITED', '建房过于频繁');
        }
        return snapshot(rooms.createRoom(user, d));
      case C2S.ROOM_JOIN:
        return snapshot(rooms.joinRoom(user, d));
      case C2S.ROOM_RESUME:
        return snapshot(rooms.resumeRoom(user, d));
      case C2S.ROOM_LEAVE:
        return ack(rooms.leaveRoom(user));
      case C2S.ROOM_UPDATE_SETTINGS:
        return ack(rooms.updateSettings(user, d));
      case C2S.QUEUE_ADD:
        if (!this.opts.queueAddLimiter.tryConsume(user.uuid)) {
          throw new ProtocolError('RATE_LIMITED', '点歌过于频繁');
        }
        return ack(rooms.queueAdd(user, d));
      case C2S.QUEUE_ADD_BATCH:
        // 整批只消耗一次点歌配额；批次上限由 maxQueueLength 约束。
        if (!this.opts.queueAddLimiter.tryConsume(user.uuid)) {
          throw new ProtocolError('RATE_LIMITED', '点歌过于频繁');
        }
        return ack(rooms.queueAddBatch(user, d));
      case C2S.QUEUE_REMOVE:
        return ack(rooms.queueRemove(user, d));
      case C2S.QUEUE_PIN:
        return ack(rooms.queuePin(user, d));
      case C2S.PLAYBACK_PLAY:
        return ack(rooms.play(user, d));
      case C2S.PLAYBACK_PAUSE:
        return ack(rooms.pause(user, d));
      case C2S.PLAYBACK_SEEK:
        return ack(rooms.seek(user, d));
      case C2S.PLAYBACK_SKIP:
        return ack(rooms.skip(user, d));
      case C2S.PLAYBACK_VOTE_SKIP:
        return ack(rooms.voteSkip(user, d));
      case C2S.PLAYBACK_SET_LOOP:
        return ack(rooms.setLoop(user, d));
      case C2S.MEMBER_HEALTH_REPORT:
        return ack(rooms.reportHealth(user, d));
      // ---- 社交 ----
      case C2S.FRIEND_LIST:
        return encode(S2C.FRIEND_LIST, social.friendList(user), reqId);
      case C2S.LOBBY_SNAPSHOT:
        return encode(S2C.LOBBY_SNAPSHOT, social.lobby(user.uuid), reqId);
      case C2S.FRIEND_REQUEST_SEND:
        return ack(social.sendFriendRequest(user, d));
      case C2S.FRIEND_REQUEST_ACCEPT:
        return ack(social.acceptFriendRequest(user, d));
      case C2S.FRIEND_REQUEST_REJECT:
        return ack(social.rejectFriendRequest(user, d));
      case C2S.FRIEND_REMOVE:
        return ack(social.removeFriend(user, d));
      case C2S.USER_BLOCK:
        return ack(social.block(user, d));
      case C2S.USER_UNBLOCK:
        return ack(social.unblock(user, d));
      case C2S.PRIVACY_UPDATE:
        return ack(social.updatePrivacy(user, d));
      case C2S.ROOM_INVITE_SEND:
        return ack(social.sendInvite(user, d));
      case C2S.AUTH:
        throw new ProtocolError('BAD_FRAME', '已认证，无需重复 AUTH（重试请复用首次 reqId）');
      default:
        throw new ProtocolError('UNKNOWN_OP', `未知操作: ${env.op}`);
    }
  }

  private sendError(conn: Connection, code: ErrorCode, message: string, reqId?: string): void {
    this.sendRaw(conn, encode(S2C.ERROR, { code, message }, reqId));
  }

  private sendRaw(conn: Connection, frame: string): void {
    if (conn.ws.readyState === WebSocket.OPEN) conn.ws.send(frame);
  }
}

function rememberReply(cache: Map<string, string>, reqId: string, frame: string): void {
  cache.set(reqId, frame);
  if (cache.size > REPLY_CACHE_SIZE) {
    const oldest = cache.keys().next().value;
    if (oldest !== undefined) cache.delete(oldest);
  }
}

function encode(op: string, d: unknown, reqId?: string): string {
  const env: Envelope = { v: PROTOCOL_VERSION, op, ts: Date.now(), d };
  if (reqId !== undefined) env.reqId = reqId;
  return JSON.stringify(env);
}

function rawToString(data: RawData): string {
  if (Array.isArray(data)) return Buffer.concat(data).toString('utf8');
  if (data instanceof ArrayBuffer) return Buffer.from(data).toString('utf8');
  return data.toString('utf8');
}
