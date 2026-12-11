import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';
import { randomBytes } from 'node:crypto';
import { WebSocket } from 'ws';
import { loadConfig } from '../src/config.js';
import { IdlePlaylist } from '../src/room/idle-playlist.js';
import type { TrackRef } from '../src/protocol.js';
import { channelConfig, sleep, startServer, TestClient, testTrack, type Frame, type Started } from './helpers.js';

const TOKEN = randomBytes(32).toString('hex');
const AUTH_HEADERS = { authorization: `Bearer ${TOKEN}` };
const UUID_RE = /^[0-9a-f]{32}$/;

const idleTrack = (id: string, durationMs = 60_000): TrackRef => ({
  source: 'test',
  trackId: id,
  title: `Idle ${id}`,
  artists: ['Radio'],
  durationMs,
});
const idlePlaylist = () => new IdlePlaylist([idleTrack('i1'), idleTrack('i2'), idleTrack('i3')], false);

const bridgeWsUrl = (s: Started, v = '1') => s.wsUrl.replace(/\/ws\?v=\d+$/, `/bridge/ws?v=${v}`);

interface CallOptions {
  token?: string;
  /** 直接指定 Authorization 头（优先于 token）。 */
  rawAuth?: string;
  body?: unknown;
  method?: string;
}

async function call(url: string, opts: CallOptions = {}): Promise<{ status: number; json: any }> {
  const headers: Record<string, string> = {};
  if (opts.rawAuth !== undefined) headers.authorization = opts.rawAuth;
  else if (opts.token !== undefined) headers.authorization = `Bearer ${opts.token}`;
  if (opts.body !== undefined) headers['content-type'] = 'application/json';
  const res = await fetch(url, {
    method: opts.method ?? (opts.body !== undefined ? 'POST' : 'GET'),
    headers,
    ...(opts.body !== undefined ? { body: JSON.stringify(opts.body) } : {}),
  });
  const text = await res.text();
  return { status: res.status, json: text ? JSON.parse(text) : null };
}

const control = (s: Started, body: unknown, token: string = TOKEN) =>
  call(`${s.httpUrl}/api/v1/bridge/channel/control`, { token, body });

/** 发起 WS 升级并返回被拒绝时的 HTTP 状态码（升级成功则测试失败）。 */
function upgradeStatus(url: string, headers: Record<string, string> = {}): Promise<number> {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, { headers });
    ws.on('unexpected-response', (req, res) => {
      resolve(res.statusCode ?? 0);
      res.resume();
      req.destroy();
    });
    ws.on('open', () => {
      ws.terminate();
      reject(new Error('升级不应成功'));
    });
    ws.on('error', () => {});
  });
}

async function waitFor(pred: () => boolean, timeoutMs = 3000): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (!pred()) {
    if (Date.now() > deadline) throw new Error('等待条件超时');
    await sleep(20);
  }
}

/** 取走下一条包含指定玩家更新的 BRIDGE_PLAYER_LISTENING，返回该玩家的 listening。 */
async function nextListening(bridge: TestClient, uuid: string): Promise<any> {
  const f = await bridge.next(
    (fr) => fr.op === 'BRIDGE_PLAYER_LISTENING' && fr.d.updates.some((u: any) => u.uuid === uuid),
  );
  return f.d.updates.find((u: any) => u.uuid === uuid).listening;
}

function assertEnvelope(f: Frame, op: string): void {
  assert.equal(f.v, 1);
  assert.equal(f.op, op);
  assert.equal(typeof f.ts, 'number');
  assert.ok(f.d && typeof f.d === 'object');
}

const DISABLED_CHANNEL = {
  enabled: false,
  roomId: null,
  roomCode: null,
  name: null,
  memberCount: 0,
  status: 'STOPPED',
  currentTrack: null,
  isIdle: false,
  queueLength: 0,
};

// =============================================================================

test('不广播藏在配置展示名中的凭据或链接', () => {
  assert.throws(() => loadConfig({ YUISYNC_CHANNEL_NAME: 'https://example.com/radio' }));
  assert.throws(() => loadConfig({ YUISYNC_CHANNEL_IDLE_REQUESTER: 'MUSIC_U=test' }));
});

