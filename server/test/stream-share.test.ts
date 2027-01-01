import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { test, type TestContext } from 'node:test';
import { loadConfig } from '../src/config.js';
import type { PlaybackHealth, TrackRef } from '../src/protocol.js';
import { RoomManager } from '../src/room/room-manager.js';
import { isShareableStreamUrl } from '../src/room/stream-share.js';
import { channelConfig, sleep, startServer, TestClient, type Started } from './helpers.js';

const SIGNATURE = 'SIGNATURE0123456789';
const URL_A = `https://m701.music.126.net/20270101120000/abc/jdymusic/obj/w5/1/2/song.mp3?vuutv=${SIGNATURE}`;
const TTL = 1_200_000;
const ncm = (id: string, durationMs = 240_000): TrackRef =>
  ({ source: 'netease', trackId: id, title: `歌 ${id}`, artists: ['歌手'], durationMs });

test('直链校验：只接受网易云音频 CDN 的 https mp3 地址', () => {
  for (const ok of [
    URL_A,
    'https://m7.music.126.net/a/b.mp3',
    'https://m10.music.126.net/20180104125640/930a/ymusic/0fd6/a87.mp3',
    'https://m801c.music.126.net/a/b.mp3?vuutv=a%2Bb/c==',
  ]) assert.equal(isShareableStreamUrl(ok), true, ok);
  for (const bad of [
    undefined, 1, '', 'not a url',
    'http://m701.music.126.net/a/b.mp3',
    'https://p1.music.126.net/a/b.mp3',
    'https://music.163.com/a/b.mp3',
    'https://m701.music.126.net.evil.com/a/b.mp3',
    'https://evil.com/m701.music.126.net/b.mp3',
    'https://m701.music.126.net@evil.com/b.mp3',
    'https://user:pw@m701.music.126.net/b.mp3',
    'https://m701.music.126.net:8443/b.mp3',
    'https://m701.music.126.net:443/b.mp3',
    'https://59.111.1.1/b.mp3',
    'https://[::1]/b.mp3',
    'https://m701.music.126.net/b.jpg',
    'https://m701.music.126.net/b.flac',
    'https://m701.music.126.net/b.mp3#x',
    'https://m701.music.126.net/b.mp3\n',
    'https://m701.music.126.net/a b.mp3',
    'https://m701.music.126.net\\@evil.com/b.mp3',
    'https://m701.music.126.net/b.mp3?MUSIC_U=x',
    'https://m701.music.126.net/b.mp3?%4dUSIC_U=x',
    'https://m701.music.126.net/b.mp3?%254dUSIC_U=x',
    'https://m701.music.126.net/b.mp3?__csrf=x',
    'https://m701.music.126.net/b.mp3?cookie=x',
    'https://m701.music.126.net/b.mp3?x=%zz',
    `https://m701.music.126.net/${'a'.repeat(2048)}.mp3`,
  ]) assert.equal(isShareableStreamUrl(bad), false, String(bad));
});

test('开关默认关闭，只有显式真值才开启', () => {
  assert.equal(loadConfig({}).allowStreamShare, false);
  assert.equal(loadConfig({ YUISYNC_ALLOW_STREAM_SHARE: 'false' }).allowStreamShare, false);
  assert.equal(loadConfig({ YUISYNC_ALLOW_STREAM_SHARE: 'typo' }).allowStreamShare, false);
  assert.equal(loadConfig({ YUISYNC_ALLOW_STREAM_SHARE: 'true' }).allowStreamShare, true);
});

// ---------- RoomManager 级：状态与清理 ----------

interface Sent { to: string; op: string; d: any }

const actor = (uuid: string) => ({ uuid, username: uuid.toUpperCase() });
const [A, B, C] = [actor('a'), actor('b'), actor('c')];

