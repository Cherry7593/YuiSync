import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { after, before, describe, test } from 'node:test';
import { loadConfig } from '../src/config.js';
import { IdlePlaylist, loadIdlePlaylist, parseIdlePlaylist, type IdleLogger } from '../src/room/idle-playlist.js';
import type { TrackRef } from '../src/protocol.js';

function collectLogger(): IdleLogger & { warns: string[]; infos: string[] } {
  const warns: string[] = [];
  const infos: string[] = [];
  return {
    warns,
    infos,
    warn: (_o, msg) => warns.push(msg),
    info: (_o, msg) => infos.push(msg),
  };
}

/** 真实 mpsync-idle.json 的字段结构（匿名占位数据）。 */
const LEGACY_FILE = {
  enabled: true,
  shuffle: false,
  name: '示例歌单',
  cursor: 0,
  tracks: [
    {
      source: 'netease',
      songId: '186016',
      name: '示例歌曲 A',
      artist: '歌手A, 歌手B',
      album: '专辑',
      cover: 'https://p3.music.126.net/abcDEF123/109951163.jpg?param=300y300',
      duration: 223030,
    },
    {
      source: 'netease',
      songId: 347230,
      name: '示例歌曲 B',
      artist: '',
      album: '',
      cover: '',
      duration: 180000.4,
    },
  ],
};

const t = (trackId: string): TrackRef => ({ source: 'test', trackId, title: `T ${trackId}`, artists: ['Y'], durationMs: 1000 });

describe('空闲兜底歌单解析', () => {
  test('YuiSync 原生格式：白名单重建、未知字段丢弃', () => {
    const p = parseIdlePlaylist({
      shuffle: true,
      name: '原生',
      tracks: [
        {
          source: 'netease',
          trackId: '186016',
          title: '原生 A',
          artists: ['甲', '乙'],
          durationMs: 200000,
          coverUrl: 'https://p1.music.126.net/x/1.jpg',
          extra: 'drop-me',
        },
      ],
    });
    assert.equal(p.enabled, true);
    assert.equal(p.shuffle, true);
    assert.equal(p.name, '原生');
    assert.deepEqual(p.tracks, [
      {
        source: 'netease',
        trackId: '186016',
        title: '原生 A',
        artists: ['甲', '乙'],
        durationMs: 200000,
        coverUrl: 'https://p1.music.126.net/x/1.jpg',
      },
    ]);
  });

  test('旧 mpsync-idle.json 格式无损转换（含 ?param=300y300 封面）', () => {
    const p = parseIdlePlaylist(LEGACY_FILE);
    assert.equal(p.enabled, true);
    assert.equal(p.shuffle, false);
    assert.equal(p.name, '示例歌单');
    assert.equal(p.skipped, 0);
    assert.deepEqual(p.tracks[0], {
      source: 'netease',
      trackId: '186016',
      title: '示例歌曲 A',
      artists: ['歌手A', '歌手B'],
      durationMs: 223030,
      coverUrl: 'https://p3.music.126.net/abcDEF123/109951163.jpg?param=300y300',
    });
    // 数字 songId 转字符串、空歌手回落「未知歌手」、空封面省略、时长取整。
    assert.deepEqual(p.tracks[1], {
      source: 'netease',
      trackId: '347230',
      title: '示例歌曲 B',
      artists: ['未知歌手'],
      durationMs: 180000,
    });
  });

  test('坏条目跳过并记 warn：音频直链 / 禁止字段 / 非法 trackId / 标题藏链接；非白名单封面只丢封面', () => {
    const log = collectLogger();
    const good = LEGACY_FILE.tracks[0]!;
    const p = parseIdlePlaylist(
      {
        tracks: [
          good,
          { ...good, songId: '1', url: 'https://m701.music.126.net/a/b.mp3' },
          { ...good, songId: '2', cover: 'https://m701.music.126.net/a/b.flac' },
          { ...good, songId: '3', cover: 'https://p3.music.126.net/a/b.jpg?x=y.mp3' },
          { ...good, songId: '../etc/passwd' },
          { ...good, songId: '4', name: '点我 https://evil.example/x' },
          { ...good, songId: '5', cookie: 'MUSIC_U=abc' },
          { ...good, songId: '6', duration: -1 },
          'not-an-object',
          { ...good, songId: '7', cover: 'http://p3.music.126.net/a/b.jpg' },
          { ...good, songId: '8', cover: 'https://p3.music.126.net/a/b.txt' },
        ],
      },
      log,
    );
    assert.deepEqual(
      p.tracks.map((x) => x.trackId),
      ['186016', '7', '8'],
    );
    assert.equal(p.skipped, 8);
    assert.equal(p.tracks[1]!.coverUrl, undefined, 'http 封面被丢弃');
    assert.equal(p.tracks[2]!.coverUrl, undefined, '非图片封面被丢弃');
    assert.ok(log.warns.length >= 10);
    // 任何保留下来的曲目都不含音频直链。
    assert.doesNotMatch(JSON.stringify(p.tracks), /\.(mp3|flac|m4a)/);
  });

  test('顶层结构不对时抛错（由加载器兜住）', () => {
    assert.throws(() => parseIdlePlaylist([]));
    assert.throws(() => parseIdlePlaylist({ tracks: 'x' }));
  });
});

