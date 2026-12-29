import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';
import { sleep, startServer, TestClient, testTrack, type Frame, type Started } from './helpers.js';

test('同房广播仅编码一次，下一次广播不复用旧内容', async (t) => {
  const s = await startServer();
  t.after(() => s.server.close());
  const a = await TestClient.login(s.wsUrl, s.httpUrl, 'GroupA');
  const b = await TestClient.login(s.wsUrl, s.httpUrl, 'GroupB');
  const send = (title: string) => {
    let reads = 0;
    const deliver = s.server.gateway.prepareBroadcast('ROOM_QUEUE_UPDATE', {
      get title() { reads++; return title; },
    });
    deliver(a.uuid);
    deliver(b.uuid);
    assert.equal(reads, 1);
  };
  send('first');
  send('second');
  for (const client of [a, b]) {
    assert.equal((await client.next('ROOM_QUEUE_UPDATE')).d.title, 'first');
    assert.equal((await client.next('ROOM_QUEUE_UPDATE')).d.title, 'second');
  }
});

const timelineOf = (f: Frame) => f.d.timeline as {
  stateVersion: number;
  status: string;
  currentItem: { itemId: string; track: { trackId: string; durationMs: number } } | null;
  anchorServerTimeMs: number;
  anchorPositionMs: number;
};

