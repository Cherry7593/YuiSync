import { readFileSync } from 'node:fs';
import { findForbiddenContent, isObject, ProtocolError, validateTrack, type TrackRef } from '../protocol.js';

/**
 * 官方频道空闲兜底歌单。
 *
 * 支持两种 JSON 格式（无损直读）：
 * 1. YuiSync 原生：`{ enabled?, shuffle?, name?, tracks: TrackRef[] }`
 * 2. 旧 mpsync 插件的 `mpsync-idle.json`：
 *    `{ enabled, shuffle, name, cursor, tracks: [{ source, songId, name, artist, album, cover, duration }] }`
 *
 * 每条曲目都经过与 C2S 相同的白名单重建（`validateTrack`）与禁止内容扫描（ADR-002）：
 * 含音频直链 / 凭据 / 禁止字段的条目整条丢弃；非白名单封面只丢封面、保留曲目。
 * 单条不合规只记 warn 并跳过，绝不让整个文件加载失败。
 */

export interface IdleLogger {
  info(obj: object, msg: string): void;
  warn(obj: object, msg: string): void;
}

export interface ParsedIdlePlaylist {
  enabled: boolean;
  name: string;
  shuffle: boolean;
  /** 旧格式 `cursor` 对应到有效曲目中的起始下标（顺序模式下从这里接着播）。 */
  startIndex: number;
  tracks: TrackRef[];
  skipped: number;
}

const NOOP_LOGGER: IdleLogger = { info: () => undefined, warn: () => undefined };
const MAX_ARTISTS = 10;
/** 兜底歌单最多读取的曲目数，防止误配超大文件吃内存。 */
export const MAX_TRACKS = 5000;

/** 解析已 JSON.parse 的歌单对象；格式整体不对时抛错，单条坏条目跳过。 */
export function parseIdlePlaylist(raw: unknown, log: IdleLogger = NOOP_LOGGER): ParsedIdlePlaylist {
  if (!isObject(raw)) throw new Error('歌单文件顶层必须是对象');
  if (!Array.isArray(raw.tracks)) throw new Error('歌单文件缺少 tracks 数组');
  const label = typeof raw.name === 'string' ? raw.name.replace(/[\u0000-\u001f\u007f]/g, '').trim() : '';
  const name = label && !findForbiddenContent(label) && !label.includes('://') ? label.slice(0, 64) : '兜底歌单';
  const cursor = typeof raw.cursor === 'number' && Number.isInteger(raw.cursor) && raw.cursor >= 0 ? raw.cursor : 0;

  const tracks: TrackRef[] = [];
  let skipped = 0;
  let startIndex = -1;
  const entries = raw.tracks.slice(0, MAX_TRACKS);
  if (raw.tracks.length > MAX_TRACKS) {
    log.warn({ total: raw.tracks.length, max: MAX_TRACKS }, '兜底歌单曲目过多，只读取前若干首');
  }
  entries.forEach((entry, index) => {
    const track = normalizeEntry(entry, index, log);
    if (!track) {
      skipped += 1;
      return;
    }
    if (startIndex < 0 && index >= cursor) startIndex = tracks.length;
    tracks.push(track);
  });
  return {
    enabled: raw.enabled !== false,
    name,
    shuffle: raw.shuffle === true,
    startIndex: startIndex < 0 ? 0 : startIndex,
    tracks,
    skipped,
  };
}

function normalizeEntry(entry: unknown, index: number, log: IdleLogger): TrackRef | null {
  if (!isObject(entry)) {
    log.warn({ index }, '兜底歌单条目不是对象，已跳过');
    return null;
  }
  // 整条扫描：凭据 / 音频直链 / 禁止字段（url、streamUrl…）一律整条丢弃，绝不广播出去。
  const forbidden = findForbiddenContent(entry, `tracks[${index}]`);
  if (forbidden) {
    log.warn({ index, reason: forbidden }, '兜底歌单条目包含禁止内容，已跳过');
    return null;
  }
  const isLegacy = entry.trackId === undefined && entry.title === undefined;
  const candidate: Record<string, unknown> = isLegacy
    ? {
        source: entry.source ?? 'netease',
        trackId: typeof entry.songId === 'number' ? String(entry.songId) : entry.songId,
        title: entry.name,
        artists: splitArtists(entry.artist),
        durationMs: typeof entry.duration === 'number' ? Math.round(entry.duration) : entry.duration,
        coverUrl: entry.cover,
      }
    : {
        source: entry.source,
        trackId: entry.trackId,
        title: entry.title,
        artists: Array.isArray(entry.artists) ? entry.artists.slice(0, MAX_ARTISTS) : entry.artists,
        durationMs: entry.durationMs,
        coverUrl: entry.coverUrl,
      };
  if (candidate.coverUrl === undefined || candidate.coverUrl === null || candidate.coverUrl === '') {
    delete candidate.coverUrl;
  }
  try {
    return validateTrack(candidate);
  } catch (err) {
    if (!(err instanceof ProtocolError)) throw err;
    // 封面不合规（非 https / 非图片路径）只丢封面，曲目本身仍可用。
    if (candidate.coverUrl !== undefined && err.message.startsWith('track.coverUrl')) {
      delete candidate.coverUrl;
      try {
        const track = validateTrack(candidate);
        log.warn({ index, reason: err.message }, '兜底歌单条目封面不合规，已去掉封面');
        return track;
      } catch (err2) {
        if (!(err2 instanceof ProtocolError)) throw err2;
        log.warn({ index, reason: err2.message }, '兜底歌单条目格式不合规，已跳过');
        return null;
      }
    }
    log.warn({ index, reason: err.message }, '兜底歌单条目格式不合规，已跳过');
    return null;
  }
}

