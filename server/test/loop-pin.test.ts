import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';
import { devUuid } from '../src/auth/mojang.js';
import type { TrackRef } from '../src/protocol.js';
import { IdlePlaylist } from '../src/room/idle-playlist.js';
import { channelConfig, sleep, startServer, TestClient, testTrack, type Frame, type Started } from './helpers.js';

const ROOM_DENIED = '仅房主可操作单曲循环与置顶';
const OFFICIAL_DENIED = '官方公共频道仅管理员可操作单曲循环与置顶';
const timeline = (match: (t: any) => boolean) => (f: Frame) => f.op === 'ROOM_TIMELINE_UPDATE' && match(f.d.timeline);
const queueIds = (f: Frame) => f.d.queue.map((q: any) => q.track.trackId);

describe('单曲循环与置顶', () => {
  let s: Started;
  const clients: TestClient[] = [];
  const login = async (name: string) => {
    const c = await TestClient.login(s.wsUrl, s.httpUrl, name);
    clients.push(c);
    return c;
  };
  /** 房主 + 一名成员，按给定时长点歌（t0 在播，其余待播）。 */
  const party = async (prefix: string, durations: number[]) => {
    const host = await login(`${prefix}H`);
    const guest = await login(`${prefix}G`);
    const snap = await host.request('ROOM_CREATE', { name: prefix, visibility: 'PUBLIC' });
    await guest.request('ROOM_JOIN', { roomId: snap.d.roomId });
    if (durations.length > 0) {
      await host.request('QUEUE_ADD_BATCH', { tracks: durations.map((ms, i) => testTrack(`t${i}`, ms)) });
    }
    await sleep(30);
    host.clear();
    guest.clear();
    const state = async () => (await host.request('ROOM_RESUME', { roomId: snap.d.roomId })).d;
    return { host, guest, roomId: snap.d.roomId as string, state };
  };

  before(async () => {
    s = await startServer({ channel: channelConfig({ adminUuids: [devUuid('LoopAdmin')] }) });
  });
  after(async () => {
    await Promise.all(clients.map((c) => c.close()));
    await s.server.close();
  });

  test('自然播完重播本曲：同一队列项、进度归零、队列不动，关闭后正常切下一首', async () => {
    const { host, guest, state } = await party('Natural', [1200, 60_000]);
    const before = (await state()).timeline;
    const ack = await host.request('PLAYBACK_SET_LOOP', { enabled: true });
    assert.equal(ack.op, 'ACK');
    assert.equal(ack.d.singleLoop, true);
    const on = (await guest.next(timeline((t) => t.singleLoop))).d.timeline;
    assert.equal(on.stateVersion, before.stateVersion + 1);
    assert.equal(on.anchorServerTimeMs, before.anchorServerTimeMs, '开关循环不改变播放锚点');
    assert.equal(on.anchorPositionMs, before.anchorPositionMs);

    for (let round = 1; round <= 2; round++) {
      const again = (await guest.next(timeline((t) => t.stateVersion === on.stateVersion + round))).d.timeline;
      assert.equal(again.currentItem.itemId, before.currentItem.itemId);
      assert.equal(again.status, 'PLAYING');
      assert.equal(again.anchorPositionMs, 0);
      assert.equal(again.singleLoop, true);
    }
    await guest.expectNone('ROOM_QUEUE_UPDATE', 50);

    await host.request('PLAYBACK_SET_LOOP', { enabled: false });
    const next = await guest.next(timeline((t) => t.currentItem?.track.trackId === 't1'));
    assert.equal(next.d.timeline.singleLoop, false);
  });

  test('暂停 / 继续 / Seek 保留循环；重复开关不推进版本；重连快照带状态', async () => {
    const { host, guest, roomId, state } = await party('Keep', [60_000, 60_000]);
    const v = (await host.request('PLAYBACK_SET_LOOP', { enabled: true })).d.stateVersion;
    assert.equal((await host.request('PLAYBACK_SET_LOOP', { enabled: true })).d.stateVersion, v);
    await host.request('PLAYBACK_PAUSE');
    await host.request('PLAYBACK_SEEK', { positionMs: 5000 });
    await host.request('PLAYBACK_PLAY');
    assert.equal((await state()).timeline.singleLoop, true);
    assert.equal((await guest.request('ROOM_RESUME', { roomId })).d.timeline.singleLoop, true);
  });

  test('手动切歌、投票通过、移除当前曲目都会切走并关闭循环', async () => {
    const { host, guest } = await party('Manual', [60_000, 60_000, 60_000, 60_000]);
    const cases: Array<[string, (itemId: string) => Promise<Frame>]> = [
      ['t1', () => host.request('PLAYBACK_SKIP')],
      ['t2', () => guest.request('PLAYBACK_VOTE_SKIP')],
      ['t3', (itemId) => host.request('QUEUE_REMOVE', { itemId })],
    ];
    for (const [expected, act] of cases) {
      await host.request('PLAYBACK_SET_LOOP', { enabled: true });
      const on = await guest.next(timeline((t) => t.singleLoop));
      assert.equal((await act(on.d.timeline.currentItem.itemId)).op, 'ACK', expected);
      const moved = await guest.next(timeline((t) => t.currentItem?.track.trackId === expected));
      assert.equal(moved.d.timeline.singleLoop, false, expected);
    }
    await host.request('PLAYBACK_SET_LOOP', { enabled: true });
    await host.request('PLAYBACK_SKIP');
    const stopped = await guest.next(timeline((t) => t.status === 'STOPPED'));
    assert.equal(stopped.d.timeline.singleLoop, false, '播空后关闭');
  });

  test('开启循环的边界：无歌曲、目标曲目或房间已变化、参数非法', async () => {
    const { host } = await party('Edge', []);
    assert.equal((await host.request('PLAYBACK_SET_LOOP', { enabled: true })).d.code, 'NOTHING_TO_PLAY');
    assert.equal((await host.request('PLAYBACK_SET_LOOP', { enabled: false })).op, 'ACK');
    assert.equal((await host.request('PLAYBACK_SET_LOOP', {})).d.code, 'INVALID_PAYLOAD');
    assert.equal((await host.request('PLAYBACK_SET_LOOP', { enabled: 1 })).d.code, 'INVALID_PAYLOAD');
    await host.request('QUEUE_ADD', { track: testTrack('t0', 60_000) });
    assert.equal((await host.request('PLAYBACK_SET_LOOP', { enabled: true, itemId: 'q_99' })).d.code, 'STALE_STATE');
    assert.equal((await host.request('PLAYBACK_SET_LOOP', { enabled: true, roomId: 'rm_x' })).d.code, 'STALE_STATE');
  });

  test('500ms 曲目两次重播相隔至少 1 秒', async () => {
    const h = await login('HalfH');
    await h.request('ROOM_CREATE', {
      initial: { currentTrack: testTrack('half', 500), positionMs: 0, status: 'PLAYING', singleLoop: true, queue: [] },
    });
    const first = (await h.next('ROOM_TIMELINE_UPDATE')).d.timeline;
    const second = (await h.next('ROOM_TIMELINE_UPDATE')).d.timeline;
    const gap = second.anchorServerTimeMs - first.anchorServerTimeMs;
    assert.ok(gap >= 990 && gap < 1500, `间隔 ${gap}ms`);
  });

  test('极短曲目循环受最短间隔限制，不会高频广播', async () => {
    const host = await login('ShortH');
    // 1ms 曲目瞬间播完，来不及单独开循环，用建房 initial 直接带上。
    await host.request('ROOM_CREATE', {
      initial: { currentTrack: testTrack('tiny', 1), positionMs: 0, status: 'PLAYING', singleLoop: true, queue: [] },
    });
    await sleep(1500);
    const n = host.frames.filter((f) => f.op === 'ROOM_TIMELINE_UPDATE').length;
    assert.ok(n >= 1 && n <= 2, `1.5 秒内应重播 1~2 次，实际 ${n}`);
  });

  test('本地房间升级可携带单曲循环，省略时为关闭', async () => {
    const h = await login('UpgradeH');
    const initial = { currentTrack: testTrack('t0', 60_000), positionMs: 3000, status: 'PAUSED', queue: [] };
    assert.equal((await h.request('ROOM_CREATE', { initial })).d.timeline.singleLoop, false);
    const on = await h.request('ROOM_CREATE', { initial: { ...initial, singleLoop: true } });
    assert.equal(on.d.timeline.singleLoop, true);
    assert.equal(on.d.timeline.anchorPositionMs, 3000);
    assert.equal((await h.request('ROOM_CREATE', { initial: { ...initial, singleLoop: 'yes' } })).d.code, 'INVALID_PAYLOAD');
  });

  test('置顶移到下一首并同步全员，不打断当前曲目；队首空操作，不存在 / 空队列 / 当前曲目报错', async () => {
    const { host, guest, roomId, state } = await party('Pin', [60_000, 60_000, 60_000, 60_000]);
    const before = await state();
    const target = before.queue[2].itemId;
    const ack = await host.request('QUEUE_PIN', { itemId: target, roomId });
    assert.equal(ack.op, 'ACK');
    assert.equal(ack.d.queueVersion, before.queueVersion + 1);
    assert.equal(ack.d.stateVersion, before.timeline.stateVersion);
    assert.deepEqual(queueIds(await guest.next('ROOM_QUEUE_UPDATE')), ['t3', 't1', 't2']);
    await guest.expectNone('ROOM_TIMELINE_UPDATE', 50);

    assert.equal((await host.request('QUEUE_PIN', { itemId: target })).d.queueVersion, ack.d.queueVersion);
    await guest.expectNone('ROOM_QUEUE_UPDATE', 50);
    for (const [d, code] of [
      [{ itemId: 'q_999' }, 'ITEM_NOT_FOUND'],
      [{ itemId: before.timeline.currentItem.itemId }, 'ITEM_NOT_FOUND'],
      [{}, 'INVALID_PAYLOAD'],
      [{ itemId: target, roomId: 'rm_x' }, 'STALE_STATE'],
    ] as const) {
      assert.equal((await host.request('QUEUE_PIN', d)).d.code, code);
    }

    await host.request('PLAYBACK_SKIP');
    await guest.next(timeline((t) => t.currentItem?.track.trackId === 't3'));

    const empty = await party('PinEmpty', []);
    assert.equal((await empty.host.request('QUEUE_PIN', { itemId: 'q_1' })).d.code, 'ITEM_NOT_FOUND');
  });

  test('普通房仅房主可操作，开放成员控播也不放开', async () => {
    const { host, guest, state } = await party('Perm', [60_000, 60_000, 60_000]);
    await host.request('ROOM_UPDATE_SETTINGS', { permissions: { membersCanControl: true } });
    const before = await state();
    for (const [op, d] of [
      ['PLAYBACK_SET_LOOP', { enabled: true }],
      ['QUEUE_PIN', { itemId: before.queue[1].itemId }],
    ] as const) {
      const err = await guest.request(op, d);
      assert.equal(err.op, 'ERROR');
      assert.equal(err.d.code, 'PERMISSION_DENIED');
      assert.equal(err.d.message, ROOM_DENIED);
    }
    const now = await state();
    assert.deepEqual(now.timeline, before.timeline);
    assert.deepEqual(now.queue, before.queue);
  });

  test('官方频道仅管理员可操作', async () => {
    const admin = await login('LoopAdmin');
    const member = await login('LoopMember');
    await member.request('ROOM_JOIN', { roomCode: 'SERVER' });
    await admin.request('ROOM_JOIN', { roomCode: 'SERVER' });
    const add = await member.request('QUEUE_ADD_BATCH', { tracks: ['a', 'b', 'c'].map((id) => testTrack(id, 60_000)) });
    const last = add.d.itemIds[2];
    for (const [op, d] of [
      ['PLAYBACK_SET_LOOP', { enabled: true }],
      ['QUEUE_PIN', { itemId: last }],
    ] as const) {
      const err = await member.request(op, d);
      assert.equal(err.d.code, 'PERMISSION_DENIED');
      assert.equal(err.d.message, OFFICIAL_DENIED);
    }
    member.clear();
    assert.equal((await admin.request('PLAYBACK_SET_LOOP', { enabled: true })).op, 'ACK');
    await member.next(timeline((t) => t.singleLoop));
    assert.equal((await admin.request('QUEUE_PIN', { itemId: last })).op, 'ACK');
    assert.deepEqual(queueIds(await member.next('ROOM_QUEUE_UPDATE')), ['c', 'b']);
  });
});

