import { randomBytes, randomInt } from 'node:crypto';
import {
  isObject,
  optionalBoolean,
  optionalString,
  ProtocolError,
  S2C,
  trackView,
  validateHealth,
  validatePermissionsPatch,
  validatePositionMs,
  validateRoomName,
  validateTrack,
  validateVisibility,
  type PublicTrack,
  type RoomPermissions,
  type RoomSnapshot,
  type TrackRef,
} from '../protocol.js';
import type { IdlePlaylist } from './idle-playlist.js';
import { StreamShare } from './stream-share.js';
import { DEFAULT_PERMISSIONS, Room, type Actor, type MemberState, type VoteSkipRuntime } from './room.js';

export interface RoomManagerOptions {
  reconnectGraceMs: number;
  emptyRoomGraceMs: number;
  maxRoomMembers: number;
  maxQueueLength: number;
  blockedWords: readonly string[];
  now?: () => number;
  /** 通知类钩子抛错时的记录回调（不中断房间状态机，尤其是定时器回调里）。 */
  onHookError?: (err: unknown, hook: string) => void;
  /** 普通 PUBLIC 房非房主成员的个人待播上限；0 / 省略表示不限。 */
  publicMaxQueuePerMember?: number;
  /** 投票切歌通过比例（默认 0.5）。 */
  voteSkipRatio?: number;
  /** 投票窗口（默认 30s）。 */
  voteSkipWindowMs?: number;
  /** 非公开房共享音源；省略 / false 时完全不启用。 */
  allowStreamShare?: boolean;
  /** 等待单名成员提供共享音源的时限（测试用）。 */
  streamShareAskTimeoutMs?: number;
  /** 常驻官方频道；省略表示不启用。 */
  channel?: OfficialChannelOptions;
}

export interface OfficialChannelOptions {
  roomId: string;
  roomCode: string;
  name: string;
  maxMembers: number;
  /** 非管理员个人待播上限；0 表示不限。 */
  maxQueuePerMember: number;
  idleRequesterName: string;
  /** 规范化后的管理员 UUID（32 位小写无连字符）。 */
  adminUuids: readonly string[];
  /** 空闲兜底歌单；null / 省略表示不启用。 */
  idlePlaylist?: IdlePlaylist | null;
}

export interface PublicRoomInfo {
  roomId: string;
  /** 官方频道（始终排在列表第一位，0 人也返回）。 */
  isOfficial?: boolean;
  /** 当前正在播放兜底歌单曲目。 */
  idlePlaying?: boolean;
  name: string;
  memberCount: number;
  hostName: string;
  status: string;
  currentTrack: PublicTrack | null;
}

/**
 * 社交层接入点（由 SocialService 实现），避免 RoomManager 直接依赖好友 / 拉黑存储。
 */
export interface RoomHooks {
  /** 新成员加入前的访问控制；抛 ProtocolError 拒绝。 */
  checkJoin(actor: Actor, room: Room): void;
  /** 成功加入后（消费邀请等）。 */
  onJoined(uuid: string, room: Room): void;
  /** 这些用户对好友可见的「在线 / 正在听」摘要可能已变化。 */
  onPresenceAffected(uuids: Iterable<string>): void;
  /** 房间被回收。 */
  onRoomDisposed(roomId: string): void;
}

export interface OpResult {
  stateVersion: number;
  queueVersion: number;
  [k: string]: unknown;
}

/**
 * 房间状态变化观察者（MC 插件桥接用）。只通知「可能变化」，由观察者自行重算并去重。
 * 触发点：时间轴变化（切歌 / 播放 / 暂停 / Seek / 停播）、队列变化（官方频道）、
 * 成员进出 / 断线 / 恢复、房间名或可见性变化。
 */
export interface RoomChangeObserver {
  /** `uuids`：听歌状态可能变化的用户（含刚离开的人）。 */
  onRoomChanged(room: Room, uuids: readonly string[]): void;
}

/** 桥接管理员对官方频道的控制动作。 */
export type OfficialControlAction = 'skip' | 'pause' | 'resume';

const MAX_UNAVAILABLE_SKIPS = 5;
/** 单曲循环两次重播的最短间隔，避免极短曲目造成高频广播。 */
const MIN_LOOP_INTERVAL_MS = 1000;
const ROOM_CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';

function memberQueueLimitError(limit: number): ProtocolError {
  return new ProtocolError('MEMBER_QUEUE_LIMIT', `你在当前房间最多同时排队 ${limit} 首，等播完一首再点吧`, {
    limit,
  });
}

/**
 * 统一 RoomManager：所有在线房间（好友 / 公开）共用同一套状态机，内存权威。
 * 负责成员关系、权限校验、广播、自然播完推进定时器、断线宽限与空房回收。
 */
export class RoomManager {
  private readonly rooms = new Map<string, Room>();
  private readonly codes = new Map<string, string>();
  private readonly userRoom = new Map<string, string>();
  private readonly now: () => number;
  private hooks: RoomHooks | undefined;
  private observer: RoomChangeObserver | undefined;
  private official: Room | undefined;
  private readonly voteSkipRatio: number;
  private readonly voteSkipWindowMs: number;
  /** 共享音源状态；功能未开启时为 undefined。 */
  readonly streamShare: StreamShare | undefined;

  constructor(
    private readonly opts: RoomManagerOptions,
    private readonly prepareBroadcast: (op: string, d: unknown) => (uuid: string) => void,
  ) {
    this.now = opts.now ?? Date.now;
    this.voteSkipRatio = Math.min(1, Math.max(0.1, opts.voteSkipRatio ?? 0.5));
    this.voteSkipWindowMs = Math.max(1, opts.voteSkipWindowMs ?? 30_000);
    if (opts.allowStreamShare) {
      this.streamShare = new StreamShare({
        now: this.now,
        send: (uuid, op, d) => {
          try {
            this.prepareBroadcast(op, d)(uuid);
          } catch (err) {
            this.opts.onHookError?.(err, `send:${op}`);
          }
        },
        safely: (label, fn) => this.safely(label, fn),
        askTimeoutMs: opts.streamShareAskTimeoutMs,
      });
    }
    if (opts.channel) this.registerOfficial(opts.channel);
  }

