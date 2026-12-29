import assert from 'node:assert/strict';
import { after, before, describe, test } from 'node:test';
import { WebSocket } from 'ws';
import { devLogin, sleep, startServer, TestClient, type Started } from './helpers.js';

describe('WebSocket 信封与 NTP 对时', () => {
  let s: Started;
  before(async () => {
    s = await startServer();
  });
  after(async () => s.server.close());

  test('非 v=1 的连接被拒绝升级', async () => {
    const ws = new WebSocket(s.wsUrl.replace('v=1', 'v=2'));
    const err = await new Promise<Error>((resolve) => ws.once('error', resolve));
    assert.match(err.message, /400/);
  });

  test('未 AUTH 发送其他操作被拒并关闭', async () => {
    const c = await TestClient.connect(s.wsUrl);
    const err = await c.request('TIME_PING', { t0: Date.now() });
    assert.equal(err.op, 'ERROR');
    assert.equal(err.d.code, 'NOT_AUTHENTICATED');
    assert.equal((await c.waitClose()).code, 4401);
  });

  test('非法帧返回 BAD_FRAME / UNSUPPORTED_VERSION 且连接保持', async () => {
    const c = await TestClient.login(s.wsUrl, s.httpUrl, 'Frame');
    c.sendRaw('not json');
    assert.equal((await c.next('ERROR')).d.code, 'BAD_FRAME');
    c.sendRaw({ v: 2, op: 'TIME_PING', ts: 0, d: { t0: 1 } });
    assert.equal((await c.next('ERROR')).d.code, 'UNSUPPORTED_VERSION');
    const unknown = await c.request('NOPE', {});
    assert.equal(unknown.d.code, 'UNKNOWN_OP');
    await c.close();
  });

  test('二进制帧拒绝策略按通道隔离，玩家仍能在期限内认证', async (t) => {
    const local = await startServer({ bridgeToken: 'loopback-test' });
    t.after(() => local.server.close());
    const player = await TestClient.connect(local.wsUrl);
    const bridge = await TestClient.connect(local.wsUrl.replace('/ws?', '/bridge/ws?'));
    for (const client of [player, bridge]) {
      client.ws.send(Buffer.from('{}'));
      assert.equal((await client.next('ERROR')).d.code, 'BAD_FRAME');
    }
    assert.equal((await bridge.waitClose()).code, 4401);
    const { token } = await devLogin(local.httpUrl, 'Binary');
    assert.equal((await player.request('AUTH', { token })).op, 'AUTH_OK');
    assert.equal(local.server.gateway.connectionCount, 1);
    await player.close();
  });

  test('对端不完成关闭握手时，玩家和桥接连接均由心跳回收', async (t) => {
    const local = await startServer({ bridgeToken: 'loopback-test', heartbeatIntervalMs: 50 });
    t.after(() => local.server.close());
    for (const url of [local.wsUrl, local.wsUrl.replace('/ws?', '/bridge/ws?')]) {
      const c = await TestClient.connect(url);
      t.after(() => c.ws.terminate());
      c.ws.pause(); // 暂停读端，故意不回应服务端的关闭帧。
      c.send('TIME_PING', { t0: 1 }); // 两个网关都要求先鉴权，主动发起关闭。
    }
    const counts = () => [local.server.gateway.connectionCount, local.server.bridge.connectionCount];
    const deadline = Date.now() + 1500;
    while (counts().some(Boolean) && Date.now() < deadline) await sleep(20);
    assert.deepEqual(counts(), [0, 0]);
  });

  test('AUTH_OK 携带 serverTimeMs，TIME_PING/TIME_PONG 往返满足 NTP 公式', async () => {
    const before = Date.now();
    const c = await TestClient.login(s.wsUrl, s.httpUrl, 'Clock');
    const samples: Array<{ rtt: number; offset: number }> = [];
    for (let i = 0; i < 3; i++) {
      const t0 = Date.now();
      const pong = await c.request('TIME_PING', { t0 });
      const t3 = Date.now();
      assert.equal(pong.op, 'TIME_PONG');
      const { t1, t2 } = pong.d;
      assert.equal(pong.d.t0, t0, 't0 原样回显');
      assert.ok(t1 >= before && t2 >= t1, 't1 <= t2');
      const rtt = t3 - t0 - (t2 - t1);
      const offset = (t1 - t0 + (t2 - t3)) / 2;
      samples.push({ rtt, offset });
    }
    // 同机测试：RTT 非负，偏移应接近 0。
    for (const { rtt, offset } of samples) {
      assert.ok(rtt >= 0 && rtt < 200, `rtt=${rtt}`);
      assert.ok(Math.abs(offset) < 50, `offset=${offset}`);
    }
    const bad = await c.request('TIME_PING', {});
    assert.equal(bad.d.code, 'INVALID_PAYLOAD');
    await c.close();
  });

  test('同一用户新连接顶替旧连接（旧连接以 4002 关闭）', async () => {
    const a = await TestClient.login(s.wsUrl, s.httpUrl, 'Dup');
    const b = await TestClient.login(s.wsUrl, s.httpUrl, 'Dup');
    assert.equal((await a.waitClose()).code, 4002);
    const pong = await b.request('TIME_PING', { t0: Date.now() });
    assert.equal(pong.op, 'TIME_PONG');
    await b.close();
  });
});