describe('桥接：未配置令牌时整体关闭', () => {
  let s: Started;
  before(async () => {
    s = await startServer({ channel: channelConfig() }, { idlePlaylist: idlePlaylist() });
  });
  after(async () => {
    await s.server.close();
  });

  test('所有 HTTP 桥接接口回 503，带不带令牌都一样', async () => {
    for (const token of [undefined, TOKEN, '']) {
      const opts = token === undefined ? {} : { token };
      const st = await call(`${s.httpUrl}/api/v1/bridge/status`, opts);
      assert.equal(st.status, 503);
      assert.equal(st.json.error, 'BRIDGE_DISABLED');
      assert.equal((await call(`${s.httpUrl}/api/v1/bridge/rooms/SERVER`, opts)).status, 503);
      assert.equal((await call(`${s.httpUrl}/api/v1/bridge/channel/control`, { ...opts, body: { action: 'skip' } })).status, 503);
    }
    assert.equal(s.server.rooms.officialRoom()!.timeline.stateVersion, 0, '被拒请求不得触发控制');
  });

  test('桥接 WS 拒绝升级（503），不影响玩家 /ws', async () => {
    assert.equal(await upgradeStatus(bridgeWsUrl(s), AUTH_HEADERS), 503);
    assert.equal(await upgradeStatus(bridgeWsUrl(s)), 503);
    assert.equal(s.server.bridge.connectionCount, 0);
    const player = await TestClient.login(s.wsUrl, s.httpUrl, 'NoBridgeP');
    assert.equal(player.ws.readyState, WebSocket.OPEN);
    await player.close();
  });
});

describe('桥接：鉴权', () => {
  let s: Started;
  before(async () => {
    s = await startServer({ bridgeToken: TOKEN, authTimeoutMs: 300, channel: channelConfig() });
  });
  after(async () => {
    await s.server.close();
  });

  test('HTTP：缺失 / 错误 / 非 Bearer 令牌 401，正确令牌 200', async () => {
    const url = `${s.httpUrl}/api/v1/bridge/status`;
    const missing = await call(url);
    assert.equal(missing.status, 401);
    assert.equal(missing.json.error, 'UNAUTHORIZED');
    assert.equal((await call(url, { token: 'wrong' })).status, 401);
    assert.equal((await call(url, { token: `${TOKEN}x` })).status, 401, '前缀相同但更长');
    assert.equal((await call(url, { token: TOKEN.slice(0, -1) })).status, 401, '前缀相同但更短');
    assert.equal((await call(url, { rawAuth: `Basic ${TOKEN}` })).status, 401);
    assert.equal((await call(url, { rawAuth: TOKEN })).status, 401);
    // 用户会话令牌不能冒充桥接令牌。
    assert.equal((await call(url, { token: 'ys_not_a_bridge_token' })).status, 401);
    assert.equal((await call(`${s.httpUrl}/api/v1/bridge/rooms/SERVER`, { token: 'wrong' })).status, 401);
    const ctl = await control(s, { action: 'skip' }, 'wrong');
    assert.equal(ctl.status, 401);

    const ok = await call(url, { token: TOKEN });
    assert.equal(ok.status, 200);
    assert.ok(ok.json.officialChannel);
    assert.ok(Array.isArray(ok.json.listeningPlayers));
    assert.equal((await call(url, { rawAuth: `bearer ${TOKEN}` })).status, 200, 'scheme 大小写不敏感');
  });

  test('WS：错误 Authorization 头 401、协议版本不符 400', async () => {
    assert.equal(await upgradeStatus(bridgeWsUrl(s), { authorization: 'Bearer wrong' }), 401);
    assert.equal(await upgradeStatus(bridgeWsUrl(s), { authorization: TOKEN }), 401);
    assert.equal(await upgradeStatus(bridgeWsUrl(s, '2'), AUTH_HEADERS), 400);
    assert.equal(s.server.bridge.connectionCount, 0);
  });

  test('WS：首帧 BRIDGE_AUTH 令牌错误 → AUTH_FAILED 并以 4401 关闭', async () => {
    const c = await TestClient.connect(bridgeWsUrl(s));
    const err = await c.request('BRIDGE_AUTH', { token: 'wrong' });
    assertEnvelope(err, 'ERROR');
    assert.equal(err.d.code, 'AUTH_FAILED');
    assert.equal((await c.waitClose()).code, 4401);
  });

  test('WS：未认证先发其他操作 → NOT_AUTHENTICATED 并关闭', async () => {
    const c = await TestClient.connect(bridgeWsUrl(s));
    const err = await c.request('BRIDGE_SNAPSHOT', {});
    assert.equal(err.d.code, 'NOT_AUTHENTICATED');
    assert.equal((await c.waitClose()).code, 4401);
  });

  test('WS：建连后不认证，超时断开', async () => {
    const c = await TestClient.connect(bridgeWsUrl(s));
    const info = await c.waitClose(2000);
    assert.equal(info.code, 4401);
    assert.equal(info.reason, 'auth timeout');
    await waitFor(() => s.server.bridge.connectionCount === 0);
  });

  test('WS：首帧认证成功回带 reqId 的 BRIDGE_SNAPSHOT；可重拉快照；不计入玩家连接', async () => {
    const player = await TestClient.login(s.wsUrl, s.httpUrl, 'AuthPlayer');
    const c = await TestClient.connect(bridgeWsUrl(s));
    const snap = await c.request('BRIDGE_AUTH', { token: TOKEN }, 'auth-1');
    assertEnvelope(snap, 'BRIDGE_SNAPSHOT');
    assert.equal(snap.reqId, 'auth-1');
    assert.equal(snap.d.officialChannel.enabled, true);
    assert.deepEqual(snap.d.listeningPlayers, []);

    // 超过认证超时也不会被断开。
    await sleep(400);
    assert.equal(c.closeInfo, null);

    const again = await c.request('BRIDGE_SNAPSHOT', {});
    assertEnvelope(again, 'BRIDGE_SNAPSHOT');
    assert.deepEqual(again.d, snap.d);
    assert.equal((await c.request('BRIDGE_AUTH', { token: TOKEN })).d.code, 'BAD_FRAME');
    assert.equal((await c.request('ROOM_JOIN', { roomCode: 'SERVER' })).d.code, 'UNKNOWN_OP');
    assert.equal((await c.request('BRIDGE_SNAPSHOT', { cookie: 'x' })).d.code, 'FORBIDDEN_PAYLOAD');

    const health = (await (await fetch(`${s.httpUrl}/healthz`)).json()) as { connections: number };
    assert.equal(health.connections, 1, '只有玩家连接计入');
    assert.equal(s.server.bridge.connectionCount, 1);
    assert.equal(player.ws.readyState, WebSocket.OPEN, '桥接连接不会顶掉玩家');

    // Authorization 头直连：建连即下发快照（无 reqId）。
    const h = await TestClient.connect(bridgeWsUrl(s), { headers: AUTH_HEADERS });
    const hs = await h.next('BRIDGE_SNAPSHOT');
    assert.equal(hs.reqId, undefined);
    assert.equal(hs.d.officialChannel.roomCode, 'SERVER');

    await Promise.all([c.close(), h.close(), player.close()]);
    await waitFor(() => s.server.bridge.connectionCount === 0);
  });
});

