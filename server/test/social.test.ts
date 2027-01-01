import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { after, before, describe, test } from 'node:test';
import { openDatabase } from '../src/db.js';
import { InviteStore } from '../src/social/invites.js';
import { RoomManager } from '../src/room/room-manager.js';
import { sleep, startServer, TestClient, testTrack, type Frame, type Started } from './helpers.js';

const login = (s: Started, name: string) => TestClient.login(s.wsUrl, s.httpUrl, name);

/** A 向 B 发申请、B 同意，并消费双方的 FRIEND_UPDATED。 */
async function makeFriends(a: TestClient, b: TestClient): Promise<void> {
  const ack = await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid });
  assert.equal(ack.op, 'ACK', JSON.stringify(ack.d));
  const recv = await b.next((f) => f.op === 'FRIEND_REQUEST_RECEIVED' && f.d.request.fromUuid === a.uuid);
  const acc = await b.request('FRIEND_REQUEST_ACCEPT', { requestId: recv.d.request.requestId });
  assert.equal(acc.op, 'ACK', JSON.stringify(acc.d));
  await a.next((f) => f.op === 'FRIEND_UPDATED' && f.d.friend.uuid === b.uuid);
  await b.next((f) => f.op === 'FRIEND_UPDATED' && f.d.friend.uuid === a.uuid);
}

const presenceOf = (uuid: string, extra: (d: any) => boolean = () => true) => (f: Frame) =>
  f.op === 'FRIEND_PRESENCE_UPDATE' && f.d.uuid === uuid && extra(f.d);

test('邀请按收件人独立续期、撤销与消费；全局清理间隔内也严格过期', () => {
  let now = 100;
  const invites = new InviteStore(10, () => now);
  const a = { uuid: 'a', username: 'Alice' };
  const b = { uuid: 'b', username: 'Bob' };
  invites.create('x', a, 'c');
  const other = invites.create('x', b, 'c');
  invites.create('x', a, 'b');
  invites.create('y', b, 'a');
  now++;
  const renewed = invites.create('x', a, 'c');
  assert.deepEqual(invites.listFor('c'), [renewed, other]);
  invites.removeBetween('a', 'b');
  assert.deepEqual(invites.listFor('a'), []);
  assert.deepEqual(invites.listFor('b'), []);
  assert.deepEqual(invites.listFor('c'), [renewed, other]);
  now = 110;
  assert.deepEqual(invites.listFor('c'), [renewed]);
  assert.equal(invites.hasValid('c', 'x'), true);
  now++;
  assert.equal(invites.hasValid('c', 'x'), false);
  assert.deepEqual(invites.listFor('c'), []);
  invites.create('x', a, 'c');
  invites.create('x', b, 'c');
  const keep = invites.create('y', a, 'c');
  invites.create('x', a, 'b');
  invites.consume('c', 'x');
  assert.deepEqual(invites.listFor('c'), [keep]);
  assert.equal(invites.hasValid('b', 'x'), true);
  invites.removeForRoom('x');
  assert.equal(invites.hasValid('b', 'x'), false);
  assert.deepEqual(invites.listFor('c'), [keep]);
});

