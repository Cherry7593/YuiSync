import type { DatabaseSync } from 'node:sqlite';
import type { ChannelConfig } from '../config.js';
import { isObject } from '../protocol.js';
import { IdlePlaylist, loadIdlePlaylist, MAX_TRACKS, parseIdlePlaylist, type IdleLogger } from './idle-playlist.js';
import { fetchNeteasePlaylist, parsePlaylistId } from './netease-playlist.js';
import type { RoomManager } from './room-manager.js';

type Change = { action: 'set'; source: string; shuffle?: boolean }
  | { action: 'refresh'; shuffle?: boolean }
  | { action: 'shuffle'; shuffle: boolean };

export class IdleError extends Error {
  constructor(readonly status: number, readonly code: string, message: string, readonly skipped?: number) {
    super(message);
  }
}

/** 每个官方频道只有一个写者。网络等待期间查询仍返回旧摘要，落库成功才替换游标。 */
export class IdleService {
  private playlist: IdlePlaylist | null;
  private sourceId: string | null = null;
  private updatedAt: number | null = null;
  private updating = false;
  private readonly shutdown = new AbortController();

  constructor(
    private readonly db: DatabaseSync,
    private readonly channel: ChannelConfig,
    private readonly rooms: RoomManager,
    private readonly log: IdleLogger,
    private readonly fetchImpl: typeof fetch = fetch,
    injected?: IdlePlaylist | null,
  ) {
    this.playlist = injected !== undefined ? injected : this.restore() ?? this.fromFile(channel.idleShuffle);
    if (this.playlist) {
      this.updatedAt ??= Date.now();
      rooms.replaceIdlePlaylist(this.playlist);
    }
  }

  close(): void {
    this.shutdown.abort();
  }

  summary() {
    const p = this.playlist;
    return {
      enabled: !!p, name: p?.name ?? '', trackCount: p?.size ?? 0, skipped: p?.skipped ?? 0,
      shuffle: p?.shuffle ?? false, updatedAt: this.updatedAt,
      source: this.sourceId ? 'netease' : p ? 'file' : null,
      sourceId: this.sourceId,
      sourceUrl: this.sourceId ? `https://music.163.com/playlist?id=${this.sourceId}` : null,
    };
  }

  private fromFile(shuffleOverride?: boolean) {
    const path = this.channel.idlePlaylistPath;
    return path ? loadIdlePlaylist(path, { log: this.log, shuffleOverride }) : null;
  }

  private restore(): IdlePlaylist | null {
    const row = this.db.prepare('SELECT * FROM channel_idle_playlists WHERE room_id = ?').get(this.channel.roomId);
    if (!row) return null;
    try {
      const id = row.source_id;
      if (id !== null && (typeof id !== 'string' || parsePlaylistId(id) !== id)) throw new Error();
      const raw: unknown = JSON.parse(String(row.playlist));
      const parsed = parseIdlePlaylist(raw);
      if (!isObject(raw) || !parsed.enabled || parsed.skipped || !parsed.tracks.length) throw new Error();
      const skipped = typeof raw.skipped === 'number' && Number.isSafeInteger(raw.skipped) && raw.skipped >= 0 ? raw.skipped : 0;
      const playlist = new IdlePlaylist(parsed.tracks, parsed.shuffle, { ...parsed, skipped });
      this.sourceId = id;
      this.updatedAt = Number(row.updated_at);
      return playlist;
    } catch {
      this.log.warn({ roomId: this.channel.roomId }, '持久化空闲歌单无效，回退到本地文件');
      return null;
    }
  }

  async update(change: Change, client: AbortSignal) {
    if (this.updating) throw new IdleError(409, 'IDLE_BUSY', '空闲歌单正在更新，请稍后重试');
    this.updating = true;
    try {
      let id = this.sourceId;
      let next: IdlePlaylist | null;
      if (change.action === 'shuffle') {
        next = this.playlist?.withShuffle(change.shuffle) ?? null;
      } else {
        if (change.action === 'set') {
          id = parsePlaylistId(change.source);
          if (!id) throw new IdleError(400, 'INVALID_SOURCE', '请输入有效的网易云歌单链接或ID');
        }
        const shuffle = change.shuffle ?? this.playlist?.shuffle ?? this.channel.idleShuffle;
        next = id ? await this.download(id, shuffle ?? false, client) : this.fromFile(shuffle);
      }
      if (!next) throw new IdleError(409, 'IDLE_UNAVAILABLE', '未启用空闲歌单或本地文件不可用');
      const updatedAt = Date.now();
      try {
        this.db.prepare(`INSERT OR REPLACE INTO channel_idle_playlists (room_id, source_id, updated_at, playlist)
          VALUES (?, ?, ?, ?)`).run(this.channel.roomId, id, updatedAt, next.serialize());
      } catch {
        throw new IdleError(500, 'IDLE_SAVE_FAILED', '无法保存空闲歌单');
      }
      this.sourceId = id;
      this.updatedAt = updatedAt;
      this.playlist = next;
      this.rooms.replaceIdlePlaylist(next);
      const summary = this.summary();
      this.log.info({ ...summary, roomId: this.channel.roomId, action: change.action }, '官方频道空闲歌单已更新');
      return summary;
    } finally {
      this.updating = false;
    }
  }

  private async download(id: string, shuffle: boolean, client: AbortSignal) {
    const signal = AbortSignal.any([client, this.shutdown.signal, AbortSignal.timeout(60_000)]);
    let parsed;
    try {
      parsed = await fetchNeteasePlaylist(id, signal, this.fetchImpl);
      signal.throwIfAborted();
    } catch (err) {
      if (err instanceof RangeError) throw new IdleError(422, 'IDLE_TOO_LARGE', `歌单最多支持 ${MAX_TRACKS} 首曲目`);
      if (signal.aborted || (err instanceof Error && err.name === 'TimeoutError')) {
        throw new IdleError(504, 'IDLE_TIMEOUT', '拉取网易云歌单超时');
      }
      throw new IdleError(502, 'IDLE_FETCH_FAILED', '无法拉取网易云公开歌单，请检查歌单或稍后重试');
    }
    if (!parsed.tracks.length) {
      this.log.warn({ sourceId: id, skipped: parsed.skipped }, '网易云歌单没有可播曲目');
      throw new IdleError(422, 'IDLE_EMPTY', '歌单没有可播曲目', parsed.skipped);
    }
    return new IdlePlaylist(parsed.tracks, shuffle, parsed);
  }
}
