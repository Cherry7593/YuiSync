import {
  isObject,
  optionalBoolean,
  optionalString,
  ProtocolError,
  S2C,
  validateTarget,
  type RoomVisibility,
  type TrackRef,
} from '../protocol.js';
import type { Actor, Room } from '../room/room.js';
import type { RoomHooks, RoomManager, SendFn } from '../room/room-manager.js';
import type { RateLimiter } from '../util/rate-limiter.js';
import type { InviteStore, RoomInvite } from './invites.js';
import type { FriendRequestRow, PrivacySettings, SocialStore, UserRow } from './store.js';

// ---------- 对外视图 ----------

export interface RoomSummary {
  roomId: string;
  /**
   * FRIENDS 房间的房主关闭了 shareListeningStatus 时，经其他好友看到的摘要会隐去
   * 房名与房主身份（null），只保留该好友自己的听歌信息；PUBLIC 房间本身是公开信息，不打码。
   */
  roomName: string | null;
  visibility: RoomVisibility;
  hostUuid: string | null;
  hostName: string | null;
  memberCount: number;
  status: string;
  currentTrack: TrackRef | null;
  /** 查看者此刻能否直接加入（可见性 / 好友 / 邀请 / 拉黑 / 人数综合判断）。 */
  joinable: boolean;
  /** 服务器常驻官方频道（大厅 publicRooms 永远置顶）。 */
  isOfficial?: boolean;
  /** 当前正在播放兜底歌单曲目。 */
  idlePlaying?: boolean;
}

export interface FriendView {
  uuid: string;
  username: string;
  online: boolean;
  /** 仅当对方在线、开启分享听歌状态、且与房主无拉黑关系时才暴露。 */
  roomSummary: RoomSummary | null;
  sinceMs?: number;
}

export interface RequestView {
  requestId: string;
  fromUuid: string;
  fromName: string;
  toUuid: string;
  toName: string;
  createdAtMs: number;
}

export interface InviteView {
  inviteId: string;
  roomId: string;
  roomCode: string;
  roomName: string;
  visibility: RoomVisibility;
  fromUuid: string;
  fromName: string;
  /** 邀请人关闭 shareListeningStatus 时为 null。 */
  currentTrack: TrackRef | null;
  memberCount: number;
  expiresAtMs: number;
}

export interface SocialServiceDeps {
  store: SocialStore;
  invites: InviteStore;
  rooms: RoomManager;
  send: SendFn;
  isOnline: (uuid: string) => boolean;
  friendRequestLimiter: RateLimiter;
  inviteLimiter: RateLimiter;
}

/**
 * 好友 / 拉黑 / 隐私 / 房间邀请 / 在线态推送。
 *
 * 可见性规则（集中在这里，便于审计）：
 * - 好友与拉黑互斥：拉黑会解除好友并关闭双方待处理申请、删除双方邀请。
 * - 「在线 / 正在听」只推送给在线好友；对方关闭 shareListeningStatus 时 roomSummary 恒为 null。
 * - 查看者与房间房主之间存在任一方向拉黑时，不暴露该房间摘要，也不出现在大厅。
 * - FRIENDS 房间仅允许：房主本人、房主好友、持有效邀请者加入；房主拉黑的人任何房间都进不去。
 */
export class SocialService implements RoomHooks {
  /** `${owner}>${viewer}` → 上次推送的摘要 JSON，用于去重（同内容不重复推送）。 */
  private readonly lastPushed = new Map<string, string>();

  constructor(private readonly deps: SocialServiceDeps) {}

  // ======================= 查询 =======================

  friendList(actor: Actor) {
    const { store } = this.deps;
    return {
      friends: store.listFriends(actor.uuid).map((f) => ({ ...this.friendView(f, actor.uuid), sinceMs: f.sinceMs })),
      incomingRequests: store.listIncoming(actor.uuid).map(requestView),
      outgoingRequests: store.listOutgoing(actor.uuid).map(requestView),
      blocked: store.listBlocks(actor.uuid),
      privacy: store.getPrivacy(actor.uuid),
    };
  }