  /** 启动即注册常驻官方频道：无房主、PUBLIC、成员可点歌不可控播。 */
  private registerOfficial(ch: OfficialChannelOptions): void {
    const room = new Room(ch.roomId, ch.roomCode, {
      name: ch.name,
      visibility: 'PUBLIC',
      permissions: { membersCanAddQueue: true, membersCanControl: false },
      hostUuid: '',
      nowMs: this.now(),
      isOfficial: true,
      adminUuids: ch.adminUuids,
      publicQueueLimit: ch.maxQueuePerMember,
      allowStreamShare: this.opts.allowStreamShare ?? false,
    });
    this.rooms.set(room.roomId, room);
    this.codes.set(room.roomCode, room.roomId);
    this.official = room;
  }

  /** 常驻官方频道（未启用时 undefined）。 */
  officialRoom(): Room | undefined {
    return this.official;
  }

  /** 只替换下一次兜底的来源；沿用入房时的起播条件，不打断当前曲目或暂停状态。 */
  replaceIdlePlaylist(playlist: IdlePlaylist): void {
    if (!this.official || !this.opts.channel) return;
    this.opts.channel.idlePlaylist = playlist;
    this.ensureOfficialPlayback(this.official);
  }

  /** 房间人数上限：官方频道用 channel.maxMembers，其余用全局 maxRoomMembers。 */
  memberCapOf(room: Room): number {
    return room.isOfficial && this.opts.channel ? this.opts.channel.maxMembers : this.opts.maxRoomMembers;
  }

  setHooks(hooks: RoomHooks): void {
    this.hooks = hooks;
  }

  setObserver(observer: RoomChangeObserver): void {
    this.observer = observer;
  }

  /**
   * 调用通知类钩子（onJoined / onPresenceAffected / onRoomDisposed）。
   * 这些钩子可能在定时器回调里触发，异常若冒泡会使进程退出，因此在边界捕获并记录；
   * 房间状态变化已完成，不回滚。checkJoin 是鉴权，不经过这里。
   */
  private notify(hook: 'onJoined' | 'onPresenceAffected' | 'onRoomDisposed', call: (h: RoomHooks) => void): void {
    if (!this.hooks) return;
    try {
      call(this.hooks);
    } catch (err) {
      this.opts.onHookError?.(err, hook);
    }
  }

  get roomCount(): number {
    return this.rooms.size;
  }

  /** 官方频道启动时最先注册且不回收；普通房只展示有成员的。 */
  *activeRooms(): Iterable<Room> {
    for (const room of this.rooms.values()) {
      if (room.isOfficial || room.members.size > 0) yield room;
    }
  }

  publicRooms(): Room[] {
    const visible: Room[] = [];
    for (const room of this.activeRooms()) if (room.visibility === 'PUBLIC') visible.push(room);
    return visible
      .sort((a, b) => Number(b.isOfficial) - Number(a.isOfficial) || b.members.size - a.members.size);
  }

  getRoom(roomId: string): Room | undefined {
    return this.rooms.get(roomId);
  }

  roomOf(uuid: string): Room | undefined {
    const id = this.userRoom.get(uuid);
    return id ? this.rooms.get(id) : undefined;
  }

  /** 普通 roomId 是小写 hex，只有官方频道可能配置混合大小写标识。 */
  findRoom(idOrCode: string): Room | undefined {
    const key = idOrCode.trim();
    if (key.length === 0 || key.length > 64) return undefined;
    const id = key.toLowerCase();
    if (this.official?.roomId.toLowerCase() === id) return this.official;
    return this.rooms.get(id) ?? this.rooms.get(this.codes.get(key.toUpperCase()) ?? '');
  }

  // ======================= 房间管理 =======================

  createRoom(actor: Actor, d: unknown): RoomSnapshot {
    const p = isObject(d) ? d : {};
    const name = p.name === undefined ? `${actor.username} 的房间` : validateRoomName(p.name, this.opts.blockedWords);
    const visibility = p.visibility === undefined ? 'FRIENDS' : validateVisibility(p.visibility);
    const permissions: RoomPermissions = {
      ...DEFAULT_PERMISSIONS,
      ...(p.permissions === undefined ? {} : validatePermissionsPatch(p.permissions)),
    };

    // 本地私人房间无缝升级：校验初始曲目、进度与队列。
    let initialCurrent: { track: TrackRef; positionMs: number; status: 'PLAYING' | 'PAUSED'; singleLoop: boolean } | null =
      null;
    let initialQueue: TrackRef[] = [];
    if (p.initial !== undefined) {
      if (!isObject(p.initial)) throw new ProtocolError('INVALID_PAYLOAD', 'initial 必须是对象');
      const init = p.initial;
      if (init.currentTrack !== undefined && init.currentTrack !== null) {
        const track = validateTrack(init.currentTrack);
        const positionMs = init.positionMs === undefined ? 0 : validatePositionMs(init.positionMs);
        const status = init.status === undefined ? 'PLAYING' : init.status;
        if (status !== 'PLAYING' && status !== 'PAUSED') {
          throw new ProtocolError('INVALID_PAYLOAD', 'initial.status 仅支持 PLAYING / PAUSED');
        }
        const singleLoop = optionalBoolean(init.singleLoop, 'initial.singleLoop') ?? false;
        initialCurrent = { track, positionMs: Math.min(positionMs, track.durationMs), status, singleLoop };
      }
      if (init.queue !== undefined) {
        if (!Array.isArray(init.queue)) throw new ProtocolError('INVALID_PAYLOAD', 'initial.queue 必须是数组');
        if (init.queue.length > this.opts.maxQueueLength) throw new ProtocolError('QUEUE_FULL', '初始队列超过上限');
        initialQueue = init.queue.map((t) => validateTrack(t));
      }
    }

    this.detachFromCurrentRoom(actor.uuid);

    const nowMs = this.now();
    const room = new Room(this.newRoomId(), this.newRoomCode(), {
      name,
      visibility,
      permissions,
      hostUuid: actor.uuid,
      nowMs,
      publicQueueLimit: this.opts.publicMaxQueuePerMember ?? 0,
      allowStreamShare: this.opts.allowStreamShare ?? false,
    });
    this.rooms.set(room.roomId, room);
    this.codes.set(room.roomCode, room.roomId);
    this.addMember(room, actor, nowMs);

    for (const track of initialQueue) room.enqueue(room.makeItem(track, actor, nowMs));
    if (initialCurrent) {
      room.load(room.makeItem(initialCurrent.track, actor, nowMs), initialCurrent.positionMs, initialCurrent.status, nowMs);
      if (initialCurrent.singleLoop) room.setSingleLoop(true);
      this.scheduleAdvance(room);
    }
    room.presenceItemId = room.timeline.currentItem?.itemId ?? null;
    this.notify('onPresenceAffected', (h) => h.onPresenceAffected([actor.uuid]));
    this.emitChange(room, [actor.uuid]);
    return room.snapshot(this.now());
  }