describe('好友申请 / 同意 / 拒绝 / 删除', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('申请、重复拦截、同意后双向成为好友、删除', async () => {
    const a = await login(s, 'FrA');
    const b = await login(s, 'FrB');

    const sent = await a.request('FRIEND_REQUEST_SEND', { username: 'frb' }); // 用户名大小写不敏感
    assert.equal(sent.op, 'ACK');
    assert.equal(sent.d.result, 'SENT');
    const recv = await b.next('FRIEND_REQUEST_RECEIVED');
    assert.equal(recv.d.request.fromUuid, a.uuid);
    assert.equal(recv.d.request.fromName, 'FrA');

    const dup = await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid });
    assert.equal(dup.d.code, 'REQUEST_EXISTS');
    assert.equal((await a.request('FRIEND_REQUEST_SEND', { username: 'NoSuchUser' })).d.code, 'USER_NOT_FOUND');
    assert.equal((await a.request('FRIEND_REQUEST_SEND', { targetUuid: a.uuid })).d.code, 'INVALID_TARGET');
    assert.equal((await a.request('FRIEND_REQUEST_SEND', {})).d.code, 'INVALID_PAYLOAD');

    const listB = await b.request('FRIEND_LIST');
    assert.equal(listB.op, 'FRIEND_LIST');
    assert.equal(listB.d.incomingRequests.length, 1);
    assert.deepEqual(listB.d.privacy, { allowFriendRequests: true, shareListeningStatus: true });
    const listA = await a.request('FRIEND_LIST');
    assert.equal(listA.d.outgoingRequests[0].toUuid, b.uuid);

    // 申请只能由接收方处理。
    const wrong = await a.request('FRIEND_REQUEST_ACCEPT', { requestId: recv.d.request.requestId });
    assert.equal(wrong.d.code, 'REQUEST_NOT_FOUND');

    const acc = await b.request('FRIEND_REQUEST_ACCEPT', { requestId: recv.d.request.requestId });
    assert.equal(acc.d.friend.uuid, a.uuid);
    const updA = await a.next('FRIEND_UPDATED');
    assert.equal(updA.d.friend.uuid, b.uuid);
    assert.equal(updA.d.friend.online, true);
    assert.equal(updA.d.friend.roomSummary, null);
    assert.equal((await b.next('FRIEND_UPDATED')).d.friend.uuid, a.uuid);

    assert.equal((await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid })).d.code, 'ALREADY_FRIENDS');
    const again = await b.request('FRIEND_REQUEST_ACCEPT', { requestId: recv.d.request.requestId });
    assert.equal(again.d.code, 'REQUEST_NOT_FOUND', '已处理的申请不可重复同意');

    const friendsA = (await a.request('FRIEND_LIST')).d;
    assert.deepEqual(friendsA.friends.map((f: any) => [f.username, f.online]), [['FrB', true]]);
    assert.equal(friendsA.outgoingRequests.length, 0);
    assert.equal((await b.request('FRIEND_LIST')).d.incomingRequests.length, 0);

    // 删除好友：对方收到 FRIEND_REMOVED。
    const rm = await a.request('FRIEND_REMOVE', { targetUuid: b.uuid });
    assert.equal(rm.op, 'ACK');
    assert.equal((await b.next('FRIEND_REMOVED')).d.uuid, a.uuid);
    assert.equal((await a.request('FRIEND_LIST')).d.friends.length, 0);
    assert.equal((await b.request('FRIEND_LIST')).d.friends.length, 0);
    assert.equal((await a.request('FRIEND_REMOVE', { targetUuid: b.uuid })).d.code, 'NOT_FRIENDS');
    await Promise.all([a.close(), b.close()]);
  });

  test('拒绝后申请方可再次申请；拒绝不推送给申请方', async () => {
    const a = await login(s, 'RjA');
    const c = await login(s, 'RjC');
    await c.request('FRIEND_REQUEST_SEND', { targetUuid: a.uuid });
    const recv = await a.next('FRIEND_REQUEST_RECEIVED');
    const rej = await a.request('FRIEND_REQUEST_REJECT', { requestId: recv.d.request.requestId });
    assert.equal(rej.op, 'ACK');
    await c.expectNone((f) => f.op.startsWith('FRIEND_'), 150);
    assert.equal((await c.request('FRIEND_LIST')).d.outgoingRequests.length, 0);
    assert.equal((await a.request('FRIEND_LIST')).d.incomingRequests.length, 0);
    assert.equal((await c.request('FRIEND_REQUEST_SEND', { targetUuid: a.uuid })).d.result, 'SENT');
    await Promise.all([a.close(), c.close()]);
  });

  test('双方互发申请时自动互加并通知双方', async () => {
    const d = await login(s, 'MuD');
    const e = await login(s, 'MuE');
    await d.request('FRIEND_REQUEST_SEND', { targetUuid: e.uuid });
    await e.next('FRIEND_REQUEST_RECEIVED');
    const res = await e.request('FRIEND_REQUEST_SEND', { username: 'MuD' });
    assert.equal(res.d.result, 'FRIENDS');
    assert.equal(res.d.friend.uuid, d.uuid);
    assert.equal((await d.next('FRIEND_UPDATED')).d.friend.uuid, e.uuid);
    assert.equal((await e.next('FRIEND_UPDATED')).d.friend.uuid, d.uuid);
    assert.equal((await d.request('FRIEND_LIST')).d.outgoingRequests.length, 0);
    assert.equal((await e.request('FRIEND_LIST')).d.friends.length, 1);
    await Promise.all([d.close(), e.close()]);
  });

  test('关闭 allowFriendRequests 后申请被拒；离线目标申请可在上线后看到', async () => {
    const a = await login(s, 'PvA');
    const b = await login(s, 'PvB');
    const priv = await b.request('PRIVACY_UPDATE', { allowFriendRequests: false });
    assert.equal(priv.d.privacy.allowFriendRequests, false);
    assert.equal((await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid })).d.code, 'REQUEST_NOT_ALLOWED');
    assert.equal((await b.request('PRIVACY_UPDATE', { allowFriendRequests: 'no' })).d.code, 'INVALID_PAYLOAD');
    await b.request('PRIVACY_UPDATE', { allowFriendRequests: true });
    await b.close();
    assert.equal((await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid })).d.result, 'SENT');
    const b2 = await login(s, 'PvB');
    assert.equal((await b2.request('FRIEND_LIST')).d.incomingRequests[0].fromName, 'PvA');
    await Promise.all([a.close(), b2.close()]);
  });
});