function setup(t: TestContext, opts: { track?: TrackRef; visibility?: string; members?: Array<typeof A> } = {}) {
  const sent: Sent[] = [];
  let skew = 0;
  const rm = new RoomManager({
    reconnectGraceMs: 30_000, emptyRoomGraceMs: 10, maxRoomMembers: 10, maxQueueLength: 100, blockedWords: [],
    allowStreamShare: true, streamShareAskTimeoutMs: 40, now: () => Date.now() + skew,
  }, (op, d) => (to) => { sent.push({ to, op, d }); });
  t.after(() => rm.close());
  rm.createRoom(A, { visibility: opts.visibility ?? 'FRIENDS' });
  const room = rm.roomOf(A.uuid)!;
  for (const m of opts.members ?? [B]) rm.joinRoom(m, { roomId: room.roomId });
  rm.queueAddBatch(A, { tracks: [opts.track ?? ncm('1'), ncm('2')] });
  const item = () => room.timeline.currentItem!.itemId;
  const report = (who: typeof A, health: PlaybackHealth, extra = {}) =>
    rm.reportHealth(who, { roomId: room.roomId, itemId: item(), health, ...extra });
  const need = (who: typeof A, extra = {}) => {
    report(who, 'UNAVAILABLE_VIP');
    return rm.requestStreamShare(who, { roomId: room.roomId, itemId: item(), ...extra });
  };
  const offer = (who: typeof A, extra = {}) =>
    rm.offerStreamShare(who, { roomId: room.roomId, itemId: item(), streamUrl: URL_A, expiresInMs: TTL, ...extra });
  const to = (who: typeof A, op: string) => sent.filter((s) => s.to === who.uuid && s.op === op).map((s) => s.d);
  const holds = () => rm.streamShare!.holds(room.roomId);
  return { rm, room, item, report, need, offer, to, sent, holds, advance: (ms: number) => { skew += ms; } };
}

const code = (c: string) => (err: any) => err.code === c && !String(err.message).includes('126.net');

test('好友房：只问一名可播成员，直链只发给请求者，后来的成员复用同一条', (t) => {
  const x = setup(t, { members: [B, C] });
  x.report(A, 'READY');
  assert.equal(x.need(B).status, 'PENDING');
  assert.equal(x.need(C).status, 'PENDING');
  assert.deepEqual(x.to(A, 'STREAM_SHARE_NEEDED'), [{ roomId: x.room.roomId, itemId: x.item(), refresh: false }]);
  const ack = x.offer(A);
  assert.equal(ack.accepted, true);
  assert.ok(!JSON.stringify(ack).includes('126.net'), 'ACK 会进入 reqId 重放缓存，不得带直链');
  for (const who of [B, C]) {
    const [grant] = x.to(who, 'STREAM_SHARE_GRANT');
    assert.equal(grant.streamUrl, URL_A);
    assert.equal(grant.itemId, x.item());
    assert.ok(grant.expiresInMs > 0 && grant.expiresInMs <= TTL);
  }
  assert.equal(x.to(A, 'STREAM_SHARE_GRANT').length, 0);

  const D = actor('d');
  x.rm.joinRoom(D, { roomId: x.room.roomId });
  const late = x.need(D);
  assert.equal(late.status, 'READY');
  assert.ok(!JSON.stringify(late).includes('126.net'));
  assert.equal(x.to(D, 'STREAM_SHARE_GRANT')[0].streamUrl, URL_A);
  assert.equal(x.to(A, 'STREAM_SHARE_NEEDED').length, 1, '不重复询问提供者');
  assert.ok(!JSON.stringify(x.room.snapshot(Date.now())).includes(SIGNATURE), '快照不含直链');
});

test('提供者晚于请求者就绪时补问；不应答则换下一名', async (t) => {
  const x = setup(t, { members: [B, C] });
  assert.equal(x.need(B).status, 'NONE');
  x.report(A, 'READY');
  x.report(C, 'READY');
  assert.equal(x.to(A, 'STREAM_SHARE_NEEDED').length, 1);
  assert.equal(x.to(C, 'STREAM_SHARE_NEEDED').length, 0);
  await sleep(80);
  assert.equal(x.to(C, 'STREAM_SHARE_NEEDED').length, 1);
  x.offer(C);
  assert.equal(x.to(B, 'STREAM_SHARE_GRANT').length, 1);
});

