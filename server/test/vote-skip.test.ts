import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';
import { RoomManager } from '../src/room/room-manager.js';
import { IdlePlaylist } from '../src/room/idle-playlist.js';
import { channelConfig, sleep, startServer, TestClient, testTrack, type Frame, type Started } from './helpers.js';

const isVoteUpdate = (f: Frame) => f.op === 'ROOM_VOTE_SKIP_UPDATE';
const isVoteCleared = (f: Frame) => f.op === 'ROOM_VOTE_SKIP_UPDATE' && f.d.voteSkip === null;
const timelineTo = (trackId: string) => (f: Frame) =>
  f.op === 'ROOM_TIMELINE_UPDATE' && f.d.timeline.currentItem?.track.trackId === trackId;

test('定时器滞后：过期票不进快照、不与新票合并、不因离线降阈值而通过', (t) => {
  let now = 0;
  const rooms = new RoomManager({
    now: () => now, voteSkipWindowMs: 30_000, maxQueueLength: 10, maxRoomMembers: 10,
    reconnectGraceMs: 30_000, emptyRoomGraceMs: 60_000, blockedWords: [],
  }, () => () => {});
  t.after(() => rooms.close());
  const host = { uuid: 'a', username: 'Alice' };
  const guest = { uuid: 'b', username: 'Bob' };
  const { roomId } = rooms.createRoom(host, {});
  rooms.joinRoom(guest, { roomId });
  rooms.joinRoom({ uuid: 'c', username: 'Cat' }, { roomId });
  rooms.queueAdd(host, { track: testTrack() });
  const room = rooms.getRoom(roomId)!;
  const initial = room.timeline;
  assert.equal(rooms.voteSkip(host, {}).count, 1);
  now = 30_000;
  assert.equal(rooms.resumeRoom(guest, { roomId }).voteSkip, null);
  assert.equal(rooms.voteSkip(guest, {}).count, 1);
  assert.deepEqual(room.voteSkipView()?.voters, ['b']);
  now = 60_000;
  rooms.onDisconnect('c');
  assert.equal(room.voteSkip, null);
  assert.equal(room.timeline, initial);
});

interface Party {
  roomId: string;
  host: TestClient;
  guests: TestClient[];
  all: TestClient[];
}

/** 建一个 n 人 PUBLIC 房间，房主点好 3 首长歌（第一首自动起播）。 */
async function party(s: Started, prefix: string, n: number, withTracks = true): Promise<Party> {
  const all = await Promise.all(
    Array.from({ length: n }, (_, i) => TestClient.login(s.wsUrl, s.httpUrl, `${prefix}${i}`)),
  );
  const host = all[0]!;
  const snap = await host.request('ROOM_CREATE', { name: `${prefix} 房`, visibility: 'PUBLIC' });
  for (const g of all.slice(1)) await g.request('ROOM_JOIN', { roomId: snap.d.roomId });
  if (withTracks) {
    const batch = await host.request('QUEUE_ADD_BATCH', {
      tracks: [testTrack('v-1', 60_000), testTrack('v-2', 60_000), testTrack('v-3', 60_000)],
    });
    assert.equal(batch.op, 'ACK');
  }
  await sleep(30);
  for (const c of all) c.clear();
  return { roomId: snap.d.roomId, host, guests: all.slice(1), all };
}

async function closeAll(p: Party): Promise<void> {
  await Promise.all(p.all.map((c) => c.close()));
}