describe('桥接：鉴权失败限流', () => {
  let s: Started;
  before(async () => {
    s = await startServer({
      bridgeToken: TOKEN,
      rateLimit: {
        authPerMinute: 3,
        roomCreatePerMinute: 1000,
        queueAddPerMinute: 1000,
        friendRequestPerMinute: 1000,
        inviteSendPerMinute: 1000,
      },
    });
  });
  after(async () => {
    await s.server.close();
  });

  test('同一 IP 连续失败后窗口内一律 429（含正确令牌与 WS）', async () => {
    const url = `${s.httpUrl}/api/v1/bridge/status`;
    // 正确令牌不计入失败次数。
    assert.equal((await call(url, { token: TOKEN })).status, 200);
    for (let i = 0; i < 3; i++) assert.equal((await call(url, { token: `bad-${i}` })).status, 401);
    const limited = await call(url, { token: TOKEN });
    assert.equal(limited.status, 429);
    assert.equal(limited.json.error, 'RATE_LIMITED');
    assert.equal(await upgradeStatus(bridgeWsUrl(s), AUTH_HEADERS), 429);
  });
});

describe('桥接：状态、房间查询与官方频道控制', () => {
  let s: Started;
  const clients: TestClient[] = [];
  const login = async (name: string) => {
    const c = await TestClient.login(s.wsUrl, s.httpUrl, name);
    clients.push(c);
    return c;
  };
  const official = () => s.server.rooms.officialRoom()!;
  let friendRoom: { roomId: string; roomCode: string };

  before(async () => {
    s = await startServer({ bridgeToken: TOKEN, channel: channelConfig() }, { idlePlaylist: idlePlaylist() });
  });
  after(async () => {
    await Promise.all(clients.map((c) => c.close()));
    await s.server.close();
  });
  beforeEach(async () => {
    await sleep(20);
    for (const c of clients) c.clear();
  });

  test('空闲官方频道：字段齐全，无人在听', async () => {
    const st = await call(`${s.httpUrl}/api/v1/bridge/status`, { token: TOKEN });
    assert.equal(st.status, 200);
    assert.deepEqual(st.json, {
      officialChannel: {
        enabled: true,
        roomId: 'server-channel',
        roomCode: 'SERVER',
        name: '服务器频道',
        memberCount: 0,
        status: 'STOPPED',
        currentTrack: null,
        isIdle: false,
        queueLength: 0,
      },
      listeningPlayers: [],
    });
  });

  test('玩家在官方频道与好友房：状态含精简曲目、32 位 UUID，不含封面 / 链接', async () => {
    const a = await login('ListenerA');
    const b = await login('ListenerB');
    await a.request('ROOM_JOIN', { roomCode: 'SERVER' });
    const created = await b.request('ROOM_CREATE', {
      name: '好友小屋',
      initial: {
        currentTrack: { ...testTrack('song-b', 90_000, '<red>晴天'), coverUrl: 'https://p1.example.com/cover.jpg' },
        positionMs: 0,
        status: 'PLAYING',
      },
    });
    friendRoom = { roomId: created.d.roomId, roomCode: created.d.roomCode };

    const st = await call(`${s.httpUrl}/api/v1/bridge/status`, { token: TOKEN });
    assert.deepEqual(st.json.officialChannel, {
      enabled: true,
      roomId: 'server-channel',
      roomCode: 'SERVER',
      name: '服务器频道',
      memberCount: 1,
      status: 'PLAYING',
      currentTrack: { source: 'test', trackId: 'i1', title: 'Idle i1', artists: ['Radio'], durationMs: 60_000 },
      isIdle: true,
      queueLength: 0,
    });
    const players = st.json.listeningPlayers as any[];
    assert.equal(players.length, 2);
    const pa = players.find((p) => p.username === 'ListenerA');
    const pb = players.find((p) => p.username === 'ListenerB');
    assert.match(pa.uuid, UUID_RE);
    assert.equal(pa.uuid, a.uuid);
    assert.deepEqual(pa, {
      uuid: a.uuid,
      username: 'ListenerA',
      roomId: 'server-channel',
      roomCode: 'SERVER',
      roomName: '服务器频道',
      visibility: 'PUBLIC',
      isOfficial: true,
      status: 'PLAYING',
      currentTrack: { source: 'test', trackId: 'i1', title: 'Idle i1', artists: ['Radio'], durationMs: 60_000 },
    });
    assert.equal(pb.uuid, b.uuid);
    assert.equal(pb.roomName, '好友小屋');
    assert.equal(pb.visibility, 'FRIENDS');
    assert.equal(pb.isOfficial, false);
    assert.equal(pb.currentTrack.title, '<red>晴天', '标题原样透传，转义由插件负责');
    assert.equal('coverUrl' in pb.currentTrack, false);
    const raw = JSON.stringify(st.json);
    assert.ok(!raw.includes('example.com'), '桥接不转发任何 URL');
    assert.ok(!/token|cookie/i.test(raw));
  });

  test('按 roomId / 房间码（大小写不敏感）查房间；不存在 404', async () => {
    const byCode = await call(`${s.httpUrl}/api/v1/bridge/rooms/server`, { token: TOKEN });
    assert.equal(byCode.status, 200);
    assert.deepEqual(byCode.json, {
      roomId: 'server-channel',
      roomCode: 'SERVER',
      name: '服务器频道',
      visibility: 'PUBLIC',
      isOfficial: true,
      memberCount: 1,
      maxMembers: 200,
      status: 'PLAYING',
      currentTrack: { source: 'test', trackId: 'i1', title: 'Idle i1', artists: ['Radio'], durationMs: 60_000 },
    });
    assert.equal((await call(`${s.httpUrl}/api/v1/bridge/rooms/SERVER-CHANNEL`, { token: TOKEN })).json.roomCode, 'SERVER');

    const byId = await call(`${s.httpUrl}/api/v1/bridge/rooms/${friendRoom.roomId.toUpperCase()}`, { token: TOKEN });
    assert.equal(byId.status, 200);
    assert.equal(byId.json.roomCode, friendRoom.roomCode);
    assert.equal(byId.json.name, '好友小屋');
    assert.equal(byId.json.visibility, 'FRIENDS');
    assert.equal(byId.json.isOfficial, false);
    assert.equal(byId.json.maxMembers, 50);
    assert.equal(byId.json.currentTrack.trackId, 'song-b');
    const byLowerCode = await call(`${s.httpUrl}/api/v1/bridge/rooms/${friendRoom.roomCode.toLowerCase()}`, { token: TOKEN });
    assert.equal(byLowerCode.json.roomId, friendRoom.roomId);

    const missing = await call(`${s.httpUrl}/api/v1/bridge/rooms/NOPE99`, { token: TOKEN });
    assert.equal(missing.status, 404);
    assert.equal(missing.json.error, 'ROOM_NOT_FOUND');
    assert.equal((await call(`${s.httpUrl}/api/v1/bridge/rooms/${'x'.repeat(80)}`, { token: TOKEN })).status, 404);
  });

  test('控制请求校验：非法 action / 缺请求体 / 禁止字段 / 非法 actorName 均 400', async () => {
    const before = official().timeline.stateVersion;
    const bad = await control(s, { action: 'stop' });
    assert.equal(bad.status, 400);
    assert.equal(bad.json.error, 'INVALID_ACTION');
    assert.equal((await control(s, {})).status, 400);
    assert.equal((await call(`${s.httpUrl}/api/v1/bridge/channel/control`, { token: TOKEN, method: 'POST' })).status, 400);
    const forbidden = await control(s, { action: 'skip', url: 'https://cdn.example.com/a.mp3' });
    assert.equal(forbidden.status, 400);
    assert.equal(forbidden.json.error, 'FORBIDDEN_PAYLOAD');
    assert.equal((await control(s, { action: 'skip', actorName: 42 })).status, 400);
    assert.equal(official().timeline.stateVersion, before, '被拒请求不改变状态');
  });

  test('skip：清空进行中的投票并切到兜底下一首，频道内玩家实时收到', async () => {
    const a = clients.find((c) => c.username === 'ListenerA')!;
    const c = await login('ListenerC');
    const d = await login('ListenerD');
    await c.request('ROOM_JOIN', { roomCode: 'SERVER' });
    await d.request('ROOM_JOIN', { roomCode: 'SERVER' });
    const vote = await c.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(vote.op, 'ACK');
    assert.equal(vote.d.passed, false);
    assert.equal(vote.d.required, 2);
    assert.ok(official().voteSkip);
    a.clear();

    const res = await control(s, { action: 'skip', actorName: 'Console' });
    assert.equal(res.status, 200);
    assert.equal(res.json.ok, true);
    assert.equal(res.json.action, 'skip');
    assert.equal(res.json.status, 'PLAYING');
    assert.deepEqual(res.json.currentTrack, { source: 'test', trackId: 'i2', title: 'Idle i2', artists: ['Radio'], durationMs: 60_000 });
    assert.equal(res.json.stateVersion, official().timeline.stateVersion);
    assert.equal(official().voteSkip, null);

    // 发起投票时的广播可能晚于 clear() 到达，按内容匹配。
    await a.next((f) => f.op === 'ROOM_VOTE_SKIP_UPDATE' && f.d.voteSkip === null);
    const tl = await a.next(
      (f) => f.op === 'ROOM_TIMELINE_UPDATE' && f.d.timeline.currentItem?.track.trackId === 'i2',
    );
    assert.equal(tl.d.timeline.currentItem.isIdle, true);
    assert.equal(tl.d.timeline.stateVersion, res.json.stateVersion);
    await d.next((f) => f.op === 'ROOM_TIMELINE_UPDATE' && f.d.timeline.currentItem?.track.trackId === 'i2');
  });

  test('pause / resume：玩家实时收到；重复操作是幂等空操作', async () => {
    const a = clients.find((c) => c.username === 'ListenerA')!;
    const paused = await control(s, { action: 'pause' });
    assert.equal(paused.status, 200);
    assert.equal(paused.json.status, 'PAUSED');
    assert.equal(paused.json.currentTrack.trackId, 'i2');
    const tl = await a.next('ROOM_TIMELINE_UPDATE');
    assert.equal(tl.d.timeline.status, 'PAUSED');
    assert.equal(tl.d.timeline.stateVersion, paused.json.stateVersion);

    const again = await control(s, { action: 'pause' });
    assert.equal(again.json.stateVersion, paused.json.stateVersion);
    await a.expectNone('ROOM_TIMELINE_UPDATE', 100);

    const resumed = await control(s, { action: 'resume' });
    assert.equal(resumed.json.status, 'PLAYING');
    assert.equal(resumed.json.currentTrack.trackId, 'i2');
    assert.equal(resumed.json.stateVersion, paused.json.stateVersion + 1);
    const tl2 = await a.next('ROOM_TIMELINE_UPDATE');
    assert.equal(tl2.d.timeline.status, 'PLAYING');

    const noop = await control(s, { action: 'resume' });
    assert.equal(noop.json.stateVersion, resumed.json.stateVersion);
  });

  test('skip：玩家点歌优先于兜底歌单', async () => {
    const a = clients.find((c) => c.username === 'ListenerA')!;
    await a.request('QUEUE_ADD', { track: testTrack('player-1', 60_000) });
    a.clear();
    const res = await control(s, { action: 'skip' });
    assert.equal(res.json.currentTrack.trackId, 'player-1');
    assert.equal(official().queue.length, 0);
    const q = await a.next('ROOM_QUEUE_UPDATE');
    assert.equal(q.d.queue.length, 0);
    const tl = await a.next('ROOM_TIMELINE_UPDATE');
    assert.equal(tl.d.timeline.currentItem.addedByUuid, a.uuid);
  });
});

