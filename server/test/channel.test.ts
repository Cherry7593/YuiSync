import assert from 'node:assert/strict';
import { after, before, beforeEach, describe, test } from 'node:test';
import { devUuid } from '../src/auth/mojang.js';
import { IdlePlaylist } from '../src/room/idle-playlist.js';
import type { TrackRef } from '../src/protocol.js';
import { channelConfig, sleep, startServer, TestClient, testTrack, type Started } from './helpers.js';

const idleTrack = (id: string, durationMs: number): TrackRef => ({
  source: 'test',
  trackId: id,
  title: `Idle ${id}`,
  artists: ['Radio'],
  durationMs,
});

async function waitFor(pred: () => boolean, timeoutMs = 3000, stepMs = 20): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (!pred()) {
    if (Date.now() > deadline) throw new Error('等待条件超时');
    await sleep(stepMs);
  }
}

async function publicList(httpUrl: string): Promise<Array<Record<string, any>>> {
  const r = await fetch(`${httpUrl}/api/v1/rooms/public`);
  return ((await r.json()) as { rooms: Array<Record<string, any>> }).rooms;
}

describe('官方频道：常驻生命周期、置顶与权限', () => {
  let s: Started;
  const clients: TestClient[] = [];
  const login = async (name: string) => {
    const c = await TestClient.login(s.wsUrl, s.httpUrl, name);
    clients.push(c);
    return c;
  };

  before(async () => {
    s = await startServer({
      emptyRoomGraceMs: 50,
      channel: channelConfig({ adminUuids: [devUuid('ChanAdmin')], maxQueuePerMember: 3 }),
    });
  });
  after(async () => {
    await Promise.all(clients.map((c) => c.close()));
    await s.server.close();
  });

  test('启动即常驻：0 人也出现在公开列表第一位', async () => {
    assert.equal(s.server.rooms.roomCount, 1);
    const rooms = await publicList(s.httpUrl);
    assert.equal(rooms.length, 1);
    assert.equal(rooms[0]!.roomId, 'server-channel');
    assert.equal(rooms[0]!.isOfficial, true);
    assert.equal(rooms[0]!.idlePlaying, false);
    assert.equal(rooms[0]!.memberCount, 0);
    assert.equal(rooms[0]!.name, '服务器频道');
    assert.equal(rooms[0]!.status, 'STOPPED');
  });

  test('普通公开房人更多时官方频道仍置顶（HTTP 与 LOBBY_SNAPSHOT）', async () => {
    const h = await login('PubHost');
    const g = await login('PubGuest');
    const viewer = await login('Viewer');
    const snap = await h.request('ROOM_CREATE', { name: '热闹房', visibility: 'PUBLIC' });
    await g.request('ROOM_JOIN', { roomId: snap.d.roomId });

    const rooms = await publicList(s.httpUrl);
    assert.deepEqual(
      rooms.map((r) => [r.roomId, r.memberCount]),
      [
        ['server-channel', 0],
        [snap.d.roomId, 2],
      ],
    );
    assert.equal(rooms[1]!.isOfficial, false);

    const lobby = await viewer.request('LOBBY_SNAPSHOT');
    assert.equal(lobby.op, 'LOBBY_SNAPSHOT');
    assert.equal(lobby.d.publicRooms.length, 2);
    assert.equal(lobby.d.publicRooms[0].roomId, 'server-channel');
    assert.equal(lobby.d.publicRooms[0].isOfficial, true);
    assert.equal(lobby.d.publicRooms[0].memberCount, 0);
    assert.equal(lobby.d.publicRooms[0].joinable, true);
    assert.equal(lobby.d.publicRooms[1].roomId, snap.d.roomId);
    await h.request('ROOM_LEAVE');
    await g.request('ROOM_LEAVE');
  });

  test('房间码加入（大小写不敏感）：无房主、成员不抢房主、管理员带 isAdmin', async () => {
    const m = await login('ChanMember');
    const snap = await m.request('ROOM_JOIN', { roomCode: 'server' });
    assert.equal(snap.op, 'ROOM_SNAPSHOT');
    assert.equal(snap.d.roomId, 'server-channel');
    assert.equal(snap.d.roomCode, 'SERVER');
    assert.equal(snap.d.isOfficial, true);
    assert.equal(snap.d.hostUuid, '', '第一个进入的玩家不会成为房主');
    assert.equal(snap.d.visibility, 'PUBLIC');
    assert.deepEqual(snap.d.permissions, { membersCanAddQueue: true, membersCanControl: false });
    assert.equal(snap.d.maxQueuePerMember, 3);
    assert.equal(snap.d.voteSkip, null);
    assert.equal(snap.d.members[0].isHost, false);
    assert.equal(snap.d.members[0].isAdmin, false);

    const admin = await login('ChanAdmin');
    const snap2 = await admin.request('ROOM_JOIN', { roomId: 'server-channel' });
    assert.equal(snap2.d.hostUuid, '');
    const join = await m.next('ROOM_MEMBER_JOIN');
    assert.equal(join.d.member.uuid, admin.uuid);
    assert.equal(join.d.member.isAdmin, true);
    assert.equal(join.d.member.isHost, false);
  });

  test('普通成员可点歌但不能控播、不能改设置；管理员可控播与改名', async () => {
    const m = clients.find((c) => c.username === 'ChanMember')!;
    const admin = clients.find((c) => c.username === 'ChanAdmin')!;
    await sleep(30);
    m.clear();
    admin.clear();

    const add = await m.request('QUEUE_ADD', { track: testTrack('tone-a', 60_000) });
    assert.equal(add.op, 'ACK');
    await admin.next('ROOM_TIMELINE_UPDATE');

    for (const op of ['PLAYBACK_PAUSE', 'PLAYBACK_SKIP', 'PLAYBACK_PLAY']) {
      const err = await m.request(op, {});
      assert.equal(err.d.code, 'PERMISSION_DENIED', op);
    }
    const setErr = await m.request('ROOM_UPDATE_SETTINGS', { name: '我的频道' });
    assert.equal(setErr.d.code, 'PERMISSION_DENIED');

    const pause = await admin.request('PLAYBACK_PAUSE', {});
    assert.equal(pause.op, 'ACK');
    await m.next((f) => f.op === 'ROOM_TIMELINE_UPDATE' && f.d.timeline.status === 'PAUSED');

    const rename = await admin.request('ROOM_UPDATE_SETTINGS', { name: '公共电台' });
    assert.equal(rename.op, 'ACK');
    assert.equal((await m.next('ROOM_SETTINGS_UPDATED')).d.name, '公共电台');
    const vis = await admin.request('ROOM_UPDATE_SETTINGS', { visibility: 'FRIENDS' });
    assert.equal(vis.d.code, 'PERMISSION_DENIED');
    const ctl = await admin.request('ROOM_UPDATE_SETTINGS', { permissions: { membersCanControl: true } });
    assert.equal(ctl.d.code, 'INVALID_PAYLOAD');
    assert.equal(s.server.rooms.officialRoom()!.visibility, 'PUBLIC');

    // 管理员可以删除普通成员点的待播。
    const queued = await m.request('QUEUE_ADD', { track: testTrack('tone-b', 60_000) });
    const rm = await admin.request('QUEUE_REMOVE', { itemId: queued.d.itemId });
    assert.equal(rm.op, 'ACK');
    const skip = await admin.request('PLAYBACK_SKIP', {});
    assert.equal(skip.op, 'ACK');
    assert.equal(s.server.rooms.officialRoom()!.timeline.status, 'STOPPED');
  });

  test('管理员离开不触发房主变更；全员离开后频道永不回收，可再次进入', async () => {
    const m = clients.find((c) => c.username === 'ChanMember')!;
    const admin = clients.find((c) => c.username === 'ChanAdmin')!;
    await sleep(30);
    m.clear();
    await admin.request('ROOM_LEAVE');
    await m.next('ROOM_MEMBER_LEAVE');
    await m.expectNone('ROOM_HOST_CHANGED', 100);
    await m.request('ROOM_LEAVE');

    await sleep(200); // 远超 emptyRoomGraceMs=50
    assert.equal(s.server.rooms.roomCount, 1);
    const room = s.server.rooms.officialRoom()!;
    assert.equal(room.members.size, 0);
    assert.equal(room.emptyTimer, undefined);
    const rooms = await publicList(s.httpUrl);
    assert.equal(rooms[0]!.roomId, 'server-channel');
    assert.equal(rooms[0]!.memberCount, 0);

    const again = await m.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(again.op, 'ROOM_SNAPSHOT');
    assert.equal(again.d.hostUuid, '');
    await m.request('ROOM_LEAVE');
  });

  test('拉黑关系不影响进入官方频道', async () => {
    const a = await login('BlockerA');
    const b = await login('BlockedB');
    await a.request('USER_BLOCK', { targetUuid: b.uuid });
    await a.request('ROOM_JOIN', { roomCode: 'SERVER' });
    const snap = await b.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(snap.op, 'ROOM_SNAPSHOT');
    await a.request('ROOM_LEAVE');
    await b.request('ROOM_LEAVE');
  });
});