describe('双客户端同房间：权威时间轴', () => {
  let s: Started;
  let host: TestClient;
  let guest: TestClient;
  let roomId = '';
  let roomCode = '';

  before(async () => {
    s = await startServer();
    host = await TestClient.login(s.wsUrl, s.httpUrl, 'HostA');
    guest = await TestClient.login(s.wsUrl, s.httpUrl, 'GuestB');
  });
  after(async () => {
    await host.close();
    await guest.close();
    await s.server.close();
  });
  beforeEach(async () => {
    // 等上一用例的广播落地后清空缓存帧，每个用例只断言自己触发的事件。
    await sleep(30);
    host.frames.length = 0;
    guest.frames.length = 0;
  });

  test('房主建房：6 位房间码、默认权限、空闲时间轴', async () => {
    const snap = await host.request('ROOM_CREATE', { name: '一起听', visibility: 'PUBLIC' });
    assert.equal(snap.op, 'ROOM_SNAPSHOT');
    assert.match(snap.d.roomCode, /^[A-Z2-9]{6}$/);
    assert.match(snap.d.roomId, /^rm_/);
    assert.deepEqual(snap.d.permissions, { membersCanAddQueue: true, membersCanControl: false });
    assert.equal(snap.d.hostUuid, host.uuid);
    assert.equal(snap.d.timeline.status, 'STOPPED');
    assert.equal(snap.d.timeline.stateVersion, 0);
    roomId = snap.d.roomId;
    roomCode = snap.d.roomCode;
  });

  test('成员用房间码加入（大小写不敏感），房主收到 ROOM_MEMBER_JOIN', async () => {
    const snap = await guest.request('ROOM_JOIN', { roomCode: roomCode.toLowerCase() });
    assert.equal(snap.op, 'ROOM_SNAPSHOT');
    assert.equal(snap.d.roomId, roomId);
    assert.equal(snap.d.members.length, 2);
    const join = await host.next('ROOM_MEMBER_JOIN');
    assert.equal(join.d.member.uuid, guest.uuid);
    assert.equal(join.d.member.isHost, false);
  });

  test('加入不存在的房间返回 ROOM_NOT_FOUND', async () => {
    const outsider = await TestClient.login(s.wsUrl, s.httpUrl, 'Outsider');
    const err = await outsider.request('ROOM_JOIN', { roomCode: 'ZZZZZZ' });
    assert.equal(err.d.code, 'ROOM_NOT_FOUND');
    await outsider.close();
  });

  test('成员点歌：空闲自动切入播放，双方收到同一时间轴', async () => {
    const ack = await guest.request('QUEUE_ADD', { track: testTrack('tone-a') });
    assert.equal(ack.op, 'ACK');
    assert.equal(ack.d.stateVersion, 1);
    const [th, tg] = await Promise.all([host.next('ROOM_TIMELINE_UPDATE'), guest.next('ROOM_TIMELINE_UPDATE')]);
    assert.deepEqual(th.d, tg.d);
    const tl = timelineOf(th);
    assert.equal(tl.status, 'PLAYING');
    assert.equal(tl.currentItem?.track.trackId, 'tone-a');
    assert.equal(tl.anchorPositionMs, 0);
    assert.equal(tl.stateVersion, 1);
    assert.ok(Math.abs(tl.anchorServerTimeMs - Date.now()) < 1000);
    // 再点一首进入待播队列，不改变 stateVersion。
    const ack2 = await host.request('QUEUE_ADD', { track: testTrack('tone-b') });
    assert.equal(ack2.d.stateVersion, 1);
    const q = await guest.next((f) => f.op === 'ROOM_QUEUE_UPDATE' && f.d.queue.length === 1);
    assert.equal(q.d.queue[0].track.trackId, 'tone-b');
    assert.equal(q.d.queue[0].addedByName, 'HostA');
  });

  test('成员默认无控制权：暂停/Seek/切歌被拒，时间轴不变', async () => {
    for (const op of ['PLAYBACK_PAUSE', 'PLAYBACK_SEEK', 'PLAYBACK_SKIP']) {
      const err = await guest.request(op, { positionMs: 1000 });
      assert.equal(err.op, 'ERROR', op);
      assert.equal(err.d.code, 'PERMISSION_DENIED', op);
    }
    const err = await guest.request('ROOM_UPDATE_SETTINGS', { permissions: { membersCanControl: true } });
    assert.equal(err.d.code, 'PERMISSION_DENIED');
    await host.expectNone('ROOM_TIMELINE_UPDATE', 150);
  });

  test('房主暂停：冻结位置并递增 stateVersion', async () => {
    await sleep(120);
    const ack = await host.request('PLAYBACK_PAUSE');
    assert.equal(ack.d.stateVersion, 2);
    const tl = timelineOf(await guest.next('ROOM_TIMELINE_UPDATE'));
    await host.next('ROOM_TIMELINE_UPDATE');
    assert.equal(tl.status, 'PAUSED');
    assert.ok(tl.anchorPositionMs >= 100 && tl.anchorPositionMs < 2000, `pos=${tl.anchorPositionMs}`);
    // 重复暂停是幂等的空操作。
    const again = await host.request('PLAYBACK_PAUSE');
    assert.equal(again.d.stateVersion, 2);
  });

  test('房主 Seek：校验范围并广播新锚点', async () => {
    const bad = await host.request('PLAYBACK_SEEK', { positionMs: 999_999 });
    assert.equal(bad.d.code, 'INVALID_PAYLOAD');
    const ack = await host.request('PLAYBACK_SEEK', { positionMs: 60_000 });
    assert.equal(ack.d.stateVersion, 3);
    const tl = timelineOf(await guest.next('ROOM_TIMELINE_UPDATE'));
    await host.next('ROOM_TIMELINE_UPDATE');
    assert.equal(tl.status, 'PAUSED');
    assert.equal(tl.anchorPositionMs, 60_000);
  });

  test('房主播放：从冻结位置继续', async () => {
    const ack = await host.request('PLAYBACK_PLAY');
    assert.equal(ack.d.stateVersion, 4);
    const tl = timelineOf(await guest.next('ROOM_TIMELINE_UPDATE'));
    await host.next('ROOM_TIMELINE_UPDATE');
    assert.equal(tl.status, 'PLAYING');
    assert.equal(tl.anchorPositionMs, 60_000);
  });

  test('乐观并发：expectedStateVersion 过期时返回 STALE_STATE', async () => {
    const err = await host.request('PLAYBACK_SKIP', { expectedStateVersion: 1 });
    assert.equal(err.d.code, 'STALE_STATE');
  });

  test('房主开放 membersCanControl 后成员可切歌', async () => {
    const ack = await host.request('ROOM_UPDATE_SETTINGS', { permissions: { membersCanControl: true } });
    assert.equal(ack.op, 'ACK');
    const upd = await guest.next('ROOM_SETTINGS_UPDATED');
    assert.equal(upd.d.permissions.membersCanControl, true);
    await host.next('ROOM_SETTINGS_UPDATED');

    const skip = await guest.request('PLAYBACK_SKIP', { expectedStateVersion: 4 });
    assert.equal(skip.d.stateVersion, 5);
    const tl = timelineOf(await host.next('ROOM_TIMELINE_UPDATE'));
    await guest.next('ROOM_TIMELINE_UPDATE');
    assert.equal(tl.currentItem?.track.trackId, 'tone-b');
    assert.equal(tl.status, 'PLAYING');
    assert.equal(tl.anchorPositionMs, 0);
  });

  test('关闭点歌权限后成员点歌被拒；房主仍可点歌', async () => {
    // 同时收回控播权：有控播权的成员可以删除任意待播。
    await host.request('ROOM_UPDATE_SETTINGS', { permissions: { membersCanAddQueue: false, membersCanControl: false } });
    await guest.next('ROOM_SETTINGS_UPDATED');
    await host.next('ROOM_SETTINGS_UPDATED');
    const err = await guest.request('QUEUE_ADD', { track: testTrack('tone-c') });
    assert.equal(err.d.code, 'PERMISSION_DENIED');
    const ok = await host.request('QUEUE_ADD', { track: testTrack('tone-c') });
    assert.equal(ok.op, 'ACK');
    await guest.next('ROOM_QUEUE_UPDATE');
    // 无控播权的成员不能移除他人点的歌。
    const rm = await guest.request('QUEUE_REMOVE', { itemId: ok.d.itemId });
    assert.equal(rm.d.code, 'PERMISSION_DENIED');
    const rmHost = await host.request('QUEUE_REMOVE', { itemId: ok.d.itemId });
    assert.equal(rmHost.op, 'ACK');
    const q = await guest.next('ROOM_QUEUE_UPDATE');
    assert.equal(q.d.queue.length, 0);
  });

  test('健康状态上报只在变化时广播', async () => {
    await guest.request('MEMBER_HEALTH_REPORT', { health: 'UNAVAILABLE_VIP' });
    const upd = await host.next('ROOM_MEMBER_UPDATE');
    assert.equal(upd.d.member.playbackHealth, 'UNAVAILABLE_VIP');
    await guest.request('MEMBER_HEALTH_REPORT', { health: 'UNAVAILABLE_VIP' });
    await host.expectNone('ROOM_MEMBER_UPDATE', 150);
    const bad = await guest.request('MEMBER_HEALTH_REPORT', { health: 'WHATEVER' });
    assert.equal(bad.d.code, 'INVALID_PAYLOAD');
  });

  test('拒绝 Cookie / 音频直链等禁止负载', async () => {
    await host.request('ROOM_UPDATE_SETTINGS', { permissions: { membersCanAddQueue: true } });
    const cases = [
      { track: { ...testTrack(), url: 'https://m701.music.126.net/a/b.mp3' } },
      { track: testTrack(), cookie: 'MUSIC_U=abc' },
      { track: { ...testTrack(), title: 'see https://m8.music.126.net/x/y.flac?vuutv=1' } },
      { track: { ...testTrack(), coverUrl: 'https://m701.music.126.net/a/b.m4a' } },
    ];
    for (const d of cases) {
      const err = await guest.request('QUEUE_ADD', d);
      assert.equal(err.op, 'ERROR');
      assert.equal(err.d.code, 'FORBIDDEN_PAYLOAD', JSON.stringify(d));
    }
    // 合法封面图允许，未知字段被白名单丢弃。
    const ok = await guest.request('QUEUE_ADD', {
      track: { ...testTrack('tone-a'), coverUrl: 'https://p1.music.126.net/abc/123.jpg?param=200y200', extra: 1 },
    });
    assert.equal(ok.op, 'ACK');
    const q = await host.next((f) => f.op === 'ROOM_QUEUE_UPDATE' && f.d.queue.length === 1);
    assert.equal(q.d.queue[0].track.extra, undefined);
    assert.equal(q.d.queue[0].track.coverUrl, 'https://p1.music.126.net/abc/123.jpg?param=200y200');
    await guest.next('ROOM_QUEUE_UPDATE');
  });

  test('reqId 幂等：重复请求重放同一响应、不重复执行', async () => {
    const first = await guest.request('QUEUE_ADD', { track: testTrack('tone-b') }, 'dup-1');
    await host.next('ROOM_QUEUE_UPDATE');
    await guest.next('ROOM_QUEUE_UPDATE');
    const second = await guest.request('QUEUE_ADD', { track: testTrack('tone-b') }, 'dup-1');
    assert.deepEqual(second.d, first.d);
    await host.expectNone('ROOM_QUEUE_UPDATE', 150);
  });

  test('公开房间列表只读返回名称、当前曲目、人数', async () => {
    const r = await fetch(`${s.httpUrl}/api/v1/rooms/public`);
    const j = (await r.json()) as { rooms: Array<Record<string, any>> };
    const room = j.rooms.find((x) => x.roomId === roomId);
    assert.ok(room);
    assert.equal(room.name, '一起听');
    assert.equal(room.memberCount, 2);
    assert.equal(room.hostName, 'HostA');
    assert.equal(room.currentTrack.trackId, 'tone-b');
    assert.deepEqual(Object.keys(room.currentTrack).sort(), ['artists', 'durationMs', 'source', 'title', 'trackId']);
    assert.equal(room.roomCode, undefined, '公开列表用 roomId 加入，不暴露房间码');
    await host.request('ROOM_UPDATE_SETTINGS', { visibility: 'FRIENDS' });
    const j2 = (await (await fetch(`${s.httpUrl}/api/v1/rooms/public`)).json()) as { rooms: unknown[] };
    assert.equal(j2.rooms.length, 0);
    // 恢复公开，便于后续陌生成员加入（FRIENDS 房间的访问控制见 social.test）。
    await host.request('ROOM_UPDATE_SETTINGS', { visibility: 'PUBLIC' });
  });

  test('成员离开：房主收到 ROOM_MEMBER_LEAVE；房主离开时顺位转移', async () => {
    const third = await TestClient.login(s.wsUrl, s.httpUrl, 'ThirdC');
    await third.request('ROOM_JOIN', { roomId });
    await third.request('ROOM_LEAVE');
    const leave = await host.next((f) => f.op === 'ROOM_MEMBER_LEAVE' && f.d.uuid === third.uuid);
    assert.equal(leave.d.reason, 'LEFT');
    await third.close();

    await host.request('ROOM_LEAVE');
    const hc = await guest.next('ROOM_HOST_CHANGED');
    assert.equal(hc.d.hostUuid, guest.uuid);
    assert.equal(hc.d.previousHostUuid, host.uuid);
    // 新房主拥有设置权限。
    const ok = await guest.request('ROOM_UPDATE_SETTINGS', { name: '新房主' });
    assert.equal(ok.op, 'ACK');
  });
});