  joinRoom(actor: Actor, d: unknown): RoomSnapshot {
    const p = isObject(d) ? d : {};
    const roomId = optionalString(p.roomId, 'roomId');
    const roomCode = optionalString(p.roomCode, 'roomCode', 16)?.toUpperCase();
    if (!roomId && !roomCode) throw new ProtocolError('INVALID_PAYLOAD', '需要 roomId 或 roomCode');
    const room = roomId ? this.rooms.get(roomId) : this.rooms.get(this.codes.get(roomCode ?? '') ?? '');
    if (!room) throw new ProtocolError('ROOM_NOT_FOUND', '房间不存在或已关闭');

    // 已在该房间：等价于恢复。
    if (room.members.has(actor.uuid)) return this.resumeMember(room, actor.uuid);
    // 官方频道是公共电台：没有房主，不受好友 / 拉黑访问控制拦截。
    if (!room.isOfficial) this.hooks?.checkJoin(actor, room);
    if (room.members.size >= this.memberCapOf(room)) throw new ProtocolError('ROOM_FULL', '房间已满');

    this.detachFromCurrentRoom(actor.uuid);
    const nowMs = this.now();
    if (room.members.size === 0 && !room.isOfficial) {
      // 空房宽限期内有人进入：接管为房主并取消回收。
      room.hostUuid = actor.uuid;
    }
    const member = this.addMember(room, actor, nowMs);
    this.broadcast(room, S2C.ROOM_MEMBER_JOIN, { roomId: room.roomId, member: room.memberView(member) }, actor.uuid);
    this.notify('onJoined', (h) => h.onJoined(actor.uuid, room));
    this.recheckVote(room);
    // 官方频道空闲时有人进来：自动起播（玩家队列优先，其次兜底歌单）。
    const started = this.ensureOfficialPlayback(room);
    if (!started) this.notify('onPresenceAffected', (h) => h.onPresenceAffected([...room.members.keys()]));
    this.emitChange(room, [actor.uuid]);
    return room.snapshot(this.now());
  }

  leaveRoom(actor: Actor): OpResult {
    const room = this.requireRoom(actor.uuid);
    this.removeMember(room, actor.uuid, 'LEFT');
    return this.result(room);
  }

  resumeRoom(actor: Actor, d: unknown): RoomSnapshot {
    const p = isObject(d) ? d : {};
    const roomId = optionalString(p.roomId, 'roomId');
    if (!roomId) throw new ProtocolError('INVALID_PAYLOAD', '需要 roomId');
    const room = this.rooms.get(roomId);
    if (!room) throw new ProtocolError('ROOM_NOT_FOUND', '房间不存在或已关闭');
    if (!room.members.has(actor.uuid)) {
      throw new ProtocolError('NOT_MEMBER', '已不在该房间（重连宽限期已过），请重新加入');
    }
    return this.resumeMember(room, actor.uuid);
  }

  updateSettings(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    if (room.isOfficial) {
      if (!room.isAdmin(actor.uuid)) throw new ProtocolError('PERMISSION_DENIED', '只有管理员可以修改官方频道设置');
    } else if (!room.isHost(actor.uuid)) {
      throw new ProtocolError('PERMISSION_DENIED', '只有房主可以修改房间设置');
    }
    const p = isObject(d) ? d : {};
    const name = p.name === undefined ? undefined : validateRoomName(p.name, this.opts.blockedWords);
    const visibility = p.visibility === undefined ? undefined : validateVisibility(p.visibility);
    const perms = p.permissions === undefined ? undefined : validatePermissionsPatch(p.permissions);
    if (room.isOfficial) {
      if (visibility !== undefined && visibility !== 'PUBLIC') {
        throw new ProtocolError('PERMISSION_DENIED', '官方频道必须保持公开');
      }
      if (perms?.membersCanControl === true) {
        throw new ProtocolError('INVALID_PAYLOAD', '官方频道不支持成员控播，请使用投票切歌');
      }
    }
    const presenceChanged =
      (name !== undefined && name !== room.name) || (visibility !== undefined && visibility !== room.visibility);
    if (name !== undefined) room.name = name;
    if (visibility !== undefined) room.visibility = visibility;
    // 转为公开房：先清空直链并撤销持有者，再告知成员；共享标记一并清掉，转回后不会复活。
    if (this.streamShare && !room.streamShare) {
      this.streamShare.disable(room);
      for (const m of room.members.values()) m.sharedItemId = undefined;
    }
    if (perms) room.permissions = { ...room.permissions, ...perms };
    this.broadcast(room, S2C.ROOM_SETTINGS_UPDATED, {
      roomId: room.roomId,
      name: room.name,
      visibility: room.visibility,
      permissions: { ...room.permissions },
      // 可见性变化会改变个人待播上限（FRIENDS 不限）。
      maxQueuePerMember: room.maxQueuePerMember,
      ...room.streamShareView(),
    });
    if (presenceChanged) {
      this.notify('onPresenceAffected', (h) => h.onPresenceAffected([...room.members.keys()]));
      this.emitChange(room);
    }
    return this.result(room);
  }

  // ======================= 队列 =======================

  queueAdd(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    if (!room.canAddQueue(actor.uuid)) throw new ProtocolError('PERMISSION_DENIED', room.isOfficial ? '官方频道暂未开放点歌' : '房主未允许成员点歌');
    const p = isObject(d) ? d : {};
    const track = validateTrack(p.track);
    if (room.queue.length >= this.opts.maxQueueLength) throw new ProtocolError('QUEUE_FULL', '队列已满');
    const limit = room.queueLimitFor(actor.uuid);
    if (limit > 0 && room.queuedCountBy(actor.uuid) >= limit) throw memberQueueLimitError(limit);
    const nowMs = this.now();
    const item = room.makeItem(track, actor, nowMs);
    room.enqueue(item);
    // 空闲时自动切入播放。
    const idle = room.timeline.status === 'STOPPED' && !room.timeline.currentItem;
    if (idle) room.advance(nowMs);
    this.afterEnqueue(room, idle, false);
    return this.result(room, { itemId: item.itemId });
  }