test('非法上报一律拒收，错误信息不含直链', (t) => {
  const x = setup(t, { members: [B, C] });
  x.report(A, 'READY');
  x.report(C, 'READY');
  assert.throws(() => x.offer(A), code('STALE_STATE'), '未被询问不得主动上报');
  x.need(B);
  for (const extra of [
    { streamUrl: 'https://evil.example/a.mp3' },
    { streamUrl: 'https://59.111.1.1/a.mp3' },
    { streamUrl: 'https://u:p@m701.music.126.net/a.mp3' },
    { streamUrl: 'https://m701.music.126.net:8080/a.mp3' },
    { streamUrl: `${URL_A}&MUSIC_U=secret` },
    { cookie: 'x' },
    { MUSIC_U: 'x' },
    { freeTrialInfo: { start: 0, end: 30_000 } },
  ]) assert.throws(() => x.offer(A, extra), code('FORBIDDEN_PAYLOAD'), JSON.stringify(extra));
  for (const expiresInMs of [0, -1, 1.5, '1200000', undefined]) {
    assert.throws(() => x.offer(A, { expiresInMs }), code('INVALID_PAYLOAD'));
  }
  assert.throws(() => x.offer(A, { itemId: 'q_999' }), code('STALE_STATE'));
  assert.throws(() => x.offer(A, { roomId: 'rm_other' }), code('STALE_STATE'));
  assert.throws(() => x.offer(C), code('STALE_STATE'), '只接受被询问者');
  assert.throws(() => x.offer(B), code('PERMISSION_DENIED'), '自己不可播的成员不能提供');
  assert.equal(x.holds(), false);
  assert.equal(x.to(B, 'STREAM_SHARE_GRANT').length, 0);
});

test('请求条件：必须是当前网易云曲目且本人确实缺 VIP', (t) => {
  const x = setup(t);
  const ask = (itemId = x.item()) => x.rm.requestStreamShare(B, { itemId });
  assert.throws(() => ask(), code('STALE_STATE'), '未上报不可播');
  x.report(B, 'UNAVAILABLE_COPYRIGHT');
  assert.throws(() => ask(), code('STALE_STATE'), '无版权不走共享');
  x.report(B, 'UNAVAILABLE_VIP');
  assert.throws(() => ask('q_999'), code('STALE_STATE'));

  const other = setup(t, { track: { ...ncm('tone-a'), source: 'test' } });
  other.report(A, 'READY');
  assert.throws(() => other.need(B), code('INVALID_PAYLOAD'));
});

test('公开房拒绝；好友房转公开立即清空，转回后也不复用旧直链', (t) => {
  const pub = setup(t, { visibility: 'PUBLIC' });
  pub.report(A, 'READY');
  assert.throws(() => pub.need(B), code('PERMISSION_DENIED'));
  assert.throws(() => pub.offer(A), code('PERMISSION_DENIED'));
  assert.equal(pub.room.snapshot(0).streamShare, false);

  const x = setup(t);
  x.report(A, 'READY');
  x.need(B);
  x.offer(A);
  x.report(B, 'READY', { sharedStream: true });
  assert.equal(x.holds(), true);
  x.rm.updateSettings(A, { visibility: 'PUBLIC' });
  assert.equal(x.holds(), false);
  assert.equal(x.to(B, 'ROOM_SETTINGS_UPDATED').at(-1).streamShare, false);
  assert.equal(x.room.snapshot(0).members.some((m) => m.sharedStream), false);
  assert.throws(() => x.need(B), code('PERMISSION_DENIED'));
  assert.throws(() => x.offer(A), code('PERMISSION_DENIED'));
  x.rm.updateSettings(A, { visibility: 'FRIENDS' });
  assert.equal(x.need(B).status, 'PENDING');
  assert.equal(x.to(B, 'STREAM_SHARE_GRANT').length, 1);
});

