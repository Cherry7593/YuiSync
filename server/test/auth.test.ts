import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';
import { RateLimiter } from '../src/util/rate-limiter.js';
import { ChallengeStore } from '../src/auth/challenges.js';
import { createMojangVerifier, devUuid, UpstreamUnavailableError, type FetchLike } from '../src/auth/mojang.js';
import { FakeMojang, postJson, startServer, TestClient, type Started } from './helpers.js';

const STEVE_UUID = '8667ba71b85a4004af54457a9734eed7';

describe('Mojang hasJoined 认证（真实 HTTP，本地伪 Mojang）', () => {
  const mojang = new FakeMojang();
  let s: Started;

  before(async () => {
    await mojang.start();
    s = await startServer({
      devAuth: false,
      mojang: { sessionUrl: mojang.url, timeoutMs: 1000, retries: 2 },
    });
  });
  after(async () => {
    await s.server.close();
    await mojang.stop();
  });

  test('challenge 返回 40 位 hex serverId、60 秒有效', async () => {
    const t = Date.now();
    const r = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Steve' });
    assert.equal(r.status, 200);
    assert.match(r.json.serverId, /^[0-9a-f]{40}$/);
    assert.match(r.json.challengeId, /^ch_[0-9a-f]{32}$/);
    assert.ok(r.json.expiresAtMs - t >= 59_000 && r.json.expiresAtMs - t <= 61_000);
  });

  test('非法用户名被拒绝', async () => {
    const r = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'bad name!' });
    assert.equal(r.status, 400);
  });

  test('joinServer 后 verify 成功签发令牌，令牌可用于 WS AUTH；同一挑战重放被拒', async () => {
    const ch = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Steve' });
    mojang.join('Steve', STEVE_UUID, ch.json.serverId);
    const v = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Steve' });
    assert.equal(v.status, 200);
    assert.match(v.json.token, /^ys_/);
    assert.deepEqual(v.json.user, { uuid: STEVE_UUID, username: 'Steve' });
    assert.ok(mojang.requests.some((u) => u.includes(`serverId=${ch.json.serverId}`) && u.includes('username=Steve')));

    const replay = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Steve' });
    assert.equal(replay.status, 401);
    assert.equal(replay.json.error, 'CHALLENGE_INVALID');

    const c = await TestClient.connect(s.wsUrl);
    const ok = await c.request('AUTH', { token: v.json.token });
    assert.equal(ok.op, 'AUTH_OK');
    assert.equal(ok.d.user.uuid, STEVE_UUID);
    assert.equal(typeof ok.d.serverTimeMs, 'number');
    await c.close();
  });

  test('伪造：未用该 serverId joinServer（或用了别的 serverId）被拒', async () => {
    const ch = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Steve' });
    mojang.join('Steve', STEVE_UUID, 'f'.repeat(40)); // 用了别的 serverId
    const v = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Steve' });
    assert.equal(v.status, 401);
    assert.equal(v.json.error, 'AUTH_REJECTED');
  });

  test('冒用他人用户名（挑战绑定用户名不一致）被拒', async () => {
    const ch = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Steve' });
    mojang.join('Steve', STEVE_UUID, ch.json.serverId);
    const v = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Alex' });
    assert.equal(v.status, 401);
  });

  test('Mojang 临时 503 时自动重试并成功', async () => {
    const ch = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Steve' });
    mojang.join('Steve', STEVE_UUID, ch.json.serverId);
    mojang.failNext = 2;
    const v = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Steve' });
    assert.equal(v.status, 200);
    assert.equal(mojang.failNext, 0);
  });

  test('Mojang 持续不可用返回 502', async () => {
    const ch = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Steve' });
    mojang.join('Steve', STEVE_UUID, ch.json.serverId);
    mojang.failNext = 10;
    const v = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Steve' });
    mojang.failNext = 0;
    assert.equal(v.status, 502);
    assert.equal(v.json.error, 'UPSTREAM_UNAVAILABLE');
  });

  test('无效令牌 WS AUTH 被拒并以 4401 关闭', async () => {
    const c = await TestClient.connect(s.wsUrl);
    const err = await c.request('AUTH', { token: 'ys_forged' });
    assert.equal(err.op, 'ERROR');
    assert.equal(err.d.code, 'AUTH_FAILED');
    assert.equal((await c.waitClose()).code, 4401);
  });

  test('healthz 正常且报告 devAuth=false', async () => {
    const r = await fetch(`${s.httpUrl}/healthz`);
    assert.equal(r.status, 200);
    const j = (await r.json()) as { status: string; devAuth: boolean };
    assert.equal(j.status, 'ok');
    assert.equal(j.devAuth, false);
  });
});

