import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { sleep, startServer, TestClient, testTrack } from './helpers.js';

describe('断线重连宽限与房主顺位转移', () => {
  test('宽限期内断线：保留占位、不换房主；重连 ROOM_RESUME 拿到最新快照', async () => {
    const s = await startServer({ reconnectGraceMs: 1500 });
    try {
      const host = await TestClient.login(s.wsUrl, s.httpUrl, 'RHost');
      const guest = await TestClient.login(s.wsUrl, s.httpUrl, 'RGuest');
      const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC', permissions: { membersCanControl: true } });
      const roomId = snap.d.roomId as string;
      await guest.request('ROOM_JOIN', { roomId });
      await host.request('QUEUE_ADD', { track: testTrack('tone-a') });
      const before = await guest.next('ROOM_TIMELINE_UPDATE');

      // 房主网络断开。
      await host.drop();
      const reconnecting = await guest.next('ROOM_MEMBER_UPDATE');
      assert.equal(reconnecting.d.member.uuid, host.uuid);
      assert.equal(reconnecting.d.member.presence, 'RECONNECTING');
      assert.equal(reconnecting.d.member.isHost, true, '宽限期内不换房主');

      // 断线期间房间继续推进（成员有控制权，Seek 一次）。
      await guest.request('PLAYBACK_SEEK', { positionMs: 30_000 });
      await sleep(300);
      assert.equal(s.server.rooms.getRoom(roomId)!.hostUuid, host.uuid);

      // 房主重连并恢复。
      const host2 = await TestClient.login(s.wsUrl, s.httpUrl, 'RHost');
      const authOk = host2.uuid === host.uuid;
      assert.ok(authOk);
      const resumed = await host2.request('ROOM_RESUME', { roomId, lastStateVersion: before.d.timeline.stateVersion });
      assert.equal(resumed.op, 'ROOM_SNAPSHOT');
      assert.equal(resumed.d.hostUuid, host.uuid);
      assert.equal(resumed.d.timeline.anchorPositionMs, 30_000);
      assert.ok(resumed.d.timeline.stateVersion > before.d.timeline.stateVersion);
      assert.equal(resumed.d.members.find((m: { uuid: string }) => m.uuid === host.uuid).presence, 'ONLINE');
      const online = await guest.next('ROOM_MEMBER_UPDATE');
      assert.equal(online.d.member.presence, 'ONLINE');

      // 过了原宽限期也不会被移除。
      await sleep(1600);
      const room = s.server.rooms.getRoom(roomId)!;
      assert.equal(room.members.size, 2);
      assert.equal(room.hostUuid, host.uuid);
      await guest.expectNone('ROOM_HOST_CHANGED', 50);

      // 重连后继续收到广播。
      await guest.request('PLAYBACK_PAUSE');
      const tl = await host2.next('ROOM_TIMELINE_UPDATE');
      assert.equal(tl.d.timeline.status, 'PAUSED');
      await host2.close();
      await guest.close();
    } finally {
      await s.server.close();
    }
  });

  test('房主超时未重连：按最早加入顺位转移房主，旧房主需重新加入', async () => {
    const s = await startServer({ reconnectGraceMs: 300 });
    try {
      const host = await TestClient.login(s.wsUrl, s.httpUrl, 'THost');
      const second = await TestClient.login(s.wsUrl, s.httpUrl, 'TSecond');
      const third = await TestClient.login(s.wsUrl, s.httpUrl, 'TThird');
      const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC' });
      const roomId = snap.d.roomId as string;
      await second.request('ROOM_JOIN', { roomId });
      await third.request('ROOM_JOIN', { roomId });

      await host.drop();
      const t0 = Date.now();
      const changed = await third.next('ROOM_HOST_CHANGED', 2000);
      const waited = Date.now() - t0;
      assert.ok(waited >= 250, `宽限期内不应转移，waited=${waited}`);
      assert.equal(changed.d.hostUuid, second.uuid, '最早加入的成员接任');
      assert.equal(changed.d.previousHostUuid, host.uuid);
      assert.equal(changed.d.reason, 'TIMEOUT');
      const leave = await second.next((f) => f.op === 'ROOM_MEMBER_LEAVE');
      assert.equal(leave.d.reason, 'TIMEOUT');
      await second.next('ROOM_HOST_CHANGED');

      // 新房主获得控制权。
      await second.request('QUEUE_ADD', { track: testTrack('tone-b') });
      const pause = await second.request('PLAYBACK_PAUSE');
      assert.equal(pause.op, 'ACK');

      // 旧房主重连后 RESUME 失败，需重新加入（成为普通成员）。
      const back = await TestClient.login(s.wsUrl, s.httpUrl, 'THost');
      const resume = await back.request('ROOM_RESUME', { roomId });
      assert.equal(resume.d.code, 'NOT_MEMBER');
      const rejoin = await back.request('ROOM_JOIN', { roomId });
      assert.equal(rejoin.d.hostUuid, second.uuid);
      await Promise.all([back.close(), second.close(), third.close()]);
    } finally {
      await s.server.close();
    }
  });

  test('在线成员优先接任：最早加入者也在断线时跳过', async () => {
    const s = await startServer({ reconnectGraceMs: 300 });
    try {
      const host = await TestClient.login(s.wsUrl, s.httpUrl, 'PHost');
      const early = await TestClient.login(s.wsUrl, s.httpUrl, 'PEarly');
      const late = await TestClient.login(s.wsUrl, s.httpUrl, 'PLate');
      const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC' });
      await early.request('ROOM_JOIN', { roomId: snap.d.roomId });
      await late.request('ROOM_JOIN', { roomId: snap.d.roomId });
      await early.drop();
      await sleep(50);
      await host.request('ROOM_LEAVE');
      const changed = await late.next('ROOM_HOST_CHANGED');
      assert.equal(changed.d.hostUuid, late.uuid);
      await late.close();
      await host.close();
    } finally {
      await s.server.close();
    }
  });

  test('空房宽限期后回收；宽限期内可凭房间码回来', async () => {
    const s = await startServer({ reconnectGraceMs: 100, emptyRoomGraceMs: 400 });
    try {
      const a = await TestClient.login(s.wsUrl, s.httpUrl, 'EmptyA');
      const snap = await a.request('ROOM_CREATE', { visibility: 'PUBLIC' });
      await a.request('ROOM_LEAVE');
      assert.equal(s.server.rooms.roomCount, 1);
      const pub = (await (await fetch(`${s.httpUrl}/api/v1/rooms/public`)).json()) as { rooms: unknown[] };
      assert.equal(pub.rooms.length, 0, '空房不出现在公开列表');

      // 宽限期内重新加入，回收取消。
      await sleep(200);
      const back = await a.request('ROOM_JOIN', { roomCode: snap.d.roomCode });
      assert.equal(back.d.hostUuid, a.uuid);
      await sleep(400);
      assert.equal(s.server.rooms.roomCount, 1);

      // 断线 → 宽限期移除 → 空房宽限期回收。
      await a.drop();
      await sleep(100 + 400 + 200);
      assert.equal(s.server.rooms.roomCount, 0);
      const b = await TestClient.login(s.wsUrl, s.httpUrl, 'EmptyB');
      const err = await b.request('ROOM_JOIN', { roomCode: snap.d.roomCode });
      assert.equal(err.d.code, 'ROOM_NOT_FOUND');
      await b.close();
    } finally {
      await s.server.close();
    }
  });
});