  /**
   * 原子批量入队：先全量校验（任一不合法整批拒绝），再按剩余容量顺序入队，超出部分计入 skippedCount。
   * 整个批次只广播一次队列；空闲房间自动起播第一首。
   */
  queueAddBatch(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    const p = isObject(d) ? d : {};
    // 可选目标房间校验（先于权限）：客户端分片 / 后台自动点歌期间若已切房，拒绝而不是投进新房间。
    this.requireExpectedRoom(room, p);
    if (!room.canAddQueue(actor.uuid)) throw new ProtocolError('PERMISSION_DENIED', room.isOfficial ? '官方频道暂未开放点歌' : '房主未允许成员点歌');
    if (!Array.isArray(p.tracks) || p.tracks.length === 0 || p.tracks.length > this.opts.maxQueueLength) {
      throw new ProtocolError('INVALID_PAYLOAD', `tracks 必须是 1..${this.opts.maxQueueLength} 首曲目的数组`);
    }
    const tracks = p.tracks.map((t) => validateTrack(t));
    const available = this.opts.maxQueueLength - room.queue.length;
    if (available <= 0) throw new ProtocolError('QUEUE_FULL', '队列已满');
    const limit = room.queueLimitFor(actor.uuid);
    // 空闲房间整批的第一首会直接起播（成为 currentItem），不占个人待播额度。
    const autoPlayBonus = room.timeline.status === 'STOPPED' && !room.timeline.currentItem && room.queue.length === 0 ? 1 : 0;
    const memberRemaining =
      limit > 0 ? limit - room.queuedCountBy(actor.uuid) + autoPlayBonus : Number.POSITIVE_INFINITY;
    if (memberRemaining <= 0) throw memberQueueLimitError(limit);
    const take = Math.min(tracks.length, available, memberRemaining);
    const nowMs = this.now();
    const items = tracks.slice(0, take).map((t) => room.makeItem(t, actor, nowMs));
    const idle = room.enqueueAll(items, nowMs);
    this.afterEnqueue(room, idle, p.autoRefill === true);
    // 因个人上限（而非房间总容量）截断时告诉客户端原因。
    const memberLimited = take < tracks.length && memberRemaining <= available;
    return this.result(room, {
      itemIds: items.map((i) => i.itemId),
      addedCount: take,
      skippedCount: tracks.length - take,
      ...(memberLimited ? { limitReason: 'MEMBER_QUEUE_LIMIT', memberLimit: limit } : {}),
    });
  }

  private afterEnqueue(room: Room, started: boolean, autoRefill: boolean): void {
    if (!autoRefill) room.unavailableSkips = 0;
    // 之前全员不可播但没有下一首：新歌入队后直接接播，只广播最终队列。
    if (!started && this.skipIfUnavailable(room)) return;
    this.broadcastQueue(room);
    if (started) this.onTimelineChanged(room);
  }

  queueRemove(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    const p = isObject(d) ? d : {};
    const itemId = optionalString(p.itemId, 'itemId');
    if (!itemId) throw new ProtocolError('INVALID_PAYLOAD', '需要 itemId');

    const current = room.timeline.currentItem;
    if (current && current.itemId === itemId) {
      // 移除正在播放的曲目等价于切歌：房主、点歌人本人或有控制权限者可操作。
      if (!room.canControl(actor.uuid) && current.addedByUuid !== actor.uuid) {
        throw new ProtocolError('PERMISSION_DENIED', '只能移除自己点的歌');
      }
      room.unavailableSkips = 0;
      this.advanceRoom(room);
      this.broadcastQueue(room);
      this.onTimelineChanged(room);
      return this.result(room);
    }

    const item = room.queue.find((q) => q.itemId === itemId);
    if (!item) throw new ProtocolError('ITEM_NOT_FOUND', '队列中没有该歌曲');
    // 有控播权者（房主 / 官方频道管理员 / membersCanControl）可删任意待播；普通成员只能撤回自己点的。
    if (!room.canControl(actor.uuid) && item.addedByUuid !== actor.uuid) {
      throw new ProtocolError('PERMISSION_DENIED', '只能移除自己点的歌');
    }
    room.removeQueued(itemId);
    this.broadcastQueue(room);
    return this.result(room);
  }

  /** 置顶待播歌曲（下一首播放）；已在队首时空操作。 */
  queuePin(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    const p = isObject(d) ? d : {};
    this.requireExpectedRoom(room, p);
    this.requireLoopAndPin(room, actor.uuid);
    const itemId = optionalString(p.itemId, 'itemId');
    if (!itemId) throw new ProtocolError('INVALID_PAYLOAD', '需要 itemId');
    const moved = room.pinQueued(itemId);
    if (moved === null) throw new ProtocolError('ITEM_NOT_FOUND', '队列中没有该歌曲');
    if (moved) this.broadcastQueue(room);
    return this.result(room);
  }

  // ======================= 播放控制 =======================

  play(actor: Actor, d: unknown): OpResult {
    const room = this.requireControl(actor, d);
    if (room.timeline.status !== 'PLAYING') {
      const hadQueue = room.queue.length;
      if (!room.play(this.now())) throw new ProtocolError('NOTHING_TO_PLAY', '没有可播放的歌曲');
      if (room.queue.length !== hadQueue) this.broadcastQueue(room);
      if (!this.skipIfUnavailable(room)) this.onTimelineChanged(room);
    }
    return this.result(room);
  }

  pause(actor: Actor, d: unknown): OpResult {
    const room = this.requireControl(actor, d);
    if (room.pause(this.now())) this.onTimelineChanged(room);
    return this.result(room);
  }

  seek(actor: Actor, d: unknown): OpResult {
    const room = this.requireControl(actor, d);
    const p = isObject(d) ? d : {};
    const positionMs = validatePositionMs(p.positionMs);
    const current = room.timeline.currentItem;
    if (!current) throw new ProtocolError('NOTHING_TO_PLAY', '当前没有歌曲');
    if (positionMs > current.track.durationMs) {
      throw new ProtocolError('INVALID_PAYLOAD', `positionMs 超出范围 [0, ${current.track.durationMs}]`);
    }
    room.seek(positionMs, this.now());
    this.onTimelineChanged(room);
    return this.result(room);
  }