test('切歌、停播、提供者离房、房间回收均清空；暂停与 Seek 保留', async (t) => {
  const share = (x: ReturnType<typeof setup>) => {
    x.report(A, 'READY');
    x.need(B);
    x.offer(A);
    x.report(B, 'READY', { sharedStream: true });
    assert.equal(x.holds(), true);
  };
  const x = setup(t);
  share(x);
  x.rm.pause(A, {});
  x.rm.seek(A, { positionMs: 1000 });
  x.rm.play(A, {});
  assert.equal(x.holds(), true);
  x.rm.skip(A, {});
  assert.equal(x.holds(), false, '切歌');
  share(x);
  x.rm.skip(A, {});
  assert.equal(x.room.timeline.status, 'STOPPED');
  assert.equal(x.holds(), false, '停播');

  const y = setup(t);
  // 清掉待播，避免提供者离房后「全员不可播」自动跳到下一首。
  for (const q of [...y.room.queue]) y.rm.queueRemove(A, { itemId: q.itemId });
  share(y);
  const [grant] = y.to(B, 'STREAM_SHARE_GRANT');
  y.rm.leaveRoom(A);
  assert.equal(y.holds(), false, '提供者离房');
  assert.deepEqual(y.to(B, 'STREAM_SHARE_REVOKED'), [{ roomId: y.room.roomId, itemId: y.item(), shareId: grant.shareId }]);
  assert.equal(y.need(B).status, 'NONE', '没有其他人可提供；共享收听者不能当提供者');

  const z = setup(t);
  share(z);
  z.rm.leaveRoom(B);
  z.rm.leaveRoom(A);
  await sleep(40);
  assert.equal(z.rm.getRoom(z.room.roomId), undefined);

  // 直接走释放路径（提供者未离房），证明它自己会清空。
  const w = setup(t);
  share(w);
  w.rm.close();
  assert.equal(w.holds(), false, '释放房间');
});

test('等待期间不再缺 VIP 即失去资格：停止询问，迟到的直链不收也不发', (t) => {
  for (const health of ['UNAVAILABLE_COPYRIGHT', 'ERROR', 'READY', 'BUFFERING'] as const) {
    const x = setup(t, { members: [B, C] });
    x.report(A, 'READY');
    x.need(B);
    x.report(B, health);
    assert.throws(() => x.offer(A), code('STALE_STATE'), health);
    assert.equal(x.holds(), false, health);
    assert.equal(x.to(B, 'STREAM_SHARE_GRANT').length, 0, health);
    // 仍有人等待时照常发给他，但不发给已失去资格的人。
    x.need(B);
    x.need(C);
    x.report(B, health);
    x.offer(A);
    assert.equal(x.to(C, 'STREAM_SHARE_GRANT').length, 1, health);
    assert.equal(x.to(B, 'STREAM_SHARE_GRANT').length, 0, health);
  }
  const y = setup(t, { members: [B, C] });
  y.report(A, 'READY');
  y.need(B);
  y.rm.leaveRoom(B);
  assert.throws(() => y.offer(A), code('STALE_STATE'), '最后一名等待者离房');
});

test('一人刷新后提供者离房：新旧直链的持有者都收到各自编号的撤销，离线者恢复时补发', (t) => {
  const x = setup(t, { members: [B, C, actor('d')] });
  const D = actor('d');
  for (const q of [...x.room.queue]) x.rm.queueRemove(A, { itemId: q.itemId });
  x.report(A, 'READY');
  x.need(B);
  x.need(C);
  x.need(D);
  x.offer(A);
  const old = x.to(B, 'STREAM_SHARE_GRANT')[0].shareId;
  for (const who of [C, D]) x.report(who, 'READY', { sharedStream: true });
  x.need(B, { staleShareId: old });
  x.offer(A);
  const fresh = x.to(B, 'STREAM_SHARE_GRANT')[1].shareId;
  assert.notEqual(fresh, old);
  x.rm.onDisconnect(D.uuid);
  x.rm.leaveRoom(A);
  const revoked = (who: typeof A) => x.to(who, 'STREAM_SHARE_REVOKED').map((d) => d.shareId);
  assert.deepEqual(revoked(B), [fresh]);
  assert.deepEqual(revoked(C), [old]);
  assert.deepEqual(revoked(D), []);
  x.rm.resumeRoom(D, { roomId: x.room.roomId });
  assert.deepEqual(revoked(D), [old]);
  // 撤销帧发出时连接可能已在断开，没有送达确认：之后每次恢复都重发，直到换发或切歌。
  x.rm.onDisconnect(C.uuid);
  x.rm.resumeRoom(C, { roomId: x.room.roomId });
  assert.deepEqual(revoked(C), [old, old]);
  x.rm.resumeRoom(C, { roomId: x.room.roomId });
  assert.deepEqual(revoked(C), [old, old, old], '新连接接替旧连接：成员一直 ONLINE 也要重发');
  x.rm.joinRoom(A, { roomId: x.room.roomId });
  x.report(A, 'READY');
  x.need(C);
  x.offer(A);
  x.rm.onDisconnect(C.uuid);
  x.rm.resumeRoom(C, { roomId: x.room.roomId });
  assert.deepEqual(revoked(C), [old, old, old], '已换发新直链，不再重发旧撤销');
});