describe('在线状态与「正在听什么」实时推送', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('上下线、建房、切歌、可见性、离房推送给在线好友；陌生人收不到', async () => {
    const a = await login(s, 'PrA');
    let b = await login(s, 'PrB');
    const stranger = await login(s, 'PrX');
    await makeFriends(a, b);

    // 下线 → 上线。
    await b.close();
    const off = await a.next(presenceOf(b.uuid, (d) => d.online === false));
    assert.equal(off.d.roomSummary, null);
    b = await login(s, 'PrB');
    const on = await a.next(presenceOf(b.uuid, (d) => d.online === true));
    assert.equal(on.d.username, 'PrB');
    // AUTH_OK.friendsOnline 有真实在线好友。
    const c2 = await TestClient.connect(s.wsUrl);
    const authOk = await c2.request('AUTH', { token: b.token });
    assert.deepEqual(authOk.d.friendsOnline.map((f: any) => f.uuid), [a.uuid]);
    // 新连接顶替旧连接：在线态未变化，按去重不重复推送。
    await a.expectNone(presenceOf(b.uuid), 100);
    c2.uuid = authOk.d.user.uuid;
    b = c2;

    // 建房。
    const snap = await b.request('ROOM_CREATE', { name: '摸鱼电台' });
    const created = await a.next(presenceOf(b.uuid, (d) => d.roomSummary !== null));
    assert.equal(created.d.roomSummary.roomId, snap.d.roomId);
    assert.equal(created.d.roomSummary.roomName, '摸鱼电台');
    assert.equal(created.d.roomSummary.visibility, 'FRIENDS');
    assert.equal(created.d.roomSummary.memberCount, 1);
    assert.equal(created.d.roomSummary.currentTrack, null);
    assert.equal(created.d.roomSummary.joinable, true, '房主好友可加入');

    // 点歌起播 = 切歌。
    await b.request('QUEUE_ADD', { track: testTrack('tone-a') });
    const playing = await a.next(presenceOf(b.uuid, (d) => d.roomSummary?.currentTrack?.trackId === 'tone-a'));
    assert.equal(playing.d.roomSummary.status, 'PLAYING');
    // 暂停 / Seek 不推送。
    await b.request('PLAYBACK_PAUSE');
    await b.request('PLAYBACK_SEEK', { positionMs: 5000 });
    await a.expectNone(presenceOf(b.uuid), 150);
    // 切歌推送。
    await b.request('QUEUE_ADD', { track: testTrack('tone-b') });
    await b.request('PLAYBACK_SKIP');
    await a.next(presenceOf(b.uuid, (d) => d.roomSummary?.currentTrack?.trackId === 'tone-b'));
    // 修改可见性推送。
    await b.request('ROOM_UPDATE_SETTINGS', { visibility: 'PUBLIC' });
    await a.next(presenceOf(b.uuid, (d) => d.roomSummary?.visibility === 'PUBLIC'));
    // 好友入房：双方都收到对方 / 人数变化。
    await a.request('ROOM_JOIN', { roomId: snap.d.roomId });
    await a.next(presenceOf(b.uuid, (d) => d.roomSummary?.memberCount === 2));
    await b.next(presenceOf(a.uuid, (d) => d.roomSummary?.roomId === snap.d.roomId));
    // 离房。
    await a.request('ROOM_LEAVE');
    await b.next(presenceOf(a.uuid, (d) => d.roomSummary === null && d.online === true));
    await b.request('ROOM_LEAVE');
    await a.next(presenceOf(b.uuid, (d) => d.roomSummary === null));

    await stranger.expectNone((f) => f.op === 'FRIEND_PRESENCE_UPDATE', 50);
    assert.equal(stranger.frames.filter((f) => f.op === 'FRIEND_PRESENCE_UPDATE').length, 0);
    await Promise.all([a.close(), b.close(), stranger.close()]);
  });

  test('关闭 shareListeningStatus 后只暴露在线与否，不暴露房间与歌曲', async () => {
    const a = await login(s, 'ShA');
    const b = await login(s, 'ShB');
    await makeFriends(a, b);
    await b.request('ROOM_CREATE', { visibility: 'PUBLIC' });
    await b.request('QUEUE_ADD', { track: testTrack('tone-a') });
    await a.next(presenceOf(b.uuid, (d) => d.roomSummary?.currentTrack?.trackId === 'tone-a'));

    await b.request('PRIVACY_UPDATE', { shareListeningStatus: false });
    const hidden = await a.next(presenceOf(b.uuid, (d) => d.roomSummary === null));
    assert.equal(hidden.d.online, true);
    a.clear();
    // 之后切歌不再推送任何内容。
    await b.request('QUEUE_ADD', { track: testTrack('tone-b') });
    await b.request('PLAYBACK_SKIP');
    await a.expectNone(presenceOf(b.uuid), 150);
    const list = (await a.request('FRIEND_LIST')).d.friends.find((f: any) => f.uuid === b.uuid);
    assert.equal(list.online, true);
    assert.equal(list.roomSummary, null);
    const lobby = (await a.request('LOBBY_SNAPSHOT')).d;
    assert.equal(lobby.friendRooms.length, 0, '隐藏听歌状态后不出现在好友房间列表');
    // 重新开启后恢复。
    await b.request('PRIVACY_UPDATE', { shareListeningStatus: true });
    await a.next(presenceOf(b.uuid, (d) => d.roomSummary?.currentTrack?.trackId === 'tone-b'));
    await Promise.all([a.close(), b.close()]);
  });
});