  skip(actor: Actor, d: unknown): OpResult {
    const room = this.requireControl(actor, d);
    // 已停止且无待播：空操作，不递增 stateVersion。
    if (!room.timeline.currentItem && room.queue.length === 0) return this.result(room);
    this.skipCurrent(room);
    return this.result(room);
  }

  /**
   * 开关当前曲目的单曲循环。开启时可带 `itemId`，与当前曲目不符回 STALE_STATE，避免误循环刚切到的歌；
   * 换歌后循环已自动关闭，因此关闭操作总是幂等成功。
   */
  setLoop(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    const p = isObject(d) ? d : {};
    this.requireExpectedRoom(room, p);
    this.requireLoopAndPin(room, actor.uuid);
    const enabled = optionalBoolean(p.enabled, 'enabled');
    if (enabled === undefined) throw new ProtocolError('INVALID_PAYLOAD', '需要 enabled');
    const itemId = optionalString(p.itemId, 'itemId');
    if (enabled) {
      const current = room.timeline.currentItem;
      if (!current) throw new ProtocolError('NOTHING_TO_PLAY', '当前没有歌曲');
      if (itemId !== undefined && itemId !== current.itemId) throw new ProtocolError('STALE_STATE', '当前曲目已变化');
    }
    if (room.setSingleLoop(enabled)) this.onTimelineChanged(room);
    return this.result(room, { singleLoop: enabled });
  }

  /**
   * 投票切歌：只针对当前曲目；所需票数 = max(1, ceil(在线人数 × ratio))。
   * 首票发起并开启过期窗口；重复投票幂等；达标立即切歌（含兜底歌单回落）。
   */
  voteSkip(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    const p = isObject(d) ? d : {};
    this.requireExpectedRoom(room, p);
    // 投票人必须是在线成员：重连后未 ROOM_RESUME 的 RECONNECTING 成员不计入阈值，也不能投票。
    if (room.members.get(actor.uuid)?.presence !== 'ONLINE') {
      throw new ProtocolError('STALE_STATE', '请先恢复房间状态（ROOM_RESUME）后再投票');
    }
    const current = room.timeline.currentItem;
    if (!current || room.timeline.status === 'STOPPED') throw new ProtocolError('NOTHING_TO_PLAY', '当前没有正在播放的歌曲');
    const itemId = optionalString(p.itemId, 'itemId');
    if (itemId !== undefined && itemId !== current.itemId) {
      throw new ProtocolError('STALE_STATE', '当前曲目已变化');
    }

    let vote = this.activeVote(room);
    if (vote?.voters.has(actor.uuid)) {
      return this.result(room, {
        voted: true,
        alreadyVoted: true,
        passed: false,
        count: vote.voters.size,
        required: vote.required,
      });
    }
    const required = this.requiredVotes(room);
    if (!vote) {
      const created: VoteSkipRuntime = {
        itemId: current.itemId,
        voters: new Set(),
        required,
        expiresAtMs: this.now() + this.voteSkipWindowMs,
        timer: undefined,
      };
      created.timer = setTimeout(
        this.safely('voteSkipExpiry', () => {
          created.timer = undefined;
          if (this.rooms.get(room.roomId) === room && room.voteSkip === created) this.clearVote(room, true);
        }),
        this.voteSkipWindowMs,
      );
      room.voteSkip = created;
      vote = created;
    }
    vote.voters.add(actor.uuid);
    vote.required = required;
    const count = vote.voters.size;
    if (count >= required) {
      this.skipCurrent(room);
      return this.result(room, { voted: true, alreadyVoted: false, passed: true, count, required });
    }
    this.broadcastVote(room);
    return this.result(room, { voted: true, alreadyVoted: false, passed: false, count, required });
  }

  reportHealth(actor: Actor, d: unknown): OpResult {
    const room = this.requireRoom(actor.uuid);
    const p = isObject(d) ? d : {};
    const health = validateHealth(p.health);
    const member = room.members.get(actor.uuid);
    const itemId = optionalString(p.itemId, 'itemId');
    this.requireExpectedRoom(room, p);
    if (member?.presence !== 'ONLINE' || (itemId !== undefined && itemId !== room.timeline.currentItem?.itemId)) {
      return this.result(room);
    }
    let sharedChanged = false;
    // 旧客户端没有 itemId：仍展示状态，但不能据此切歌或重置护栏。
    member.unavailableItemId = health === 'UNAVAILABLE_COPYRIGHT' || health === 'UNAVAILABLE_VIP' ? itemId : undefined;
    if (itemId && health === 'READY') {
      // 靠共享音源播放的成员自己拿不到直链，不能当提供者。
      const shared = room.streamShare && p.sharedStream === true;
      sharedChanged = (member.sharedItemId === itemId) !== shared;
      member.sharedItemId = shared ? itemId : undefined;
      member.readyItemId = shared ? undefined : itemId;
    } else if (health !== 'BUFFERING') {
      member.sharedItemId = undefined;
      member.readyItemId = undefined;
    }
    if (member.health !== health || sharedChanged) {
      member.health = health;
      this.broadcast(room, S2C.ROOM_MEMBER_UPDATE, { roomId: room.roomId, member: room.memberView(member) });
    }
    if (itemId && health === 'READY') room.unavailableSkips = 0;
    if (member.unavailableItemId) this.skipIfUnavailable(room);
    this.streamShare?.onHealth(room, member);
    return this.result(room);
  }

  /** 请求当前曲目的共享音源；直链经独立推送下发，不在 ACK 里。 */
  requestStreamShare(actor: Actor, d: unknown): OpResult {
    const { room, share, member } = this.requireStreamShare(actor);
    this.requireExpectedRoom(room, isObject(d) ? d : {});
    return this.result(room, share.request(room, member, d));
  }

  offerStreamShare(actor: Actor, d: unknown): OpResult {
    const { room, share, member } = this.requireStreamShare(actor);
    return this.result(room, share.offer(room, member, d));
  }

  private requireStreamShare(actor: Actor): { room: Room; share: StreamShare; member: MemberState } {
    // 功能关闭时与旧版一致：不认识这两个操作。
    if (!this.streamShare) throw new ProtocolError('UNKNOWN_OP', '未知操作: STREAM_SHARE');
    const room = this.requireRoom(actor.uuid);
    return { room, share: this.streamShare, member: room.members.get(actor.uuid)! };
  }