describe('投票切歌（PLAYBACK_VOTE_SKIP）', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => {
    await s.server.close();
  });

  test('票数阈值：2 人 1 票、3 人 2 票、4 人 2 票（ceil(在线 × 0.5)）', async () => {
    for (const [n, required] of [
      [2, 1],
      [3, 2],
      [4, 2],
    ] as const) {
      const p = await party(s, `Th${n}x`, n);
      const ack = await p.guests[0]!.request('PLAYBACK_VOTE_SKIP', {});
      assert.equal(ack.op, 'ACK', `${n} 人`);
      assert.equal(ack.d.required, required, `${n} 人所需票数`);
      assert.equal(ack.d.count, 1);
      assert.equal(ack.d.voted, true);
      assert.equal(ack.d.passed, required === 1, `${n} 人首票是否通过`);
      await closeAll(p);
    }
  });

  test('重复投票幂等；达标立即切歌并清零投票；切歌后可对新曲目重新投票', async () => {
    const p = await party(s, 'Dup', 3);
    const [g1, g2] = p.guests as [TestClient, TestClient];
    const current = p.host;

    const first = await g1.request('PLAYBACK_VOTE_SKIP', {});
    assert.deepEqual(
      { passed: first.d.passed, alreadyVoted: first.d.alreadyVoted, count: first.d.count, required: first.d.required },
      { passed: false, alreadyVoted: false, count: 1, required: 2 },
    );
    const upd = await current.next(isVoteUpdate);
    assert.deepEqual(upd.d.voteSkip.voters, [g1.uuid]);
    assert.equal(upd.d.voteSkip.required, 2);
    assert.equal(upd.d.roomId, p.roomId);
    assert.ok(upd.d.voteSkip.expiresAtMs > Date.now());
    const snap = await g2.request('ROOM_RESUME', { roomId: p.roomId });
    assert.equal(snap.d.voteSkip.itemId, upd.d.voteSkip.itemId);
    assert.equal(snap.d.timeline.currentItem.itemId, upd.d.voteSkip.itemId);

    const again = await g1.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(again.d.alreadyVoted, true);
    assert.equal(again.d.passed, false);
    assert.equal(again.d.count, 1);
    assert.equal(again.d.stateVersion, first.d.stateVersion);
    await current.expectNone(isVoteUpdate, 100);

    const stale = await g2.request('PLAYBACK_VOTE_SKIP', { itemId: 'q_999' });
    assert.equal(stale.d.code, 'STALE_STATE');

    const pass = await g2.request('PLAYBACK_VOTE_SKIP', { itemId: upd.d.voteSkip.itemId });
    assert.equal(pass.d.passed, true);
    assert.equal(pass.d.count, 2);
    assert.equal(pass.d.required, 2);
    assert.equal(pass.d.stateVersion, first.d.stateVersion + 1);
    await current.next(isVoteCleared);
    await current.next(timelineTo('v-2'));
    await current.next('ROOM_QUEUE_UPDATE');
    const after = await g1.request('ROOM_RESUME', { roomId: p.roomId });
    assert.equal(after.d.voteSkip, null);

    const fresh = await g1.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(fresh.d.count, 1, '新曲目重新计票');
    assert.equal(fresh.d.alreadyVoted, false);
    await closeAll(p);
  });

  test('房主切歌（PLAYBACK_SKIP）立即清零投票', async () => {
    const p = await party(s, 'Skp', 3);
    const [g1, g2] = p.guests as [TestClient, TestClient];
    await g1.request('PLAYBACK_VOTE_SKIP', {});
    await g2.next(isVoteUpdate);
    await p.host.request('PLAYBACK_SKIP', {});
    await g2.next(isVoteCleared);
    await g2.next(timelineTo('v-2'));
    const snap = await g2.request('ROOM_RESUME', { roomId: p.roomId });
    assert.equal(snap.d.voteSkip, null);
    await closeAll(p);
  });

  test('成员离房使阈值降低：已有票数达标自动切歌', async () => {
    const p = await party(s, 'Lv', 3);
    const [g1, g2] = p.guests as [TestClient, TestClient];
    const v = await g1.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(v.d.required, 2);
    await p.host.next(isVoteUpdate);
    await g2.request('ROOM_LEAVE');
    await p.host.next(isVoteCleared);
    await p.host.next(timelineTo('v-2'));
    await g1.next(timelineTo('v-2'));
    await closeAll(p);
  });

  test('投票人离房：票作废，没有票时清空投票且不切歌', async () => {
    const p = await party(s, 'Vl', 3);
    const [g1] = p.guests as [TestClient, TestClient];
    await g1.request('PLAYBACK_VOTE_SKIP', {});
    await p.host.next(isVoteUpdate);
    await g1.request('ROOM_LEAVE');
    await p.host.next(isVoteCleared);
    await p.host.expectNone('ROOM_TIMELINE_UPDATE', 150);
    await closeAll(p);
  });

  test('掉线（RECONNECTING）不计入在线人数：4 人房两人掉线后自动通过', async () => {
    const p = await party(s, 'Dr', 4);
    const [g1, g2, g3] = p.guests as [TestClient, TestClient, TestClient];
    const v = await g1.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(v.d.required, 2);
    await p.host.next(isVoteUpdate);
    await g2.drop();
    // 3 人在线仍需 2 票：不广播、不切歌。
    await p.host.next('ROOM_MEMBER_UPDATE');
    await p.host.expectNone(isVoteUpdate, 100);
    await g3.drop();
    await p.host.next(isVoteCleared);
    await p.host.next(timelineTo('v-2'));
    await closeAll(p);
  });

  test('重连后未 ROOM_RESUME（仍 RECONNECTING）不能投票，避免单票绕过阈值', async () => {
    const p = await party(s, 'Rc', 3);
    const [g1] = p.guests as [TestClient, TestClient];
    await g1.drop();
    await p.host.next('ROOM_MEMBER_UPDATE');
    // 同一令牌重连并 AUTH，但不发 ROOM_RESUME。
    const re = await TestClient.connect(s.wsUrl);
    const ok = await re.request('AUTH', { token: g1.token });
    assert.equal(ok.op, 'AUTH_OK');
    const err = await re.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(err.d.code, 'STALE_STATE');
    assert.equal(s.server.rooms.getRoom(p.roomId)!.voteSkip, null);
    // 恢复后正常按 3 人在线计票。
    await re.request('ROOM_RESUME', { roomId: p.roomId });
    const v = await re.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(v.d.passed, false);
    assert.equal(v.d.required, 2);
    await re.close();
    await closeAll(p);
  });

  test('没有曲目在播时 NOTHING_TO_PLAY；不在房间 NOT_IN_ROOM', async () => {
    const p = await party(s, 'Np', 2, false);
    const err = await p.guests[0]!.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(err.d.code, 'NOTHING_TO_PLAY');
    const lone = await TestClient.login(s.wsUrl, s.httpUrl, 'NpLone');
    const err2 = await lone.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(err2.d.code, 'NOT_IN_ROOM');
    await lone.close();
    await closeAll(p);
  });
});