test('管理员可在无人时显式从兜底歌单起播并切歌', async () => {
  const s = await startServer({ bridgeToken: TOKEN, channel: channelConfig() }, { idlePlaylist: idlePlaylist() });
  try {
    assert.equal((await control(s, { action: 'resume' })).json.currentTrack.trackId, 'i1');
    assert.equal((await control(s, { action: 'skip' })).json.currentTrack.trackId, 'i2');
  } finally { await s.server.close(); }
});

describe('桥接：官方频道无兜底歌单', () => {
  let s: Started;
  before(async () => {
    s = await startServer({ bridgeToken: TOKEN, channel: channelConfig() });
  });
  after(async () => {
    await s.server.close();
  });

  test('无曲可播：skip / pause 空操作，resume 回 409', async () => {
    const skip = await control(s, { action: 'skip' });
    assert.equal(skip.status, 200);
    assert.deepEqual(skip.json, { ok: true, action: 'skip', stateVersion: 0, status: 'STOPPED', currentTrack: null });
    const pause = await control(s, { action: 'pause' });
    assert.equal(pause.json.stateVersion, 0);
    const resume = await control(s, { action: 'resume' });
    assert.equal(resume.status, 409);
    assert.equal(resume.json.error, 'NOTHING_TO_PLAY');

    // 有人在且有待播：resume 前已自动起播；管理员 skip 播完队列后回到 STOPPED。
    const p = await TestClient.login(s.wsUrl, s.httpUrl, 'NoIdleP');
    await p.request('ROOM_JOIN', { roomCode: 'SERVER' });
    await p.request('QUEUE_ADD', { track: testTrack('q1', 60_000) });
    const skip2 = await control(s, { action: 'skip' });
    assert.equal(skip2.json.status, 'STOPPED');
    assert.equal(skip2.json.currentTrack, null);
    assert.equal((await control(s, { action: 'resume' })).status, 409);
    await p.close();
  });
});

