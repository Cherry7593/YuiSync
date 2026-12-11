import type { FastifyInstance } from 'fastify';
import { DEFAULT_DURATION_SEC, SAMPLE_RATE, TONES, wavByteLength, wavRangeStream } from './wav.js';

const MAX_DURATION_SEC = 600;

export type ByteRange = { start: number; end: number };

/**
 * 解析单段 `Range: bytes=...`。
 * 返回 null 表示忽略 Range（返回 200 全量，如多段或非 bytes 单位）；'unsatisfiable' 表示应返回 416。
 */
export function parseRange(header: string | undefined, size: number): ByteRange | null | 'unsatisfiable' {
  if (!header) return null;
  // 单位名按 RFC 9110 不区分大小写。
  const m = /^bytes=(\d*)-(\d*)$/i.exec(header.trim());
  if (!m) return null;
  const [, rawStart = '', rawEnd = ''] = m;
  if (rawStart === '' && rawEnd === '') return null;
  if (rawStart === '') {
    const suffix = Number(rawEnd);
    if (suffix === 0) return 'unsatisfiable';
    return { start: Math.max(0, size - suffix), end: size - 1 };
  }
  const start = Number(rawStart);
  const end = rawEnd === '' ? size - 1 : Math.min(Number(rawEnd), size - 1);
  if (start >= size || start > end) return 'unsatisfiable';
  return { start, end };
}

/**
 * 可控测试音频源：仅用于阶段三客户端流式起播、精确 Seek 与双端同步误差验证。
 * 内容完全由程序合成，不涉及任何第三方版权音频。
 */
export function registerTestAudioRoutes(app: FastifyInstance): void {
  app.get('/api/v1/test-audio', async () => ({
    tracks: Object.values(TONES).map((t) => ({
      source: 'test',
      trackId: t.trackId,
      title: t.title,
      artists: ['YuiSync'],
      durationMs: DEFAULT_DURATION_SEC * 1000,
    })),
    format: { container: 'wav', codec: 'pcm_s16le', sampleRate: SAMPLE_RATE, channels: 1 },
  }));

  // 显式声明 GET + HEAD：HEAD 只返回头部、不构造音频流、忽略 Range。
  app.route<{ Params: { trackId: string }; Querystring: { durationSec?: string } }>({
    method: ['GET', 'HEAD'],
    url: '/api/v1/test-audio/:trackId',
    handler: async (req, reply) => {
      const spec = Object.hasOwn(TONES, req.params.trackId) ? TONES[req.params.trackId] : undefined;
      if (!spec) return reply.code(404).send({ error: 'NOT_FOUND', message: '未知测试曲目' });

      let durationSec = DEFAULT_DURATION_SEC;
      if (req.query.durationSec !== undefined) {
        const n = Number(req.query.durationSec);
        if (!Number.isInteger(n) || n < 1 || n > MAX_DURATION_SEC) {
          return reply.code(400).send({ error: 'INVALID_DURATION', message: `durationSec 需为 1-${MAX_DURATION_SEC} 的整数` });
        }
        durationSec = n;
      }

      const size = wavByteLength(durationSec);
      const etag = `"${spec.trackId}-${durationSec}-v1"`;
      reply
        .header('Accept-Ranges', 'bytes')
        .header('Content-Type', 'audio/wav')
        .header('Cache-Control', 'public, max-age=86400')
        .header('ETag', etag)
        .header('X-YuiSync-Duration-Ms', String(durationSec * 1000));

      if (req.method === 'HEAD') {
        return reply.code(200).header('Content-Length', String(size)).send();
      }

      // If-Range 与 ETag 不匹配时按 RFC 9110 忽略 Range。
      const ifRange = req.headers['if-range'];
      const rangeHeader = ifRange && ifRange !== etag ? undefined : req.headers.range;
      const range = parseRange(rangeHeader, size);

      if (range === 'unsatisfiable') {
        return reply.code(416).header('Content-Range', `bytes */${size}`).send();
      }
      if (range === null) {
        reply.code(200).header('Content-Length', String(size));
        return reply.send(wavRangeStream(spec, durationSec, 0, size - 1));
      }
      reply
        .code(206)
        .header('Content-Range', `bytes ${range.start}-${range.end}/${size}`)
        .header('Content-Length', String(range.end - range.start + 1));
      return reply.send(wavRangeStream(spec, durationSec, range.start, range.end));
    },
  });
}
