import type { FastifyInstance } from 'fastify';
import type { RateLimiter } from '../util/rate-limiter.js';
import type { ChallengeStore } from './challenges.js';
import { UpstreamUnavailableError, type IdentityVerifier } from './mojang.js';
import type { SessionStore } from './sessions.js';

import { USERNAME_RE } from '../protocol.js';

export { USERNAME_RE };

export interface AuthRouteDeps {
  challenges: ChallengeStore;
  sessions: SessionStore;
  verifier: IdentityVerifier;
  limiter: RateLimiter;
}

export function registerAuthRoutes(app: FastifyInstance, deps: AuthRouteDeps): void {
  app.post('/api/v1/auth/challenge', async (req, reply) => {
    if (!deps.limiter.tryConsume(`auth:${req.ip}`)) {
      return reply.code(429).send({ error: 'RATE_LIMITED', message: '请求过于频繁' });
    }
    const body = (req.body ?? {}) as { username?: unknown };
    if (typeof body.username !== 'string' || !USERNAME_RE.test(body.username)) {
      return reply.code(400).send({ error: 'INVALID_USERNAME', message: '用户名不合法' });
    }
    const c = deps.challenges.issue(body.username);
    return { challengeId: c.challengeId, serverId: c.serverId, expiresAtMs: c.expiresAtMs };
  });

  app.post('/api/v1/auth/verify', async (req, reply) => {
    if (!deps.limiter.tryConsume(`auth:${req.ip}`)) {
      return reply.code(429).send({ error: 'RATE_LIMITED', message: '请求过于频繁' });
    }
    const body = (req.body ?? {}) as { challengeId?: unknown; username?: unknown };
    if (typeof body.challengeId !== 'string' || typeof body.username !== 'string') {
      return reply.code(400).send({ error: 'INVALID_REQUEST', message: '缺少 challengeId 或 username' });
    }
    // 无论后续成败，挑战都在此处一次性销毁，杜绝重放。
    const challenge = deps.challenges.consume(body.challengeId);
    if (!challenge || challenge.username !== body.username) {
      return reply.code(401).send({ error: 'CHALLENGE_INVALID', message: '挑战不存在、已使用或已过期' });
    }
    let profile;
    try {
      profile = await deps.verifier.hasJoined(challenge.username, challenge.serverId);
    } catch (err) {
      if (err instanceof UpstreamUnavailableError) {
        req.log.warn({ err }, 'Mojang hasJoined 不可用');
        return reply.code(502).send({ error: 'UPSTREAM_UNAVAILABLE', message: '身份校验服务暂不可用' });
      }
      throw err;
    }
    if (!profile) {
      return reply.code(401).send({ error: 'AUTH_REJECTED', message: '身份校验未通过' });
    }
    return deps.sessions.issue(profile);
  });
}
