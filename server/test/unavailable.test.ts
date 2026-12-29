import assert from 'node:assert/strict';
import { test, type TestContext } from 'node:test';
import type { PlaybackHealth, TrackRef } from '../src/protocol.js';
import { IdlePlaylist } from '../src/room/idle-playlist.js';
import { RoomManager } from '../src/room/room-manager.js';

const alice = { uuid: 'a', username: 'Alice' };
const bob = { uuid: 'b', username: 'Bob' };
const track = (id: string): TrackRef => ({ source: 'test', trackId: id, title: id, artists: ['Test'], durationMs: 60_000 });

function setup(t: TestContext, official = false) {
  const updates: string[] = [];
  const rm = new RoomManager({
    reconnectGraceMs: 30_000, emptyRoomGraceMs: 30_000, maxRoomMembers: 10, maxQueueLength: 100, blockedWords: [],
    channel: {
      roomId: 'radio', roomCode: 'RADIO', name: 'Radio', maxMembers: 10, maxQueuePerMember: 0,
      adminUuids: [], idleRequesterName: 'Radio', idlePlaylist: new IdlePlaylist([track('A'), track('B')], false),
    },
  }, (op) => (uuid) => {
    if (op === 'ROOM_TIMELINE_UPDATE') updates.push(uuid);
  });
  t.after(() => rm.close());
  if (official) rm.joinRoom(alice, { roomId: 'radio' });
  else {
    rm.createRoom(alice, {});
    rm.queueAddBatch(alice, { tracks: Array.from({ length: 20 }, (_, i) => track(String(i))) });
  }
  updates.length = 0;
  const room = rm.roomOf(alice.uuid)!;
  const item = () => room.timeline.currentItem!.itemId;
  const report = (actor = alice, health: PlaybackHealth = 'UNAVAILABLE_VIP', itemId = item()) =>
    rm.reportHealth(actor, { roomId: room.roomId, itemId, health });
  return { rm, room, report, item, updates };
}

test('单人房只采信明确绑定当前项的上报；重复和迟到上报不能多跳', (t) => {
  const { rm, room, report, item, updates } = setup(t);
  const first = item();
  rm.reportHealth(alice, { health: 'UNAVAILABLE_VIP' });
  assert.equal(item(), first);
  report();
  report(alice, 'UNAVAILABLE_COPYRIGHT', first);
  assert.equal(room.timeline.currentItem?.track.trackId, '1');
  assert.equal(room.queue[0]?.track.trackId, '2');
  assert.deepEqual(updates, ['a']);
});

test('有人未报、缓冲、出错或正常播放均不切；全员不可播广播一次且新歌重新收集', (t) => {
  const { rm, room, report, updates } = setup(t);
  rm.joinRoom(bob, { roomId: room.roomId });
  report();
  for (const health of ['BUFFERING', 'ERROR', 'READY'] as const) report(bob, health);
  assert.equal(updates.length, 0);
  report(bob, 'UNAVAILABLE_COPYRIGHT');
  assert.deepEqual(updates, ['a', 'b']);
  report();
  assert.equal(room.timeline.currentItem?.track.trackId, '1');
  rm.onDisconnect(bob.uuid);
  assert.equal(room.timeline.currentItem?.track.trackId, '2', '断线宽限占位不计入在线成员');
  rm.resumeRoom(bob, { roomId: room.roomId });
  report();
  assert.equal(room.timeline.currentItem?.track.trackId, '2');
  rm.leaveRoom(bob);
  assert.equal(room.timeline.currentItem?.track.trackId, '3');
});

test('暂停不切，恢复后重判；没有下一首时等待补队', (t) => {
  const { rm, room, report, item } = setup(t);
  rm.pause(alice, {});
  const paused = item();
  report();
  assert.equal(item(), paused);
  rm.play(alice, {});
  assert.notEqual(item(), paused);
  for (const q of [...room.queue]) rm.queueRemove(alice, { itemId: q.itemId });
  const last = item();
  report();
  assert.equal(item(), last);
  rm.queueAdd(alice, { track: track('new') });
  assert.equal(room.timeline.currentItem?.track.trackId, 'new');
});

test('连续五次后停止；自动补队不解锁，READY、手动切歌或点歌会重置', (t) => {
  const { rm, room, report } = setup(t);
  const burst = () => { for (let i = 0; i < 8; i++) report(); };
  burst();
  rm.queueAddBatch(alice, { tracks: [track('fm')], autoRefill: true });
  assert.equal(room.timeline.currentItem?.track.trackId, '5');
  report(alice, 'READY');
  burst();
  assert.equal(room.timeline.currentItem?.track.trackId, '10');
  rm.skip(alice, {});
  burst();
  assert.equal(room.timeline.currentItem?.track.trackId, '16');
  rm.queueAdd(alice, { track: track('manual') });
  assert.equal(room.timeline.currentItem?.track.trackId, '17');
});

test('官方频道优先玩家队列，回落循环歌单也受同一上限保护', (t) => {
  const { rm, room, report, updates } = setup(t, true);
  rm.queueAdd(alice, { track: track('player') });
  report();
  assert.equal(room.timeline.currentItem?.track.trackId, 'player');
  report();
  assert.equal(room.timeline.currentItem?.track.trackId, 'B');
  for (let i = 0; i < 10; i++) report();
  assert.equal(updates.length, 5);
  rm.officialControl('skip');
  report();
  assert.equal(updates.length, 7);
});
