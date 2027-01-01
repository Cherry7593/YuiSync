import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test, type TestContext } from 'node:test';
import { loadConfig } from '../src/config.js';
import { MAX_TRACKS } from '../src/room/idle-playlist.js';
import { parsePlaylistId } from '../src/room/netease-playlist.js';
import { channelConfig, startServer, TestClient, type Started } from './helpers.js';

const id = '13581860857';
const link = `https://music.163.com/playlist?id=${id}`;
const bridgeToken = 'local-bridge-test';
const path = '/api/v1/bridge/channel/idle-playlist';

test('只接受网易云歌单路径和唯一、安全的正整数 ID', () => {
  for (const input of [id, link, `${link}&uct2=test`, `http://music.163.com/#/playlist?uid=3&id=${id}`,
    `https://y.music.163.com/m/playlist?id=${id}&share=1`]) assert.equal(parsePlaylistId(input), id);
  for (const input of ['', '0', '01', '-1', '1.5', '1e2', '9007199254740992', 'https://example.org/playlist?id=1',
    'https://music.163.com.evil/playlist?id=1', 'https://user@music.163.com/playlist?id=1', `${link}&id=2`,
    'https://music.163.com/#/song?id=1', 'https://music.163.com/playlist?uid=1', 'https://music.163.com/playlist?id=1x',
    'file://music.163.com/playlist?id=1', 'https://music.163.com:8080/playlist?id=1']) assert.equal(parsePlaylistId(input), null, input);
});

async function mockNetease(t: TestContext) {
  const requests: URL[] = [];
  const batches: number[][] = [];
  let notify!: () => void, release!: () => void;
  const entered = new Promise<void>((resolve) => { notify = resolve; });
  const wait = new Promise<void>((resolve) => { release = resolve; });
  let disconnected!: () => void;
  const aborted = new Promise<void>((resolve) => { disconnected = resolve; });
  const api = createServer(async (req, res) => {
    const url = new URL(req.url!, 'http://localhost');
    requests.push(url);
    assert.equal(req.headers.cookie, undefined);
    assert.equal(req.headers.authorization, undefined);
    const send = (body: object) => res.end(JSON.stringify({ code: 200, ...body }));
    if (url.pathname === '/api/v6/playlist/detail') {
      const key = url.searchParams.get('id');
      if (key === '2') return send({ code: 403 });
      if (key === '3') return send({ playlist: { trackIds: Array(MAX_TRACKS + 1).fill(1) } });
      if (key === '4') {
        res.once('close', disconnected);
        notify();
        await wait;
      }
      if (key === '5') return res.writeHead(302, { location: '/untrusted' }).end();
      const ids = key === id ? Array.from({ length: 105 }, (_, i) => i + 1) : key === '6' ? [2] : [201, 202];
      return send({ playlist: { name: `公开歌单 ${key}`, trackIds: ids.map((id) => ({ id })), tracks: [] } });
    }
    assert.equal(url.pathname, '/api/v3/song/detail');
    const ids = JSON.parse(url.searchParams.get('ids')!) as number[];
    batches.push(ids);
    assert.deepEqual(JSON.parse(url.searchParams.get('c')!), ids.map((id) => ({ id })));
    return send({
      privileges: ids.map((id) => ({ id, st: id === 2 ? -200 : 0 })),
      songs: ids.filter((id) => id !== 4).reverse().map((id) => ({
        id, name: `曲目 ${id}`, dt: id === 5 ? -1 : 180000, ar: [{ name: '甲' }, { name: '乙' }],
        al: { picUrl: 'https://p1.music.126.net/cover.jpg' }, privilege: { st: id === 3 ? -1 : 0 },
        ...(id === 102 ? { streamUrl: 'forbidden' } : {}),
      })),
    });
  });
  await new Promise<void>((resolve) => api.listen(0, '127.0.0.1', resolve));
  t.after(() => { release(); api.close(); api.closeAllConnections(); });
  const base = `http://127.0.0.1:${(api.address() as AddressInfo).port}`;
  const playlistFetch: typeof fetch = (input, init) => {
    assert.ok(input instanceof URL);
    assert.equal(input.origin, 'https://music.163.com');
    assert.equal(init?.credentials, 'omit');
    assert.equal(init?.redirect, 'error');
    assert.ok(init?.signal);
    return fetch(base + input.pathname + input.search, init);
  };
  return { requests, batches, playlistFetch, release, entered, aborted };
}