describe('拉黑与隐私', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('拉黑自动断交、取消待处理申请、拦截申请 / 邀请 / 入房、隐藏在线态', async () => {
    const a = await login(s, 'BkA');
    const b = await login(s, 'BkB');
    const c = await login(s, 'BkC');
    await makeFriends(a, b);
    // C 向 A 的待处理申请。
    await c.request('FRIEND_REQUEST_SEND', { targetUuid: a.uuid });
    await a.next('FRIEND_REQUEST_RECEIVED');

    // B 在房间里邀请了 A（待处理）。
    const roomB = await b.request('ROOM_CREATE', {});
    await b.request('ROOM_INVITE_SEND', { targetUuid: a.uuid });
    await a.next('INVITE_RECEIVED');

    // A 拉黑 B 与 C。
    const blk = await a.request('USER_BLOCK', { targetUuid: b.uuid });
    assert.equal(blk.op, 'ACK');
    assert.equal((await b.next('FRIEND_REMOVED')).d.uuid, a.uuid);
    await a.request('USER_BLOCK', { username: 'BkC' });
    const listA = (await a.request('FRIEND_LIST')).d;
    assert.equal(listA.friends.length, 0);
    assert.equal(listA.incomingRequests.length, 0, '待处理申请被取消');
    assert.deepEqual(listA.blocked.map((x: any) => x.username).sort(), ['BkB', 'BkC']);
    assert.equal((await b.request('FRIEND_LIST')).d.friends.length, 0);
    assert.equal((await a.request('USER_BLOCK', { targetUuid: a.uuid })).d.code, 'INVALID_TARGET');

    // 被拉黑者无法申请（不泄露拉黑），拉黑者需先解除。
    assert.equal((await b.request('FRIEND_REQUEST_SEND', { targetUuid: a.uuid })).d.code, 'REQUEST_NOT_ALLOWED');
    assert.equal((await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid })).d.code, 'BLOCKED');
    // 来自被拉黑者的待处理邀请被忽略，邀请也发不出去。
    assert.equal((await a.request('LOBBY_SNAPSHOT')).d.invites.length, 0);
    assert.equal((await a.request('ROOM_JOIN', { roomId: roomB.d.roomId })).d.code, 'FORBIDDEN_ROOM');
    // 被对方拉黑时与普通非好友同码，不泄露拉黑。
    assert.equal((await b.request('ROOM_INVITE_SEND', { targetUuid: a.uuid })).d.code, 'NOT_FRIENDS');

    // 拉黑者的房间（好友 / 公开）被拉黑者都进不去，公开房间也不出现在其大厅。
    const roomA = await a.request('ROOM_CREATE', { visibility: 'PUBLIC', name: 'A 的公开房' });
    assert.equal((await b.request('ROOM_JOIN', { roomId: roomA.d.roomId })).d.code, 'FORBIDDEN_ROOM');
    assert.equal((await b.request('ROOM_JOIN', { roomCode: roomA.d.roomCode })).d.code, 'FORBIDDEN_ROOM');
    const lobbyB = (await b.request('LOBBY_SNAPSHOT')).d;
    assert.ok(!lobbyB.publicRooms.some((r: any) => r.roomId === roomA.d.roomId));
    const lobbyC = (await c.request('LOBBY_SNAPSHOT')).d;
    assert.ok(!lobbyC.publicRooms.some((r: any) => r.roomId === roomA.d.roomId));

    // 在线态隐藏：A 上下线，B 收不到任何推送。
    b.clear();
    await a.close();
    const a2 = await login(s, 'BkA');
    await b.expectNone((f) => f.op === 'FRIEND_PRESENCE_UPDATE', 200);

    // 解除拉黑后可以重新申请，但不会自动恢复好友。
    await a2.request('USER_UNBLOCK', { targetUuid: b.uuid });
    assert.equal((await a2.request('FRIEND_LIST')).d.blocked.length, 1);
    assert.equal((await b.request('FRIEND_REQUEST_SEND', { targetUuid: a2.uuid })).d.result, 'SENT');
    await Promise.all([a2.close(), b.close(), c.close()]);
  });
});

