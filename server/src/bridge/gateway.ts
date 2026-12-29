import type { IncomingMessage } from 'node:http';
import type { Duplex } from 'node:stream';
import { type WebSocket, WebSocketServer } from 'ws';
import { AUTH_REQUIRED, encode, rejectUpgrade, SocketGroup, type Peer } from '../ws/transport.js';
import {
  findForbiddenContent,
  isObject,
  PROTOCOL_VERSION,
  type Envelope,
} from '../protocol.js';
import type { RoomChangeObserver, RoomManager } from '../room/room-manager.js';
import type { Room } from '../room/room.js';
import { bearerToken, upgradeIp, type BridgeAuth } from './auth.js';
import { bridgeStatus, channelTrackEvent, listeningView, type PlayerListeningView } from './views.js';

export const BRIDGE_WS_PATH = '/bridge/ws';

/** 桥接 WS 操作码（信封与玩家通道一致：`{ v: 1, op, reqId?, ts, d }`）。 */
export const BRIDGE_OP = {
  /** C2S：未带 Authorization 头时，建连后首帧 `{ token }`。 */
  AUTH: 'BRIDGE_AUTH',
  /** C2S 请求重新拉取 / S2C 全量快照（结构同 `GET /api/v1/bridge/status`）。 */
  SNAPSHOT: 'BRIDGE_SNAPSHOT',
  /** S2C：官方频道视图变化（曲目 / 状态 / 人数 / 待播数 / 名称）。 */
  CHANNEL_TRACK: 'BRIDGE_CHANNEL_TRACK',
  /** S2C：`{ updates: Array<{ uuid, listening: PlayerListeningView | null }> }`。 */
  PLAYER_LISTENING: 'BRIDGE_PLAYER_LISTENING',
} as const;

const MAX_FRAME_BYTES = 16 * 1024;

interface BridgeConn extends Peer {
  ip: string;
  authed: boolean;
}

export interface BridgeGatewayOptions {
  auth: BridgeAuth;
  rooms: RoomManager;
  authTimeoutMs: number;
  heartbeatIntervalMs: number;
  trustProxy: boolean;
  onInternalError?: (err: unknown, op: string) => void;
}

/**
 * `/bridge/ws?v=1`：MC 服务端插件的只读事件通道，独立于玩家 `/ws`（不占玩家连接、不触发顶号）。
 *
 * 增量推送基于「上次已推送视图」缓存做去重：RoomManager 只通知可能变化的房间 / 用户，
 * 同一同步调用链内的多次变化在微任务里合并成一次推送（例如切房时不会先推 null 再推新房间）。
 * 没有已认证连接时不维护缓存；每次有连接完成认证都从实时状态重建缓存并下发快照。
 */
export class BridgeGateway implements RoomChangeObserver {
  private readonly wss = new WebSocketServer({ noServer: true, maxPayload: MAX_FRAME_BYTES });
  private readonly sockets: SocketGroup<BridgeConn>;
  private closed = false;

  private lastChannel: string | null = null;
  private readonly lastListening = new Map<string, string>();
  private channelDirty = false;
  private readonly dirtyUuids = new Set<string>();
  private flushScheduled = false;

  constructor(private readonly opts: BridgeGatewayOptions) {
    // 桥接慢消费者断开后通过重连快照恢复。
    this.sockets = new SocketGroup(opts, 4 * 1024 * 1024);
  }

  /** 已建立（含未认证）的桥接连接数。 */
  get connectionCount(): number {
    return this.sockets.clients.size;
  }

  /** 由玩家网关的 upgrade 路由转交。 */
  handleUpgrade = (req: IncomingMessage, socket: Duplex, head: Buffer, url: URL): void => {
    if (this.closed || !this.opts.auth.enabled) {
      rejectUpgrade(socket, 503, 'Service Unavailable');
      return;
    }
    if (url.searchParams.get('v') !== String(PROTOCOL_VERSION)) {
      rejectUpgrade(socket, 400, 'Bad Request');
      return;
    }
    const ip = upgradeIp(req.headers, req.socket.remoteAddress, this.opts.trustProxy);
    let preAuthed = false;
    if (req.headers.authorization !== undefined) {
      const result = this.opts.auth.check(bearerToken(req.headers.authorization), ip);
      if (result === 'rate_limited') {
        rejectUpgrade(socket, 429, 'Too Many Requests');
        return;
      }
      if (result !== 'ok') {
        rejectUpgrade(socket, 401, 'Unauthorized', 'WWW-Authenticate: Bearer\r\n');
        return;
      }
      preAuthed = true;
    }
    this.wss.handleUpgrade(req, socket, head, (ws) => this.onConnection(ws, ip, preAuthed));
  };

  // ---------------------------------------------------------------------------
  // RoomChangeObserver

  onRoomChanged(room: Room, uuids: readonly string[]): void {
    if (this.closed || !this.hasAuthed()) return;
    if (room.isOfficial) this.channelDirty = true;
    for (const uuid of uuids) this.dirtyUuids.add(uuid);
    if (!this.flushScheduled && (this.channelDirty || this.dirtyUuids.size > 0)) {
      this.flushScheduled = true;
      queueMicrotask(() => this.flush());
    }
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    this.sockets.close();
    this.resetCache();
    this.wss.close();
  }