  /** 大厅首屏：可加入的好友房间 + 待处理邀请 + 公开房间。 */
  lobby(viewerUuid: string) {
    const { store, rooms } = this.deps;
    const friendRooms: Array<RoomSummary & { friends: Array<{ uuid: string; username: string }> }> = [];
    const seen = new Map<string, (typeof friendRooms)[number]>();
    for (const f of store.listFriends(viewerUuid)) {
      const view = this.friendView(f, viewerUuid);
      if (!view.roomSummary || !view.roomSummary.joinable) continue;
      let entry = seen.get(view.roomSummary.roomId);
      if (!entry) {
        entry = { ...view.roomSummary, friends: [] };
        seen.set(entry.roomId, entry);
        friendRooms.push(entry);
      }
      entry.friends.push({ uuid: f.uuid, username: f.username });
    }

    // activeRooms() 已包含官方频道（0 人也在）；官方频道永远置顶，其余按人数降序。
    const publicRooms = rooms
      .activeRooms()
      .filter((r) => r.visibility === 'PUBLIC' && (r.isOfficial || !store.isBlockedEither(viewerUuid, r.hostUuid)))
      .map((r) => this.roomSummary(r, viewerUuid))
      .sort((a, b) => Number(b.isOfficial === true) - Number(a.isOfficial === true) || b.memberCount - a.memberCount);

    return {
      currentRoomId: rooms.roomOf(viewerUuid)?.roomId ?? null,
      friendRooms,
      invites: this.pendingInvites(viewerUuid),
      publicRooms,
    };
  }

  // ======================= 好友申请 =======================

  sendFriendRequest(actor: Actor, d: unknown) {
    const { store } = this.deps;
    const target = this.resolveTarget(actor, d);
    if (!this.deps.friendRequestLimiter.tryConsume(actor.uuid)) {
      throw new ProtocolError('RATE_LIMITED', '好友申请过于频繁');
    }
    if (store.isBlocked(actor.uuid, target.uuid)) throw new ProtocolError('BLOCKED', '你已拉黑对方，请先解除拉黑');
    // 被对方拉黑与对方关闭申请使用同一错误码，不泄露拉黑关系。
    if (store.isBlocked(target.uuid, actor.uuid)) {
      throw new ProtocolError('REQUEST_NOT_ALLOWED', '对方暂不接受好友申请');
    }
    if (store.areFriends(actor.uuid, target.uuid)) throw new ProtocolError('ALREADY_FRIENDS', '你们已经是好友');

    // 对方已向我发过申请：直接互加。
    const reverse = store.findPending(target.uuid, actor.uuid);
    if (reverse) {
      this.becomeFriends(reverse, target.uuid, actor.uuid);
      return { result: 'FRIENDS', friend: this.friendView(target, actor.uuid) };
    }
    if (!store.getPrivacy(target.uuid).allowFriendRequests) {
      throw new ProtocolError('REQUEST_NOT_ALLOWED', '对方暂不接受好友申请');
    }
    if (store.findPending(actor.uuid, target.uuid)) throw new ProtocolError('REQUEST_EXISTS', '已发送过申请，等待对方处理');

    const req = store.createRequest(actor.uuid, target.uuid);
    const view = requestView(req);
    this.deps.send(target.uuid, S2C.FRIEND_REQUEST_RECEIVED, { request: view });
    return { result: 'SENT', request: view };
  }

  acceptFriendRequest(actor: Actor, d: unknown) {
    const req = this.requireIncoming(actor, d);
    if (this.deps.store.isBlockedEither(actor.uuid, req.fromUuid)) {
      this.deps.store.setRequestStatus(req.id, 'CANCELLED');
      throw new ProtocolError('REQUEST_NOT_FOUND', '申请不存在或已处理');
    }
    this.becomeFriends(req.id, req.fromUuid, actor.uuid);
    const other = { uuid: req.fromUuid, username: req.fromName };
    return { friend: this.friendView(other, actor.uuid) };
  }

  rejectFriendRequest(actor: Actor, d: unknown) {
    const req = this.requireIncoming(actor, d);
    this.deps.store.setRequestStatus(req.id, 'REJECTED');
    // 拒绝不通知申请方（温和处理，避免社交压力）。
    return { requestId: req.id };
  }

  removeFriend(actor: Actor, d: unknown) {
    const { store } = this.deps;
    const target = this.resolveTarget(actor, d);
    if (!store.removeFriendship(actor.uuid, target.uuid)) throw new ProtocolError('NOT_FRIENDS', '你们不是好友');
    this.afterUnfriend(actor.uuid, target.uuid);
    this.deps.send(target.uuid, S2C.FRIEND_REMOVED, { uuid: actor.uuid });
    return { uuid: target.uuid };
  }

  // ======================= 拉黑 / 隐私 =======================