describe('官方频道兜底歌单与单曲循环', () => {
  test('兜底曲目可循环；切歌回落下一首兜底并关闭；没人时播完即停', async () => {
    const s = await startServer(
      { channel: channelConfig({ adminUuids: [devUuid('IdleAdmin')] }) },
      { idlePlaylist: new IdlePlaylist([testTrack('i0', 1200), testTrack('i1', 1200)] as TrackRef[], false) },
    );
    const admin = await TestClient.login(s.wsUrl, s.httpUrl, 'IdleAdmin');
    try {
      const snap = await admin.request('ROOM_JOIN', { roomCode: 'SERVER' });
      const itemId = snap.d.timeline.currentItem.itemId;
      await admin.request('PLAYBACK_SET_LOOP', { enabled: true, itemId });
      const v = (await admin.next(timeline((t) => t.singleLoop))).d.timeline.stateVersion;
      const again = await admin.next(timeline((t) => t.stateVersion === v + 1));
      assert.equal(again.d.timeline.currentItem.itemId, itemId);

      await admin.request('PLAYBACK_SKIP');
      const next = await admin.next(timeline((t) => t.currentItem?.track.trackId === 'i1'));
      assert.equal(next.d.timeline.singleLoop, false);

      await admin.request('PLAYBACK_SET_LOOP', { enabled: true });
      await admin.request('ROOM_LEAVE');
      await sleep(1500);
      const room = s.server.rooms.officialRoom()!;
      assert.equal(room.timeline.status, 'STOPPED');
      assert.equal(room.timeline.singleLoop, false);
    } finally {
      await admin.close();
      await s.server.close();
    }
  });
});