describe('桥接：官方频道未启用', () => {
  let s: Started;
  before(async () => {
    s = await startServer({ bridgeToken: TOKEN });
  });
  after(async () => {
    await s.server.close();
  });

  test('officialChannel 仍为字段齐全对象；控制 404；仍能查普通房间', async () => {
    const st = await call(`${s.httpUrl}/api/v1/bridge/status`, { token: TOKEN });
    assert.equal(st.status, 200);
    assert.deepEqual(st.json.officialChannel, DISABLED_CHANNEL);
    assert.deepEqual(Object.keys(st.json.officialChannel).sort(), Object.keys(DISABLED_CHANNEL).sort());

    const ctl = await control(s, { action: 'skip' });
    assert.equal(ctl.status, 404);
    assert.equal(ctl.json.error, 'CHANNEL_DISABLED');
    assert.equal((await control(s, { action: 'bogus' })).status, 404, '频道未启用优先于 action 校验');
    assert.equal((await call(`${s.httpUrl}/api/v1/bridge/rooms/SERVER`, { token: TOKEN })).status, 404);

    const p = await TestClient.login(s.wsUrl, s.httpUrl, 'SoloHost');
    const snap = await p.request('ROOM_CREATE', { name: '单人房', visibility: 'PUBLIC' });
    const room = await call(`${s.httpUrl}/api/v1/bridge/rooms/${snap.d.roomCode}`, { token: TOKEN });
    assert.equal(room.json.roomId, snap.d.roomId);
    assert.equal(room.json.status, 'STOPPED');
    assert.equal(room.json.currentTrack, null);

    const b = await TestClient.connect(bridgeWsUrl(s), { headers: AUTH_HEADERS });
    const bs = await b.next('BRIDGE_SNAPSHOT');
    assert.deepEqual(bs.d.officialChannel, DISABLED_CHANNEL);
    assert.equal(bs.d.listeningPlayers[0].uuid, p.uuid);
    await p.request('QUEUE_ADD', { track: testTrack('solo', 60_000) });
    const l = await nextListening(b, p.uuid);
    assert.equal(l.status, 'PLAYING');
    await b.expectNone('BRIDGE_CHANNEL_TRACK', 100);
    await Promise.all([p.close(), b.close()]);
  });
});