  block(actor: Actor, d: unknown) {
    const { store } = this.deps;
    const target = this.resolveTarget(actor, d);
    const wasFriend = store.tx(() => {
      store.addBlock(actor.uuid, target.uuid);
      store.closePendingBetween(actor.uuid, target.uuid, 'CANCELLED');
      return store.removeFriendship(actor.uuid, target.uuid);
    });
    this.afterUnfriend(actor.uuid, target.uuid);
    // 对被拉黑者表现为普通的「好友被移除」，不暴露拉黑本身。
    if (wasFriend) this.deps.send(target.uuid, S2C.FRIEND_REMOVED, { uuid: actor.uuid });
    // 共同好友房间的摘要可见性随拉黑变化（房主与查看者拉黑时隐藏），对双方重算。
    this.refreshViewer(actor.uuid);
    this.refreshViewer(target.uuid);
    return { uuid: target.uuid, username: target.username };
  }

  unblock(actor: Actor, d: unknown) {
    const target = this.resolveTarget(actor, d);
    if (this.deps.store.removeBlock(actor.uuid, target.uuid)) {
      this.refreshViewer(actor.uuid);
      this.refreshViewer(target.uuid);
    }
    return { uuid: target.uuid };
  }

  updatePrivacy(actor: Actor, d: unknown): { privacy: PrivacySettings } {
    const p = isObject(d) ? d : {};
    const patch: Partial<PrivacySettings> = {};
    const allow = optionalBoolean(p.allowFriendRequests, 'allowFriendRequests');
    const share = optionalBoolean(p.shareListeningStatus, 'shareListeningStatus');
    if (allow !== undefined) patch.allowFriendRequests = allow;
    if (share !== undefined) patch.shareListeningStatus = share;
    const privacy = this.deps.store.updatePrivacy(actor.uuid, patch);
    // 房主的分享设置会影响同房所有成员的房间摘要（房名 / 房主打码），一并重算。
    const room = this.deps.rooms.roomOf(actor.uuid);
    this.onPresenceAffected([actor.uuid, ...(room ? room.members.keys() : [])]);
    return { privacy };
  }

  // ======================= 房间邀请 =======================

  sendInvite(actor: Actor, d: unknown) {
    const { store, rooms, invites } = this.deps;
    const room = rooms.roomOf(actor.uuid);
    if (!room) throw new ProtocolError('NOT_IN_ROOM', '当前不在任何房间');
    const target = this.resolveTarget(actor, d);
    if (!this.deps.inviteLimiter.tryConsume(actor.uuid)) throw new ProtocolError('RATE_LIMITED', '邀请过于频繁');
    // 只有「我拉黑了对方」才明确提示；被对方拉黑时好友关系已解除，与普通非好友同码同文案。
    if (store.isBlocked(actor.uuid, target.uuid)) throw new ProtocolError('BLOCKED', '你已拉黑对方，请先解除拉黑');
    if (!store.areFriends(actor.uuid, target.uuid)) throw new ProtocolError('NOT_FRIENDS', '只能邀请好友');
    // 房主与目标之间有拉黑时目标进不去，用房间级通用错误提前拦截，不指明哪一方拉黑。
    if (store.isBlockedEither(room.hostUuid, target.uuid)) throw new ProtocolError('FORBIDDEN_ROOM', FORBIDDEN_ROOM_MESSAGE);
    if (room.members.has(target.uuid)) throw new ProtocolError('ALREADY_IN_ROOM', '对方已在房间中');

    const invite = invites.create(room.roomId, actor, target.uuid);
    const online = this.deps.isOnline(target.uuid);
    if (online) this.deps.send(target.uuid, S2C.INVITE_RECEIVED, this.inviteView(invite, room));
    return { inviteId: invite.inviteId, expiresAtMs: invite.expiresAtMs, delivered: online };
  }

  // ======================= 在线态 =======================

  /** 用户上线：返回在线好友摘要（AUTH_OK.friendsOnline），并通知其在线好友。 */
  onUserOnline(uuid: string): FriendView[] {
    this.forgetViewer(uuid);
    this.onPresenceAffected([uuid]);
    return this.deps.store
      .listFriends(uuid)
      .filter((f) => this.deps.isOnline(f.uuid))
      .map((f) => this.friendView(f, uuid));
  }

  onUserOffline(uuid: string): void {
    this.forgetViewer(uuid);
    this.onPresenceAffected([uuid]);
  }

  // ======================= RoomHooks =======================