describe('自然播完自动推进', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('到期自动切下一首并递增 stateVersion，队列播完进入 STOPPED', async () => {
    const host = await TestClient.login(s.wsUrl, s.httpUrl, 'AutoHost');
    const guest = await TestClient.login(s.wsUrl, s.httpUrl, 'AutoGuest');
    const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC' });
    await guest.request('ROOM_JOIN', { roomId: snap.d.roomId });

    const started = Date.now();
    await host.request('QUEUE_ADD', { track: testTrack('tone-a', 400) });
    await host.request('QUEUE_ADD', { track: testTrack('tone-b', 300) });
    const t1 = timelineOf(await guest.next('ROOM_TIMELINE_UPDATE'));
    assert.equal(t1.currentItem?.track.trackId, 'tone-a');

    const t2 = timelineOf(await guest.next('ROOM_TIMELINE_UPDATE', 2000));
    const elapsed = Date.now() - started;
    assert.equal(t2.currentItem?.track.trackId, 'tone-b');
    assert.equal(t2.stateVersion, t1.stateVersion + 1);
    assert.equal(t2.anchorPositionMs, 0);
    assert.ok(elapsed >= 380 && elapsed < 1000, `elapsed=${elapsed}`);

    const t3 = timelineOf(await guest.next('ROOM_TIMELINE_UPDATE', 2000));
    assert.equal(t3.status, 'STOPPED');
    assert.equal(t3.currentItem, null);
    assert.equal(t3.stateVersion, t2.stateVersion + 1);

    // 暂停期间不推进：新点一首、立刻暂停，超过时长后仍停留。
    await host.request('QUEUE_ADD', { track: testTrack('tone-c', 200) });
    await host.request('PLAYBACK_PAUSE');
    await sleep(350);
    const room = s.server.rooms.getRoom(snap.d.roomId)!;
    assert.equal(room.timeline.status, 'PAUSED');
    assert.equal(room.timeline.currentItem?.track.trackId, 'tone-c');

    // Seek 到末尾且播放 → 立即推进到 STOPPED。
    await host.request('PLAYBACK_SEEK', { positionMs: 200 });
    await host.request('PLAYBACK_PLAY');
    await sleep(100);
    assert.equal(room.timeline.status, 'STOPPED');
    await host.close();
    await guest.close();
  });

  test('本地私人房间无缝升级：建房携带曲目、进度与队列', async () => {
    const host = await TestClient.login(s.wsUrl, s.httpUrl, 'Upgrader');
    const snap = await host.request('ROOM_CREATE', {
      name: '升级房',
      initial: {
        currentTrack: testTrack('tone-a', 120_000),
        positionMs: 42_150,
        status: 'PLAYING',
        queue: [testTrack('tone-b'), testTrack('tone-c')],
      },
    });
    assert.equal(snap.op, 'ROOM_SNAPSHOT');
    assert.equal(snap.d.timeline.status, 'PLAYING');
    assert.equal(snap.d.timeline.anchorPositionMs, 42_150);
    assert.equal(snap.d.timeline.currentItem.track.trackId, 'tone-a');
    assert.equal(snap.d.timeline.stateVersion, 1);
    assert.deepEqual(
      snap.d.queue.map((q: { track: { trackId: string } }) => q.track.trackId),
      ['tone-b', 'tone-c'],
    );
    const bad = await host.request('ROOM_CREATE', { initial: { currentTrack: { ...testTrack(), source: 'spotify' } } });
    assert.equal(bad.d.code, 'INVALID_PAYLOAD');
    await host.close();
  });

  test('建房房间码互不重复', async () => {
    const codes = new Set<string>();
    for (let i = 0; i < 20; i++) {
      const c = await TestClient.login(s.wsUrl, s.httpUrl, `Code${i}`);
      const snap = await c.request('ROOM_CREATE', {});
      codes.add(snap.d.roomCode);
      await c.close();
    }
    assert.equal(codes.size, 20);
  });
});

