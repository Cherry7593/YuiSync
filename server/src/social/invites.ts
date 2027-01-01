import { randomBytes } from 'node:crypto';

export interface RoomInvite {
  inviteId: string;
  roomId: string;
  fromUuid: string;
  fromName: string;
  toUuid: string;
  createdAtMs: number;
  expiresAtMs: number;
}

/**
 * 房间邀请（内存，带过期）。邀请随房间一同易失：服务重启后房间也不存在，无需持久化。
 */
export class InviteStore {
  /** 邀请只存一份；进房检查、消费与大厅查询只遍历收件人自己的邀请。 */
  private readonly byRecipient = new Map<string, Set<RoomInvite>>();
  private nextSweep = 0;

  constructor(
    private readonly ttlMs: number,
    private readonly now: () => number = Date.now,
  ) {}

  /** 同一发起人对同一目标、同一房间的旧邀请被新邀请替换（刷新有效期）。 */
  create(roomId: string, from: { uuid: string; username: string }, toUuid: string): RoomInvite {
    const t = this.now();
    this.sweep(t);
    this.removeIf(toUuid, (i) => i.roomId === roomId && i.fromUuid === from.uuid);
    const invite: RoomInvite = {
      inviteId: `inv_${randomBytes(12).toString('hex')}`,
      roomId,
      fromUuid: from.uuid,
      fromName: from.username,
      toUuid,
      createdAtMs: t,
      expiresAtMs: t + this.ttlMs,
    };
    let bucket = this.byRecipient.get(toUuid);
    if (!bucket) this.byRecipient.set(toUuid, bucket = new Set());
    bucket.add(invite);
    return invite;
  }

  hasValid(toUuid: string, roomId: string): boolean {
    const t = this.now();
    const bucket = this.byRecipient.get(toUuid);
    if (!bucket) return false;
    for (const inv of bucket) {
      if (inv.roomId === roomId && inv.expiresAtMs > t) return true;
    }
    return false;
  }

  /** 目标的有效邀请（按时间倒序）。 */
  listFor(toUuid: string): RoomInvite[] {
    const t = this.now();
    this.sweep(t);
    this.removeIf(toUuid, (i) => i.expiresAtMs <= t);
    return [...(this.byRecipient.get(toUuid) ?? [])].sort((a, b) => b.createdAtMs - a.createdAtMs);
  }

  /** 加入房间后消费该目标对该房间的全部邀请。 */
  consume(toUuid: string, roomId: string): void {
    this.removeIf(toUuid, (i) => i.roomId === roomId);
  }

  /** 删除两人之间任意方向的邀请（拉黑 / 删好友时）。 */
  removeBetween(a: string, b: string): void {
    this.removeIf(a, (i) => i.fromUuid === b);
    this.removeIf(b, (i) => i.fromUuid === a);
  }

  removeForRoom(roomId: string): void {
    for (const uuid of this.byRecipient.keys()) this.consume(uuid, roomId);
  }

  private removeIf(uuid: string, matches: (i: RoomInvite) => boolean): void {
    const bucket = this.byRecipient.get(uuid);
    if (!bucket) return;
    for (const i of bucket) if (matches(i)) bucket.delete(i);
    if (!bucket.size) this.byRecipient.delete(uuid);
  }

  /** 无人再查询的收件箱也要回收；仅此清理按 TTL 摊销，权限判断始终核对实时到期时间。 */
  private sweep(t: number): void {
    if (t < this.nextSweep) return;
    this.nextSweep = t + this.ttlMs;
    for (const uuid of this.byRecipient.keys()) this.removeIf(uuid, (i) => i.expiresAtMs <= t);
  }
}