describe('桥接 WS：快照与实时增量', () => {
  let s: Started;
  let b1: TestClient;
  let b2: TestClient | undefined;
  const clients: TestClient[] = [];
  const login = async (name: string) => {
    const c = await TestClient.login(s.wsUrl, s.httpUrl, name);
    clients.push(c);
    return c;
  };
  const byName = (name: string) => clients.find((c) => c.username === name)!;
  const bridges = () => [b1, ...(b2 ? [b2] : [])];

  before(async () => {
    s = await startServer(
      { bridgeToken: TOKEN, heartbeatIntervalMs: 100, channel: channelConfig() },
      { idlePlaylist: idlePlaylist() },
    );
    b1 = await TestClient.connect(bridgeWsUrl(s), { headers: AUTH_HEADERS });
  });
  after(async () => {
    await Promise.all([...clients.map((c) => c.close()), ...bridges().map((b) => b.close())]);
    await s.server.close();
  });
  beforeEach(async () => {
    await sleep(30);
    for (const c of clients) c.clear();
  });

  test('认证后立即下发 BRIDGE_SNAPSHOT（结构同 /status）', async () => {
    const snap = await b1.next('BRIDGE_SNAPSHOT');
    assertEnvelope(snap, 'BRIDGE_SNAPSHOT');
    const st = await call(`${s.httpUrl}/api/v1/bridge/status`, { token: TOKEN });
    assert.deepEqual(snap.d, st.json);
    assert.equal(snap.d.officialChannel.memberCount, 0);
    assert.deepEqual(snap.d.listeningPlayers, []);
  });

  test('玩家进入官方频道：推 BRIDGE_CHANNEL_TRACK 与 BRIDGE_PLAYER_LISTENING 各一次', async () => {
    const a = await login('WsA');
    await a.request('ROOM_JOIN', { roomCode: 'SERVER' });
    const ch = await b1.next('BRIDGE_CHANNEL_TRACK');
    assertEnvelope(ch, 'BRIDGE_CHANNEL_TRACK');
    assert.deepEqual(ch.d, {
      enabled: true,
      roomId: 'server-channel',
      roomCode: 'SERVER',
      name: '服务器频道',
      memberCount: 1,
      status: 'PLAYING',
      currentTrack: { source: 'test', trackId: 'i1', title: 'Idle i1', artists: ['Radio'], durationMs: 60_000 },
      isIdle: true,
      addedByName: '服务器歌单',
      queueLength: 0,
    });
    const pl = await b1.next('BRIDGE_PLAYER_LISTENING');
    assertEnvelope(pl, 'BRIDGE_PLAYER_LISTENING');
    assert.equal(pl.d.updates.length, 1);
    assert.equal(pl.d.updates[0].uuid, a.uuid);
    assert.equal(pl.d.updates[0].listening.isOfficial, true);
    assert.equal(pl.d.updates[0].listening.status, 'PLAYING');
    assert.equal(pl.d.updates[0].listening.currentTrack.trackId, 'i1');
    await b1.expectNone('BRIDGE_CHANNEL_TRACK', 150);
    await b1.expectNone('BRIDGE_PLAYER_LISTENING', 50);
  });

  test('官方频道点歌只改变 queueLength，不推玩家增量', async () => {
    const a = byName('WsA');
    await a.request('QUEUE_ADD', { track: testTrack('p1', 60_000, 'Player One') });
    const ch = await b1.next('BRIDGE_CHANNEL_TRACK');
    assert.equal(ch.d.queueLength, 1);
    assert.equal(ch.d.currentTrack.trackId, 'i1');
    await b1.expectNone('BRIDGE_PLAYER_LISTENING', 150);
  });

  test('桥接控制 pause / resume / skip 实时推给桥接连接', async () => {
    const a = byName('WsA');
    await control(s, { action: 'pause' });
    assert.equal((await b1.next('BRIDGE_CHANNEL_TRACK')).d.status, 'PAUSED');
    assert.equal((await nextListening(b1, a.uuid)).status, 'PAUSED');

    await control(s, { action: 'resume' });
    assert.equal((await b1.next('BRIDGE_CHANNEL_TRACK')).d.status, 'PLAYING');
    assert.equal((await nextListening(b1, a.uuid)).status, 'PLAYING');

    await control(s, { action: 'skip' });
    const ch = await b1.next('BRIDGE_CHANNEL_TRACK');
    assert.equal(ch.d.currentTrack.trackId, 'p1');
    assert.equal(ch.d.currentTrack.title, 'Player One');
    assert.equal(ch.d.isIdle, false);
    assert.equal(ch.d.addedByName, 'WsA');
    assert.equal(ch.d.queueLength, 0);
    assert.equal((await nextListening(b1, a.uuid)).currentTrack.trackId, 'p1');
    await b1.expectNone('BRIDGE_CHANNEL_TRACK', 100);
  });

  test('切房：同一操作内的离开 + 进入合并成一次增量（不先推 null）', async () => {
    const a = byName('WsA');
    const snap = await a.request('ROOM_CREATE', { name: 'A 的小屋' });
    const pl = await b1.next('BRIDGE_PLAYER_LISTENING');
    assert.deepEqual(pl.d.updates, [
      {
        uuid: a.uuid,
        listening: {
          uuid: a.uuid,
          username: 'WsA',
          roomId: snap.d.roomId,
          roomCode: snap.d.roomCode,
          roomName: 'A 的小屋',
          visibility: 'FRIENDS',
          isOfficial: false,
          status: 'STOPPED',
          currentTrack: null,
        },
      },
    ]);
    const ch = await b1.next('BRIDGE_CHANNEL_TRACK');
    assert.equal(ch.d.memberCount, 0);
  });

  test('普通房：起播 / Seek 去重 / 改名 / 改可见性 / 新成员加入', async () => {
    const a = byName('WsA');
    await a.request('QUEUE_ADD', { track: testTrack('t1', 60_000) });
    const started = await nextListening(b1, a.uuid);
    assert.equal(started.status, 'PLAYING');
    assert.equal(started.currentTrack.trackId, 't1');

    const seek = await a.request('PLAYBACK_SEEK', { positionMs: 5000 });
    assert.equal(seek.op, 'ACK');
    await b1.expectNone('BRIDGE_PLAYER_LISTENING', 150);

    await a.request('ROOM_UPDATE_SETTINGS', { name: '新名字' });
    assert.equal((await nextListening(b1, a.uuid)).roomName, '新名字');
    await a.request('ROOM_UPDATE_SETTINGS', { visibility: 'PUBLIC' });
    assert.equal((await nextListening(b1, a.uuid)).visibility, 'PUBLIC');

    const b = await login('WsB');
    const roomId = s.server.rooms.roomOf(a.uuid)!.roomId;
    await b.request('ROOM_JOIN', { roomId });
    const pl = await b1.next('BRIDGE_PLAYER_LISTENING');
    assert.deepEqual(
      pl.d.updates.map((u: any) => u.uuid),
      [b.uuid],
      '只推新加入者，其他成员视图未变',
    );
    assert.equal(pl.d.updates[0].listening.roomName, '新名字');
    assert.equal(pl.d.updates[0].listening.currentTrack.trackId, 't1');
    await b1.expectNone('BRIDGE_CHANNEL_TRACK', 100);
  });

  test('断线：立即推 listening=null；重连 ROOM_RESUME 后恢复', async () => {
    const b = byName('WsB');
    const roomId = s.server.rooms.roomOf(b.uuid)!.roomId;
    await b.drop();
    assert.equal(await nextListening(b1, b.uuid), null);
    assert.equal(s.server.rooms.roomOf(b.uuid)?.roomId, roomId, '宽限期内仍占位');

    const back = await TestClient.connect(s.wsUrl);
    back.uuid = b.uuid;
    back.username = 'WsB';
    clients.push(back);
    const ok = await back.request('AUTH', { token: b.token });
    assert.equal(ok.d.currentRoomId, roomId);
    await b1.expectNone('BRIDGE_PLAYER_LISTENING', 100);
    await back.request('ROOM_RESUME', { roomId });
    const l = await nextListening(b1, b.uuid);
    assert.equal(l.roomId, roomId);
    assert.equal(l.status, 'PLAYING');
  });

  test('新桥接连接（首帧认证）拿到实时快照；多连接同时收到增量', async () => {
    const a = byName('WsA');
    b2 = await TestClient.connect(bridgeWsUrl(s));
    const snap = await b2.request('BRIDGE_AUTH', { token: TOKEN });
    assert.equal(snap.op, 'BRIDGE_SNAPSHOT');
    const players = snap.d.listeningPlayers as any[];
    assert.deepEqual(players.map((p) => p.username).sort(), ['WsA', 'WsB']);
    assert.ok(players.every((p) => p.status === 'PLAYING' && p.currentTrack.trackId === 't1'));
    assert.equal(snap.d.officialChannel.memberCount, 0);

    await a.request('PLAYBACK_PAUSE', {});
    for (const br of bridges()) {
      const pl = await br.next('BRIDGE_PLAYER_LISTENING');
      assert.equal(pl.d.updates.length, 2);
      assert.ok(pl.d.updates.every((u: any) => u.listening.status === 'PAUSED'));
    }
  });

  test('离开房间推 listening=null；心跳保活；桥接断开后清理连接', async () => {
    const b = clients.filter((c) => c.username === 'WsB').at(-1)!;
    await b.request('ROOM_LEAVE');
    for (const br of bridges()) assert.equal(await nextListening(br, b.uuid), null);

    await sleep(350); // 远超 heartbeatIntervalMs=100
    assert.equal(b1.closeInfo, null);
    assert.equal(b2!.closeInfo, null);

    await b2!.close();
    b2 = undefined;
    await waitFor(() => s.server.bridge.connectionCount === 1);
    const a = byName('WsA');
    await a.request('PLAYBACK_PLAY', {});
    assert.equal((await nextListening(b1, a.uuid)).status, 'PLAYING');
  });

  test('关服时主动断开桥接连接', async () => {
    const extra = await startServer({ bridgeToken: TOKEN });
    const c = await TestClient.connect(bridgeWsUrl(extra), { headers: AUTH_HEADERS });
    await c.next('BRIDGE_SNAPSHOT');
    await extra.server.close();
    // 先发 1001 再 terminate（与玩家网关一致），关闭帧未必来得及送达。
    assert.ok([1001, 1006].includes((await c.waitClose()).code));
    assert.equal(extra.server.bridge.connectionCount, 0);
  });
});
