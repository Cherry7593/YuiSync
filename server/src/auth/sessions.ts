import { createHash, randomBytes } from 'node:crypto';
import type { DatabaseSync, StatementSync } from 'node:sqlite';

export interface SessionUser {
  uuid: string;
  username: string;
}

export interface IssuedSession {
  token: string;
  expiresAtMs: number;
  user: SessionUser;
}

/** 签发模式：dev 令牌在 Mojang 模式下无效，反之亦然。 */
export type AuthMode = 'mojang' | 'dev';

/**
 * 短期会话令牌：库里只存 SHA-256 哈希，明文令牌只在签发时返回一次。
 * 会话绑定签发模式，防止关闭 dev-auth 后复用数据库时开发令牌仍可登录。
 */
export class SessionStore {
  private readonly upsertUser: StatementSync;
  private readonly insertSession: StatementSync;
  private readonly selectSession: StatementSync;
  private readonly deleteExpired: StatementSync;

  constructor(
    db: DatabaseSync,
    private readonly mode: AuthMode,
    private readonly ttlMs: number,
    private readonly now: () => number = Date.now,
  ) {
    this.upsertUser = db.prepare(`
      INSERT INTO users (uuid, username, last_seen_at, created_at) VALUES (?, ?, ?, ?)
      ON CONFLICT(uuid) DO UPDATE SET username = excluded.username, last_seen_at = excluded.last_seen_at
    `);
    this.insertSession = db.prepare(
      'INSERT INTO sessions (token_hash, uuid, username, expires_at, created_at, auth_mode) VALUES (?, ?, ?, ?, ?, ?)',
    );
    this.selectSession = db.prepare(
      'SELECT uuid, username FROM sessions WHERE token_hash = ? AND expires_at > ? AND auth_mode = ?',
    );
    this.deleteExpired = db.prepare('DELETE FROM sessions WHERE expires_at <= ?');
  }

  issue(user: SessionUser): IssuedSession {
    const t = this.now();
    this.deleteExpired.run(t);
    this.upsertUser.run(user.uuid, user.username, t, t);
    const token = `ys_${randomBytes(32).toString('base64url')}`;
    const expiresAtMs = t + this.ttlMs;
    this.insertSession.run(hashToken(token), user.uuid, user.username, expiresAtMs, t, this.mode);
    return { token, expiresAtMs, user: { ...user } };
  }

  verify(token: string): SessionUser | null {
    if (typeof token !== 'string' || !token.startsWith('ys_') || token.length > 128) return null;
    const row = this.selectSession.get(hashToken(token), this.now(), this.mode) as
      | { uuid: string; username: string }
      | undefined;
    return row ? { uuid: row.uuid, username: row.username } : null;
  }
}

function hashToken(token: string): string {
  return createHash('sha256').update(token).digest('hex');
}