  checkJoin(actor: Actor, room: Room): void {
    // 官方频道是公共电台，没有房主：任何已认证玩家都可进入。
    if (room.isOfficial) return;
    const { store, invites } = this.deps;
    if (store.isBlocked(room.hostUuid, actor.uuid)) throw new ProtocolError('FORBIDDEN_ROOM', FORBIDDEN_ROOM_MESSAGE);
    if (room.visibility === 'PUBLIC' || actor.uuid === room.hostUuid) return;
    if (store.areFriends(actor.uuid, room.hostUuid)) return;
    if (invites.hasValid(actor.uuid, room.roomId)) return;
    throw new ProtocolError('FORBIDDEN_ROOM', FORBIDDEN_ROOM_MESSAGE);
  }

  onJoined(uuid: string, room: Room): void {
    this.deps.invites.consume(uuid, room.roomId);
  }

  onRoomDisposed(roomId: string): void {
    this.deps.invites.removeForRoom(roomId);
  }

  /** 向每个受影响用户的在线好友推送最新摘要（按查看者计算，内容未变则不推送）。 */
  onPresenceAffected(uuids: Iterable<string>): void {
    const { store, isOnline, send } = this.deps;
    for (const ownerUuid of new Set(uuids)) {
      const owner = store.findUserByUuid(ownerUuid);
      if (!owner) continue;
      for (const viewer of store.listFriends(ownerUuid)) {
        if (!isOnline(viewer.uuid)) continue;
        const view = this.friendView(owner, viewer.uuid);
        const payload = { uuid: view.uuid, username: view.username, online: view.online, roomSummary: view.roomSummary };
        const key = `${ownerUuid}>${viewer.uuid}`;
        const json = JSON.stringify(payload);
        if (this.lastPushed.get(key) === json) continue;
        this.lastPushed.set(key, json);
        send(viewer.uuid, S2C.FRIEND_PRESENCE_UPDATE, payload);
      }
    }
  }

  // ======================= 内部 =======================

  private friendView(owner: UserRow, viewerUuid: string): FriendView {
    const online = this.deps.isOnline(owner.uuid);
    let roomSummary: RoomSummary | null = null;
    if (online && this.deps.store.getPrivacy(owner.uuid).shareListeningStatus) {
      const room = this.deps.rooms.roomOf(owner.uuid);
      if (room && (room.isOfficial || !this.deps.store.isBlockedEither(viewerUuid, room.hostUuid))) {
        roomSummary = this.roomSummary(room, viewerUuid);
      }
    }
    return { uuid: owner.uuid, username: owner.username, online, roomSummary };
  }

  private roomSummary(room: Room, viewerUuid: string): RoomSummary {
    const t = room.timeline.currentItem?.track ?? null;
    const hideHost =
      room.visibility !== 'PUBLIC' &&
      room.hostUuid !== viewerUuid &&
      !room.members.has(viewerUuid) &&
      !this.deps.store.getPrivacy(room.hostUuid).shareListeningStatus;
    return {
      roomId: room.roomId,
      roomName: hideHost ? null : room.name,
      visibility: room.visibility,
      hostUuid: hideHost ? null : room.hostUuid,
      hostName: hideHost ? null : (room.members.get(room.hostUuid)?.username ?? ''),
      memberCount: room.members.size,
      status: room.timeline.status,
      currentTrack: t ? { ...t, artists: [...t.artists] } : null,
      joinable: this.canJoin(viewerUuid, room),
      isOfficial: room.isOfficial,
      idlePlaying: room.timeline.currentItem?.isIdle === true,
    };
  }

  private canJoin(viewerUuid: string, room: Room): boolean {
    if (room.members.has(viewerUuid)) return true;
    if (room.members.size >= this.deps.rooms.memberCapOf(room)) return false;
    try {
      this.checkJoin({ uuid: viewerUuid, username: '' }, room);
      return true;
    } catch {
      return false;
    }
  }

  private pendingInvites(viewerUuid: string): InviteView[] {
    const { invites, rooms, store } = this.deps;
    const out: InviteView[] = [];
    for (const inv of invites.listFor(viewerUuid)) {
      const room = rooms.getRoom(inv.roomId);
      if (!room || room.members.size === 0 || room.members.has(viewerUuid)) continue;
      if (store.isBlockedEither(viewerUuid, inv.fromUuid) || store.isBlockedEither(viewerUuid, room.hostUuid)) continue;
      out.push(this.inviteView(inv, room));
    }
    return out;
  }