  private skipIfUnavailable(room: Room): boolean {
    const { currentItem, status } = room.timeline;
    if (!currentItem || status !== 'PLAYING' || room.unavailableSkips >= MAX_UNAVAILABLE_SKIPS) return false;
    if (!room.queue.length && !(room.isOfficial && this.opts.channel?.idlePlaylist)) return false;
    let online = false;
    for (const member of room.members.values()) {
      if (member.presence !== 'ONLINE') continue;
      online = true;
      if (member.unavailableItemId !== currentItem.itemId) return false;
    }
    if (!online) return false;
    room.unavailableSkips++;
    this.advanceAndBroadcast(room);
    return true;
  }

  // ======================= 连接生命周期 =======================

  /** 用户的在线连接断开：保留占位进入 RECONNECTING，宽限期后移除并顺位转移房主。 */
  onDisconnect(uuid: string): void {
    const room = this.roomOf(uuid);
    const member = room?.members.get(uuid);
    if (!room || !member || member.presence === 'RECONNECTING') return;
    member.presence = 'RECONNECTING';
    member.unavailableItemId = undefined;
    // 恢复后须重新上报才能再提供或标记共享；已发出的直链在宽限期内保留。
    member.readyItemId = undefined;
    member.sharedItemId = undefined;
    this.streamShare?.onMemberOffline(room, uuid);
    this.broadcast(room, S2C.ROOM_MEMBER_UPDATE, { roomId: room.roomId, member: room.memberView(member) }, uuid);
    this.emitChange(room, [uuid]);
    // 掉线成员不再计入在线人数：撤销其票并重算阈值。
    this.recheckVote(room);
    this.skipIfUnavailable(room);
    member.graceTimer = setTimeout(
      this.safely('reconnectGrace', () => {
        member.graceTimer = undefined;
        if (this.rooms.get(room.roomId) === room && room.members.get(uuid) === member) {
          this.removeMember(room, uuid, 'TIMEOUT');
        }
      }),
      this.opts.reconnectGraceMs,
    );
  }

  /**
   * 桥接管理员级控制官方频道（不经过玩家权限）：
   * - `skip`：清空当前投票并切到下一首（玩家队列优先，其次兜底歌单；无人时仅显式控制可起播）；无曲可切时空操作。
   * - `pause`：播放中则暂停，否则空操作。
   * - `resume`：暂停中则继续；停止时从待播队列 / 兜底歌单起播；无曲可播回 `NOTHING_TO_PLAY`。
   * 未启用官方频道回 `ROOM_NOT_FOUND`。所有变化广播给频道内在线成员。
   */
  officialControl(action: OfficialControlAction): OpResult {
    const room = this.official;
    if (!room) throw new ProtocolError('ROOM_NOT_FOUND', '官方频道未启用');
    const nowMs = this.now();
    const t = room.timeline;
    switch (action) {
      case 'skip': {
        const hasNext = room.queue.length > 0 || !!this.opts.channel?.idlePlaylist;
        if (!t.currentItem && !hasNext) break;
        this.skipCurrent(room, true);
        break;
      }
      case 'pause':
        if (room.pause(nowMs)) this.onTimelineChanged(room);
        break;
      case 'resume':
        if (t.status === 'PLAYING') break;
        if (t.status === 'PAUSED' && t.currentItem) {
          if (room.play(nowMs) && !this.skipIfUnavailable(room)) this.onTimelineChanged(room);
          break;
        }
        if (!this.ensureOfficialPlayback(room, true)) {
          throw new ProtocolError('NOTHING_TO_PLAY', '官方频道待播队列与兜底歌单为空');
        }
        break;
    }
    return this.result(room);
  }

  listPublic(): PublicRoomInfo[] {
    return this.publicRooms().map((room) => ({
      roomId: room.roomId,
      isOfficial: room.isOfficial,
      idlePlaying: room.timeline.currentItem?.isIdle === true,
      name: room.name,
      memberCount: room.members.size,
      hostName: room.members.get(room.hostUuid)?.username ?? '',
      status: room.timeline.status,
      currentTrack: trackView(room.timeline.currentItem?.track),
    }));
  }

  close(): void {
    for (const room of this.rooms.values()) this.disposeTimers(room);
    this.rooms.clear();
    this.codes.clear();
    this.userRoom.clear();
  }

  // ======================= 内部 =======================

  private addMember(room: Room, actor: Actor, nowMs: number): MemberState {
    if (room.emptyTimer) {
      clearTimeout(room.emptyTimer);
      room.emptyTimer = undefined;
    }
    const member: MemberState = {
      uuid: actor.uuid,
      username: actor.username,
      joinedAtMs: nowMs,
      health: 'BUFFERING',
      presence: 'ONLINE',
    };
    room.members.set(actor.uuid, member);
    this.userRoom.set(actor.uuid, room.roomId);
    return member;
  }

  private resumeMember(room: Room, uuid: string): RoomSnapshot {
    const member = room.members.get(uuid)!;
    if (member.graceTimer) {
      clearTimeout(member.graceTimer);
      member.graceTimer = undefined;
    }
    if (member.presence !== 'ONLINE') {
      member.presence = 'ONLINE';
      this.broadcast(room, S2C.ROOM_MEMBER_UPDATE, { roomId: room.roomId, member: room.memberView(member) }, uuid);
      this.emitChange(room, [uuid]);
      this.recheckVote(room);
    }
    // 新连接接替旧连接时成员一直是 ONLINE，但旧连接上的撤销可能没送达：每次恢复都重发。
    this.streamShare?.onMemberResumed(room, uuid);
    return room.snapshot(this.now());
  }

  private removeMember(room: Room, uuid: string, reason: 'LEFT' | 'TIMEOUT'): void {
    const member = room.members.get(uuid);
    if (!member) return;
    if (member.graceTimer) clearTimeout(member.graceTimer);
    room.members.delete(uuid);
    if (this.userRoom.get(uuid) === room.roomId) this.userRoom.delete(uuid);

    this.broadcast(room, S2C.ROOM_MEMBER_LEAVE, { roomId: room.roomId, uuid, reason });
    this.streamShare?.onMemberGone(room, uuid);
    // 离开者的票作废，在线人数变少可能使已有票数达标。
    this.recheckVote(room);
    this.skipIfUnavailable(room);

    if (room.members.size === 0) {
      // 官方频道永不回收；当前曲目播完后停在 STOPPED，等下一位玩家进来再起播。
      if (!room.isOfficial) {
        room.emptyTimer = setTimeout(
          this.safely('emptyRoom', () => this.disposeRoom(room)),
          this.opts.emptyRoomGraceMs,
        );
      } else if (room.timeline.status === 'PAUSED') {
        // 暂停中的官方频道没人了：立即回到 STOPPED，否则既不会播完也不会在下位玩家进入时起播。
        room.stop(this.now());
        this.onTimelineChanged(room);
      }
      this.notify('onPresenceAffected', (h) => h.onPresenceAffected([uuid]));
      this.emitChange(room, [uuid]);
      return;
    }
    if (!room.isOfficial && room.hostUuid === uuid) {
      const next = room.pickSuccessor();
      if (next) {
        room.hostUuid = next.uuid;
        this.broadcast(room, S2C.ROOM_HOST_CHANGED, {
          roomId: room.roomId,
          hostUuid: next.uuid,
          previousHostUuid: uuid,
          reason,
        });
      }
    }
    this.notify('onPresenceAffected', (h) => h.onPresenceAffected([uuid, ...room.members.keys()]));
    this.emitChange(room, [uuid]);
  }