test('转公开再转回：共享标记不复活，持有者收到撤销', (t) => {
  const x = setup(t);
  x.report(A, 'READY');
  x.need(B);
  x.offer(A);
  x.report(B, 'READY', { sharedStream: true });
  const shared = () => x.room.snapshot(0).members.some((m) => m.sharedStream);
  assert.equal(shared(), true);
  x.rm.updateSettings(A, { visibility: 'PUBLIC' });
  x.rm.updateSettings(A, { visibility: 'FRIENDS' });
  assert.equal(shared(), false);
  assert.equal(x.holds(), false);
  assert.equal(x.to(B, 'STREAM_SHARE_REVOKED').length, 1);
});

test('提供者断线恢复后须重新上报可播，随后可再次被询问；直链在宽限期内保留', (t) => {
  const x = setup(t, { members: [B, C] });
  x.report(A, 'READY');
  x.need(B);
  x.rm.onDisconnect(A.uuid);
  x.rm.resumeRoom(A, { roomId: x.room.roomId });
  assert.throws(() => x.offer(A), code('PERMISSION_DENIED'), '未重新上报');
  x.report(A, 'READY');
  assert.equal(x.to(A, 'STREAM_SHARE_NEEDED').length, 2);
  x.offer(A);
  x.report(B, 'READY', { sharedStream: true });
  x.rm.onDisconnect(A.uuid);
  assert.equal(x.holds(), true);
  assert.equal(x.need(C).status, 'READY');
});

test('真实到期定时器：清空直链，下次询问要求重新解析', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  const x = setup(t);
  x.report(A, 'READY');
  x.need(B);
  x.offer(A, { expiresInMs: 15_000 });
  t.mock.timers.tick(14_999);
  assert.equal(x.holds(), true);
  t.mock.timers.tick(1);
  assert.equal(x.holds(), false);
  x.need(B);
  assert.equal(x.to(A, 'STREAM_SHARE_NEEDED').at(-1).refresh, true);
});

test('开启共享不影响全员不可播自动跳过', (t) => {
  const x = setup(t);
  const first = x.item();
  x.report(A, 'READY');
  x.need(B);
  assert.equal(x.item(), first);
  x.rm.leaveRoom(A);
  assert.notEqual(x.item(), first, '只剩缺 VIP 的成员');
  assert.equal(x.holds(), false);
});

test('失效重取：旧 shareId 触发刷新，别人的旧编号不影响现有直链；到期不再下发', (t) => {
  const x = setup(t, { members: [B, C] });
  x.report(A, 'READY');
  x.need(B);
  x.offer(A);
  const first = x.to(B, 'STREAM_SHARE_GRANT')[0].shareId;
  assert.equal(x.need(B, { staleShareId: first }).status, 'PENDING');
  assert.equal(x.to(A, 'STREAM_SHARE_NEEDED').at(-1).refresh, true);
  x.offer(A);
  assert.equal(x.need(C, { staleShareId: first }).status, 'READY', '已刷新过的不再重复刷新');
  x.advance(TTL);
  assert.equal(x.need(C).status, 'PENDING', '到期后重新询问');
  assert.equal(x.to(C, 'STREAM_SHARE_GRANT').length, 1);
});

test('请求限流', (t) => {
  const x = setup(t);
  for (let i = 0; i < 20; i++) x.need(B);
  assert.throws(() => x.need(B), code('RATE_LIMITED'));
});

// ---------- 网关级 ----------

