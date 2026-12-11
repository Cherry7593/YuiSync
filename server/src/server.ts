import Fastify, { type FastifyInstance } from 'fastify';
import type { DatabaseSync } from 'node:sqlite';
import { ChallengeStore } from './auth/challenges.js';
import { createDevVerifier, createMojangVerifier, type FetchLike, type IdentityVerifier } from './auth/mojang.js';
import { registerAuthRoutes } from './auth/routes.js';
import { SessionStore } from './auth/sessions.js';
import { BridgeAuth } from './bridge/auth.js';
import { BRIDGE_WS_PATH, BridgeGateway } from './bridge/gateway.js';
import { registerBridgeRoutes } from './bridge/routes.js';
import type { ServerConfig } from './config.js';
import { openDatabase } from './db.js';
import { PROTOCOL_VERSION } from './protocol.js';
import { loadIdlePlaylist, type IdlePlaylist } from './room/idle-playlist.js';
import { RoomManager, type OfficialChannelOptions } from './room/room-manager.js';
import { InviteStore } from './social/invites.js';
import { SocialService } from './social/service.js';
import { SocialStore } from './social/store.js';
import { registerTestAudioRoutes } from './test-audio/routes.js';
import { RateLimiter } from './util/rate-limiter.js';
import { WsGateway } from './ws/gateway.js';

export interface ServerDeps {
  /** 直接替换身份校验器（优先级最高）。 */
  verifier?: IdentityVerifier;
  /** 仅替换 Mojang 请求的 fetch 实现（单元测试注入 mock）。 */
  fetchImpl?: FetchLike;
  /** 关闭 Fastify 日志（测试用）。 */
  logger?: boolean;
  /** 直接注入兜底歌单（优先于 channel.idlePlaylistPath；测试用）。 */
  idlePlaylist?: IdlePlaylist | null;
}

export interface YuiSyncServer {
  app: FastifyInstance;
  rooms: RoomManager;
  social: SocialService;
  gateway: WsGateway;
  /** MC 服务端插件桥接（`/bridge/ws`）。 */
  bridge: BridgeGateway;
  db: DatabaseSync;
  /** 监听并返回实际地址（port=0 时随机端口）。 */
  listen(): Promise<{ httpUrl: string; wsUrl: string; port: number }>;
  close(): Promise<void>;
}

function isLoopback(host: string): boolean {
  return host === '127.0.0.1' || host === '::1' || host === 'localhost';
}