describe('官方频道：空闲兜底电台', () => {
  let s: Started;
  const clients: TestClient[] = [];
  const login = async (name: string) => {
    const c = await TestClient.login(s.wsUrl, s.httpUrl, name);
    clients.push(c);
    return c;
  };
  const official = () => s.server.rooms.officialRoom()!;

  before(async () => {
    s = await startServer(
      {
        emptyRoomGraceMs: 50,
        reconnectGraceMs: 30_000,
        channel: channelConfig({ adminUuids: [devUuid('IdleAdmin')] }),
      },
      { idlePlaylist: new IdlePlaylist([idleTrack('i1', 700), idleTrack('i2', 700), idleTrack('i3', 700)], false) },
    );
  });
  after(async () => {
    await Promise.all(clients.map((c) => c.close()));
    await s.server.close();
  });
  beforeEach(async () => {
    await sleep(20);
    for (const c of clients) c.clear();
  });

  test('无人时静默停播，不空转定时器', async () => {
    await sleep(100);
    assert.equal(official().timeline.status, 'STOPPED');
    assert.equal(official().timeline.stateVersion, 0);
    assert.equal(official().advanceTimer, undefined);
  });

  test('进人自动起播兜底曲目（system:idle / 服务器歌单 / isIdle）', async () => {
    const a = await login('IdleA');
    const snap = await a.request('ROOM_JOIN', { roomCode: 'SERVER' });
    const tl = snap.d.timeline;
    assert.equal(tl.status, 'PLAYING');
    assert.equal(tl.currentItem.track.trackId, 'i1');
    assert.equal(tl.currentItem.isIdle, true);
    assert.equal(tl.currentItem.addedByUuid, 'system:idle');
    assert.equal(tl.currentItem.addedByName, '服务器歌单');
    // 加入者也收到时间轴广播（与快照同一版本）。
    const upd = await a.next('ROOM_TIMELINE_UPDATE');
    assert.equal(upd.d.timeline.stateVersion, tl.stateVersion);
    const rooms = await publicList(s.httpUrl);
    assert.equal(rooms[0]!.idlePlaying, true);
    assert.equal(rooms[0]!.currentTrack.trackId, 'i1');
  });

  test('玩家点歌优先于兜底：当前兜底曲目播完后先播玩家队列', async () => {
    const a = clients[0]!;
    const ack = await a.request('QUEUE_ADD', { track: testTrack('player-1', 60_000) });
    assert.equal(ack.op, 'ACK');
    const q = await a.next('ROOM_QUEUE_UPDATE');
    assert.equal(q.d.queue.length, 1, '兜底曲目在播时玩家点歌进入待播');
    const next = await a.next(
      (f) => f.op === 'ROOM_TIMELINE_UPDATE' && f.d.timeline.currentItem?.track.trackId === 'player-1',
      2000,
    );
    assert.equal(next.d.timeline.currentItem.isIdle, undefined);
    assert.equal(next.d.timeline.currentItem.addedByUuid, a.uuid);
    assert.equal(official().queue.length, 0);
  });

  test('玩家队列播空后回落到兜底歌单下一首（顺序循环）', async () => {
    const a = clients[0]!;
    const admin = await login('IdleAdmin');
    await admin.request('ROOM_JOIN', { roomCode: 'SERVER' });
    const skip = await admin.request('PLAYBACK_SKIP', {});
    assert.equal(skip.op, 'ACK');
    const tl = await a.next((f) => f.op === 'ROOM_TIMELINE_UPDATE' && f.d.timeline.currentItem?.isIdle === true);
    assert.equal(tl.d.timeline.currentItem.track.trackId, 'i2');
    assert.equal(tl.d.timeline.status, 'PLAYING');
  });

  test('房间完全没人后当前曲目播完即停，不再起播下一首', async () => {
    const [a, admin] = clients;
    await a!.request('ROOM_LEAVE');
    await admin!.request('ROOM_LEAVE');
    await waitFor(() => official().timeline.status === 'STOPPED', 2000);
    assert.equal(official().timeline.currentItem, null);
    const version = official().timeline.stateVersion;
    await sleep(600);
    assert.equal(official().timeline.stateVersion, version, '空房不空转');
    assert.equal(official().advanceTimer, undefined);
  });

  test('下一位玩家进入时接着兜底歌单起播；断线宽限期成员仍算在场', async () => {
    const b = await login('IdleB');
    const snap = await b.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(snap.d.timeline.currentItem.track.trackId, 'i3');
    assert.equal(snap.d.timeline.currentItem.isIdle, true);
    await b.drop();
    await waitFor(() => official().members.get(b.uuid)?.presence === 'RECONNECTING');
    // i3 播完后成员仍在宽限期内：继续循环到 i1。
    await waitFor(() => official().timeline.currentItem?.track.trackId === 'i1', 2000);
    assert.equal(official().timeline.currentItem?.isIdle, true);
    assert.equal(official().timeline.status, 'PLAYING');
  });
});