describe('房间邀请与 FRIENDS 房间访问控制', () => {
  let s: Started;
  before(async () => {
    s = await startServer({ inviteTtlMs: 1000 });
  });
  after(async () => s.server.close());

  test('陌生人被拒 / 房主好友可进 / 持有效邀请可进；邀请消费与各类拦截', async () => {
    const host = await login(s, 'IvHost');
    const friend = await login(s, 'IvFriend');
    const member = await login(s, 'IvMember');
    const invitee = await login(s, 'IvInvitee');
    const stranger = await login(s, 'IvStranger');
    await makeFriends(host, friend);
    await makeFriends(host, member);
    await makeFriends(member, invitee); // invitee 不是房主好友

    const snap = await host.request('ROOM_CREATE', { name: '好友局' });
    await host.request('QUEUE_ADD', { track: testTrack('tone-a') });
    const { roomId, roomCode } = snap.d;

    const denied = await stranger.request('ROOM_JOIN', { roomCode });
    assert.equal(denied.d.code, 'FORBIDDEN_ROOM');
    assert.equal((await invitee.request('ROOM_JOIN', { roomId })).d.code, 'FORBIDDEN_ROOM');
    assert.equal((await friend.request('ROOM_JOIN', { roomCode })).op, 'ROOM_SNAPSHOT');
    assert.equal((await member.request('ROOM_JOIN', { roomId })).op, 'ROOM_SNAPSHOT');

    // 成员邀请自己的好友。
    assert.equal((await member.request('ROOM_INVITE_SEND', { targetUuid: stranger.uuid })).d.code, 'NOT_FRIENDS');
    assert.equal((await member.request('ROOM_INVITE_SEND', { targetUuid: friend.uuid })).d.code, 'NOT_FRIENDS');
    assert.equal((await member.request('ROOM_INVITE_SEND', { targetUuid: host.uuid })).d.code, 'ALREADY_IN_ROOM');
    assert.equal((await invitee.request('ROOM_INVITE_SEND', { targetUuid: member.uuid })).d.code, 'NOT_IN_ROOM');
    const before = Date.now();
    const inv = await member.request('ROOM_INVITE_SEND', { targetUuid: invitee.uuid });
    assert.equal(inv.op, 'ACK');
    assert.equal(inv.d.delivered, true);
    const recv = await invitee.next('INVITE_RECEIVED');
    assert.equal(recv.d.inviteId, inv.d.inviteId);
    assert.equal(recv.d.roomId, roomId);
    assert.equal(recv.d.roomCode, roomCode);
    assert.equal(recv.d.roomName, '好友局');
    assert.equal(recv.d.fromUuid, member.uuid);
    assert.equal(recv.d.fromName, 'IvMember');
    assert.equal(recv.d.currentTrack.trackId, 'tone-a');
    assert.equal(recv.d.memberCount, 3);
    assert.ok(recv.d.expiresAtMs >= before + 900 && recv.d.expiresAtMs <= Date.now() + 1100);

    const lobby = (await invitee.request('LOBBY_SNAPSHOT')).d;
    assert.equal(lobby.invites.length, 1);
    assert.equal(lobby.invites[0].inviteId, inv.d.inviteId);

    // 持有效邀请可凭房间码加入；加入后邀请被消费。
    assert.equal((await invitee.request('ROOM_JOIN', { roomCode })).op, 'ROOM_SNAPSHOT');
    assert.equal((await invitee.request('LOBBY_SNAPSHOT')).d.invites.length, 0);
    await invitee.request('ROOM_LEAVE');
    assert.equal((await invitee.request('ROOM_JOIN', { roomId })).d.code, 'FORBIDDEN_ROOM', '邀请已消费');

    // 过期邀请无效。
    await member.request('ROOM_INVITE_SEND', { targetUuid: invitee.uuid });
    await invitee.next('INVITE_RECEIVED');
    await sleep(1100);
    assert.equal((await invitee.request('LOBBY_SNAPSHOT')).d.invites.length, 0);
    assert.equal((await invitee.request('ROOM_JOIN', { roomId })).d.code, 'FORBIDDEN_ROOM', '邀请已过期');

    // PUBLIC 房间任何未被拉黑者都可进。
    await host.request('ROOM_UPDATE_SETTINGS', { visibility: 'PUBLIC' });
    assert.equal((await stranger.request('ROOM_JOIN', { roomCode })).op, 'ROOM_SNAPSHOT');
    await Promise.all([host, friend, member, invitee, stranger].map((c) => c.close()));
  });

  test('离线目标：邀请保留，上线后在大厅可见', async () => {
    const host = await login(s, 'OfHost');
    let target = await login(s, 'OfTarget');
    await makeFriends(host, target);
    await target.close();
    await host.request('ROOM_CREATE', {});
    const inv = await host.request('ROOM_INVITE_SEND', { targetUuid: target.uuid });
    assert.equal(inv.d.delivered, false);
    target = await login(s, 'OfTarget');
    const lobby = (await target.request('LOBBY_SNAPSHOT')).d;
    assert.equal(lobby.invites.length, 1);
    assert.equal(lobby.invites[0].fromName, 'OfHost');
    await Promise.all([host.close(), target.close()]);
  });
});

