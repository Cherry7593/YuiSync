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
  private readonly invites = new Map<string, RoomInvite>();

  constructor(
    private readonly ttlMs: number,
    private readonly now: () => number = Date.now,
  ) {}

  /** 同一发起人对同一目标、同一房间的旧邀请被新邀请替换（刷新有效期）。 */
  create(roomId: string, from: { uuid: string; username: string }, toUuid: string): RoomInvite {
    this.sweep();
    for (const [id, inv] of this.invites) {
      if (inv.roomId === roomId && inv.fromUuid === from.uuid && inv.toUuid === toUuid) this.invites.delete(id);
    }
    const t = this.now();
    const invite: RoomInvite = {
      inviteId: `inv_${randomBytes(12).toString('hex')}`,
      roomId,
      fromUuid: from.uuid,
      fromName: from.username,
      toUuid,
      createdAtMs: t,
      expiresAtMs: t + this.ttlMs,
    };
    this.invites.set(invite.inviteId, invite);
    return invite;
  }

  hasValid(toUuid: string, roomId: string): boolean {
    const t = this.now();
    for (const inv of this.invites.values()) {
      if (inv.toUuid === toUuid && inv.roomId === roomId && inv.expiresAtMs > t) return true;
    }
    return false;
  }

  /** 目标的有效邀请（按时间倒序）。 */
  listFor(toUuid: string): RoomInvite[] {
    this.sweep();
    return [...this.invites.values()].filter((i) => i.toUuid === toUuid).sort((a, b) => b.createdAtMs - a.createdAtMs);
  }

  /** 加入房间后消费该目标对该房间的全部邀请。 */
  consume(toUuid: string, roomId: string): void {
    for (const [id, inv] of this.invites) {
      if (inv.toUuid === toUuid && inv.roomId === roomId) this.invites.delete(id);
    }
  }

  /** 删除两人之间任意方向的邀请（拉黑 / 删好友时）。 */
  removeBetween(a: string, b: string): void {
    for (const [id, inv] of this.invites) {
      if ((inv.fromUuid === a && inv.toUuid === b) || (inv.fromUuid === b && inv.toUuid === a)) this.invites.delete(id);
    }
  }

  removeForRoom(roomId: string): void {
    for (const [id, inv] of this.invites) if (inv.roomId === roomId) this.invites.delete(id);
  }

  private sweep(): void {
    const t = this.now();
    for (const [id, inv] of this.invites) if (inv.expiresAtMs <= t) this.invites.delete(id);
  }
}
