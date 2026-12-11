import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';
import { parseRange } from '../src/test-audio/routes.js';
import { SAMPLE_RATE, wavByteLength } from '../src/test-audio/wav.js';
import { startServer, type Started } from './helpers.js';

describe('可控测试音频源 /api/v1/test-audio', () => {
  let s: Started;
  const FULL_SIZE = wavByteLength(120);

  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('曲目清单', async () => {
    const j = (await (await fetch(`${s.httpUrl}/api/v1/test-audio`)).json()) as {
      tracks: Array<{ trackId: string; durationMs: number; source: string }>;
    };
    assert.deepEqual(j.tracks.map((t) => t.trackId), ['tone-a', 'tone-b', 'tone-c']);
    assert.ok(j.tracks.every((t) => t.durationMs === 120_000 && t.source === 'test'));
  });

  test('200 全量：合法 WAV 头、120 秒、Accept-Ranges', async () => {
    const r = await fetch(`${s.httpUrl}/api/v1/test-audio/tone-a`);
    assert.equal(r.status, 200);
    assert.equal(r.headers.get('accept-ranges'), 'bytes');
    assert.equal(r.headers.get('content-type'), 'audio/wav');
    assert.equal(Number(r.headers.get('content-length')), FULL_SIZE);
    const buf = Buffer.from(await r.arrayBuffer());
    assert.equal(buf.length, FULL_SIZE);
    assert.equal(buf.toString('ascii', 0, 4), 'RIFF');
    assert.equal(buf.toString('ascii', 8, 12), 'WAVE');
    assert.equal(buf.readUInt16LE(20), 1, 'PCM');
    assert.equal(buf.readUInt32LE(24), SAMPLE_RATE);
    assert.equal(buf.readUInt16LE(34), 16);
    const dataBytes = buf.readUInt32LE(40);
    assert.equal(dataBytes / (SAMPLE_RATE * 2), 120, '时长 120 秒');
    // 有实际声音（非全静音）。
    let peak = 0;
    for (let i = 44; i < 44 + SAMPLE_RATE * 2; i += 2) peak = Math.max(peak, Math.abs(buf.readInt16LE(i)));
    assert.ok(peak > 5000, `peak=${peak}`);
  });

  test('206 Range：首尾、中段、开放区间、后缀区间与全量切片逐字节一致', async () => {
    const full = Buffer.from(await (await fetch(`${s.httpUrl}/api/v1/test-audio/tone-a`)).arrayBuffer());
    const cases: Array<[string, number, number]> = [
      ['bytes=0-43', 0, 43],
      ['bytes=1000-1999', 1000, 1999],
      // 精确 Seek：60 秒处。
      [`bytes=${44 + 60 * SAMPLE_RATE * 2}-${44 + 60 * SAMPLE_RATE * 2 + 4095}`, 44 + 60 * SAMPLE_RATE * 2, 44 + 60 * SAMPLE_RATE * 2 + 4095],
      [`bytes=${FULL_SIZE - 100}-`, FULL_SIZE - 100, FULL_SIZE - 1],
      ['bytes=-500', FULL_SIZE - 500, FULL_SIZE - 1],
      [`bytes=${FULL_SIZE - 10}-${FULL_SIZE + 1000}`, FULL_SIZE - 10, FULL_SIZE - 1],
    ];
    for (const [range, start, end] of cases) {
      const r = await fetch(`${s.httpUrl}/api/v1/test-audio/tone-a`, { headers: { Range: range } });
      assert.equal(r.status, 206, range);
      assert.equal(r.headers.get('content-range'), `bytes ${start}-${end}/${FULL_SIZE}`, range);
      assert.equal(Number(r.headers.get('content-length')), end - start + 1, range);
      assert.equal(r.headers.get('accept-ranges'), 'bytes');
      const body = Buffer.from(await r.arrayBuffer());
      assert.ok(body.equals(full.subarray(start, end + 1)), `字节不一致: ${range}`);
    }
  });

  test('416 越界、404 未知曲目、durationSec 参数与 HEAD', async () => {
    const r416 = await fetch(`${s.httpUrl}/api/v1/test-audio/tone-a`, { headers: { Range: `bytes=${FULL_SIZE}-` } });
    assert.equal(r416.status, 416);
    assert.equal(r416.headers.get('content-range'), `bytes */${FULL_SIZE}`);
    assert.equal((await fetch(`${s.httpUrl}/api/v1/test-audio/nope`)).status, 404);
    const short = await fetch(`${s.httpUrl}/api/v1/test-audio/tone-b?durationSec=2`);
    assert.equal(short.status, 200);
    assert.equal((await short.arrayBuffer()).byteLength, wavByteLength(2));
    assert.equal((await fetch(`${s.httpUrl}/api/v1/test-audio/tone-b?durationSec=0`)).status, 400);
    const head = await fetch(`${s.httpUrl}/api/v1/test-audio/tone-a`, { method: 'HEAD' });
    assert.equal(head.status, 200);
    assert.equal(Number(head.headers.get('content-length')), FULL_SIZE);
    assert.equal(head.headers.get('accept-ranges'), 'bytes');
  });

  test('tone-a 与 tone-b 内容不同（可区分）', async () => {
    const range = { Range: `bytes=44-${44 + 8191}` };
    const a = Buffer.from(await (await fetch(`${s.httpUrl}/api/v1/test-audio/tone-a`, { headers: range })).arrayBuffer());
    const b = Buffer.from(await (await fetch(`${s.httpUrl}/api/v1/test-audio/tone-b`, { headers: range })).arrayBuffer());
    assert.equal(a.length, 8192);
    assert.ok(!a.equals(b));
  });

  test('parseRange 边界', () => {
    assert.equal(parseRange(undefined, 100), null);
    assert.equal(parseRange('bytes=0-1,5-6', 100), null, '多段忽略');
    assert.equal(parseRange('items=0-1', 100), null);
    assert.equal(parseRange('bytes=50-10', 100), 'unsatisfiable');
    assert.equal(parseRange('bytes=-0', 100), 'unsatisfiable');
    assert.deepEqual(parseRange('bytes=-1000', 100), { start: 0, end: 99 });
  });
});
