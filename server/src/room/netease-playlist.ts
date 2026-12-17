import { findForbiddenContent, isObject } from '../protocol.js';
import { MAX_TRACKS, parseIdlePlaylist, type ParsedIdlePlaylist } from './idle-playlist.js';

const BATCH_SIZE = 100;
const MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
const ID = /^[1-9]\d{0,15}$/;
const LINK = /^https?:\/\/(?:(?:y|www)\.)?music\.163\.com\/(?:#\/|m\/)?playlist\?([^#\s\\]+)$/i;

function validId(value: unknown): value is string {
  return typeof value === 'string' && ID.test(value) && Number.isSafeInteger(Number(value));
}

/** 永不访问输入的 URL；只取唯一的正整数 ID，丢弃分享参数。 */
export function parsePlaylistId(input: string): string | null {
  const raw = input.trim();
  if (validId(raw)) return raw;
  const query = LINK.exec(raw)?.[1];
  if (!query) return null;
  const ids = query.split('&').filter((part) => part.startsWith('id='));
  const id = ids[0]?.slice(3);
  return ids.length === 1 && validId(id) ? id : null;
}

function trackId(entry: unknown): string | null {
  const id = isObject(entry) ? entry.id : entry;
  const value = typeof id === 'number' ? String(id) : id;
  return validId(value) ? value : null;
}

/** 限制解压后的实际响应大小，不依赖 Content-Length。 */
async function readDetail(url: URL, signal: AbortSignal, fetchImpl: typeof fetch) {
  const res = await fetchImpl(url, {
    headers: { Referer: 'https://music.163.com/' },
    credentials: 'omit', redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(10_000)]),
  });
  if (!res.ok || !res.body) {
    await res.body?.cancel();
    throw new Error('网易云请求失败');
  }
  const chunks: Uint8Array[] = [];
  let size = 0;
  for await (const chunk of res.body) {
    size += chunk.byteLength;
    if (size > MAX_RESPONSE_BYTES) throw new Error('网易云响应过大');
    chunks.push(chunk);
  }
  const data: unknown = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  if (!isObject(data) || data.code !== 200) throw new Error('网易云接口不可用');
  return data;
}

function unavailable(value: unknown): boolean {
  return isObject(value) && typeof value.st === 'number' && value.st < 0;
}

/** 只取公开元数据。按 ID 关联权限和曲目，不能假定详情数组与请求等长或同序。 */
export async function fetchNeteasePlaylist(
  id: string, signal: AbortSignal, fetchImpl: typeof fetch = fetch,
): Promise<ParsedIdlePlaylist> {
  const url = new URL('https://music.163.com/api/v6/playlist/detail');
  url.search = new URLSearchParams({ id, n: '0', s: '0' }).toString();
  const detail = await readDetail(url, signal, fetchImpl);
  const playlist = detail.playlist;
  if (!isObject(playlist) || !Array.isArray(playlist.trackIds)) throw new Error('歌单不可用');
  if (playlist.trackIds.length > MAX_TRACKS) throw new RangeError('歌单曲目过多');
  const order = playlist.trackIds.map(trackId);
  const ids = [...new Set(order.filter((v) => v !== null))];
  const blocked = new Set<string>();
  const songs = new Map<string, unknown>();
  function collectBlocked(entries: unknown) {
    if (!Array.isArray(entries)) return;
    for (const entry of entries) {
      const key = trackId(entry);
      if (key && isObject(entry) && (unavailable(entry) || unavailable(entry.privilege))) blocked.add(key);
    }
  }
  collectBlocked(playlist.trackIds);
  collectBlocked(playlist.tracks);
  collectBlocked(playlist.privileges);
  collectBlocked(detail.privileges);
  for (let i = 0; i < ids.length; i += BATCH_SIZE) {
    const batch = ids.slice(i, i + BATCH_SIZE).map(Number);
    const url = new URL('https://music.163.com/api/v3/song/detail');
    url.search = new URLSearchParams({
      c: JSON.stringify(batch.map((id) => ({ id }))), ids: JSON.stringify(batch),
    }).toString();
    const data = await readDetail(url, signal, fetchImpl);
    if (!Array.isArray(data.songs)) throw new Error('曲目详情不可用');
    collectBlocked(data.privileges);
    collectBlocked(data.songs);
    for (const song of data.songs) {
      const key = trackId(song);
      if (!key || !batch.includes(Number(key)) || !isObject(song) || findForbiddenContent(song)) continue;
      const artists = song.ar ?? song.artists;
      const album = song.al ?? song.album;
      songs.set(key, {
        source: 'netease', trackId: key, title: song.name, durationMs: song.dt ?? song.duration,
        artists: Array.isArray(artists) ? artists.map((a) => isObject(a) ? a.name : null) : null,
        coverUrl: isObject(album) ? album.picUrl : undefined,
      });
    }
  }
  // 保留原顺序和重复曲目，缺失、灰歌及校验未通过的条目都计入 skipped。
  return parseIdlePlaylist({
    name: playlist.name,
    tracks: order.map((key) => key && !blocked.has(key) ? songs.get(key) : null),
  });
}
