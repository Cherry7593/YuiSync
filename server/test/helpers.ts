import { createServer, type Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { WebSocket, type ClientOptions } from 'ws';
import { loadConfig, type ChannelConfig, type ServerConfig } from '../src/config.js';
import { buildServer, type ServerDeps, type YuiSyncServer } from '../src/server.js';

export interface Started {
  server: YuiSyncServer;
  httpUrl: string;
  wsUrl: string;
}

export async function startServer(
  overrides: Partial<ServerConfig> = {},
  deps: ServerDeps = {},
): Promise<Started> {
  const config: ServerConfig = {
    ...loadConfig({}),
    host: '127.0.0.1',
    port: 0,
    dbPath: ':memory:',
    devAuth: true,
    reconnectGraceMs: 30_000,
    emptyRoomGraceMs: 60_000,
    heartbeatIntervalMs: 60_000,
    rateLimit: { authPerMinute: 1000, roomCreatePerMinute: 1000, queueAddPerMinute: 1000, friendRequestPerMinute: 1000, inviteSendPerMinute: 1000 },
    ...overrides,
  };
  const server = await buildServer(config, { logger: false, ...deps });
  const { httpUrl, wsUrl } = await server.listen();
  return { server, httpUrl, wsUrl };
}

/** 开启官方频道的配置（其余取默认值）。 */
export function channelConfig(overrides: Partial<ChannelConfig> = {}): ChannelConfig {
  return { ...loadConfig({}).channel, enabled: true, ...overrides };
}

export async function postJson(url: string, body: unknown): Promise<{ status: number; json: any }> {
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(body),
  });
  const text = await res.text();
  return { status: res.status, json: text ? JSON.parse(text) : null };
}