function splitArtists(v: unknown): unknown {
  if (Array.isArray(v)) return v.slice(0, MAX_ARTISTS);
  if (typeof v !== 'string') return ['未知歌手'];
  const parts = v
    .split(/,\s*/)
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
  return parts.length > 0 ? parts.slice(0, MAX_ARTISTS) : ['未知歌手'];
}

/**
 * 循环游标：顺序模式依次循环；洗牌模式每轮 Fisher-Yates 重新洗牌，
 * 并保证新一轮首曲不等于上一轮末曲（曲目数 > 1 时）。
 */
export class IdlePlaylist {
  readonly name: string;
  readonly skipped: number;
  private readonly tracks: readonly TrackRef[];
  private order: number[] = [];
  private pos = 0;
  private last: number;
  private readonly startIndex: number;
  private readonly random: () => number;

  constructor(
    tracks: readonly TrackRef[],
    readonly shuffle: boolean,
    opts: { name?: string; skipped?: number; startIndex?: number; last?: number; random?: () => number } = {},
  ) {
    if (tracks.length === 0) throw new Error('兜底歌单至少需要 1 首曲目');
    this.tracks = tracks.map((t) => ({ ...t, artists: [...t.artists] }));
    this.name = opts.name ?? '兜底歌单';
    this.skipped = opts.skipped ?? 0;
    this.random = opts.random ?? Math.random;
    this.last = opts.last ?? -1;
    this.startIndex = opts.startIndex ?? 0;
    if (shuffle) {
      this.reshuffle();
    } else {
      this.order = this.tracks.map((_, i) => i);
      const start = this.last >= 0 ? this.last + 1 : this.startIndex;
      this.pos = start >= 0 && start < this.tracks.length ? start : 0;
    }
  }

  get size(): number {
    return this.tracks.length;
  }

  /** 持久化白名单元数据，不保存随机顺序或运行中的播放进度。 */
  serialize(): string {
    return JSON.stringify({
      name: this.name, tracks: this.tracks, skipped: this.skipped, shuffle: this.shuffle, cursor: this.startIndex,
    });
  }

  withShuffle(shuffle: boolean): IdlePlaylist {
    if (shuffle === this.shuffle) return this;
    return new IdlePlaylist(this.tracks, shuffle, {
      name: this.name, skipped: this.skipped, startIndex: this.startIndex, last: this.last, random: this.random,
    });
  }

  /** 取下一首（返回副本）。 */
  next(): TrackRef {
    if (this.pos >= this.order.length) {
      if (this.shuffle) this.reshuffle();
      this.pos = 0;
    }
    const idx = this.order[this.pos++]!;
    this.last = idx;
    const t = this.tracks[idx]!;
    return { ...t, artists: [...t.artists] };
  }

  private reshuffle(): void {
    const order = this.tracks.map((_, i) => i);
    for (let i = order.length - 1; i > 0; i--) {
      const j = Math.min(i, Math.floor(this.random() * (i + 1)));
      [order[i], order[j]] = [order[j]!, order[i]!];
    }
    if (order.length > 1 && order[0] === this.last) {
      // 与新一轮中随机另一首交换，避免跨轮连续重复。
      const j = 1 + Math.min(order.length - 2, Math.floor(this.random() * (order.length - 1)));
      [order[0], order[j]] = [order[j]!, order[0]!];
    }
    this.order = order;
    this.pos = 0;
  }
}

/**
 * 从文件加载兜底歌单。文件不存在 / 为空 / 非法 JSON / `enabled: false` / 无有效曲目时
 * 打日志并返回 null（优雅禁用），绝不阻断服务启动。
 */
export function loadIdlePlaylist(
  path: string,
  opts: { shuffleOverride?: boolean; log?: IdleLogger; random?: () => number } = {},
): IdlePlaylist | null {
  const log = opts.log ?? NOOP_LOGGER;
  let text: string;
  try {
    text = readFileSync(path, 'utf8');
  } catch (err) {
    log.warn({ path, err: (err as Error).message }, '兜底歌单文件不可读，已禁用兜底播放');
    return null;
  }
  if (text.trim() === '') {
    log.warn({ path }, '兜底歌单文件为空，已禁用兜底播放');
    return null;
  }
  let parsed: ParsedIdlePlaylist;
  try {
    // 兼容带 UTF-8 BOM 的文件。
    parsed = parseIdlePlaylist(JSON.parse(text.replace(/^\uFEFF/, '')), log);
  } catch {
    // JSON 解析异常可能带原文片段，不写入日志。
    log.warn({ path }, '兜底歌单文件格式错误，已禁用兜底播放');
    return null;
  }
  if (!parsed.enabled) {
    log.info({ path }, '兜底歌单 enabled=false，已禁用兜底播放');
    return null;
  }
  if (parsed.tracks.length === 0) {
    log.warn({ path, skipped: parsed.skipped }, '兜底歌单没有有效曲目，已禁用兜底播放');
    return null;
  }
  const shuffle = opts.shuffleOverride ?? parsed.shuffle;
  log.info(
    { path, name: parsed.name, tracks: parsed.tracks.length, skipped: parsed.skipped, shuffle },
    '兜底歌单已加载',
  );
  return new IdlePlaylist(parsed.tracks, shuffle, {
    name: parsed.name,
    skipped: parsed.skipped,
    startIndex: parsed.startIndex,
    ...(opts.random ? { random: opts.random } : {}),
  });
}