  private onConnection(ws: WebSocket, ip: string, preAuthed: boolean): void {
    const conn: BridgeConn = { ws, ip, authed: false, alive: true };
    this.sockets.track(conn, {
      message: (env) => this.onMessage(conn, env),
      badFrame: () => {
        if (!conn.authed) ws.close(AUTH_REQUIRED, 'auth required');
      },
      close: () => {
        if (!this.hasAuthed()) this.resetCache();
      },
      error: (err) => this.opts.onInternalError?.(err, 'BRIDGE_MESSAGE'),
    });
    if (preAuthed) this.markAuthed(conn);
  }

  private onMessage(conn: BridgeConn, env: Envelope): void {
    const forbidden = findForbiddenContent(env.d);
    if (forbidden) {
      this.sockets.sendError(conn, 'FORBIDDEN_PAYLOAD', `负载包含禁止内容: ${forbidden}`, env.reqId);
      if (!conn.authed) conn.ws.close(AUTH_REQUIRED, 'auth required');
      return;
    }

    if (!conn.authed) {
      if (env.op !== BRIDGE_OP.AUTH) {
        this.sockets.sendError(conn, 'NOT_AUTHENTICATED', '请先发送 BRIDGE_AUTH 或携带 Authorization 头', env.reqId);
        conn.ws.close(AUTH_REQUIRED, 'auth required');
        return;
      }
      const token = isObject(env.d) && typeof env.d.token === 'string' ? env.d.token : '';
      const result = this.opts.auth.check(token, conn.ip);
      if (result !== 'ok') {
        if (result === 'rate_limited') this.sockets.sendError(conn, 'RATE_LIMITED', '鉴权失败过多，请稍后再试', env.reqId);
        else this.sockets.sendError(conn, 'AUTH_FAILED', '桥接令牌无效', env.reqId);
        conn.ws.close(AUTH_REQUIRED, 'auth failed');
        return;
      }
      this.markAuthed(conn, env.reqId);
      return;
    }

    switch (env.op) {
      case BRIDGE_OP.SNAPSHOT:
        // 先把挂起的增量推给所有连接，再给请求方全量快照，保证缓存与快照一致。
        this.flush();
        this.sockets.send(conn, encode(BRIDGE_OP.SNAPSHOT, bridgeStatus(this.opts.rooms), env.reqId));
        return;
      case BRIDGE_OP.AUTH:
        this.sockets.sendError(conn, 'BAD_FRAME', '已认证，无需重复 BRIDGE_AUTH', env.reqId);
        return;
      default:
        this.sockets.sendError(conn, 'UNKNOWN_OP', `未知操作: ${env.op}`, env.reqId);
    }
  }

  private markAuthed(conn: BridgeConn, reqId?: string): void {
    this.sockets.authenticated(conn);
    // 先把挂起增量推给已有连接（新连接尚未认证，不会收到），再按实时状态重建缓存。
    this.flush();
    conn.authed = true;
    const status = bridgeStatus(this.opts.rooms);
    this.lastChannel = JSON.stringify(channelTrackEvent(this.opts.rooms));
    this.lastListening.clear();
    for (const p of status.listeningPlayers) this.lastListening.set(p.uuid, JSON.stringify(p));
    this.sockets.send(conn, encode(BRIDGE_OP.SNAPSHOT, status, reqId));
  }

  private flush(): void {
    this.flushScheduled = false;
    if (this.closed || !this.hasAuthed()) {
      this.resetCache();
      return;
    }
    const rooms = this.opts.rooms;
    if (this.channelDirty) {
      this.channelDirty = false;
      if (rooms.officialRoom()) {
        const event = channelTrackEvent(rooms);
        const key = JSON.stringify(event);
        if (key !== this.lastChannel) {
          this.lastChannel = key;
          this.broadcast(encode(BRIDGE_OP.CHANNEL_TRACK, event));
        }
      }
    }
    if (this.dirtyUuids.size === 0) return;
    const updates: Array<{ uuid: string; listening: PlayerListeningView | null }> = [];
    for (const uuid of this.dirtyUuids) {
      const view = listeningView(rooms, uuid);
      const key = view ? JSON.stringify(view) : null;
      if (key === (this.lastListening.get(uuid) ?? null)) continue;
      if (key) this.lastListening.set(uuid, key);
      else this.lastListening.delete(uuid);
      updates.push({ uuid, listening: view });
    }
    this.dirtyUuids.clear();
    if (updates.length > 0) this.broadcast(encode(BRIDGE_OP.PLAYER_LISTENING, { updates }));
  }

  private resetCache(): void {
    this.lastChannel = null;
    this.lastListening.clear();
    this.channelDirty = false;
    this.dirtyUuids.clear();
  }

  private hasAuthed(): boolean {
    for (const c of this.sockets.clients) if (c.authed) return true;
    return false;
  }

  private broadcast(frame: string): void {
    for (const conn of this.sockets.clients) if (conn.authed) this.sockets.send(conn, frame);
  }
}
