import { createHash } from 'node:crypto';

export interface VerifiedProfile {
  /** 无连字符 32 位小写 UUID。 */
  uuid: string;
  username: string;
}

export interface IdentityVerifier {
  /**
   * 校验玩家已用 serverId 调用过 joinServer。
   * 返回 null 表示 Mojang 明确拒绝（未 join / 伪造）；上游不可用时抛 UpstreamUnavailableError。
   */
  hasJoined(username: string, serverId: string): Promise<VerifiedProfile | null>;
}

export class UpstreamUnavailableError extends Error {
  constructor(message: string, options?: { cause?: unknown }) {
    super(message, options);
    this.name = 'UpstreamUnavailableError';
  }
}

export type FetchLike = (input: string, init?: { signal?: AbortSignal }) => Promise<{
  status: number;
  text(): Promise<string>;
}>;

export interface MojangVerifierOptions {
  sessionUrl: string;
  timeoutMs: number;
  retries: number;
  /** 单元测试可注入 mock；默认使用全局 fetch（代理见 .env.example 的 NODE_USE_ENV_PROXY）。 */
  fetchImpl?: FetchLike;
  retryDelayMs?: number;
}

const UUID_RE = /^[0-9a-f]{32}$/;

/**
 * 调用 Mojang Session Server hasJoined。
 * 200 + JSON → 通过；204/其余 4xx → 拒绝；网络错误/超时/5xx/429 → 重试，用尽后抛 UpstreamUnavailableError。
 */
export function createMojangVerifier(options: MojangVerifierOptions): IdentityVerifier {
  const fetchImpl: FetchLike = options.fetchImpl ?? ((input, init) => fetch(input, init));
  const retryDelayMs = options.retryDelayMs ?? 200;

  return {
    async hasJoined(username, serverId) {
      const url = new URL(options.sessionUrl);
      url.searchParams.set('username', username);
      url.searchParams.set('serverId', serverId);

      let lastError: unknown;
      for (let attempt = 0; attempt <= options.retries; attempt++) {
        if (attempt > 0) await sleep(retryDelayMs * attempt);
        try {
          const res = await fetchImpl(url.toString(), { signal: AbortSignal.timeout(options.timeoutMs) });
          if (res.status === 200) {
            const body = JSON.parse(await res.text()) as { id?: unknown; name?: unknown };
            const id = typeof body.id === 'string' ? body.id.replace(/-/g, '').toLowerCase() : '';
            const name = typeof body.name === 'string' ? body.name : '';
            if (!UUID_RE.test(id) || name.toLowerCase() !== username.toLowerCase()) {
              return null;
            }
            return { uuid: id, username: name };
          }
          if (res.status === 429 || res.status >= 500) {
            lastError = new Error(`Mojang 返回 HTTP ${res.status}`);
            continue;
          }
          // 204 No Content 或其他 4xx：明确未通过。
          return null;
        } catch (err) {
          lastError = err;
        }
      }
      throw new UpstreamUnavailableError('Mojang Session Server 不可用', { cause: lastError });
    },
  };
}

/**
 * 开发模式身份：与 Minecraft 离线模式一致的 UUID v3（"OfflinePlayer:<name>" 的 MD5），确定性可复现。
 */
export function devUuid(username: string): string {
  const hash = createHash('md5').update(`OfflinePlayer:${username}`, 'utf8').digest();
  hash[6] = (hash[6]! & 0x0f) | 0x30;
  hash[8] = (hash[8]! & 0x3f) | 0x80;
  return hash.toString('hex');
}

export function createDevVerifier(): IdentityVerifier {
  return {
    async hasJoined(username) {
      return { uuid: devUuid(username), username };
    },
  };
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}