describe('LOBBY_SNAPSHOT 大厅聚合', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('聚合可加入的好友房间、待处理邀请与公开房间（WS 与 HTTP 一致）', async () => {
    const v = await login(s, 'LbViewer');
    const f1 = await login(s, 'LbF1'); // 好友，自己开好友房
    const f2 = await login(s, 'LbF2'); // 好友，在陌生人的公开房
    const f3 = await login(s, 'LbF3'); // 好友，在陌生人的好友房（不可加入）
    const x = await login(s, 'LbX'); // 好友，邀请 viewer
    const p = await login(s, 'LbP'); // 陌生人，公开房房主
    const q = await login(s, 'LbQ'); // 陌生人，好友房房主
    for (const f of [f1, f2, f3, x]) await makeFriends(v, f);
    await makeFriends(q, f3);

    const r1 = await f1.request('ROOM_CREATE', { name: 'F1 好友房' });
    const r2 = await p.request('ROOM_CREATE', { name: 'P 公开房', visibility: 'PUBLIC' });
    await f2.request('ROOM_JOIN', { roomId: r2.d.roomId });
    const r3 = await q.request('ROOM_CREATE', { name: 'Q 好友房' });
    await f3.request('ROOM_JOIN', { roomId: r3.d.roomId });
    const r4 = await x.request('ROOM_CREATE', { name: 'X 邀请房' });
    await x.request('ROOM_INVITE_SEND', { targetUuid: v.uuid });
    await v.next('INVITE_RECEIVED');

    const lobby = await v.request('LOBBY_SNAPSHOT');
    assert.equal(lobby.op, 'LOBBY_SNAPSHOT');
    const d = lobby.d;
    assert.equal(d.currentRoomId, null);
    const friendRoomIds = d.friendRooms.map((r: any) => r.roomId).sort();
    assert.deepEqual(friendRoomIds, [r1.d.roomId, r2.d.roomId, r4.d.roomId].sort(), 'Q 的好友房不可加入，不应出现');
    const r2Entry = d.friendRooms.find((r: any) => r.roomId === r2.d.roomId);
    assert.deepEqual(r2Entry.friends.map((f: any) => f.username), ['LbF2']);
    assert.equal(r2Entry.memberCount, 2);
    assert.equal(r2Entry.hostName, 'LbP');
    assert.ok(d.friendRooms.every((r: any) => r.joinable === true));
    assert.deepEqual(d.invites.map((i: any) => i.roomId), [r4.d.roomId]);
    assert.deepEqual(d.publicRooms.map((r: any) => r.roomId), [r2.d.roomId]);
    assert.ok(!JSON.stringify(d).includes(r3.d.roomId), '不可加入的陌生好友房不出现在大厅任何位置');

    // HTTP 版本同结构。
    const http = await fetch(`${s.httpUrl}/api/v1/lobby`, { headers: { Authorization: `Bearer ${v.token}` } });
    assert.equal(http.status, 200);
    const hj = (await http.json()) as any;
    assert.deepEqual(hj.friendRooms.map((r: any) => r.roomId).sort(), friendRoomIds);
    assert.equal(hj.invites.length, 1);
    assert.equal((await fetch(`${s.httpUrl}/api/v1/lobby`)).status, 401);
    assert.equal(
      (await fetch(`${s.httpUrl}/api/v1/lobby`, { headers: { Authorization: 'Bearer ys_forged' } })).status,
      401,
    );
    await Promise.all([v, f1, f2, f3, x, p, q].map((c) => c.close()));
  });
});

