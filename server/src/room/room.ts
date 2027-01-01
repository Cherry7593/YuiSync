import type {
  MemberPresence,
  PlaybackHealth,
  PlaybackStatus,
  PlaybackTimeline,
  QueueItem,
  RoomMemberView,
  RoomPermissions,
  RoomSnapshot,
  RoomVisibility,
  TrackRef,
  VoteSkipState,
} from '../protocol.js';

/** 兜底歌单曲目的「点歌人」占位 UUID（不是合法 Minecraft UUID，永远不会与玩家撞车）。 */
export const IDLE_REQUESTER_UUID = 'system:idle';

/** 进行中的投票切歌（服务端内部状态，含过期定时器）。 */
export interface VoteSkipRuntime {
  itemId: string;
  voters: Set<string>;
  required: number;
  expiresAtMs: number;
  timer: NodeJS.Timeout | undefined;
}

export interface MemberState {
  uuid: string;
  username: string;
  joinedAtMs: number;
  health: PlaybackHealth;
  /** 只有明确绑定当前队列项的健康状态才参与自动切歌。 */
  unavailableItemId?: string;
  /** 最近一次用本机权限正常播放的队列项；只有他们能提供共享音源。 */
  readyItemId?: string;
  /** 正通过共享音源播放的队列项。 */
  sharedItemId?: string;
  presence: MemberPresence;
  graceTimer?: NodeJS.Timeout;
}

export interface Actor {
  uuid: string;
  username: string;
}

export const DEFAULT_PERMISSIONS: Readonly<RoomPermissions> = {
  membersCanAddQueue: true,
  membersCanControl: false,
};

/**
 * 单个房间的权威状态：成员、队列与播放时间轴。
 * 纯同步逻辑，不做 I/O、不管定时器调度（由 RoomManager 负责），便于推理与测试。
 *
 * 约定：`queue` 只包含「待播」项，当前曲目在 `timeline.currentItem`。
 * `stateVersion` 只在时间轴变化时单调递增；队列变化递增独立的 `queueVersion`。
 */
export class Room {
  /** 服务器常驻官方频道：无房主、永不回收、由管理员控播。 */
  readonly isOfficial: boolean;
  /** 官方频道管理员集合（普通房间为空）。 */
  private readonly adminUuids: ReadonlySet<string>;
  /** 房间处于 PUBLIC 时非豁免成员的个人待播上限；0 表示不限。 */
  readonly publicQueueLimit: number;
  /** 服务端是否开启共享音源；房间是否可用见 {@link streamShare}。 */
  private readonly allowStreamShare: boolean;
  voteSkip: VoteSkipRuntime | null = null;
  unavailableSkips = 0;
  name: string;
  visibility: RoomVisibility;
  permissions: RoomPermissions;
  hostUuid: string;
  readonly members = new Map<string, MemberState>();
  queue: QueueItem[] = [];
  queueVersion = 0;
  timeline: PlaybackTimeline;
  advanceTimer: NodeJS.Timeout | undefined;
  emptyTimer: NodeJS.Timeout | undefined;
  /** 上次通知好友「正在听」时的当前曲目 itemId，用于只在切歌时推送 Presence。 */
  presenceItemId: string | null = null;
  private itemSeq = 0;

  constructor(
    readonly roomId: string,
    readonly roomCode: string,
    opts: {
      name: string;
      visibility: RoomVisibility;
      permissions: RoomPermissions;
      hostUuid: string;
      nowMs: number;
      isOfficial?: boolean;
      adminUuids?: Iterable<string>;
      publicQueueLimit?: number;
      allowStreamShare?: boolean;
    },
  ) {
    this.isOfficial = opts.isOfficial ?? false;
    this.adminUuids = new Set(this.isOfficial ? (opts.adminUuids ?? []) : []);
    this.publicQueueLimit = Math.max(0, opts.publicQueueLimit ?? 0);
    this.allowStreamShare = opts.allowStreamShare ?? false;
    this.name = opts.name;
    this.visibility = opts.visibility;
    this.permissions = { ...opts.permissions };
    this.hostUuid = opts.hostUuid;
    this.timeline = {
      stateVersion: 0,
      status: 'STOPPED',
      currentItem: null,
      anchorServerTimeMs: opts.nowMs,
      anchorPositionMs: 0,
      singleLoop: false,
    };
  }

  // ---------- 权限 ----------

  isHost(uuid: string): boolean {
    return this.hostUuid === uuid;
  }

  /** 官方频道管理员（普通房间恒为 false）。 */
  isAdmin(uuid: string): boolean {
    return this.isOfficial && this.adminUuids.has(uuid);
  }

  canControl(uuid: string): boolean {
    // 官方频道没有房主，控播只归管理员；普通成员用投票切歌。
    if (this.isOfficial) return this.isAdmin(uuid);
    return this.isHost(uuid) || this.permissions.membersCanControl;
  }

