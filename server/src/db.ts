import { mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import { DatabaseSync } from 'node:sqlite';

/**
 * 打开 SQLite（Node 24 内置 node:sqlite，零原生编译依赖）并执行建表迁移。
 * 好友 / 屏蔽表按 ARCHITECTURE.md 预建，业务逻辑在阶段四实现。
 */
export function openDatabase(path: string): DatabaseSync {
  if (path !== ':memory:') {
    mkdirSync(dirname(path), { recursive: true });
  }
  const db = new DatabaseSync(path);
  if (path !== ':memory:') {
    db.exec('PRAGMA journal_mode = WAL;');
  }
  db.exec('PRAGMA foreign_keys = ON; PRAGMA busy_timeout = 5000;');
  db.exec(`
    CREATE TABLE IF NOT EXISTS users (
      uuid TEXT PRIMARY KEY,
      username TEXT NOT NULL,
      last_seen_at INTEGER NOT NULL,
      created_at INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS sessions (
      token_hash TEXT PRIMARY KEY,
      uuid TEXT NOT NULL,
      username TEXT NOT NULL,
      expires_at INTEGER NOT NULL,
      created_at INTEGER NOT NULL,
      auth_mode TEXT NOT NULL DEFAULT 'unknown'
    );
    CREATE INDEX IF NOT EXISTS idx_sessions_expires ON sessions (expires_at);
    CREATE TABLE IF NOT EXISTS friendships (
      user_a TEXT NOT NULL,
      user_b TEXT NOT NULL,
      created_at INTEGER NOT NULL,
      PRIMARY KEY (user_a, user_b)
    );
    CREATE TABLE IF NOT EXISTS friend_requests (
      id TEXT PRIMARY KEY,
      from_uuid TEXT NOT NULL,
      to_uuid TEXT NOT NULL,
      status TEXT NOT NULL,
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS channel_idle_playlists (
      room_id TEXT PRIMARY KEY,
      source_id TEXT,
      updated_at INTEGER NOT NULL,
      playlist TEXT NOT NULL
    );
    CREATE TABLE IF NOT EXISTS blocks (
      blocker_uuid TEXT NOT NULL,
      blocked_uuid TEXT NOT NULL,
      created_at INTEGER NOT NULL,
      PRIMARY KEY (blocker_uuid, blocked_uuid)
    );
  `);
  // 早期原型库迁移：补 sessions.auth_mode（旧会话标记为 unknown，任何模式下都不再有效）。
  addColumnIfMissing(db, 'sessions', 'auth_mode', "TEXT NOT NULL DEFAULT 'unknown'");
  // 阶段四：隐私开关（默认允许好友申请、分享听歌状态）。
  addColumnIfMissing(db, 'users', 'allow_friend_requests', 'INTEGER NOT NULL DEFAULT 1');
  addColumnIfMissing(db, 'users', 'share_listening_status', 'INTEGER NOT NULL DEFAULT 1');
  db.exec(`
    CREATE INDEX IF NOT EXISTS idx_users_username ON users (username COLLATE NOCASE);
    CREATE INDEX IF NOT EXISTS idx_friendships_b ON friendships (user_b);
    CREATE INDEX IF NOT EXISTS idx_friend_requests_to ON friend_requests (to_uuid, status);
    CREATE INDEX IF NOT EXISTS idx_friend_requests_from ON friend_requests (from_uuid, status);
    CREATE INDEX IF NOT EXISTS idx_blocks_blocked ON blocks (blocked_uuid);
  `);
  return db;
}

function addColumnIfMissing(db: DatabaseSync, table: string, column: string, ddl: string): void {
  const cols = db.prepare(`PRAGMA table_info(${table})`).all() as Array<{ name: string }>;
  if (!cols.some((c) => c.name === column)) {
    db.exec(`ALTER TABLE ${table} ADD COLUMN ${column} ${ddl}`);
  }
}