describe('社交操作的安全保护', () => {
  test('禁止负载扫描、reqId 幂等、好友申请与邀请限流', async () => {
    const s = await startServer({
      rateLimit: { authPerMinute: 1000, roomCreatePerMinute: 1000, queueAddPerMinute: 1000, friendRequestPerMinute: 2, inviteSendPerMinute: 1 },
    });
    try {
      const a = await login(s, 'SecA');
      const b = await login(s, 'SecB');
      const c = await login(s, 'SecC');
      const d = await login(s, 'SecD');
      const bad = await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid, cookie: 'MUSIC_U=abc' });
      assert.equal(bad.d.code, 'FORBIDDEN_PAYLOAD');
      const bad2 = await a.request('USER_BLOCK', { username: 'SecB', note: 'https://m7.music.126.net/x.mp3' });
      assert.equal(bad2.d.code, 'FORBIDDEN_PAYLOAD');

      const first = await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid }, 'fr-1');
      const replay = await a.request('FRIEND_REQUEST_SEND', { targetUuid: b.uuid }, 'fr-1');
      assert.equal(first.d.result, 'SENT');
      assert.deepEqual(replay.d, first.d, '同 reqId 重放首次响应而不是 REQUEST_EXISTS');
      await a.request('FRIEND_REQUEST_SEND', { targetUuid: c.uuid });
      assert.equal((await a.request('FRIEND_REQUEST_SEND', { targetUuid: d.uuid })).d.code, 'RATE_LIMITED');

      await makeFriends(b, c);
      await makeFriends(b, d);
      await b.request('ROOM_CREATE', {});
      assert.equal((await b.request('ROOM_INVITE_SEND', { targetUuid: c.uuid })).op, 'ACK');
      assert.equal((await b.request('ROOM_INVITE_SEND', { targetUuid: d.uuid })).d.code, 'RATE_LIMITED');
      await Promise.all([a, b, c, d].map((x) => x.close()));
    } finally {
      await s.server.close();
    }
  });
});