  /** 房主 / 官方频道管理员。单曲循环、置顶和个人额度豁免不随 membersCanControl 开放。 */
  canManage(uuid: string): boolean {
    return this.isOfficial ? this.isAdmin(uuid) : this.isHost(uuid);
  }

  canAddQueue(uuid: string): boolean {
    return this.canManage(uuid) || this.permissions.membersCanAddQueue;
  }

  /** 房间层面公示的个人待播上限（FRIENDS 房不限）。 */
  get maxQueuePerMember(): number {
    return this.visibility === 'PUBLIC' ? this.publicQueueLimit : 0;
  }

  /** 共享音源只对非公开房开放，官方频道一律禁用。 */
  get streamShare(): boolean {
    return this.allowStreamShare && !this.isOfficial && this.visibility !== 'PUBLIC';
  }

  /** 功能未开启时不下发任何字段，帧内容与旧版完全一致。 */
  streamShareView(): { streamShare?: boolean } {
    return this.allowStreamShare ? { streamShare: this.streamShare } : {};
  }

  /** 某成员实际受到的个人待播上限：房主与官方频道管理员豁免，0 表示不限。 */
  queueLimitFor(uuid: string): number {
    if (this.canManage(uuid)) return 0;
    return this.maxQueuePerMember;
  }

  /** 某成员在待播队列中的条数（不含正在播放的曲目）。 */
  queuedCountBy(uuid: string): number {
    let n = 0;
    for (const q of this.queue) if (q.addedByUuid === uuid) n += 1;
    return n;
  }

  /** 在线（非断线宽限）成员数。 */
  onlineCount(): number {
    let n = 0;
    for (const m of this.members.values()) if (m.presence === 'ONLINE') n += 1;
    return n;
  }

  // ---------- 队列 ----------

  makeItem(track: TrackRef, by: Actor, nowMs: number): QueueItem {
    this.itemSeq += 1;
    return {
      itemId: `q_${this.itemSeq}`,
      track,
      addedByUuid: by.uuid,
      addedByName: by.username,
      addedAtMs: nowMs,
    };
  }

  enqueue(item: QueueItem): void {
    this.queue.push(item);
    this.queueVersion += 1;
  }

  /**
   * 批量入队：整批只递增一次 queueVersion；房间空闲时顺带切入队首播放。
   * 返回是否发生了自动起播（时间轴已变化）。
   */
  enqueueAll(items: QueueItem[], nowMs: number): boolean {
    if (items.length === 0) return false;
    this.queue.push(...items);
    this.queueVersion += 1;
    if (this.timeline.status !== 'STOPPED' || this.timeline.currentItem) return false;
    const next = this.queue.shift()!;
    this.setTimeline('PLAYING', next, 0, nowMs);
    return true;
  }

  removeQueued(itemId: string): QueueItem | null {
    const idx = this.queue.findIndex((q) => q.itemId === itemId);
    if (idx < 0) return null;
    const [removed] = this.queue.splice(idx, 1);
    this.queueVersion += 1;
    return removed ?? null;
  }

  /** 把待播项移到队首；返回是否移动，不在待播队列中返回 null。 */
  pinQueued(itemId: string): boolean | null {
    const idx = this.queue.findIndex((q) => q.itemId === itemId);
    if (idx < 0) return null;
    if (idx === 0) return false;
    this.queue.unshift(...this.queue.splice(idx, 1));
    this.queueVersion += 1;
    return true;
  }

  // ---------- 时间轴 ----------

  /** 指定服务端时刻的播放位置（播放中按锚点外推，封顶到曲目时长）。 */
  positionAt(nowMs: number): number {
    const t = this.timeline;
    if (!t.currentItem) return 0;
    if (t.status !== 'PLAYING') return t.anchorPositionMs;
    return Math.min(t.currentItem.track.durationMs, t.anchorPositionMs + Math.max(0, nowMs - t.anchorServerTimeMs));
  }

  /** 当前曲目在 nowMs 时剩余毫秒；非播放状态返回 null。 */
  remainingMs(nowMs: number): number | null {
    const t = this.timeline;
    if (t.status !== 'PLAYING' || !t.currentItem) return null;
    return Math.max(0, t.currentItem.track.durationMs - this.positionAt(nowMs));
  }

  /** 单曲循环绑定当前队列项：同一项的播放 / 暂停 / Seek / 重播保留，换歌或停播自动关闭。 */
  private setTimeline(status: PlaybackStatus, item: QueueItem | null, positionMs: number, nowMs: number): void {
    this.timeline = {
      stateVersion: this.timeline.stateVersion + 1,
      status,
      currentItem: item,
      anchorServerTimeMs: nowMs,
      anchorPositionMs: item ? Math.min(Math.max(0, positionMs), item.track.durationMs) : 0,
      singleLoop: item !== null && item.itemId === this.timeline.currentItem?.itemId && this.timeline.singleLoop === true,
    };
  }