describe('MojangVerifier 单元（注入 mock fetcher）', () => {
  test('请求参数正确，200 通过、204 拒绝、超时重试后抛 UpstreamUnavailableError', async () => {
    const calls: string[] = [];
    let mode: 'ok' | 'nocontent' | 'hang' = 'ok';
    const fetchImpl: FetchLike = async (url, init) => {
      calls.push(url);
      if (mode === 'hang') {
        return new Promise((_, reject) => init?.signal?.addEventListener('abort', () => reject(new Error('aborted'))));
      }
      if (mode === 'nocontent') return { status: 204, text: async () => '' };
      return { status: 200, text: async () => JSON.stringify({ id: STEVE_UUID, name: 'Steve' }) };
    };
    const v = createMojangVerifier({
      sessionUrl: 'https://sessionserver.mojang.com/session/minecraft/hasJoined',
      timeoutMs: 100,
      retries: 1,
      retryDelayMs: 10,
      fetchImpl,
    });
    assert.deepEqual(await v.hasJoined('Steve', 'abc123'), { uuid: STEVE_UUID, username: 'Steve' });
    const u = new URL(calls[0]!);
    assert.equal(u.origin + u.pathname, 'https://sessionserver.mojang.com/session/minecraft/hasJoined');
    assert.equal(u.searchParams.get('username'), 'Steve');
    assert.equal(u.searchParams.get('serverId'), 'abc123');

    mode = 'nocontent';
    assert.equal(await v.hasJoined('Steve', 'abc123'), null);

    mode = 'hang';
    calls.length = 0;
    await assert.rejects(v.hasJoined('Steve', 'abc123'), UpstreamUnavailableError);
    assert.equal(calls.length, 2, '超时后应重试 1 次');
  });

  test('Mojang 返回的名字与请求不一致时拒绝', async () => {
    const v = createMojangVerifier({
      sessionUrl: 'https://example.invalid/hasJoined',
      timeoutMs: 100,
      retries: 0,
      fetchImpl: async () => ({ status: 200, text: async () => JSON.stringify({ id: STEVE_UUID, name: 'Other' }) }),
    });
    assert.equal(await v.hasJoined('Steve', 'x'), null);
  });
});

describe('ChallengeStore', () => {
  test('只清理过期前缀，保留未到期的挑战', () => {
    let now = 0;
    const store = new ChallengeStore(100, () => now);
    store.issue('First');
    now = 1;
    const second = store.issue('Second');
    now = 100;
    store.issue('Third');
    assert.equal(store.size, 2);
    assert.equal(store.consume(second.challengeId), second);
  });

  test('过期挑战失效、一次性消费', () => {
    let now = 1_000_000;
    const store = new ChallengeStore(60_000, () => now);
    const a = store.issue('Steve');
    const b = store.issue('Steve');
    assert.notEqual(a.serverId, b.serverId);
    assert.ok(store.consume(a.challengeId));
    assert.equal(store.consume(a.challengeId), null, '重放被拒');
    now += 60_000;
    assert.equal(store.consume(b.challengeId), null, '过期被拒');
  });
});

describe('dev-auth 模式', () => {
  let s: Started;
  before(async () => {
    s = await startServer({ devAuth: true });
  });
  after(async () => s.server.close());

  test('跳过 Mojang，按用户名生成确定性离线 UUID', async () => {
    // Minecraft 离线 UUID：OfflinePlayer:Notch → b50ad385-829d-3141-a216-7e7d7539ba7f
    assert.equal(devUuid('Notch'), 'b50ad385829d3141a2167e7d7539ba7f');
    const ch = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Notch' });
    const v = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Notch' });
    assert.equal(v.status, 200);
    assert.equal(v.json.user.uuid, 'b50ad385829d3141a2167e7d7539ba7f');
    const replay = await postJson(`${s.httpUrl}/api/v1/auth/verify`, { challengeId: ch.json.challengeId, username: 'Notch' });
    assert.equal(replay.status, 401, 'dev 模式同样禁止挑战重放');
    const h = (await (await fetch(`${s.httpUrl}/healthz`)).json()) as { devAuth: boolean };
    assert.equal(h.devAuth, true);
  });
});

describe('基础限流', () => {
  test('越过清理窗口时不重置活跃桶，保留按时间补充的部分额度', () => {
    let now = 0;
    const limiter = new RateLimiter(2, 100, () => now);
    for (let i = 0; i < 10_001; i++) assert.ok(limiter.tryConsume(String(i)));
    now = 80;
    assert.ok(limiter.tryConsume('active'));
    assert.ok(limiter.tryConsume('active'));
    now = 100;
    assert.equal(limiter.tryConsume('active'), false);
    assert.ok(limiter.tryConsume('0'));
    assert.ok(limiter.tryConsume('0'));
    assert.equal(limiter.tryConsume('0'), false);
    now = 130;
    assert.ok(limiter.tryConsume('active'));
    assert.equal(limiter.tryConsume('active'), false);
  });

  test('认证按 IP 限流、点歌按用户限流', async () => {
    const s = await startServer({ rateLimit: { authPerMinute: 4, roomCreatePerMinute: 10, queueAddPerMinute: 2, friendRequestPerMinute: 10, inviteSendPerMinute: 10 } });
    try {
      const c = await TestClient.login(s.wsUrl, s.httpUrl, 'Limited'); // 消耗 2 次
      await c.request('ROOM_CREATE', {});
      await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Limited' });
      await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Limited' });
      const limited = await postJson(`${s.httpUrl}/api/v1/auth/challenge`, { username: 'Limited' });
      assert.equal(limited.status, 429);

      const track = { source: 'test', trackId: 'tone-a', title: 't', artists: [], durationMs: 120_000 };
      assert.equal((await c.request('QUEUE_ADD', { track })).op, 'ACK');
      assert.equal((await c.request('QUEUE_ADD', { track })).op, 'ACK');
      const err = await c.request('QUEUE_ADD', { track });
      assert.equal(err.d.code, 'RATE_LIMITED');
      await c.close();
    } finally {
      await s.server.close();
    }
  });
});