describe('SQLite 迁移', () => {
  test('旧版 users 表自动补齐隐私列，默认值为 1', () => {
    const dir = mkdtempSync(join(tmpdir(), 'yuisync-mig-'));
    const path = join(dir, 'old.db');
    try {
      const old = new DatabaseSync(path);
      old.exec(`CREATE TABLE users (uuid TEXT PRIMARY KEY, username TEXT NOT NULL, last_seen_at INTEGER NOT NULL, created_at INTEGER NOT NULL);
        INSERT INTO users VALUES ('${'a'.repeat(32)}', 'Old', 1, 1);`);
      old.close();
      const db = openDatabase(path);
      const row = db.prepare('SELECT allow_friend_requests a, share_listening_status s FROM users').get() as { a: number; s: number };
      assert.deepEqual({ ...row }, { a: 1, s: 1 });
      db.close();
      // 幂等：再次打开不报错。
      openDatabase(path).close();
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});

describe('审查回归：跨视图隐私、拉黑撤回、错误码一致、钩子异常隔离', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('FRIENDS 房主关闭分享：经同房好友看到的摘要隐去房名与房主', async () => {
    const a = await login(s, 'HdA');
    const host = await login(s, 'HdHost');
    const c = await login(s, 'HdC');
    await makeFriends(a, host);
    await makeFriends(a, c);
    await makeFriends(host, c);
    const snap = await host.request('ROOM_CREATE', {});
    await c.request('ROOM_JOIN', { roomId: snap.d.roomId });
    await host.request('QUEUE_ADD', { track: testTrack('tone-a') });
    await host.request('PRIVACY_UPDATE', { shareListeningStatus: false });
    await a.next(presenceOf(host.uuid, (d) => d.roomSummary === null));
    const viaC = await a.next(presenceOf(c.uuid, (d) => d.roomSummary?.hostName === null));
    assert.equal(viaC.d.roomSummary.roomName, null);
    assert.equal(viaC.d.roomSummary.hostUuid, null);
    assert.equal(viaC.d.roomSummary.currentTrack.trackId, 'tone-a', 'C 自己的听歌信息仍可见');
    const list = (await a.request('FRIEND_LIST')).d.friends;
    assert.equal(list.find((f: any) => f.uuid === host.uuid).roomSummary, null);
    assert.equal(list.find((f: any) => f.uuid === c.uuid).roomSummary.hostName, null);
    assert.ok(!JSON.stringify((await a.request('LOBBY_SNAPSHOT')).d).includes('HdHost'));
    // 同房成员看到的不打码。
    const cView = (await c.request('FRIEND_LIST')).d.friends.find((f: any) => f.uuid === a.uuid);
    assert.equal(cView.roomSummary, null);
    await Promise.all([a, host, c].map((x) => x.close()));
  });

  test('邀请人关闭分享后，邀请不再附带实时曲目', async () => {
    const host = await login(s, 'IsHost');
    const t = await login(s, 'IsTarget');
    await makeFriends(host, t);
    await host.request('ROOM_CREATE', {});
    await host.request('QUEUE_ADD', { track: testTrack('tone-a') });
    await host.request('ROOM_INVITE_SEND', { targetUuid: t.uuid });
    assert.equal((await t.next('INVITE_RECEIVED')).d.currentTrack.trackId, 'tone-a');
    await host.request('PRIVACY_UPDATE', { shareListeningStatus: false });
    await host.request('QUEUE_ADD', { track: testTrack('tone-b') });
    await host.request('PLAYBACK_SKIP');
    const lobby = (await t.request('LOBBY_SNAPSHOT')).d;
    assert.equal(lobby.invites[0].currentTrack, null);
    assert.ok(!JSON.stringify(lobby).includes('tone-b'));
    await Promise.all([host.close(), t.close()]);
  });

  test('房主拉黑查看者：撤回共同好友的房间摘要；解除后恢复', async () => {
    const a = await login(s, 'RvA');
    const host = await login(s, 'RvHost');
    const c = await login(s, 'RvC');
    await makeFriends(a, c);
    const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC' });
    await c.request('ROOM_JOIN', { roomId: snap.d.roomId });
    await a.next(presenceOf(c.uuid, (d) => d.roomSummary?.roomId === snap.d.roomId));
    await host.request('USER_BLOCK', { targetUuid: a.uuid });
    await a.next(presenceOf(c.uuid, (d) => d.roomSummary === null && d.online === true));
    await host.request('USER_UNBLOCK', { targetUuid: a.uuid });
    await a.next(presenceOf(c.uuid, (d) => d.roomSummary?.roomId === snap.d.roomId));
    await Promise.all([a, host, c].map((x) => x.close()));
  });

  test('FORBIDDEN_ROOM 对「被房主拉黑」与「非好友无邀请」返回同一文案', async () => {
    const host = await login(s, 'FmHost');
    const blocked = await login(s, 'FmBlocked');
    const stranger = await login(s, 'FmStranger');
    await host.request('USER_BLOCK', { targetUuid: blocked.uuid });
    const snap = await host.request('ROOM_CREATE', {});
    const e1 = await blocked.request('ROOM_JOIN', { roomId: snap.d.roomId });
    const e2 = await stranger.request('ROOM_JOIN', { roomId: snap.d.roomId });
    assert.equal(e1.d.code, 'FORBIDDEN_ROOM');
    assert.deepEqual(e1.d, e2.d);
    await Promise.all([host, blocked, stranger].map((x) => x.close()));
  });

  test('定时器里通知钩子抛错不会中断自然播完推进，也不会让进程崩溃', async () => {
    const errors: string[] = [];
    const sent: string[] = [];
    const rm = new RoomManager(
      {
        reconnectGraceMs: 50,
        emptyRoomGraceMs: 50,
        maxRoomMembers: 10,
        maxQueueLength: 10,
        blockedWords: [],
        onHookError: (_err, hook) => errors.push(hook),
      },
      (op) => () => sent.push(op),
    );
    rm.setHooks({
      checkJoin: () => undefined,
      onJoined: () => undefined,
      onPresenceAffected: () => {
        throw new Error('db down');
      },
      onRoomDisposed: () => {
        throw new Error('db down');
      },
    });
    const actor = { uuid: 'a'.repeat(32), username: 'Hook' };
    const snap = rm.createRoom(actor, {});
    rm.queueAdd(actor, { track: testTrack('tone-a', 100) });
    await sleep(250);
    const room = rm.getRoom(snap.roomId)!;
    assert.equal(room.timeline.status, 'STOPPED', '自然播完照常推进');
    assert.ok(errors.includes('onPresenceAffected'));
    // 断线超时 + 空房回收路径同样不抛。
    rm.onDisconnect(actor.uuid);
    await sleep(200);
    assert.equal(rm.roomCount, 0);
    assert.ok(errors.includes('onRoomDisposed'));
    rm.close();
  });
});