describe('兜底歌单循环游标', () => {
  test('顺序循环，旧格式 cursor 作为起点', () => {
    const pl = new IdlePlaylist([t('a'), t('b'), t('c')], false);
    assert.deepEqual(
      Array.from({ length: 7 }, () => pl.next().trackId),
      ['a', 'b', 'c', 'a', 'b', 'c', 'a'],
    );
    const p = parseIdlePlaylist({ cursor: 2, tracks: [t('a'), t('b'), t('c')] });
    const fromCursor = new IdlePlaylist(p.tracks, false, { startIndex: p.startIndex });
    assert.deepEqual([fromCursor.next().trackId, fromCursor.next().trackId], ['c', 'a']);
  });

  test('cursor 指向被跳过的条目时从其后第一首有效曲目开始', () => {
    const p = parseIdlePlaylist({ cursor: 1, tracks: [t('a'), { ...t('b'), trackId: '!!' }, t('c')] });
    assert.equal(p.tracks[p.startIndex]!.trackId, 'c');
  });

  test('洗牌循环：每轮覆盖全部曲目，跨轮首尾不连续重复', () => {
    const ids = ['a', 'b', 'c', 'd', 'e'];
    const pl = new IdlePlaylist(ids.map(t), true);
    let prev = '';
    for (let round = 0; round < 200; round++) {
      const got = Array.from({ length: ids.length }, () => pl.next().trackId);
      assert.deepEqual([...got].sort(), ids, '每轮恰好覆盖全部曲目');
      assert.notEqual(got[0], prev, '新一轮首曲不等于上一轮末曲');
      for (let i = 1; i < got.length; i++) assert.notEqual(got[i], got[i - 1]);
      prev = got[got.length - 1]!;
    }
  });

  test('洗牌：注入的随机源恒返回 0 时仍避开上一轮末曲', () => {
    const pl = new IdlePlaylist([t('a'), t('b'), t('c')], true, { random: () => 0 });
    const seq = Array.from({ length: 9 }, () => pl.next().trackId);
    for (let i = 1; i < seq.length; i++) assert.notEqual(seq[i], seq[i - 1], seq.join(','));
  });

  test('单曲歌单可以无限循环；返回副本不会污染内部状态', () => {
    const pl = new IdlePlaylist([t('only')], true);
    const first = pl.next();
    first.artists.push('mutated');
    assert.deepEqual(pl.next().artists, ['Y']);
    assert.throws(() => new IdlePlaylist([], false));
  });
});

describe('兜底歌单文件加载（优雅禁用）', () => {
  let dir = '';
  before(() => {
    dir = mkdtempSync(join(tmpdir(), 'yuisync-idle-'));
  });
  after(() => {
    rmSync(dir, { recursive: true, force: true });
  });
  const write = (name: string, content: string) => {
    const p = join(dir, name);
    writeFileSync(p, content);
    return p;
  };

  test('旧 mpsync-idle.json（带 BOM）直接加载', () => {
    const log = collectLogger();
    const pl = loadIdlePlaylist(write('mpsync-idle.json', `\uFEFF${JSON.stringify(LEGACY_FILE)}`), { log });
    assert.ok(pl);
    assert.equal(pl.size, 2);
    assert.equal(pl.shuffle, false);
    assert.equal(pl.next().trackId, '186016');
    assert.ok(log.infos.includes('兜底歌单已加载'));
  });

  test('shuffleOverride 覆盖文件里的 shuffle', () => {
    const pl = loadIdlePlaylist(write('s.json', JSON.stringify(LEGACY_FILE)), { shuffleOverride: true });
    assert.equal(pl?.shuffle, true);
  });

  test('enabled=false / 不存在 / 空文件 / 非法 JSON / 无有效曲目 → null 且不抛', () => {
    const log = collectLogger();
    assert.equal(loadIdlePlaylist(write('off.json', JSON.stringify({ ...LEGACY_FILE, enabled: false })), { log }), null);
    assert.equal(loadIdlePlaylist(join(dir, 'missing.json'), { log }), null);
    assert.equal(loadIdlePlaylist(write('empty.json', '  \n'), { log }), null);
    assert.equal(loadIdlePlaylist(write('bad.json', '{ nope'), { log }), null);
    assert.equal(loadIdlePlaylist(write('none.json', JSON.stringify({ tracks: [{ songId: 'x' }] })), { log }), null);
    assert.equal(log.warns.filter((w) => w.includes('已禁用')).length, 4);
    assert.ok(log.infos.some((m) => m.includes('enabled=false')));
  });

  test('仓库自带示例文件可加载', () => {
    const example = fileURLToPath(new URL('../../idle-playlist.example.json', import.meta.url));
    const pl = loadIdlePlaylist(example);
    assert.ok(pl, '示例文件应能加载');
    assert.ok(pl.size >= 2 && pl.size <= 3);
  });
});