async function friendsRoom(s: Started, names: [string, string]) {
  const a = await TestClient.login(s.wsUrl, s.httpUrl, names[0]);
  const b = await TestClient.login(s.wsUrl, s.httpUrl, names[1]);
  const snap = await a.request('ROOM_CREATE', { visibility: 'PUBLIC' });
  const roomId: string = snap.d.roomId;
  await b.request('ROOM_JOIN', { roomId });
  await a.request('ROOM_UPDATE_SETTINGS', { visibility: 'FRIENDS' });
  await a.request('QUEUE_ADD', { track: ncm('186016') });
  const itemId: string = (await b.next('ROOM_TIMELINE_UPDATE')).d.timeline.currentItem.itemId;
  await a.request('MEMBER_HEALTH_REPORT', { roomId, itemId, health: 'READY' });
  await b.request('MEMBER_HEALTH_REPORT', { roomId, itemId, health: 'UNAVAILABLE_VIP' });
  return { a, b, roomId, itemId, offer: { roomId, itemId, streamUrl: URL_A, expiresInMs: TTL } };
}

test('默认关闭：帧里没有新字段，上报与请求按旧版方式拒绝', async () => {
  const s = await startServer();
  try {
    const { a, b, roomId, itemId, offer } = await friendsRoom(s, ['OffA', 'OffB']);
    const snap = await a.request('ROOM_RESUME', { roomId });
    assert.equal('streamShare' in snap.d, false);
    assert.equal('streamShare' in (await b.next('ROOM_SETTINGS_UPDATED')).d, false);
    assert.equal((await a.request('STREAM_SHARE_OFFER', offer)).d.code, 'FORBIDDEN_PAYLOAD');
    assert.equal((await b.request('STREAM_SHARE_REQUEST', { roomId, itemId })).d.code, 'UNKNOWN_OP');
    await b.request('MEMBER_HEALTH_REPORT', { roomId, itemId, health: 'READY', sharedStream: true });
    assert.equal('sharedStream' in (await a.next((f) => f.op === 'ROOM_MEMBER_UPDATE' && f.d.member.playbackHealth === 'READY'
      && f.d.member.username === 'OffB')).d.member, false);
    await b.expectNone((f) => f.op.startsWith('STREAM_SHARE'), 100);
    await a.close();
    await b.close();
  } finally {
    await s.server.close();
  }
});