  /** 通知桥接观察者（异常只记录，不影响房间状态机）。默认影响房间全部成员。 */
  private emitChange(room: Room, uuids: Iterable<string> = room.members.keys()): void {
    if (!this.observer) return;
    try {
      this.observer.onRoomChanged(room, [...uuids]);
    } catch (err) {
      this.opts.onHookError?.(err, 'onRoomChanged');
    }
  }

  private detachFromCurrentRoom(uuid: string): void {
    const room = this.roomOf(uuid);
    if (room) this.removeMember(room, uuid, 'LEFT');
  }

  private disposeRoom(room: Room): void {
    if (this.rooms.get(room.roomId) !== room || room.members.size > 0 || room.isOfficial) return;
    this.disposeTimers(room);
    this.rooms.delete(room.roomId);
    this.codes.delete(room.roomCode);
    this.notify('onRoomDisposed', (h) => h.onRoomDisposed(room.roomId));
  }

  private disposeTimers(room: Room): void {
    if (room.advanceTimer) clearTimeout(room.advanceTimer);
    if (room.emptyTimer) clearTimeout(room.emptyTimer);
    room.advanceTimer = undefined;
    room.emptyTimer = undefined;
    this.clearVote(room, false);
    this.streamShare?.clear(room.roomId);
    for (const m of room.members.values()) {
      if (m.graceTimer) clearTimeout(m.graceTimer);
      m.graceTimer = undefined;
    }
  }

  private onTimelineChanged(room: Room): void {
    // 任何切歌 / 停播都让针对旧曲目的投票作废。
    this.activeVote(room);
    this.streamShare?.onTimeline(room);
    this.broadcast(room, S2C.ROOM_TIMELINE_UPDATE, { roomId: room.roomId, timeline: { ...room.timeline } });
    this.scheduleAdvance(room);
    // 只在切歌（当前曲目变化）时通知好友，暂停 / Seek 不推送。
    const itemId = room.timeline.currentItem?.itemId ?? null;
    if (itemId !== room.presenceItemId) {
      room.presenceItemId = itemId;
      this.notify('onPresenceAffected', (h) => h.onPresenceAffected([...room.members.keys()]));
    }
    // 桥接侧自行去重：暂停 / 继续也要推（听歌状态含 status），Seek 不会产生可见变化。
    this.emitChange(room);
  }

  /** 按剩余时长设定自然播完定时器；到期仍是同一 stateVersion 才推进，避免与手动操作竞争。 */
  private scheduleAdvance(room: Room): void {
    if (room.advanceTimer) {
      clearTimeout(room.advanceTimer);
      room.advanceTimer = undefined;
    }
    let remaining = room.remainingMs(this.now());
    if (remaining === null) return;
    if (room.timeline.singleLoop) {
      // 短于最短间隔的曲目播完后补足等待，从头播放时两次重播正好相隔该间隔。
      remaining += Math.max(0, MIN_LOOP_INTERVAL_MS - room.timeline.currentItem!.track.durationMs);
    }
    const version = room.timeline.stateVersion;
    room.advanceTimer = setTimeout(this.safely('advance', () => {
      room.advanceTimer = undefined;
      if (this.rooms.get(room.roomId) !== room || room.timeline.stateVersion !== version) return;
      const left = room.remainingMs(this.now());
      if (left !== null && left > 0) {
        // 定时器提前触发（时钟精度），补足剩余时长。
        this.scheduleAdvance(room);
        return;
      }
      // 官方频道没人时不循环，走正常推进停到 STOPPED。
      if (room.timeline.singleLoop && !(room.isOfficial && room.members.size === 0)) {
        room.replay(this.now());
        this.onTimelineChanged(room);
        return;
      }
      this.advanceAndBroadcast(room);
    }), remaining);
  }

  /** 手动切歌（含投票、桥接）重置护栏，自然播完和自动跳过均不重置。 */
  private skipCurrent(room: Room, explicitControl = false): void {
    room.unavailableSkips = 0;
    this.advanceAndBroadcast(room, explicitControl);
  }

  private advanceAndBroadcast(room: Room, explicitControl = false): void {
    const hadQueue = room.queue.length;
    this.advanceRoom(room, explicitControl);
    if (room.queue.length !== hadQueue) this.broadcastQueue(room);
    this.onTimelineChanged(room);
  }

  /** 包装定时器回调：异常只记录，不冒泡成 uncaughtException 拖垮进程。 */
  private safely(label: string, fn: () => void): () => void {
    return () => {
      try {
        fn();
      } catch (err) {
        this.opts.onHookError?.(err, `timer:${label}`);
      }
    };
  }

  /**
   * 切到下一首（只改状态，广播由调用方负责）：玩家待播队列优先；
   * 官方频道队列为空且仍有成员（含断线宽限）时回落到兜底歌单；
   * 官方频道已完全没人则停在 STOPPED（不空转定时器，待播队列保留）。
   */
  private advanceRoom(room: Room, explicitControl = false): void {
    const nowMs = this.now();
    if (room.isOfficial && room.members.size === 0 && !explicitControl) {
      room.stop(nowMs);
      return;
    }
    if (room.queue.length === 0) {
      const idleItem = this.nextIdleItem(room, nowMs);
      if (idleItem) {
        room.load(idleItem, 0, 'PLAYING', nowMs);
        return;
      }
    }
    room.advance(nowMs);
  }