  /** 开关单曲循环：锚点不变，只递增 stateVersion。没有当前曲目或状态未变时返回 false。 */
  setSingleLoop(enabled: boolean): boolean {
    const t = this.timeline;
    if (!t.currentItem || t.singleLoop === enabled) return false;
    this.timeline = { ...t, stateVersion: t.stateVersion + 1, singleLoop: enabled };
    return true;
  }

  /** 单曲循环：当前曲目从头重播（itemId 不变，不动队列）。 */
  replay(nowMs: number): void {
    this.setTimeline('PLAYING', this.timeline.currentItem, 0, nowMs);
  }

  /** 生成一条兜底歌单曲目（不入队，直接作为当前曲目载入）。 */
  makeIdleItem(track: TrackRef, requesterName: string, nowMs: number): QueueItem {
    return { ...this.makeItem(track, { uuid: IDLE_REQUESTER_UUID, username: requesterName }, nowMs), isIdle: true };
  }

  /** 停播并清空当前曲目（待播队列保留）。 */
  stop(nowMs: number): void {
    this.setTimeline('STOPPED', null, 0, nowMs);
  }

  /** 直接载入一首曲目（用于建房升级 / 兜底歌单起播）。 */
  load(item: QueueItem, positionMs: number, status: 'PLAYING' | 'PAUSED', nowMs: number): void {
    this.setTimeline(status, item, positionMs, nowMs);
  }

  /** 切到下一首；队列为空则进入 STOPPED。返回是否仍有曲目在播。 */
  advance(nowMs: number): boolean {
    const next = this.queue.shift();
    if (next) {
      this.queueVersion += 1;
      this.setTimeline('PLAYING', next, 0, nowMs);
      return true;
    }
    this.setTimeline('STOPPED', null, 0, nowMs);
    return false;
  }

  /** 播放：PAUSED → PLAYING；STOPPED 且有待播 → 开始下一首。已在播放返回 false（无变化）。 */
  play(nowMs: number): boolean {
    const t = this.timeline;
    if (t.status === 'PLAYING') return false;
    if (t.status === 'PAUSED' && t.currentItem) {
      this.setTimeline('PLAYING', t.currentItem, t.anchorPositionMs, nowMs);
      return true;
    }
    if (this.queue.length === 0) return false;
    this.advance(nowMs);
    return true;
  }

  pause(nowMs: number): boolean {
    const t = this.timeline;
    if (t.status !== 'PLAYING' || !t.currentItem) return false;
    this.setTimeline('PAUSED', t.currentItem, this.positionAt(nowMs), nowMs);
    return true;
  }

  seek(positionMs: number, nowMs: number): void {
    const t = this.timeline;
    if (!t.currentItem) return;
    this.setTimeline(t.status, t.currentItem, positionMs, nowMs);
  }

  // ---------- 成员 ----------

  /** 顺位选出新房主：优先在线成员中最早加入者，其次任意最早加入者。 */
  pickSuccessor(): MemberState | null {
    // Map 保持加入顺序（同毫秒也确定）；断线恢复只修改成员，不会重新插入。
    let first: MemberState | null = null;
    for (const member of this.members.values()) {
      if (member.presence === 'ONLINE') return member;
      first ??= member;
    }
    return first;
  }

  memberView(m: MemberState): RoomMemberView {
    return {
      uuid: m.uuid,
      username: m.username,
      isHost: this.isHost(m.uuid),
      playbackHealth: m.health,
      presence: m.presence,
      joinedAtMs: m.joinedAtMs,
      isAdmin: this.isAdmin(m.uuid),
      ...(this.streamShare && m.sharedItemId !== undefined && m.sharedItemId === this.timeline.currentItem?.itemId
        ? { sharedStream: true }
        : {}),
    };
  }

  voteSkipView(nowMs?: number): VoteSkipState | null {
    const v = this.voteSkip;
    if (!v || (nowMs !== undefined && v.expiresAtMs <= nowMs)) return null;
    return { itemId: v.itemId, voters: [...v.voters], required: v.required, expiresAtMs: v.expiresAtMs };
  }

  snapshot(nowMs: number): RoomSnapshot {
    return {
      roomId: this.roomId,
      roomCode: this.roomCode,
      name: this.name,
      visibility: this.visibility,
      permissions: { ...this.permissions },
      hostUuid: this.hostUuid,
      members: [...this.members.values()].map((m) => this.memberView(m)),
      queue: [...this.queue],
      queueVersion: this.queueVersion,
      timeline: { ...this.timeline },
      serverTimeMs: nowMs,
      isOfficial: this.isOfficial,
      maxQueuePerMember: this.maxQueuePerMember,
      voteSkip: this.voteSkipView(nowMs),
      ...this.streamShareView(),
    };
  }
}