test('开启后：端到端下发；其他操作仍全量拦截；公开列表与桥接不含直链；官方频道禁用', async () => {
  const token = 't'.repeat(32);
  const s = await startServer({ allowStreamShare: true, bridgeToken: token, channel: channelConfig() });
  try {
    const { a, b, roomId, itemId, offer } = await friendsRoom(s, ['OnA', 'OnB']);
    // 原始收帧记录：TestClient.frames 会被 next() 取走，不能用来证明「从未收到」。
    const raw = { a: [] as string[], b: [] as string[] };
    a.ws.on('message', (m) => raw.a.push(m.toString()));
    b.ws.on('message', (m) => raw.b.push(m.toString()));
    assert.equal((await b.request('STREAM_SHARE_REQUEST', { roomId, itemId }, 'ask-1')).d.status, 'PENDING');
    await a.next('STREAM_SHARE_NEEDED');
    for (const extra of [{ cookie: 'MUSIC_U=1' }, { streamUrl: 'https://evil.example/a.mp3' }]) {
      const err = await a.request('STREAM_SHARE_OFFER', { ...offer, ...extra });
      assert.equal(err.d.code, 'FORBIDDEN_PAYLOAD');
      assert.ok(!JSON.stringify(err).includes('evil.example'));
    }
    assert.equal((await a.request('STREAM_SHARE_OFFER', offer, 'offer-1')).d.accepted, true);
    assert.equal((await b.next('STREAM_SHARE_GRANT')).d.streamUrl, URL_A);
    // 重放同一 reqId 只得到缓存的 ACK，不会再次下发直链。
    assert.equal((await a.request('STREAM_SHARE_OFFER', offer, 'offer-1')).d.accepted, true);
    assert.equal((await b.request('STREAM_SHARE_REQUEST', { roomId, itemId }, 'ask-1')).d.status, 'PENDING');
    assert.equal(raw.b.filter((f) => f.includes(SIGNATURE)).length, 1);
    await b.request('MEMBER_HEALTH_REPORT', { roomId, itemId, health: 'READY', sharedStream: true });
    await a.next((f) => f.op === 'ROOM_MEMBER_UPDATE' && f.d.member.sharedStream === true);

    // 既有操作的禁止内容扫描没有放宽。
    for (const [op, d] of [
      ['QUEUE_ADD', { track: { ...ncm('1'), url: URL_A } }],
      ['QUEUE_ADD', { track: { ...ncm('1'), title: URL_A } }],
      ['STREAM_SHARE_REQUEST', { roomId, itemId, streamUrl: URL_A }],
      ['MEMBER_HEALTH_REPORT', { health: 'READY', streamUrl: URL_A }],
      ['TIME_PING', { t0: 1, cookie: 'x' }],
    ] as const) assert.equal((await a.request(op, d)).d.code, 'FORBIDDEN_PAYLOAD', op);

    const headers = { authorization: `Bearer ${token}` };
    for (const path of ['/api/v1/rooms/public', '/api/v1/bridge/status', `/api/v1/bridge/rooms/${roomId}`]) {
      const res = await fetch(s.httpUrl + path, { headers });
      const text = await res.text();
      assert.equal(res.status, 200, path);
      // 桥接两个接口都应带出当前曲目，证明检查的是真实数据。
      if (path.includes('bridge')) assert.ok(text.includes('186016'), path);
      assert.ok(!/126\.net|streamShare|sharedStream/.test(text), path);
    }
    const bridged = await fetch(`${s.httpUrl}/api/v1/bridge/channel/control`, {
      method: 'POST', headers: { ...headers, 'content-type': 'application/json' },
      body: JSON.stringify({ action: 'pause', streamUrl: URL_A }),
    });
    assert.equal(bridged.status, 400);
    assert.ok(raw.a.length > 0 && !raw.a.some((f) => f.includes(SIGNATURE)), '直链只发给请求者');

    const radio = await a.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(radio.d.streamShare, false);
    await a.request('QUEUE_ADD', { track: ncm('9') });
    const current = (await a.next('ROOM_TIMELINE_UPDATE')).d.timeline.currentItem.itemId;
    const channelOffer = { ...offer, roomId: radio.d.roomId, itemId: current };
    assert.equal((await a.request('STREAM_SHARE_OFFER', channelOffer)).d.code, 'PERMISSION_DENIED');
    await a.close();
    await b.close();
  } finally {
    await s.server.close();
  }
});

test('最详细日志级别下也不打印直链或签名参数', async () => {
  const child = spawn(process.execPath, [fileURLToPath(new URL('../src/index.js', import.meta.url))], {
    env: {
      ...process.env, PORT: '0', HOST: '127.0.0.1', YUISYNC_DEV_AUTH: 'true', YUISYNC_DB_PATH: ':memory:',
      LOG_LEVEL: 'trace', YUISYNC_ALLOW_STREAM_SHARE: 'true',
    },
  });
  let out = '';
  child.stdout.on('data', (d) => { out += d; });
  child.stderr.on('data', (d) => { out += d; });
  try {
    let url: string | undefined;
    for (let i = 0; i < 200 && !url; i++) {
      await sleep(50);
      url = /"httpUrl":"([^"]+)"/.exec(out)?.[1];
    }
    assert.ok(url, '服务端未启动');
    const s = { httpUrl: url, wsUrl: `${url.replace('http', 'ws')}/ws?v=1` } as Started;
    const { a, b, roomId, itemId, offer } = await friendsRoom(s, ['LogA', 'LogB']);
    await b.request('STREAM_SHARE_REQUEST', { roomId, itemId });
    await a.next('STREAM_SHARE_NEEDED');
    await a.request('STREAM_SHARE_OFFER', { ...offer, streamUrl: `${URL_A}&cookie=LEAKED` });
    await a.request('STREAM_SHARE_OFFER', offer);
    await b.next('STREAM_SHARE_GRANT');
    await a.close();
    await b.close();
    await sleep(100);
    assert.match(out, /YUISYNC_ALLOW_STREAM_SHARE/);
    assert.doesNotMatch(out, /126\.net|SIGNATURE0123456789|LEAKED/);
  } finally {
    child.kill();
  }
});
