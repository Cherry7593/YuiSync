/**
 * 简单令牌桶限流（按 key 独立计数），内存实现，单进程足够。
 */
export class RateLimiter {
  private readonly buckets = new Map<string, { tokens: number; updatedAt: number }>();
  private readonly refillPerMs: number;
  private nextPrune = 0;

  constructor(
    private readonly capacity: number,
    private readonly windowMs = 60_000,
    private readonly now: () => number = Date.now,
  ) {
    this.refillPerMs = capacity / windowMs;
  }

  /** 尝试消耗一个令牌；返回 false 表示被限流。 */
  tryConsume(key: string): boolean {
    const t = this.now();
    // 每个窗口最多扫描一次；不能因 key 过多就逐请求遍历，或驱逐尚未回满的桶。
    if (t >= this.nextPrune) {
      this.prune(t);
      this.nextPrune = t + this.windowMs;
    }
    let bucket = this.buckets.get(key);
    if (!bucket) {
      bucket = { tokens: this.capacity, updatedAt: t };
      this.buckets.set(key, bucket);
    } else {
      bucket.tokens = Math.min(this.capacity, bucket.tokens + (t - bucket.updatedAt) * this.refillPerMs);
      bucket.updatedAt = t;
    }
    if (bucket.tokens < 1) return false;
    bucket.tokens -= 1;
    return true;
  }

  private prune(t: number): void {
    for (const [key, bucket] of this.buckets) {
      if (bucket.tokens + (t - bucket.updatedAt) * this.refillPerMs >= this.capacity) {
        this.buckets.delete(key);
      }
    }
  }
}