describe('QUEUE_ADD_BATCH 原子批量入队', () => {
  let s: Started;
  before(async () => {
    s = await startServer({ maxQueueLength: 5 });
  });
  after(async () => s.server.close());

  const ids = (q: Array<{ track: { trackId: string } }>) => q.map((x) => x.track.trackId);

  test('空闲房间自动起播第一首、其余入队，只递增一次 queueVersion 并广播一次', async () => {
    const host = await TestClient.login(s.wsUrl, s.httpUrl, 'BatchHost');
    const guest = await TestClient.login(s.wsUrl, s.httpUrl, 'BatchGuest');
    const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC' });
    await guest.request('ROOM_JOIN', { roomId: snap.d.roomId });
    await sleep(30);
    host.frames.length = 0;
    guest.frames.length = 0;
    const room = s.server.rooms.getRoom(snap.d.roomId)!;
    const qv0 = room.queueVersion;

    const ack = await guest.request('QUEUE_ADD_BATCH', {
      tracks: [testTrack('tone-a'), testTrack('tone-b'), testTrack('tone-c')],
    });
    assert.equal(ack.op, 'ACK');
    assert.equal(ack.d.addedCount, 3);
    assert.equal(ack.d.skippedCount, 0);
    assert.equal(ack.d.itemIds.length, 3);
    assert.equal(ack.d.stateVersion, 1);
    assert.equal(ack.d.queueVersion, qv0 + 1);
    assert.equal(room.queueVersion, qv0 + 1);

    const tl = timelineOf(await host.next('ROOM_TIMELINE_UPDATE'));
    assert.equal(tl.status, 'PLAYING');
    assert.equal(tl.currentItem?.track.trackId, 'tone-a');
    const q = await host.next('ROOM_QUEUE_UPDATE');
    assert.deepEqual(ids(q.d.queue), ['tone-b', 'tone-c']);
    await host.expectNone('ROOM_QUEUE_UPDATE', 150);
    assert.equal(guest.frames.filter((f) => f.op === 'ROOM_QUEUE_UPDATE').length, 1);
    await host.close();
    await guest.close();
  });

  test('容量不足时部分入队并返回 addedCount / skippedCount；已满抛 QUEUE_FULL', async () => {
    const host = await TestClient.login(s.wsUrl, s.httpUrl, 'BatchFull');
    const snap = await host.request('ROOM_CREATE', {});
    const room = s.server.rooms.getRoom(snap.d.roomId)!;
    // 第 1 首起播，队列 2 首（上限 5，剩余 3）。
    await host.request('QUEUE_ADD_BATCH', { tracks: [testTrack('tone-a'), testTrack('tone-b'), testTrack('tone-c')] });
    assert.equal(room.queue.length, 2);
    const ack = await host.request('QUEUE_ADD_BATCH', {
      tracks: ['p1', 'p2', 'p3', 'p4', 'p5'].map((id) => testTrack(id)),
    });
    assert.equal(ack.op, 'ACK');
    assert.equal(ack.d.addedCount, 3);
    assert.equal(ack.d.skippedCount, 2);
    assert.deepEqual(ids(room.queue), ['tone-b', 'tone-c', 'p1', 'p2', 'p3']);
    const full = await host.request('QUEUE_ADD_BATCH', { tracks: [testTrack('p6')] });
    assert.equal(full.op, 'ERROR');
    assert.equal(full.d.code, 'QUEUE_FULL');
    assert.equal(room.queue.length, 5);
    // 超过 maxQueueLength 的批次与空批次直接拒绝。
    const tooMany = await host.request('QUEUE_ADD_BATCH', { tracks: Array.from({ length: 6 }, () => testTrack()) });
    assert.equal(tooMany.d.code, 'INVALID_PAYLOAD');
    const empty = await host.request('QUEUE_ADD_BATCH', { tracks: [] });
    assert.equal(empty.d.code, 'INVALID_PAYLOAD');
    await host.close();
  });

  test('无点歌权限抛 PERMISSION_DENIED；非法或违禁曲目整批原子拒绝', async () => {
    const host = await TestClient.login(s.wsUrl, s.httpUrl, 'BatchPerm');
    const guest = await TestClient.login(s.wsUrl, s.httpUrl, 'BatchPermG');
    const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC', permissions: { membersCanAddQueue: false } });
    await guest.request('ROOM_JOIN', { roomId: snap.d.roomId });
    const room = s.server.rooms.getRoom(snap.d.roomId)!;

    const denied = await guest.request('QUEUE_ADD_BATCH', { tracks: [testTrack('tone-a')] });
    assert.equal(denied.d.code, 'PERMISSION_DENIED');
    // 迟到的旧房间批次：先核对房间（STALE_STATE），不被新房间的权限结果掩盖。
    const stale = await guest.request('QUEUE_ADD_BATCH', { roomId: 'rm_old', tracks: [testTrack('tone-a')] });
    assert.equal(stale.d.code, 'STALE_STATE');
    const staleSkip = await host.request('PLAYBACK_SKIP', { roomId: 'rm_old' });
    assert.equal(staleSkip.d.code, 'STALE_STATE', '控播同样支持 roomId 校验');

    const qv = room.queueVersion;
    const cases: Array<[unknown[], string]> = [
      [[testTrack('ok-1'), { ...testTrack('bad'), source: 'spotify' }], 'INVALID_PAYLOAD'],
      [[testTrack('ok-1'), { ...testTrack('bad'), url: 'https://m701.music.126.net/a/b.mp3' }], 'FORBIDDEN_PAYLOAD'],
      [[testTrack('ok-1'), { ...testTrack('bad'), cookie: 'MUSIC_U=abc' }], 'FORBIDDEN_PAYLOAD'],
    ];
    for (const [tracks, code] of cases) {
      const err = await host.request('QUEUE_ADD_BATCH', { tracks });
      assert.equal(err.op, 'ERROR');
      assert.equal(err.d.code, code);
    }
    assert.equal(room.queue.length, 0);
    assert.equal(room.timeline.currentItem, null);
    assert.equal(room.queueVersion, qv);
    await host.close();
    await guest.close();
  });

  test('roomId 不符拒绝；相同 reqId 重放幂等，不重复入队', async () => {
    const host = await TestClient.login(s.wsUrl, s.httpUrl, 'BatchDup');
    const snap = await host.request('ROOM_CREATE', {});
    const room = s.server.rooms.getRoom(snap.d.roomId)!;
    const wrongRoom = await host.request('QUEUE_ADD_BATCH', { roomId: 'rm_other', tracks: [testTrack('tone-a')] });
    assert.equal(wrongRoom.d.code, 'STALE_STATE', '携带的 roomId 与当前房间不符时拒绝，不投进新房间');
    assert.equal(room.queue.length + (room.timeline.currentItem ? 1 : 0), 0);
    const d = { roomId: snap.d.roomId, tracks: [testTrack('tone-a'), testTrack('tone-b')] };
    const first = await host.request('QUEUE_ADD_BATCH', d, 'batch-dup');
    const second = await host.request('QUEUE_ADD_BATCH', d, 'batch-dup');
    assert.deepEqual(second.d, first.d);
    assert.equal(room.timeline.currentItem?.track.trackId, 'tone-a');
    assert.deepEqual(ids(room.queue), ['tone-b']);
    await host.close();
  });
});
