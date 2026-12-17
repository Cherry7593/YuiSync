import type { FastifyInstance, FastifyReply, FastifyRequest } from 'fastify';
import { findForbiddenContent, isObject, ProtocolError } from '../protocol.js';
import { IdleError, type IdleService } from '../room/idle-service.js';
import type { OfficialControlAction, RoomManager } from '../room/room-manager.js';
import { bearerToken, type BridgeAuth } from './auth.js';
import { bridgeStatus, roomView, trackView } from './views.js';

export interface BridgeRouteDeps {
  auth: BridgeAuth;
  rooms: RoomManager;
  idle: IdleService | undefined;
}

const ACTIONS: readonly OfficialControlAction[] = ['skip', 'pause', 'resume'];

/**
 * `/api/v1/bridge/*`：MC 服务端插件用的 HTTP 接口，需 `Authorization: Bearer <YUISYNC_BRIDGE_TOKEN>`。
 * 未配置令牌时一律 503；令牌错误 401；同一 IP 鉴权失败过多 429。
 */
export function registerBridgeRoutes(app: FastifyInstance, deps: BridgeRouteDeps): void {
  const { auth, rooms, idle } = deps;

  // onRequest 在解析请求体之前执行：未授权请求不会触发 JSON 解析。
  const guard = async (req: FastifyRequest, reply: FastifyReply) => {
    if (!auth.enabled) {
      return reply.code(503).send({ error: 'BRIDGE_DISABLED', message: '同步服未配置 YUISYNC_BRIDGE_TOKEN，桥接接口未启用' });
    }
    const result = auth.check(bearerToken(req.headers.authorization), req.ip);
    if (result === 'rate_limited') {
      return reply.code(429).send({ error: 'RATE_LIMITED', message: '鉴权失败过多，请稍后再试' });
    }
    if (result !== 'ok') {
      return reply
        .code(401)
        .header('www-authenticate', 'Bearer')
        .send({ error: 'UNAUTHORIZED', message: '桥接令牌无效' });
    }
    return undefined;
  };

  app.get('/api/v1/bridge/status', { onRequest: guard }, async () => bridgeStatus(rooms));

  app.get<{ Params: { roomIdOrCode: string } }>(
    '/api/v1/bridge/rooms/:roomIdOrCode',
    { onRequest: guard },
    async (req, reply) => {
      const room = rooms.findRoom(req.params.roomIdOrCode);
      if (!room) return reply.code(404).send({ error: 'ROOM_NOT_FOUND', message: '房间不存在或已关闭' });
      return roomView(rooms, room);
    },
  );

  const idlePath = '/api/v1/bridge/channel/idle-playlist';
  const disabled = { error: 'CHANNEL_DISABLED', message: '官方频道未启用' };
  app.get(idlePath, { onRequest: guard }, async (_req, reply) =>
    idle ? idle.summary() : reply.code(404).send(disabled));

  app.post(idlePath, { onRequest: guard }, async (req, reply) => {
    if (!idle) return reply.code(404).send(disabled);
    const body = req.body;
    if (findForbiddenContent(body)) {
      return reply.code(400).send({ error: 'FORBIDDEN_PAYLOAD', message: '请求体包含禁止内容' });
    }
    if (!isObject(body) || Object.keys(body).some((key) => !['action', 'source', 'shuffle'].includes(key))
        || (body.shuffle !== undefined && typeof body.shuffle !== 'boolean')) {
      return reply.code(400).send({ error: 'INVALID_REQUEST', message: '请求参数不合法' });
    }
    const { action, source, shuffle } = body;
    // 客户端卸载或代理断开时，取消仍在等待上游的更新，避免迟到的写入。
    const client = new AbortController();
    reply.raw.once('close', () => client.abort());
    try {
      if (action === 'set' && typeof source === 'string') return await idle.update({ action, source, shuffle }, client.signal);
      if (action === 'refresh' && source === undefined) return await idle.update({ action, shuffle }, client.signal);
      if (action === 'shuffle' && source === undefined && shuffle !== undefined) {
        return await idle.update({ action, shuffle }, client.signal);
      }
      return reply.code(400).send({ error: 'INVALID_REQUEST', message: '请检查 action、source 和 shuffle 参数' });
    } catch (err) {
      if (err instanceof IdleError) {
        return reply.code(err.status).send({ error: err.code, message: err.message, skipped: err.skipped });
      }
      throw err;
    }
  });

  app.post('/api/v1/bridge/channel/control', { onRequest: guard }, async (req, reply) => {
    if (!rooms.officialRoom()) {
      return reply.code(404).send(disabled);
    }
    const body = req.body;
    if (!isObject(body)) {
      return reply.code(400).send({ error: 'INVALID_REQUEST', message: '请求体必须是 JSON 对象' });
    }
    const forbidden = findForbiddenContent(body, 'body');
    if (forbidden) {
      return reply.code(400).send({ error: 'FORBIDDEN_PAYLOAD', message: `请求体包含禁止内容: ${forbidden}` });
    }
    const action = body.action;
    if (typeof action !== 'string' || !(ACTIONS as readonly string[]).includes(action)) {
      return reply.code(400).send({ error: 'INVALID_ACTION', message: 'action 仅支持 skip / pause / resume' });
    }
    let actorName: string | undefined;
    if (body.actorName !== undefined && body.actorName !== null) {
      if (typeof body.actorName !== 'string' || body.actorName.length > 64) {
        return reply.code(400).send({ error: 'INVALID_REQUEST', message: 'actorName 必须是不超过 64 字符的字符串' });
      }
      actorName = body.actorName.replace(/[\u0000-\u001f\u007f]/g, '').trim() || undefined;
    }

    try {
      rooms.officialControl(action as OfficialControlAction);
    } catch (err) {
      if (err instanceof ProtocolError) {
        const status = err.code === 'ROOM_NOT_FOUND' ? 404 : err.code === 'NOTHING_TO_PLAY' ? 409 : 400;
        return reply.code(status).send({ error: err.code, message: err.message });
      }
      throw err;
    }
    const room = rooms.officialRoom()!;
    req.log.info({ action, actorName, stateVersion: room.timeline.stateVersion }, '桥接控制官方频道');
    return {
      ok: true,
      action,
      stateVersion: room.timeline.stateVersion,
      status: room.timeline.status,
      currentTrack: trackView(room.timeline.currentItem?.track),
    };
  });
}