describe('投票切歌：超时清零与兜底电台', () => {
  let s: Started;
  before(async () => {
    s = await startServer(
      { voteSkipWindowMs: 300, channel: channelConfig() },
      {
        idlePlaylist: new IdlePlaylist(
          ['i1', 'i2', 'i3'].map((id) => ({ source: 'test', trackId: id, title: `Idle ${id}`, artists: ['R'], durationMs: 60_000 })),
          false,
        ),
      },
    );
  });
  after(async () => {
    await s.server.close();
  });

  test('窗口到期未达标：自动清零并广播 voteSkip=null', async () => {
    const p = await party(s, 'Exp', 3);
    const [g1] = p.guests as [TestClient];
    const v = await g1.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(v.d.passed, false);
    await p.host.next(isVoteUpdate);
    const cleared = await p.host.next(isVoteCleared, 1500);
    assert.equal(cleared.d.roomId, p.roomId);
    assert.equal(s.server.rooms.getRoom(p.roomId)!.voteSkip, null);
    // 曲目没切。
    const snap = await g1.request('ROOM_RESUME', { roomId: p.roomId });
    assert.equal(snap.d.timeline.currentItem.track.trackId, 'v-1');
    const again = await g1.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(again.d.alreadyVoted, false);
    assert.equal(again.d.count, 1);
    await closeAll(p);
  });

  test('官方频道：投票切掉兜底曲目，玩家点歌优先，其后回落兜底歌单', async () => {
    const [a, b] = await Promise.all([
      TestClient.login(s.wsUrl, s.httpUrl, 'ChanVoteA'),
      TestClient.login(s.wsUrl, s.httpUrl, 'ChanVoteB'),
    ]);
    const snapA = await a.request('ROOM_JOIN', { roomCode: 'SERVER' });
    assert.equal(snapA.d.timeline.currentItem.track.trackId, 'i1');
    await b.request('ROOM_JOIN', { roomCode: 'SERVER' });
    await sleep(30);
    a.clear();
    b.clear();

    // 2 人在线需 1 票：直接切到下一首兜底曲目。
    const v1 = await b.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(v1.d.passed, true);
    assert.equal(v1.d.required, 1);
    const t1 = await a.next(timelineTo('i2'));
    assert.equal(t1.d.timeline.currentItem.isIdle, true);

    // 玩家点歌进入待播；投票切掉兜底曲目后先播玩家点的歌。
    await a.request('QUEUE_ADD', { track: testTrack('player-x', 60_000) });
    const v2 = await a.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(v2.d.passed, true);
    const t2 = await b.next(timelineTo('player-x'));
    assert.equal(t2.d.timeline.currentItem.isIdle, undefined);

    // 玩家曲目被投掉后，队列空 → 回落兜底歌单下一首。
    const v3 = await b.request('PLAYBACK_VOTE_SKIP', {});
    assert.equal(v3.d.passed, true);
    const t3 = await a.next(timelineTo('i3'));
    assert.equal(t3.d.timeline.currentItem.isIdle, true);
    assert.equal(t3.d.timeline.status, 'PLAYING');
    await a.close();
    await b.close();
  });
});
