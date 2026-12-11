import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';
import { devUuid } from '../src/auth/mojang.js';
import { channelConfig, sleep, startServer, TestClient, testTrack, type Started } from './helpers.js';

const long = (id: string) => testTrack(id, 60_000);

describe('每人待播上限与撤回自己点的歌', () => {
  let s: Started;
  let host: TestClient;
  let guest: TestClient;
  let roomId = '';
  const hostItems: string[] = [];
  const guestItems: string[] = [];

  before(async () => {
    s = await startServer({
      publicMaxQueuePerMember: 2,
      channel: channelConfig({ adminUuids: [devUuid('QlAdmin')], maxQueuePerMember: 1 }),
    });
    host = await TestClient.login(s.wsUrl, s.httpUrl, 'QlHost');
    guest = await TestClient.login(s.wsUrl, s.httpUrl, 'QlGuest');
    const snap = await host.request('ROOM_CREATE', { name: '秩序房', visibility: 'PUBLIC' });
    roomId = snap.d.roomId;
    assert.equal(snap.d.maxQueuePerMember, 2);
    assert.equal(snap.d.isOfficial, false);
    await guest.request('ROOM_JOIN', { roomId });
  });
  after(async () => {
    await host.close();
    await guest.close();
    await s.server.close();
  });

  test('QUEUE_ADD：正在播放的不计入；待播达上限报 MEMBER_QUEUE_LIMIT', async () => {
    const first = await guest.request('QUEUE_ADD', { track: long('g-1') });
    assert.equal(first.op, 'ACK');
    assert.equal(s.server.rooms.getRoom(roomId)!.timeline.currentItem?.itemId, first.d.itemId, '首首自动起播');
    for (const id of ['g-2', 'g-3']) {
      const ack = await guest.request('QUEUE_ADD', { track: long(id) });
      assert.equal(ack.op, 'ACK', id);
      guestItems.push(ack.d.itemId);
    }
    const err = await guest.request('QUEUE_ADD', { track: long('g-4') });
    assert.equal(err.op, 'ERROR');
    assert.equal(err.d.code, 'MEMBER_QUEUE_LIMIT');
    assert.equal(err.d.limit, 2);
    assert.equal(err.d.op, 'QUEUE_ADD');
    assert.equal(err.d.message, '你在当前房间最多同时排队 2 首，等播完一首再点吧');
  });

  test('房主不受个人上限约束（仍受总队列上限）', async () => {
    for (const id of ['h-1', 'h-2', 'h-3', 'h-4']) {
      const ack = await host.request('QUEUE_ADD', { track: long(id) });
      assert.equal(ack.op, 'ACK', id);
      hostItems.push(ack.d.itemId);
    }
  });

  test('普通成员可撤回自己点的歌，但不能删别人点的歌', async () => {
    const denied = await guest.request('QUEUE_REMOVE', { itemId: hostItems[0] });
    assert.equal(denied.d.code, 'PERMISSION_DENIED');
    const ok = await guest.request('QUEUE_REMOVE', { itemId: guestItems.pop() });
    assert.equal(ok.op, 'ACK');
    assert.equal(s.server.rooms.getRoom(roomId)!.queuedCountBy(guest.uuid), 1);
  });

  test('QUEUE_ADD_BATCH：按剩余个人额度部分入队并返回 limitReason；额度为 0 时报错', async () => {
    const batch = await guest.request('QUEUE_ADD_BATCH', { tracks: [long('b-1'), long('b-2'), long('b-3')] });
    assert.equal(batch.op, 'ACK');
    assert.equal(batch.d.addedCount, 1);
    assert.equal(batch.d.skippedCount, 2);
    assert.equal(batch.d.itemIds.length, 1);
    assert.equal(batch.d.limitReason, 'MEMBER_QUEUE_LIMIT');
    assert.equal(batch.d.memberLimit, 2);
    assert.equal(typeof batch.d.queueVersion, 'number');
    assert.equal(typeof batch.d.stateVersion, 'number');

    const full = await guest.request('QUEUE_ADD_BATCH', { tracks: [long('b-4')] });
    assert.equal(full.d.code, 'MEMBER_QUEUE_LIMIT');
    assert.equal(full.d.limit, 2);

    // 房主批量不受限，也不会带 limitReason。
    const hostBatch = await host.request('QUEUE_ADD_BATCH', { tracks: [long('hb-1'), long('hb-2'), long('hb-3')] });
    assert.equal(hostBatch.d.addedCount, 3);
    assert.equal(hostBatch.d.limitReason, undefined);
  });

  test('FRIENDS 房间不限制个人待播', async () => {
    guest.clear();
    await host.request('ROOM_UPDATE_SETTINGS', { visibility: 'FRIENDS' });
    const settings = await guest.next('ROOM_SETTINGS_UPDATED');
    assert.equal(settings.d.maxQueuePerMember, 0);
    const snap = await guest.request('ROOM_RESUME', { roomId });
    assert.equal(snap.d.maxQueuePerMember, 0);
    for (const id of ['f-1', 'f-2', 'f-3']) {
      const ack = await guest.request('QUEUE_ADD', { track: long(id) });
      assert.equal(ack.op, 'ACK', id);
    }
    await host.request('ROOM_UPDATE_SETTINGS', { visibility: 'PUBLIC' });
    const err = await guest.request('QUEUE_ADD', { track: long('f-4') });
    assert.equal(err.d.code, 'MEMBER_QUEUE_LIMIT', '恢复 PUBLIC 后重新受限');
  });

  test('空闲房间批量点歌：自动起播的第一首不占个人额度', async () => {
    const h = await TestClient.login(s.wsUrl, s.httpUrl, 'QlIdleHost');
    const g = await TestClient.login(s.wsUrl, s.httpUrl, 'QlIdleGuest');
    const snap = await h.request('ROOM_CREATE', { name: '空闲房', visibility: 'PUBLIC' });
    await g.request('ROOM_JOIN', { roomId: snap.d.roomId });
    const batch = await g.request('QUEUE_ADD_BATCH', { tracks: [long('i-1'), long('i-2'), long('i-3'), long('i-4')] });
    assert.equal(batch.d.addedCount, 3, '1 首起播 + 2 首待播');
    assert.equal(batch.d.skippedCount, 1);
    assert.equal(batch.d.limitReason, 'MEMBER_QUEUE_LIMIT');
    const room = s.server.rooms.getRoom(snap.d.roomId)!;
    assert.equal(room.timeline.currentItem?.track.trackId, 'i-1');
    assert.equal(room.queuedCountBy(g.uuid), 2);
    await h.close();
    await g.close();
  });

  test('官方频道：非管理员受频道上限，管理员不受限；成员只能撤回自己的', async () => {
    const admin = await TestClient.login(s.wsUrl, s.httpUrl, 'QlAdmin');
    const m = await TestClient.login(s.wsUrl, s.httpUrl, 'QlMember');
    const snap = await m.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(snap.d.maxQueuePerMember, 1);
    await admin.request('ROOM_JOIN', { roomCode: 'SERVER' });

    const playing = await m.request('QUEUE_ADD', { track: long('o-1') });
    assert.equal(playing.op, 'ACK');
    const queued = await m.request('QUEUE_ADD', { track: long('o-2') });
    assert.equal(queued.op, 'ACK');
    const err = await m.request('QUEUE_ADD', { track: long('o-3') });
    assert.equal(err.d.code, 'MEMBER_QUEUE_LIMIT');
    assert.equal(err.d.limit, 1);
    const batchErr = await m.request('QUEUE_ADD_BATCH', { tracks: [long('o-4')] });
    assert.equal(batchErr.d.code, 'MEMBER_QUEUE_LIMIT');

    const adminItems: string[] = [];
    for (const id of ['a-1', 'a-2', 'a-3']) {
      const ack = await admin.request('QUEUE_ADD', { track: long(id) });
      assert.equal(ack.op, 'ACK', id);
      adminItems.push(ack.d.itemId);
    }
    const denied = await m.request('QUEUE_REMOVE', { itemId: adminItems[0] });
    assert.equal(denied.d.code, 'PERMISSION_DENIED');
    const own = await m.request('QUEUE_REMOVE', { itemId: queued.d.itemId });
    assert.equal(own.op, 'ACK');
    await sleep(20);
    const again = await m.request('QUEUE_ADD', { track: long('o-5') });
    assert.equal(again.op, 'ACK', '撤回后额度恢复');
    await admin.close();
    await m.close();
  });
});
