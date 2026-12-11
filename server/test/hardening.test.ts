import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { connect } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, test } from 'node:test';
import { devLogin, sleep, startServer, TestClient, testTrack } from './helpers.js';

/** 审查发现问题的回归测试。 */
describe('网关与安全加固回归', () => {
  test('畸形 Upgrade 请求返回 400，进程与其他客户端不受影响', async () => {
    const s = await startServer();
    try {
      const port = new URL(s.httpUrl).port;
      const resp = await new Promise<string>((resolve, reject) => {
        const sock = connect(Number(port), '127.0.0.1', () => {
          sock.write(
            'GET http://[bad/ws?v=1 HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' +
              'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n',
          );
        });
        let buf = '';
        sock.on('data', (d) => (buf += d.toString()));
        sock.on('close', () => resolve(buf));
        sock.on('error', reject);
      });
      assert.match(resp, /^HTTP\/1\.1 400/);
      const c = await TestClient.login(s.wsUrl, s.httpUrl, 'StillAlive');
      assert.equal((await c.request('TIME_PING', { t0: Date.now() })).op, 'TIME_PONG');
      await c.close();
    } finally {
      await s.server.close();
    }
  });

  test('禁止内容不能藏进展示文本进入广播', async () => {
    const s = await startServer();
    try {
      const host = await TestClient.login(s.wsUrl, s.httpUrl, 'FHost');
      const guest = await TestClient.login(s.wsUrl, s.httpUrl, 'FGuest');
      const snap = await host.request('ROOM_CREATE', { visibility: 'PUBLIC' });
      await guest.request('ROOM_JOIN', { roomId: snap.d.roomId });
      const titles = [
        'x https://m701.music.126.net/a/b.mp3 hello',
        'htt\u0000p://evil.example/c',
        'go www.example.com',
        'MUSIC_U=deadbeef',
      ];
      for (const title of titles) {
        const err = await guest.request('QUEUE_ADD', { track: { ...testTrack(), title } });
        assert.equal(err.d.code, 'FORBIDDEN_PAYLOAD', title);
      }
      const artistErr = await guest.request('QUEUE_ADD', { track: { ...testTrack(), artists: ['a', 'https://x.y/z'] } });
      assert.equal(artistErr.d.code, 'FORBIDDEN_PAYLOAD');
      const nameErr = await host.request('ROOM_UPDATE_SETTINGS', { name: 'join https://evil.example' });
      assert.equal(nameErr.d.code, 'FORBIDDEN_PAYLOAD');
      // AUTH / TIME_PING 也做整帧扫描。
      const pingErr = await guest.request('TIME_PING', { t0: Date.now(), cookie: 'MUSIC_U=1' });
      assert.equal(pingErr.d.code, 'FORBIDDEN_PAYLOAD');
      await host.expectNone('ROOM_QUEUE_UPDATE', 100);
      await Promise.all([host.close(), guest.close()]);
    } finally {
      await s.server.close();
    }
  });

  test('空 reqId 被拒；AUTH 用同一 reqId 重试会重放 AUTH_OK', async () => {
    const s = await startServer();
    try {
      const { token } = await devLogin(s.httpUrl, 'Retry');
      const c = await TestClient.connect(s.wsUrl);
      const first = await c.request('AUTH', { token }, 'auth-1');
      const again = await c.request('AUTH', { token }, 'auth-1');
      assert.equal(first.op, 'AUTH_OK');
      assert.deepEqual(again, first);
      c.sendRaw({ v: 1, op: 'ROOM_CREATE', reqId: '', ts: 0, d: {} });
      assert.equal((await c.next('ERROR')).d.code, 'BAD_FRAME');
      await c.close();
    } finally {
      await s.server.close();
    }
  });

  test('被新连接顶替的旧连接，其在途帧不会改变房间', async () => {
    const s = await startServer();
    try {
      const { token } = await devLogin(s.httpUrl, 'Swap');
      const old = await TestClient.connect(s.wsUrl);
      await old.request('AUTH', { token });
      const snap = await old.request('ROOM_CREATE', {});
      await old.request('QUEUE_ADD', { track: testTrack() });
      const fresh = await TestClient.connect(s.wsUrl);
      await fresh.request('AUTH', { token });
      // 旧连接在收到 4002 前继续发写操作。
      old.send('PLAYBACK_PAUSE');
      old.send('ROOM_LEAVE');
      await old.waitClose();
      await sleep(100);
      const room = s.server.rooms.getRoom(snap.d.roomId)!;
      assert.equal(room.timeline.status, 'PLAYING');
      assert.equal(room.members.size, 1);
      await fresh.close();
    } finally {
      await s.server.close();
    }
  });

  test('dev-auth 签发的令牌在正式 Mojang 模式下无效（共用数据库）', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'yuisync-'));
    const dbPath = join(dir, 'y.db');
    try {
      const dev = await startServer({ devAuth: true, dbPath });
      const { token } = await devLogin(dev.httpUrl, 'DevOnly');
      await dev.server.close();

      const prod = await startServer({ devAuth: false, dbPath });
      try {
        const c = await TestClient.connect(prod.wsUrl);
        const err = await c.request('AUTH', { token });
        assert.equal(err.d.code, 'AUTH_FAILED');
        assert.equal((await c.waitClose()).code, 4401);
      } finally {
        await prod.server.close();
      }
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  test('已停止且无待播时 Skip 为空操作，不递增 stateVersion', async () => {
    const s = await startServer();
    try {
      const c = await TestClient.login(s.wsUrl, s.httpUrl, 'Skipper');
      const snap = await c.request('ROOM_CREATE', {});
      const ack = await c.request('PLAYBACK_SKIP', { expectedStateVersion: 0 });
      assert.equal(ack.op, 'ACK');
      assert.equal(ack.d.stateVersion, 0);
      assert.equal(s.server.rooms.getRoom(snap.d.roomId)!.timeline.stateVersion, 0);
      await c.expectNone('ROOM_TIMELINE_UPDATE', 100);
      await c.close();
    } finally {
      await s.server.close();
    }
  });

  test('测试音频：HEAD 忽略 Range、Range 单位大小写不敏感、原型属性名返回 404', async () => {
    const s = await startServer();
    try {
      const url = `${s.httpUrl}/api/v1/test-audio/tone-a`;
      const head = await fetch(url, { method: 'HEAD', headers: { Range: 'bytes=0-9' } });
      assert.equal(head.status, 200);
      assert.equal(Number(head.headers.get('content-length')), 44 + 22_050 * 2 * 120);
      const upper = await fetch(url, { headers: { Range: 'Bytes=0-9' } });
      assert.equal(upper.status, 206);
      assert.equal((await upper.arrayBuffer()).byteLength, 10);
      for (const id of ['constructor', 'toString', '__proto__']) {
        assert.equal((await fetch(`${s.httpUrl}/api/v1/test-audio/${id}`)).status, 404, id);
      }
    } finally {
      await s.server.close();
    }
  });
});