  private inviteView(inv: RoomInvite, room: Room): InviteView {
    // 邀请是邀请人主动分享的入房凭据；实时曲目只在邀请人此刻仍分享听歌状态时附带。
    const share = this.deps.store.getPrivacy(inv.fromUuid).shareListeningStatus;
    const t = share ? (room.timeline.currentItem?.track ?? null) : null;
    return {
      inviteId: inv.inviteId,
      roomId: room.roomId,
      roomCode: room.roomCode,
      roomName: room.name,
      visibility: room.visibility,
      fromUuid: inv.fromUuid,
      fromName: inv.fromName,
      currentTrack: t ? { ...t, artists: [...t.artists] } : null,
      memberCount: room.members.size,
      expiresAtMs: inv.expiresAtMs,
    };
  }

  private becomeFriends(requestId: string, fromUuid: string, toUuid: string): void {
    const { store, send } = this.deps;
    store.tx(() => {
      store.setRequestStatus(requestId, 'ACCEPTED');
      // 双方互相发过申请时一并关闭。
      store.closePendingBetween(fromUuid, toUuid, 'ACCEPTED');
      store.addFriendship(fromUuid, toUuid);
    });
    const from = store.findUserByUuid(fromUuid)!;
    const to = store.findUserByUuid(toUuid)!;
    send(fromUuid, S2C.FRIEND_UPDATED, { friend: this.friendView(to, fromUuid) });
    send(toUuid, S2C.FRIEND_UPDATED, { friend: this.friendView(from, toUuid) });
  }

  private afterUnfriend(a: string, b: string): void {
    this.deps.invites.removeBetween(a, b);
    this.lastPushed.delete(`${a}>${b}`);
    this.lastPushed.delete(`${b}>${a}`);
  }

  /** 丢弃查看者的去重缓存并按当前状态把其全部在线好友的摘要重推一遍（拉黑 / 解黑后撤回或恢复）。 */
  private refreshViewer(viewerUuid: string): void {
    this.forgetViewer(viewerUuid);
    if (!this.deps.isOnline(viewerUuid)) return;
    for (const f of this.deps.store.listFriends(viewerUuid)) {
      if (!this.deps.isOnline(f.uuid)) continue;
      const view = this.friendView(f, viewerUuid);
      const payload = { uuid: view.uuid, username: view.username, online: view.online, roomSummary: view.roomSummary };
      this.lastPushed.set(`${f.uuid}>${viewerUuid}`, JSON.stringify(payload));
      this.deps.send(viewerUuid, S2C.FRIEND_PRESENCE_UPDATE, payload);
    }
  }

  private forgetViewer(viewerUuid: string): void {
    const suffix = `>${viewerUuid}`;
    for (const key of this.lastPushed.keys()) if (key.endsWith(suffix)) this.lastPushed.delete(key);
  }

  private requireIncoming(actor: Actor, d: unknown): FriendRequestRow {
    const p = isObject(d) ? d : {};
    const id = optionalString(p.requestId, 'requestId');
    if (!id) throw new ProtocolError('INVALID_PAYLOAD', '需要 requestId');
    const req = this.deps.store.getRequest(id);
    if (!req || req.toUuid !== actor.uuid || req.status !== 'PENDING') {
      throw new ProtocolError('REQUEST_NOT_FOUND', '申请不存在或已处理');
    }
    return req;
  }

  private resolveTarget(actor: Actor, d: unknown): UserRow {
    const t = validateTarget(d);
    const user = 'uuid' in t ? this.deps.store.findUserByUuid(t.uuid) : this.deps.store.findUserByName(t.username);
    if (!user) throw new ProtocolError('USER_NOT_FOUND', '找不到该玩家（对方需至少登录过一次）');
    if (user.uuid === actor.uuid) throw new ProtocolError('INVALID_TARGET', '不能对自己执行该操作');
    return user;
  }
}

/** 所有 FORBIDDEN_ROOM 拒绝使用同一文案，不区分「被拉黑」与「非好友无邀请」。 */
const FORBIDDEN_ROOM_MESSAGE = '无法加入该房间（好友房间需要房主好友身份或有效邀请）';

function requestView(r: FriendRequestRow): RequestView {
  return {
    requestId: r.id,
    fromUuid: r.fromUuid,
    fromName: r.fromName,
    toUuid: r.toUuid,
    toName: r.toName,
    createdAtMs: r.createdAtMs,
  };
}
