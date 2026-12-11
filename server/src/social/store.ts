import { randomBytes } from 'node:crypto';
import type { DatabaseSync, StatementSync } from 'node:sqlite';

export interface UserRow {
  uuid: string;
  username: string;
}

export interface PrivacySettings {
  allowFriendRequests: boolean;
  shareListeningStatus: boolean;
}

export type FriendRequestStatus = 'PENDING' | 'ACCEPTED' | 'REJECTED' | 'CANCELLED';

export interface FriendRequestRow {
  id: string;
  fromUuid: string;
  fromName: string;
  toUuid: string;
  toName: string;
  status: FriendRequestStatus;
  createdAtMs: number;
}

export interface FriendRow extends UserRow {
  sinceMs: number;
}

export interface BlockRow extends UserRow {
  createdAtMs: number;
}

/** friendships 规范化存储：user_a < user_b。 */
function pair(a: string, b: string): [string, string] {
  return a < b ? [a, b] : [b, a];
}

/**
 * 社交关系持久化（SQLite 同步 API）。只做数据访问，不含业务规则与推送。
 */
export class SocialStore {
  private readonly st: Record<string, StatementSync>;

  constructor(
    private readonly db: DatabaseSync,
    private readonly now: () => number = Date.now,
  ) {
    const p = (sql: string) => db.prepare(sql);
    this.st = {
      userByUuid: p('SELECT uuid, username FROM users WHERE uuid = ?'),
      userByName: p(
        'SELECT uuid, username FROM users WHERE username = ? COLLATE NOCASE ORDER BY last_seen_at DESC LIMIT 1',
      ),
      privacy: p('SELECT allow_friend_requests AS a, share_listening_status AS s FROM users WHERE uuid = ?'),
      setAllow: p('UPDATE users SET allow_friend_requests = ? WHERE uuid = ?'),
      setShare: p('UPDATE users SET share_listening_status = ? WHERE uuid = ?'),

      areFriends: p('SELECT 1 FROM friendships WHERE user_a = ? AND user_b = ?'),
      addFriend: p('INSERT OR IGNORE INTO friendships (user_a, user_b, created_at) VALUES (?, ?, ?)'),
      removeFriend: p('DELETE FROM friendships WHERE user_a = ? AND user_b = ?'),
      listFriends: p(`
        SELECT u.uuid, u.username, f.created_at AS since FROM friendships f
        JOIN users u ON u.uuid = CASE WHEN f.user_a = ? THEN f.user_b ELSE f.user_a END
        WHERE f.user_a = ? OR f.user_b = ?
        ORDER BY u.username COLLATE NOCASE`),

      insertRequest: p(`INSERT INTO friend_requests (id, from_uuid, to_uuid, status, created_at, updated_at)
        VALUES (?, ?, ?, 'PENDING', ?, ?)`),
      pendingBetween: p(`SELECT id FROM friend_requests WHERE from_uuid = ? AND to_uuid = ? AND status = 'PENDING'
        ORDER BY created_at LIMIT 1`),
      requestById: p(`SELECT r.id, r.from_uuid, fu.username AS from_name, r.to_uuid, tu.username AS to_name,
          r.status, r.created_at FROM friend_requests r
        JOIN users fu ON fu.uuid = r.from_uuid JOIN users tu ON tu.uuid = r.to_uuid WHERE r.id = ?`),
      setRequestStatus: p('UPDATE friend_requests SET status = ?, updated_at = ? WHERE id = ?'),
      closePendingBetween: p(`UPDATE friend_requests SET status = ?, updated_at = ?
        WHERE status = 'PENDING' AND ((from_uuid = ? AND to_uuid = ?) OR (from_uuid = ? AND to_uuid = ?))`),
      incoming: p(`SELECT r.id, r.from_uuid, fu.username AS from_name, r.to_uuid, tu.username AS to_name,
          r.status, r.created_at FROM friend_requests r
        JOIN users fu ON fu.uuid = r.from_uuid JOIN users tu ON tu.uuid = r.to_uuid
        WHERE r.to_uuid = ? AND r.status = 'PENDING' ORDER BY r.created_at DESC`),
      outgoing: p(`SELECT r.id, r.from_uuid, fu.username AS from_name, r.to_uuid, tu.username AS to_name,
          r.status, r.created_at FROM friend_requests r
        JOIN users fu ON fu.uuid = r.from_uuid JOIN users tu ON tu.uuid = r.to_uuid
        WHERE r.from_uuid = ? AND r.status = 'PENDING' ORDER BY r.created_at DESC`),

      isBlocked: p('SELECT 1 FROM blocks WHERE blocker_uuid = ? AND blocked_uuid = ?'),
      addBlock: p('INSERT OR IGNORE INTO blocks (blocker_uuid, blocked_uuid, created_at) VALUES (?, ?, ?)'),
      removeBlock: p('DELETE FROM blocks WHERE blocker_uuid = ? AND blocked_uuid = ?'),
      listBlocks: p(`SELECT u.uuid, u.username, b.created_at FROM blocks b JOIN users u ON u.uuid = b.blocked_uuid
        WHERE b.blocker_uuid = ? ORDER BY b.created_at DESC`),
    };
  }

