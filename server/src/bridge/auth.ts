import { createHash, timingSafeEqual } from 'node:crypto';
import type { IncomingHttpHeaders } from 'node:http';

export type BridgeAuthResult = 'ok' | 'invalid' | 'rate_limited';

export interface BridgeAuthOptions {
  /** 每个来源 IP 每分钟允许的鉴权失败次数，超出后在窗口内一律拒绝（含正确令牌）。 */
  maxFailuresPerMinute: number;
  now?: () => number;
}

const WINDOW_MS = 60_000;
const MAX_TRACKED_IPS = 10_000;

/**
 * 桥接令牌校验：两侧先做 SHA-256 再 `timingSafeEqual`，比较耗时与令牌内容 / 长度无关。
 * 失败计数按 IP 固定窗口，防止对令牌做在线爆破。令牌为空时桥接整体关闭。
 */
export class BridgeAuth {
  private readonly digest: Buffer | null;
  private readonly failures = new Map<string, { count: number; windowStart: number }>();
  private readonly now: () => number;

  constructor(token: string, private readonly opts: BridgeAuthOptions) {
    this.digest = token.length > 0 ? sha256(token) : null;
    this.now = opts.now ?? Date.now;
  }

  get enabled(): boolean {
    return this.digest !== null;
  }

  check(presented: string | null | undefined, ip: string): BridgeAuthResult {
    if (!this.digest) return 'invalid';
    const t = this.now();
    const entry = this.failures.get(ip);
    if (entry && t - entry.windowStart < WINDOW_MS && entry.count >= this.opts.maxFailuresPerMinute) {
      return 'rate_limited';
    }
    const ok =
      typeof presented === 'string' &&
      presented.length > 0 &&
      presented.length <= 512 &&
      timingSafeEqual(sha256(presented), this.digest);
    if (ok) return 'ok';
    this.recordFailure(ip, t);
    return 'invalid';
  }

  private recordFailure(ip: string, t: number): void {
    const entry = this.failures.get(ip);
    if (!entry || t - entry.windowStart >= WINDOW_MS) {
      this.failures.set(ip, { count: 1, windowStart: t });
    } else {
      entry.count += 1;
    }
    if (this.failures.size > MAX_TRACKED_IPS) {
      const oldest = this.failures.keys().next();
      if (!oldest.done) this.failures.delete(oldest.value);
    }
  }
}

/** 从 `Authorization: Bearer <token>` 取令牌；缺失或格式不符返回 null。 */
export function bearerToken(header: string | string[] | undefined): string | null {
  if (typeof header !== 'string') return null;
  const m = /^Bearer\s+(\S+)\s*$/i.exec(header);
  return m ? m[1]! : null;
}

/** WS 升级请求的来源 IP（`trustProxy` 时取 X-Forwarded-For 最左端，与 Fastify 一致）。 */
export function upgradeIp(headers: IncomingHttpHeaders, remoteAddress: string | undefined, trustProxy: boolean): string {
  if (trustProxy) {
    const xff = headers['x-forwarded-for'];
    const first = (Array.isArray(xff) ? xff[0] : xff)?.split(',')[0]?.trim();
    if (first) return first;
  }
  return remoteAddress ?? 'unknown';
}

function sha256(s: string): Buffer {
  return createHash('sha256').update(s, 'utf8').digest();
}