export async function buildServer(config: ServerConfig, deps: ServerDeps = {}): Promise<YuiSyncServer> {
  const app = Fastify({
    logger: deps.logger === false ? false : { level: config.logLevel },
    bodyLimit: 16 * 1024,
    // 仅在反向代理之后部署时开启，否则客户端可伪造 X-Forwarded-For 绕过按 IP 限流。
    trustProxy: config.trustProxy,
  });

  const db = openDatabase(config.dbPath);
  const sessions = new SessionStore(db, config.devAuth ? 'dev' : 'mojang', config.tokenTtlMs);
  const challenges = new ChallengeStore(config.challengeTtlMs);
  const verifier =
    deps.verifier ??
    (config.devAuth
      ? createDevVerifier()
      : createMojangVerifier({
          sessionUrl: config.mojang.sessionUrl,
          timeoutMs: config.mojang.timeoutMs,
          retries: config.mojang.retries,
          ...(deps.fetchImpl ? { fetchImpl: deps.fetchImpl } : {}),
        }));
  if (config.devAuth && !deps.verifier) {
    app.log.warn('YUISYNC_DEV_AUTH=true：已跳过 Mojang 校验，仅限本地开发联调，切勿用于公网！');
    if (!isLoopback(config.host)) {
      app.log.warn({ host: config.host }, 'dev-auth 正监听非回环地址：同网段任何人都可冒充任意玩家');
    }
  }

  const gateway = new WsGateway({
    sessions,
    authTimeoutMs: config.authTimeoutMs,
    heartbeatIntervalMs: config.heartbeatIntervalMs,
    roomCreateLimiter: new RateLimiter(config.rateLimit.roomCreatePerMinute, 60_000),
    queueAddLimiter: new RateLimiter(config.rateLimit.queueAddPerMinute, 60_000),
    onInternalError: (err, op) => app.log.error({ err, op }, 'WS 操作内部错误'),
  });
  let channel: OfficialChannelOptions | undefined;
  if (config.channel.enabled) {
    const ch = config.channel;
    let idlePlaylist: IdlePlaylist | null = null;
    if (deps.idlePlaylist !== undefined) {
      idlePlaylist = deps.idlePlaylist;
    } else if (ch.idlePlaylistPath) {
      idlePlaylist = loadIdlePlaylist(ch.idlePlaylistPath, {
        log: app.log,
        ...(ch.idleShuffle !== undefined ? { shuffleOverride: ch.idleShuffle } : {}),
      });
    } else {
      app.log.info('未配置 YUISYNC_CHANNEL_IDLE_PLAYLIST_PATH，官方频道不启用兜底歌单');
    }
    channel = {
      roomId: ch.roomId,
      roomCode: ch.roomCode,
      name: ch.name,
      maxMembers: ch.maxMembers,
      maxQueuePerMember: ch.maxQueuePerMember,
      idleRequesterName: ch.idleRequesterName,
      adminUuids: ch.adminUuids,
      idlePlaylist,
    };
    app.log.info(
      { roomId: ch.roomId, roomCode: ch.roomCode, admins: ch.adminUuids.length, idle: idlePlaylist?.size ?? 0 },
      '官方频道已启用',
    );
  }
  const rooms = new RoomManager(
    {
      reconnectGraceMs: config.reconnectGraceMs,
      emptyRoomGraceMs: config.emptyRoomGraceMs,
      maxRoomMembers: config.maxRoomMembers,
      maxQueueLength: config.maxQueueLength,
      blockedWords: config.blockedWords,
      onHookError: (err, hook) => app.log.error({ err, hook }, '房间钩子执行失败'),
      publicMaxQueuePerMember: config.publicMaxQueuePerMember,
      voteSkipRatio: config.voteSkipRatio,
      voteSkipWindowMs: config.voteSkipWindowMs,
      ...(channel ? { channel } : {}),
    },
    gateway.sendTo,
  );
  const social = new SocialService({
    store: new SocialStore(db),
    invites: new InviteStore(config.inviteTtlMs),
    rooms,
    send: gateway.sendTo,
    isOnline: gateway.isOnline,
    friendRequestLimiter: new RateLimiter(config.rateLimit.friendRequestPerMinute, 60_000),
    inviteLimiter: new RateLimiter(config.rateLimit.inviteSendPerMinute, 60_000),
  });
  rooms.setHooks(social);
  gateway.bindRooms(rooms);
  gateway.bindSocial(social);

  // MC 服务端插件桥接：令牌为空时 HTTP 回 503、WS 拒绝升级。
  const bridgeAuth = new BridgeAuth(config.bridgeToken, { maxFailuresPerMinute: config.rateLimit.authPerMinute });
  const bridge = new BridgeGateway({
    auth: bridgeAuth,
    rooms,
    authTimeoutMs: config.authTimeoutMs,
    heartbeatIntervalMs: config.heartbeatIntervalMs,
    trustProxy: config.trustProxy,
    onInternalError: (err, op) => app.log.error({ err, op }, '桥接连接内部错误'),
  });
  if (bridgeAuth.enabled) rooms.setObserver(bridge);
  if (!bridgeAuth.enabled) {
    app.log.info('未配置 YUISYNC_BRIDGE_TOKEN，MC 插件桥接接口保持关闭');
  } else if (config.bridgeToken.length < 24) {
    app.log.warn('YUISYNC_BRIDGE_TOKEN 过短，建议使用至少 32 位随机字符');
  }
  gateway.attach(app.server, new Map([[BRIDGE_WS_PATH, bridge.handleUpgrade]]));

  app.get('/healthz', async () => ({
    status: 'ok',
    protocolVersion: PROTOCOL_VERSION,
    devAuth: config.devAuth,
    serverTimeMs: Date.now(),
    rooms: rooms.roomCount,
    connections: gateway.connectionCount,
  }));

  registerAuthRoutes(app, {
    challenges,
    sessions,
    verifier,
    limiter: new RateLimiter(config.rateLimit.authPerMinute, 60_000),
  });

  app.get('/api/v1/rooms/public', async () => ({ rooms: rooms.listPublic() }));

  // 大厅首屏聚合（需 Bearer 令牌）：与 WS LOBBY_SNAPSHOT 同结构。
  app.get('/api/v1/lobby', async (req, reply) => {
    const auth = req.headers.authorization ?? '';
    const user = auth.startsWith('Bearer ') ? sessions.verify(auth.slice(7).trim()) : null;
    if (!user) return reply.code(401).send({ error: 'UNAUTHORIZED', message: '需要有效令牌' });
    return social.lobby(user.uuid);
  });

  registerBridgeRoutes(app, { auth: bridgeAuth, rooms });

  registerTestAudioRoutes(app);

  let closed = false;
  return {
    app,
    rooms,
    social,
    gateway,
    bridge,
    db,
    async listen() {
      await app.listen({ host: config.host, port: config.port });
      const addr = app.server.address();
      const port = typeof addr === 'object' && addr ? addr.port : config.port;
      const host = config.host === '0.0.0.0' || config.host === '::' ? '127.0.0.1' : config.host;
      return { httpUrl: `http://${host}:${port}`, wsUrl: `ws://${host}:${port}/ws?v=${PROTOCOL_VERSION}`, port };
    },
    async close() {
      if (closed) return;
      closed = true;
      bridge.close();
      gateway.close();
      rooms.close();
      await app.close();
      db.close();
    },
  };
}