  /** 在单个事务中执行（失败回滚）。 */
  tx<T>(fn: () => T): T {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const out = fn();
      this.db.exec('COMMIT');
      return out;
    } catch (err) {
      this.db.exec('ROLLBACK');
      throw err;
    }
  }

  // ---------- 用户 / 隐私 ----------

  findUserByUuid(uuid: string): UserRow | null {
    return (this.st.userByUuid!.get(uuid) as UserRow | undefined) ?? null;
  }

  findUserByName(username: string): UserRow | null {
    return (this.st.userByName!.get(username) as UserRow | undefined) ?? null;
  }

  getPrivacy(uuid: string): PrivacySettings {
    const row = this.st.privacy!.get(uuid) as { a: number; s: number } | undefined;
    return { allowFriendRequests: row ? row.a === 1 : true, shareListeningStatus: row ? row.s === 1 : true };
  }

  updatePrivacy(uuid: string, patch: Partial<PrivacySettings>): PrivacySettings {
    this.tx(() => {
      if (patch.allowFriendRequests !== undefined) this.st.setAllow!.run(patch.allowFriendRequests ? 1 : 0, uuid);
      if (patch.shareListeningStatus !== undefined) this.st.setShare!.run(patch.shareListeningStatus ? 1 : 0, uuid);
    });
    return this.getPrivacy(uuid);
  }

  // ---------- 好友 ----------

  areFriends(a: string, b: string): boolean {
    return this.st.areFriends!.get(...pair(a, b)) !== undefined;
  }

  addFriendship(a: string, b: string): void {
    this.st.addFriend!.run(...pair(a, b), this.now());
  }

  /** 返回是否确实删除了好友关系。 */
  removeFriendship(a: string, b: string): boolean {
    return Number(this.st.removeFriend!.run(...pair(a, b)).changes) > 0;
  }

  listFriends(uuid: string): FriendRow[] {
    return (this.st.listFriends!.all(uuid, uuid, uuid) as Array<{ uuid: string; username: string; since: number }>).map(
      (r) => ({ uuid: r.uuid, username: r.username, sinceMs: r.since }),
    );
  }

  // ---------- 好友申请 ----------

  createRequest(fromUuid: string, toUuid: string): FriendRequestRow {
    const id = `fr_${randomBytes(12).toString('hex')}`;
    const t = this.now();
    this.st.insertRequest!.run(id, fromUuid, toUuid, t, t);
    return this.getRequest(id)!;
  }

  findPending(fromUuid: string, toUuid: string): string | null {
    const row = this.st.pendingBetween!.get(fromUuid, toUuid) as { id: string } | undefined;
    return row?.id ?? null;
  }

  getRequest(id: string): FriendRequestRow | null {
    const row = this.st.requestById!.get(id) as RawRequest | undefined;
    return row ? toRequest(row) : null;
  }

  setRequestStatus(id: string, status: FriendRequestStatus): void {
    this.st.setRequestStatus!.run(status, this.now(), id);
  }

  /** 关闭两人之间所有方向的待处理申请。 */
  closePendingBetween(a: string, b: string, status: FriendRequestStatus): void {
    this.st.closePendingBetween!.run(status, this.now(), a, b, b, a);
  }

  listIncoming(uuid: string): FriendRequestRow[] {
    return (this.st.incoming!.all(uuid) as unknown as RawRequest[]).map(toRequest);
  }

  listOutgoing(uuid: string): FriendRequestRow[] {
    return (this.st.outgoing!.all(uuid) as unknown as RawRequest[]).map(toRequest);
  }

  // ---------- 拉黑 ----------

  isBlocked(blocker: string, blocked: string): boolean {
    return this.st.isBlocked!.get(blocker, blocked) !== undefined;
  }

  isBlockedEither(a: string, b: string): boolean {
    return this.isBlocked(a, b) || this.isBlocked(b, a);
  }

  addBlock(blocker: string, blocked: string): void {
    this.st.addBlock!.run(blocker, blocked, this.now());
  }

  removeBlock(blocker: string, blocked: string): boolean {
    return Number(this.st.removeBlock!.run(blocker, blocked).changes) > 0;
  }

  listBlocks(uuid: string): BlockRow[] {
    return (this.st.listBlocks!.all(uuid) as Array<{ uuid: string; username: string; created_at: number }>).map((r) => ({
      uuid: r.uuid,
      username: r.username,
      createdAtMs: r.created_at,
    }));
  }
}

interface RawRequest {
  id: string;
  from_uuid: string;
  from_name: string;
  to_uuid: string;
  to_name: string;
  status: FriendRequestStatus;
  created_at: number;
}

function toRequest(r: RawRequest): FriendRequestRow {
  return {
    id: r.id,
    fromUuid: r.from_uuid,
    fromName: r.from_name,
    toUuid: r.to_uuid,
    toName: r.to_name,
    status: r.status,
    createdAtMs: r.created_at,
  };
}