  private nextIdleItem(room: Room, nowMs: number) {
    const ch = this.opts.channel;
    if (!room.isOfficial || !ch?.idlePlaylist) return null;
    return room.makeIdleItem(ch.idlePlaylist.next(), ch.idleRequesterName, nowMs);
  }

  /** 官方频道有人且空闲（STOPPED 无当前曲目）时自动起播；返回是否发生了起播。 */
  private ensureOfficialPlayback(room: Room, explicitControl = false): boolean {
    if (!room.isOfficial || (room.members.size === 0 && !explicitControl)) return false;
    if (room.timeline.status !== 'STOPPED' || room.timeline.currentItem) return false;
    const hadQueue = room.queue.length;
    if (hadQueue === 0 && !this.opts.channel?.idlePlaylist) return false;
    this.advanceRoom(room, explicitControl);
    if (!room.timeline.currentItem) return false;
    if (room.queue.length !== hadQueue) this.broadcastQueue(room);
    this.onTimelineChanged(room);
    return true;
  }

  // ---------- 投票切歌 ----------

  private requiredVotes(room: Room): number {
    const online = Math.max(1, room.onlineCount());
    // 减去极小量消除浮点误差（0.7 × 10 = 7.000000000000001）。
    return Math.max(1, Math.ceil(online * this.voteSkipRatio - 1e-9));
  }

  /** 事件循环拥塞时过期回调可能晚于投票、离房或重连。以截止时间而非回调顺序为准。 */
  private activeVote(room: Room): VoteSkipRuntime | null {
    const vote = room.voteSkip;
    if (vote && (vote.itemId !== room.timeline.currentItem?.itemId || vote.expiresAtMs <= this.now())) {
      this.clearVote(room, true);
      return null;
    }
    return vote;
  }

  private broadcastVote(room: Room): void {
    this.broadcast(room, S2C.ROOM_VOTE_SKIP_UPDATE, { roomId: room.roomId, voteSkip: room.voteSkipView() });
  }

  private clearVote(room: Room, broadcast: boolean): void {
    const vote = room.voteSkip;
    if (!vote) return;
    if (vote.timer) clearTimeout(vote.timer);
    room.voteSkip = null;
    if (broadcast) this.broadcastVote(room);
  }

  /** 成员变化后重算投票：移除不再在线的投票人，按新在线人数重算阈值，必要时自动通过。 */
  private recheckVote(room: Room): void {
    const vote = this.activeVote(room);
    if (!vote) return;
    let changed = false;
    for (const uuid of vote.voters) {
      if (room.members.get(uuid)?.presence !== 'ONLINE') {
        vote.voters.delete(uuid);
        changed = true;
      }
    }
    const required = this.requiredVotes(room);
    if (required !== vote.required) {
      vote.required = required;
      changed = true;
    }
    if (vote.voters.size === 0) {
      this.clearVote(room, true);
    } else if (vote.voters.size >= vote.required) {
      this.skipCurrent(room);
    } else if (changed) {
      this.broadcastVote(room);
    }
  }

  private broadcastQueue(room: Room): void {
    this.broadcast(room, S2C.ROOM_QUEUE_UPDATE, {
      roomId: room.roomId,
      queueVersion: room.queueVersion,
      queue: [...room.queue],
    });
    // 官方频道桥接视图含 queueLength；普通房间队列变化不影响任何听歌视图。
    if (room.isOfficial) this.emitChange(room, []);
  }

  private broadcast(room: Room, op: string, d: unknown, exceptUuid?: string): void {
    const send = this.prepareBroadcast(op, d);
    for (const m of room.members.values()) {
      if (m.uuid === exceptUuid || m.presence !== 'ONLINE') continue;
      try {
        send(m.uuid);
      } catch (err) {
        // 单条连接投递失败不影响其余成员。
        this.opts.onHookError?.(err, `send:${op}`);
      }
    }
  }

  private requireRoom(uuid: string): Room {
    const room = this.roomOf(uuid);
    if (!room) throw new ProtocolError('NOT_IN_ROOM', '当前不在任何房间');
    return room;
  }

  /** 可选目标房间校验：携带的 roomId 与当前所在房间不符时回 STALE_STATE。 */
  private requireExpectedRoom(room: Room, p: Record<string, unknown>): void {
    const expectedRoomId = optionalString(p.roomId, 'roomId');
    if (expectedRoomId !== undefined && expectedRoomId !== room.roomId) {
      throw new ProtocolError('STALE_STATE', '房间已变化');
    }
  }

  private requireLoopAndPin(room: Room, uuid: string): void {
    if (room.canManage(uuid)) return;
    throw new ProtocolError(
      'PERMISSION_DENIED',
      room.isOfficial ? '官方公共频道仅管理员可操作单曲循环与置顶' : '仅房主可操作单曲循环与置顶',
    );
  }

  /** 播放控制权限 + 可选目标房间 / 乐观并发校验（roomId、expectedStateVersion）。 */
  private requireControl(actor: Actor, d: unknown): Room {
    const room = this.requireRoom(actor.uuid);
    const p = isObject(d) ? d : {};
    this.requireExpectedRoom(room, p);
    if (!room.canControl(actor.uuid)) throw new ProtocolError(
        'PERMISSION_DENIED',
        room.isOfficial ? '官方频道仅管理员可控播，请使用投票切歌' : '房主未允许成员控制播放',
      );
    if (p.expectedStateVersion !== undefined && p.expectedStateVersion !== room.timeline.stateVersion) {
      throw new ProtocolError('STALE_STATE', `状态已变化，当前 stateVersion=${room.timeline.stateVersion}`);
    }
    return room;
  }

  private result(room: Room, extra: Record<string, unknown> = {}): OpResult {
    return { stateVersion: room.timeline.stateVersion, queueVersion: room.queueVersion, ...extra };
  }

  private newRoomId(): string {
    // 24 位 hex 随机串与官方频道自定义 roomId 撞车概率可忽略，仍显式避开。
    for (;;) {
      const id = `rm_${randomBytes(12).toString('hex')}`;
      if (!this.rooms.has(id)) return id;
    }
  }

  private newRoomCode(): string {
    for (let attempt = 0; attempt < 100; attempt++) {
      let code = '';
      for (let i = 0; i < 6; i++) code += ROOM_CODE_ALPHABET[randomInt(ROOM_CODE_ALPHABET.length)];
      if (!this.codes.has(code)) return code;
    }
    throw new Error('无法生成不重复的房间码');
  }
}