async function request(s: Started, payload?: object, token = bridgeToken, status = 200) {
  const response = await s.server.app.inject({ url: path, method: payload ? 'POST' : 'GET',
    headers: { authorization: `Bearer ${token}` }, payload });
  assert.equal(response.statusCode, status, response.body);
  return response.json();
}

function tempDir(t: TestContext) {
  const dir = mkdtempSync(join(tmpdir(), 'yuisync-idle-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

test('有人时立即起播，换单保留当前曲，按 ID 顺序补齐、过滤、离线重启恢复且频道隔离', async (t) => {
  const mock = await mockNetease(t);
  const config = { channel: channelConfig(), bridgeToken, dbPath: join(tempDir(t), 'test.db') };
  const s = await startServer(config, mock);
  t.after(() => s.server.close());
  const player = await TestClient.login(s.wsUrl, s.httpUrl, 'IdleListener');
  t.after(() => player.close());
  await player.request('ROOM_JOIN', { roomCode: 'SERVER' });
  const room = s.server.rooms.officialRoom()!;
  const current = () => room.timeline.currentItem?.track;
  assert.equal((await request(s)).enabled, false);
  await request(s, { action: 'set', source: '1' });
  assert.equal(current()?.trackId, '201');
  const version = room.timeline.stateVersion;
  const result = await request(s, { action: 'set', source: `${link}&uct2=discard`, shuffle: false });
  assert.deepEqual(result, { enabled: true, name: `公开歌单 ${id}`, trackCount: 100, skipped: 5, shuffle: false,
    source: 'netease', sourceId: id, sourceUrl: link, updatedAt: result.updatedAt });
  assert.ok(result.updatedAt > 0);
  assert.deepEqual(mock.batches.map((b) => b.length), [2, 100, 5]);
  assert.ok(mock.requests.every((url) => !url.href.includes('discard')));
  assert.equal(room.timeline.stateVersion, version);
  assert.equal(current()?.trackId, '201');
  s.server.rooms.officialControl('skip');
  assert.deepEqual(current(), { source: 'netease', trackId: '1', title: '曲目 1', artists: ['甲', '乙'],
    durationMs: 180000, coverUrl: 'https://p1.music.126.net/cover.jpg' });
  s.server.rooms.officialControl('skip');
  assert.equal(current()?.trackId, '6');
  const count = mock.requests.length;
  const shuffled = await request(s, { action: 'shuffle', shuffle: true });
  assert.equal(shuffled.shuffle, true);
  assert.equal(mock.requests.length, count);
  assert.equal(current()?.trackId, '6');
  const refreshed = await request(s, { action: 'refresh' });
  assert.equal(refreshed.shuffle, true);
  assert.equal(mock.requests.length, count + 3);
  await player.close();
  await s.server.close();
  const restored = await startServer(config, mock);
  t.after(() => restored.server.close());
  assert.deepEqual(await request(restored), refreshed);
  restored.server.rooms.officialControl('resume');
  assert.ok(restored.server.rooms.officialRoom()?.timeline.currentItem?.isIdle);
  assert.equal(mock.requests.length, count + 3);
  await restored.server.close();
  const other = await startServer({ ...config, channel: channelConfig({ roomId: 'other' }) }, mock);
  t.after(() => other.server.close());
  assert.equal((await request(other)).enabled, false);
});

test('桥接鉴权、输入校验、并发冲突与上游/持久化失败不破坏旧歌单', { timeout: 10000 }, async (t) => {
  const mock = await mockNetease(t);
  const s = await startServer({ channel: channelConfig(), bridgeToken }, mock);
  t.after(() => s.server.close());
  const set = (source: string) => ({ action: 'set', source });
  for (const body of [undefined, set('1')]) await request(s, body, 'wrong', 401);
  for (const body of [{}, set('https://music.163.com.other/playlist?id=1'), { action: 'shuffle' },
    { ...set('1'), shuffle: 'false' }, { action: 'refresh', source: '1' }, { ...set('1'), unknown: true }]) {
    await request(s, body, bridgeToken, 400);
  }
  assert.equal((await request(s, { ...set('1'), cookie: 'invalid' }, bridgeToken, 400)).error, 'FORBIDDEN_PAYLOAD');
  await request(s, { action: 'refresh' }, bridgeToken, 409);
  assert.equal(mock.requests.length, 0);
  const pending = request(s, set('4'));
  await mock.entered;
  try {
    assert.equal((await request(s, set('1'), bridgeToken, 409)).error, 'IDLE_BUSY');
    assert.equal((await request(s)).enabled, false);
  } finally { mock.release(); }
  const old = await pending;
  for (const [key, status, error] of [['2', 502, 'IDLE_FETCH_FAILED'], ['3', 422, 'IDLE_TOO_LARGE'],
    ['5', 502, 'IDLE_FETCH_FAILED'], ['6', 422, 'IDLE_EMPTY']] as const) {
    const result = await request(s, set(key), bridgeToken, status);
    assert.equal(result.error, error);
    if (error === 'IDLE_EMPTY') assert.equal(result.skipped, 1);
  }
  s.server.db.exec('PRAGMA query_only = ON');
  assert.equal((await request(s, { action: 'shuffle', shuffle: true }, bridgeToken, 500)).error, 'IDLE_SAVE_FAILED');
  assert.deepEqual(await request(s), old);
});

test('上游超时不会触发部分更新或留下占用锁', async (t) => {
  const mock = await mockNetease(t);
  const playlistFetch: typeof fetch = (url, init) => {
    if (url instanceof URL && url.searchParams.get('id') === '7') {
      return Promise.reject(new DOMException('模拟超时', 'TimeoutError'));
    }
    return mock.playlistFetch(url, init);
  };
  const s = await startServer({ channel: channelConfig(), bridgeToken }, { playlistFetch });
  t.after(() => s.server.close());
  const failed = await request(s, { action: 'set', source: '7' }, bridgeToken, 504);
  assert.equal(failed.error, 'IDLE_TIMEOUT');
  assert.equal((await request(s)).enabled, false);
  assert.equal((await request(s, { action: 'set', source: '1' })).sourceId, '1');
});

test('插件断开后取消在途拉取，旧结果不能覆盖新来源', { timeout: 5000 }, async (t) => {
  const mock = await mockNetease(t);
  const s = await startServer({ channel: channelConfig(), bridgeToken }, mock);
  t.after(() => s.server.close());
  const client = new AbortController();
  const pending = fetch(s.httpUrl + path, { method: 'POST', signal: client.signal,
    headers: { 'content-type': 'application/json', authorization: `Bearer ${bridgeToken}` },
    body: JSON.stringify({ action: 'set', source: '4' }) });
  await mock.entered;
  client.abort();
  await assert.rejects(pending, { name: 'AbortError' });
  await mock.aborted;
  assert.equal((await request(s)).enabled, false);
  const next = await request(s, { action: 'set', source: '1' });
  mock.release();
  assert.deepEqual(await request(s), next);
});

test('未启用桥接或频道时拒绝读写', async (t) => {
  for (const [token, status] of [['', 503], [bridgeToken, 404]] as const) {
    const s = await startServer({ bridgeToken: token });
    t.after(() => s.server.close());
    await request(s, undefined, bridgeToken, status);
    await request(s, { action: 'refresh' }, bridgeToken, status);
  }
});

test('环境变量旧 mpsync 文件保留 cursor、shuffle 覆盖与文件刷新；热更新优先于文件', async (t) => {
  const dir = tempDir(t);
  const file = join(dir, 'mpsync-idle.json');
  const save = (name: string) => writeFileSync(file, JSON.stringify({ name, cursor: 1, shuffle: true,
    tracks: [1, 2].map((songId) => ({ songId, name: `曲 ${songId}`, duration: 120000, artist: '甲,乙' })) }));
  save('旧歌单');
  const config = { bridgeToken, dbPath: join(dir, 'test.db'), channel: loadConfig({ YUISYNC_CHANNEL_ENABLED: 'true',
    YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH: file, YUISYNC_CHANNEL_IDLE_SHUFFLE: 'false' }).channel };
  const mock = await mockNetease(t);
  const s = await startServer(config, mock);
  t.after(() => s.server.close());
  const initial = await request(s);
  assert.equal(initial.source, 'file');
  assert.equal(initial.name, '旧歌单');
  assert.equal(initial.shuffle, false);
  s.server.rooms.officialControl('resume');
  assert.equal(s.server.rooms.officialRoom()?.timeline.currentItem?.track.trackId, '2');
  save('新文件');
  assert.equal((await request(s, { action: 'refresh' })).name, '新文件');
  const updated = await request(s, { action: 'set', source: '1', shuffle: true });
  await s.server.close();
  const restored = await startServer(config, mock);
  t.after(() => restored.server.close());
  assert.deepEqual(await request(restored), updated);
});