/** dev-auth 模式下走完整 challenge → verify 流程拿令牌。 */
export async function devLogin(httpUrl: string, username: string): Promise<{ token: string; uuid: string }> {
  const ch = await postJson(`${httpUrl}/api/v1/auth/challenge`, { username });
  if (ch.status !== 200) throw new Error(`challenge 失败: ${ch.status}`);
  const v = await postJson(`${httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username });
  if (v.status !== 200) throw new Error(`verify 失败: ${v.status} ${JSON.stringify(v.json)}`);
  return { token: v.json.token, uuid: v.json.user.uuid };
}

export interface Frame {
  v: number;
  op: string;
  reqId?: string;
  ts: number;
  d: any;
}

/**
 * 测试用 WS 客户端：缓存所有收到的帧，按条件「取走」第一条匹配帧，避免竞态。
 */
export class TestClient {
  readonly frames: Frame[] = [];
  private waiters: Array<{ match: (f: Frame) => boolean; resolve: (f: Frame) => void }> = [];
  private seq = 0;
  closeInfo: { code: number; reason: string } | null = null;
  private closeWaiters: Array<(info: { code: number; reason: string }) => void> = [];
  uuid = '';
  token = '';
  username = '';

  private constructor(readonly ws: WebSocket) {
    ws.on('message', (data) => {
      const frame = JSON.parse(data.toString()) as Frame;
      const idx = this.waiters.findIndex((w) => w.match(frame));
      if (idx >= 0) {
        const [w] = this.waiters.splice(idx, 1);
        w!.resolve(frame);
      } else {
        this.frames.push(frame);
      }
    });
    ws.on('close', (code, reason) => {
      this.closeInfo = { code, reason: reason.toString() };
      for (const r of this.closeWaiters) r(this.closeInfo);
      this.closeWaiters = [];
    });
  }

  static async connect(wsUrl: string, options?: ClientOptions): Promise<TestClient> {
    const ws = new WebSocket(wsUrl, options);
    const client = new TestClient(ws);
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve());
      ws.once('error', reject);
    });
    return client;
  }

  /** 连接并 AUTH，返回 AUTH_OK 之后的客户端。 */
  static async login(wsUrl: string, httpUrl: string, username: string): Promise<TestClient> {
    const { token, uuid } = await devLogin(httpUrl, username);
    const c = await TestClient.connect(wsUrl);
    c.uuid = uuid;
    c.token = token;
    c.username = username;
    const ok = await c.request('AUTH', { token });
    if (ok.op !== 'AUTH_OK') throw new Error(`AUTH 失败: ${JSON.stringify(ok)}`);
    return c;
  }

  sendRaw(obj: unknown): void {
    this.ws.send(typeof obj === 'string' ? obj : JSON.stringify(obj));
  }

  send(op: string, d: unknown = {}, reqId?: string): string {
    const id = reqId ?? `c-${++this.seq}`;
    this.sendRaw({ v: 1, op, reqId: id, ts: Date.now(), d });
    return id;
  }

  /** 发送请求并等待同 reqId 的响应（ACK / ROOM_SNAPSHOT / ERROR / AUTH_OK / TIME_PONG）。 */
  async request(op: string, d: unknown = {}, reqId?: string): Promise<Frame> {
    const id = this.send(op, d, reqId);
    return this.next((f) => f.reqId === id);
  }

  /** 取走第一条匹配帧（已到达或稍后到达）。 */
  next(match: string | ((f: Frame) => boolean), timeoutMs = 3000): Promise<Frame> {
    const pred = typeof match === 'string' ? (f: Frame) => f.op === match && f.reqId === undefined : match;
    const idx = this.frames.findIndex(pred);
    if (idx >= 0) return Promise.resolve(this.frames.splice(idx, 1)[0]!);
    return new Promise((resolve, reject) => {
      const waiter = {
        match: pred,
        resolve: (f: Frame) => {
          clearTimeout(timer);
          resolve(f);
        },
      };
      const timer = setTimeout(() => {
        this.waiters = this.waiters.filter((w) => w !== waiter);
        reject(new Error(`等待帧超时: ${typeof match === 'string' ? match : '自定义条件'}；已缓存: ${this.frames.map((f) => f.op).join(',')}`));
      }, timeoutMs);
      this.waiters.push(waiter);
    });
  }

  /** 断言在 ms 内没有收到匹配帧。 */
  async expectNone(match: string | ((f: Frame) => boolean), ms = 200): Promise<void> {
    try {
      const f = await this.next(match, ms);
      throw new Error(`不应收到帧: ${JSON.stringify(f)}`);
    } catch (err) {
      if ((err as Error).message.startsWith('不应收到帧')) throw err;
    }
  }

  waitClose(timeoutMs = 3000): Promise<{ code: number; reason: string }> {
    if (this.closeInfo) return Promise.resolve(this.closeInfo);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('等待关闭超时')), timeoutMs);
      this.closeWaiters.push((info) => {
        clearTimeout(timer);
        resolve(info);
      });
    });
  }

  async close(): Promise<void> {
    if (this.closeInfo) return;
    this.ws.close();
    await this.waitClose().catch(() => this.ws.terminate());
  }

  /** 清空已缓存的帧。 */
  clear(): void {
    this.frames.length = 0;
  }

  /** 模拟网络断开（不发 close 帧）。 */
  async drop(): Promise<void> {
    this.ws.terminate();
    await this.waitClose();
  }
}

export function testTrack(trackId = 'tone-a', durationMs = 120_000, title = `Test ${trackId}`) {
  return { source: 'test', trackId, title, artists: ['YuiSync'], durationMs };
}

export const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

/** 本地伪 Mojang Session Server：记录 joinServer，响应 hasJoined。 */
export class FakeMojang {
  private readonly joins = new Map<string, { username: string; uuid: string }>();
  failNext = 0;
  requests: string[] = [];
  private server: Server | undefined;
  url = '';

  /** 模拟客户端 sessionService.joinServer(uuid, accessToken, serverId)。 */
  join(username: string, uuid: string, serverId: string): void {
    this.joins.set(serverId, { username, uuid });
  }

  async start(): Promise<void> {
    this.server = createServer((req, res) => {
      const u = new URL(req.url ?? '/', 'http://x');
      this.requests.push(u.toString());
      if (this.failNext > 0) {
        this.failNext--;
        res.writeHead(503).end();
        return;
      }
      if (u.pathname !== '/session/minecraft/hasJoined') {
        res.writeHead(404).end();
        return;
      }
      const j = this.joins.get(u.searchParams.get('serverId') ?? '');
      if (!j || j.username !== u.searchParams.get('username')) {
        res.writeHead(204).end();
        return;
      }
      res.writeHead(200, { 'content-type': 'application/json' }).end(
        JSON.stringify({ id: j.uuid, name: j.username, properties: [] }),
      );
    });
    await new Promise<void>((r) => this.server!.listen(0, '127.0.0.1', r));
    const port = (this.server!.address() as AddressInfo).port;
    this.url = `http://127.0.0.1:${port}/session/minecraft/hasJoined`;
  }

  async stop(): Promise<void> {
    await new Promise<void>((r) => this.server?.close(() => r()) ?? r());
  }
}
