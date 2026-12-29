import type { Duplex } from 'node:stream';
import { WebSocket, type RawData } from 'ws';
import { parseEnvelope, ProtocolError, PROTOCOL_VERSION, S2C, type Envelope, type ErrorCode } from '../protocol.js';

export const AUTH_REQUIRED = 4401;

export function rejectUpgrade(socket: Duplex, status: number, text: string, extraHeaders = ''): void {
  socket.end(`HTTP/1.1 ${status} ${text}\r\n${extraHeaders}Connection: close\r\nContent-Length: 0\r\n\r\n`);
}

export function encode(op: string, d: unknown, reqId?: string): string {
  const env: Envelope = { v: PROTOCOL_VERSION, op, ts: Date.now(), d };
  if (reqId !== undefined) env.reqId = reqId;
  return JSON.stringify(env);
}

function decode(data: RawData, binary: boolean): Envelope {
  if (binary) throw new ProtocolError('BAD_FRAME', '仅支持 UTF-8 JSON 文本帧');
  const buf = Array.isArray(data) ? Buffer.concat(data) : data instanceof ArrayBuffer ? Buffer.from(data) : data;
  return parseEnvelope(buf.toString('utf8'));
}

export interface Peer {
  ws: WebSocket;
  alive: boolean;
  authTimer?: NodeJS.Timeout;
}

/** 每个网关独立持有一组连接。这里只管理传输与计时，不存身份、权限或业务状态。 */
export class SocketGroup<C extends Peer> {
  readonly clients = new Set<C>();
  private heartbeat?: NodeJS.Timeout;

  constructor(
    private readonly opts: { heartbeatIntervalMs: number; authTimeoutMs: number },
    private readonly maxBuffered?: number,
  ) {}

  track(conn: C, handlers: {
    message: (env: Envelope, receivedAt: number) => void;
    badFrame?: () => void;
    close: () => void;
    error: (err: unknown) => void;
  }): void {
    const { ws } = conn;
    this.clients.add(conn);
    this.heartbeat ??= setInterval(() => this.beat(), this.opts.heartbeatIntervalMs);
    conn.authTimer = setTimeout(() => ws.close(AUTH_REQUIRED, 'auth timeout'), this.opts.authTimeoutMs);
    ws.on('pong', () => { conn.alive = true; });
    ws.on('message', (data, binary) => {
      if (ws.readyState !== WebSocket.OPEN) return;
      const receivedAt = Date.now();
      conn.alive = true;
      try {
        handlers.message(decode(data, binary), receivedAt);
      } catch (err) {
        if (err instanceof ProtocolError) {
          this.sendError(conn, err.code, err.message);
          handlers.badFrame?.();
        } else {
          handlers.error(err);
          ws.terminate();
        }
      }
    });
    ws.on('error', () => ws.terminate());
    ws.on('close', () => {
      clearTimeout(conn.authTimer);
      if (!this.clients.delete(conn)) return;
      if (this.clients.size === 0) this.stopHeartbeat();
      handlers.close();
    });
  }

  authenticated(conn: C): void {
    clearTimeout(conn.authTimer);
    conn.authTimer = undefined;
  }

  sendError(conn: C, code: ErrorCode, message: string, reqId?: string): void {
    this.send(conn, encode(S2C.ERROR, { code, message }, reqId));
  }

  send({ ws }: C, frame: string): void {
    if (ws.readyState !== WebSocket.OPEN) return;
    if (this.maxBuffered !== undefined && ws.bufferedAmount > this.maxBuffered) ws.terminate();
    else ws.send(frame);
  }

  close(): void {
    this.stopHeartbeat();
    for (const { ws, authTimer } of this.clients) {
      clearTimeout(authTimer);
      ws.close(1001, 'server shutdown');
      ws.terminate();
    }
    this.clients.clear();
  }

  private stopHeartbeat(): void {
    clearInterval(this.heartbeat);
    this.heartbeat = undefined;
  }

  private beat(): void {
    for (const conn of this.clients) {
      if (!conn.alive) conn.ws.terminate();
      else {
        // CLOSING 也须在下一轮回收，不等对端完成关闭握手。
        conn.alive = false;
        if (conn.ws.readyState === WebSocket.OPEN) conn.ws.ping();
      }
    }
  }
}
