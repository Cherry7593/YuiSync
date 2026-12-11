import { randomBytes } from 'node:crypto';

export interface Challenge {
  challengeId: string;
  /** 40 位小写 hex，作为 Mojang joinServer / hasJoined 的 serverId。 */
  serverId: string;
  username: string;
  expiresAtMs: number;
}

/**
 * 一次性认证挑战存储（内存）。consume 后立即销毁，过期即失效，防重放。
 */
export class ChallengeStore {
  private readonly challenges = new Map<string, Challenge>();

  constructor(
    private readonly ttlMs: number,
    private readonly now: () => number = Date.now,
  ) {}

  issue(username: string): Challenge {
    this.sweep();
    const challenge: Challenge = {
      challengeId: `ch_${randomBytes(16).toString('hex')}`,
      serverId: randomBytes(20).toString('hex'),
      username,
      expiresAtMs: this.now() + this.ttlMs,
    };
    this.challenges.set(challenge.challengeId, challenge);
    return challenge;
  }

  /** 取出并销毁挑战；不存在、已用或已过期时返回 null。 */
  consume(challengeId: string): Challenge | null {
    const challenge = this.challenges.get(challengeId);
    if (!challenge) return null;
    this.challenges.delete(challengeId);
    if (challenge.expiresAtMs <= this.now()) return null;
    return challenge;
  }

  get size(): number {
    return this.challenges.size;
  }

  private sweep(): void {
    const t = this.now();
    for (const [id, c] of this.challenges) {
      if (c.expiresAtMs <= t) this.challenges.delete(id);
    }
  }
}