describe('公共频道与秩序配置', () => {
  test('默认值：频道关闭，其余取规格默认', () => {
    const c = loadConfig({});
    assert.equal(c.channel.enabled, false);
    assert.equal(c.channel.roomId, 'server-channel');
    assert.equal(c.channel.roomCode, 'SERVER');
    assert.equal(c.channel.name, '服务器频道');
    assert.equal(c.channel.maxMembers, 200);
    assert.equal(c.channel.maxQueuePerMember, 3);
    assert.equal(c.channel.idlePlaylistPath, undefined);
    assert.equal(c.channel.idleShuffle, undefined);
    assert.equal(c.channel.idleRequesterName, '服务器歌单');
    assert.deepEqual(c.channel.adminUuids, []);
    assert.equal(c.publicMaxQueuePerMember, 5);
    assert.equal(c.voteSkipRatio, 0.5);
    assert.equal(c.voteSkipWindowMs, 30_000);
  });

  test('环境变量解析：UUID 规范化去重、房间码大写、0 表示不限', () => {
    const c = loadConfig({
      YUISYNC_CHANNEL_ENABLED: 'true',
      YUISYNC_CHANNEL_ID: 'my-radio',
      YUISYNC_CHANNEL_CODE: 'myfm',
      YUISYNC_CHANNEL_NAME: '公共电台',
      YUISYNC_CHANNEL_MAX_MEMBERS: '300',
      YUISYNC_CHANNEL_MAX_QUEUE_PER_MEMBER: '0',
      YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH: '/data/idle-playlist.json',
      YUISYNC_CHANNEL_IDLE_SHUFFLE: 'false',
      YUISYNC_CHANNEL_IDLE_REQUESTER: '电台',
      YUISYNC_ADMIN_UUIDS: '0000AAAA-0000-4000-8000-00000000BEEF, 0000aaaa00004000800000000000beef ,',
      YUISYNC_PUBLIC_MAX_QUEUE_PER_MEMBER: '0',
      YUISYNC_VOTE_SKIP_RATIO: '0.66',
      YUISYNC_VOTE_SKIP_WINDOW_MS: '5000',
    });
    assert.equal(c.channel.enabled, true);
    assert.equal(c.channel.roomId, 'my-radio');
    assert.equal(c.channel.roomCode, 'MYFM');
    assert.equal(c.channel.name, '公共电台');
    assert.equal(c.channel.maxMembers, 300);
    assert.equal(c.channel.maxQueuePerMember, 0);
    assert.equal(c.channel.idlePlaylistPath, '/data/idle-playlist.json');
    assert.equal(c.channel.idleShuffle, false);
    assert.equal(c.channel.idleRequesterName, '电台');
    assert.deepEqual(c.channel.adminUuids, ['0000aaaa00004000800000000000beef']);
    assert.equal(c.publicMaxQueuePerMember, 0);
    assert.equal(c.voteSkipRatio, 0.66);
    assert.equal(c.voteSkipWindowMs, 5000);
  });

  test('非法值启动即失败', () => {
    assert.throws(() => loadConfig({ YUISYNC_CHANNEL_CODE: 'AB' }));
    assert.throws(() => loadConfig({ YUISYNC_CHANNEL_CODE: 'SERVER-1' }));
    assert.throws(() => loadConfig({ YUISYNC_CHANNEL_MAX_MEMBERS: '0' }));
    assert.throws(() => loadConfig({ YUISYNC_ADMIN_UUIDS: 'not-a-uuid' }));
    assert.throws(() => loadConfig({ YUISYNC_VOTE_SKIP_RATIO: '0.05' }));
    assert.throws(() => loadConfig({ YUISYNC_VOTE_SKIP_RATIO: '1.5' }));
    assert.throws(() => loadConfig({ YUISYNC_VOTE_SKIP_RATIO: 'abc' }));
    assert.throws(() => loadConfig({ YUISYNC_VOTE_SKIP_WINDOW_MS: '2999' }));
  });
});