describe('官方频道：人数上限与暂停后空房恢复', () => {
  let s: Started;
  const clients: TestClient[] = [];
  const login = async (name: string) => {
    const c = await TestClient.login(s.wsUrl, s.httpUrl, name);
    clients.push(c);
    return c;
  };

  before(async () => {
    s = await startServer(
      { channel: channelConfig({ maxMembers: 1, adminUuids: [devUuid('CapAdmin')] }) },
      { idlePlaylist: new IdlePlaylist([idleTrack('c1', 60_000), idleTrack('c2', 60_000)], false) },
    );
  });
  after(async () => {
    await Promise.all(clients.map((c) => c.close()));
    await s.server.close();
  });

  test('独立人数上限：满员 ROOM_FULL，大厅 joinable=false', async () => {
    const admin = await login('CapAdmin');
    const other = await login('CapOther');
    const snap = await admin.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(snap.d.timeline.currentItem.track.trackId, 'c1');
    const full = await other.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(full.d.code, 'ROOM_FULL');
    const lobby = await other.request('LOBBY_SNAPSHOT');
    assert.equal(lobby.d.publicRooms[0].isOfficial, true);
    assert.equal(lobby.d.publicRooms[0].joinable, false);
  });

  test('管理员暂停后全员离开：频道回到 STOPPED，下一位玩家进入时继续兜底', async () => {
    const [admin, other] = clients as [TestClient, TestClient];
    await admin.request('PLAYBACK_PAUSE', {});
    assert.equal(s.server.rooms.officialRoom()!.timeline.status, 'PAUSED');
    await admin.request('ROOM_LEAVE');
    const room = s.server.rooms.officialRoom()!;
    assert.equal(room.timeline.status, 'STOPPED');
    assert.equal(room.timeline.currentItem, null);
    const snap = await other.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(snap.d.timeline.status, 'PLAYING');
    assert.equal(snap.d.timeline.currentItem.track.trackId, 'c2');
    assert.equal(snap.d.timeline.currentItem.isIdle, true);
  });
});
