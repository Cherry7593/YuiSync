import { randomBytes } from 'node:crypto';
import { isObject, optionalString, ProtocolError, S2C } from '../protocol.js';
import { RateLimiter } from '../util/rate-limiter.js';
import type { MemberState, Room } from './room.js';

/**
 * 同房限时音频直链共享（`YUISYNC_ALLOW_STREAM_SHARE`，默认关闭，ADR-002 例外）。
 *
 * 直链只存在于本模块的内存里并绑定 (roomId, itemId)：不挂在 Room 上，因此不可能随快照、公开列表或桥接视图带出；
 * 也不写日志、不进 ACK（ACK 会进入 reqId 重放缓存）。
 */

const MAX_URL_LENGTH = 2048;
const MIN_EXPIRES_MS = 10_000;
/** 网易云直链约 20 分钟过期，超出部分按此截断。 */
const MAX_EXPIRES_MS = 20 * 60_000;
/** 等待一名成员提供直链的时限，超时换下一名（旧客户端不认识请求，也走这里）。 */
const DEFAULT_ASK_TIMEOUT_MS = 5_000;

/**
 * 对原始字符串做整串匹配（不先经 URL 解析，避免解析差异）：只认 https、网易云音频 CDN 主机（m7 / m701 / m801c …）、
 * 无端口、无 userinfo、无 fragment、.mp3 路径、纯 ASCII URL 字符。与客户端 SharedStreamUrls 保持一致。
 */
const STREAM_URL_RE =
  /^https:\/\/m[0-9]{1,4}[a-z]{0,3}\.music\.126\.net\/[A-Za-z0-9._~%!$&'()*+,;=:@/-]+\.mp3(?:\?[A-Za-z0-9._~%!$&'()*+,;=:@/?-]*)?$/;
const CREDENTIAL_RE = /music_[ua]|__csrf|cookie/i;
const OFFER_KEYS: ReadonlySet<string> = new Set(['roomId', 'itemId', 'streamUrl', 'expiresInMs']);

/** 只返回是否合法；调用方不得把原值写进错误信息或日志。 */
export function isShareableStreamUrl(v: unknown): v is string {
  if (typeof v !== 'string' || v.length > MAX_URL_LENGTH || !STREAM_URL_RE.test(v)) return false;
  // 逐层解码后再查凭据，防止用百分号编码藏字段名；解不开或嵌套过深直接拒绝。
  let text = v;
  for (let i = 0; i < 4; i++) {
    if (CREDENTIAL_RE.test(text)) return false;
    let decoded: string;
    try {
      decoded = decodeURIComponent(text);
    } catch {
      return false;
    }
    if (decoded === text) return true;
    text = decoded;
  }
  return false;
}

interface Offer {
  roomId: string;
  itemId: string;
  streamUrl: string;
  expiresInMs: number;
}

/** `STREAM_SHARE_OFFER` 不走全局禁止内容扫描，因此字段集合必须完全匹配，多一个都拒收（含 freeTrialInfo）。 */
function validateOffer(d: unknown): Offer {
  if (!isObject(d) || Object.keys(d).some((k) => !OFFER_KEYS.has(k))) {
    throw new ProtocolError('FORBIDDEN_PAYLOAD', '共享音源包含不允许的字段');
  }
  const roomId = optionalString(d.roomId, 'roomId');
  const itemId = optionalString(d.itemId, 'itemId');
  if (!roomId || !itemId) throw new ProtocolError('INVALID_PAYLOAD', '需要 roomId 与 itemId');
  if (!isShareableStreamUrl(d.streamUrl)) throw new ProtocolError('FORBIDDEN_PAYLOAD', '共享音源地址不合法');
  const ms = d.expiresInMs;
  if (typeof ms !== 'number' || !Number.isInteger(ms) || ms < MIN_EXPIRES_MS) {
    throw new ProtocolError('INVALID_PAYLOAD', '共享音源已过期或有效期不合法');
  }
  return { roomId, itemId, streamUrl: d.streamUrl, expiresInMs: Math.min(ms, MAX_EXPIRES_MS) };
}

interface Grant {
  shareId: string;
  url: string;
  expiresAtMs: number;
  providerUuid: string;
  timer: NodeJS.Timeout;
}

/** 成员当前持有的直链（只记编号与来源，不含地址）；换发新直链时覆盖，因此撤销不受刷新影响。 */
interface Holding {
  shareId: string;
  providerUuid: string;
  /** 已作废。撤销帧没有送达确认，因此保留到换发或切歌，每次恢复连接都重发（客户端按 shareId 幂等）。 */
  revoked: boolean;
}

interface ShareState {
  itemId: string;
  grant: Grant | null;
  /** 当前曲目需要共享音源但还没拿到的成员。 */
  waiters: Set<string>;
  holders: Map<string, Holding>;
  /** 本轮已询问过的提供者；只接受他们的上报（含超时后迟到的），本轮结束即清空。 */
  asked: Set<string>;
  asking: { uuid: string; timer: NodeJS.Timeout } | null;
  /** 下一次请求要求提供者绕过本机缓存重新解析。 */
  refresh: boolean;
}

export interface StreamShareOptions {
  now: () => number;
  send: (uuid: string, op: string, d: unknown) => void;
  /** 定时器回调的异常边界。 */
  safely: (label: string, fn: () => void) => () => void;
  askTimeoutMs?: number | undefined;
}

/** 唯一的领取资格：在线，且已对该曲目上报缺 VIP（无版权、出错、缓冲或可播都不算）。 */
function needsShare(m: MemberState, itemId: string | undefined): boolean {
  return m.presence === 'ONLINE' && m.health === 'UNAVAILABLE_VIP' && itemId !== undefined && m.unavailableItemId === itemId;
}

export class StreamShare {
  private readonly states = new Map<string, ShareState>();
  private readonly requestLimiter: RateLimiter;
  private readonly askLimiter: RateLimiter;

  constructor(private readonly opts: StreamShareOptions) {
    this.requestLimiter = new RateLimiter(20, 60_000, opts.now);
    this.askLimiter = new RateLimiter(10, 60_000, opts.now);
  }

  /** 无权限成员请求当前曲目的共享音源。直链只经 `STREAM_SHARE_GRANT` 推送，绝不放进返回值。 */
  request(room: Room, member: MemberState, d: unknown): { status: 'READY' | 'PENDING' | 'NONE' } {
    const p = isObject(d) ? d : {};
    const itemId = optionalString(p.itemId, 'itemId');
    const staleShareId = optionalString(p.staleShareId, 'staleShareId');
    this.requireShareable(room, itemId);
    if (!needsShare(member, itemId)) {
      throw new ProtocolError('STALE_STATE', '当前状态不需要共享音源');
    }
    if (!this.requestLimiter.tryConsume(member.uuid)) throw new ProtocolError('RATE_LIMITED', '请求共享音源过于频繁');

    const state = this.stateFor(room, itemId!);
    if (staleShareId !== undefined && state.holders.get(member.uuid)?.shareId === staleShareId) {
      state.holders.delete(member.uuid);
    }
    if (state.grant && staleShareId === state.grant.shareId) this.expireGrant(state);
    if (this.liveGrant(state)) {
      this.deliver(room, state, member);
      return { status: 'READY' };
    }
    state.waiters.add(member.uuid);
    if (!state.asking) state.asked.clear();
    this.pump(room, state);
    return { status: state.asking ? 'PENDING' : 'NONE' };
  }

  offer(room: Room, member: MemberState, d: unknown): { accepted: boolean } {
    const o = validateOffer(d);
    if (o.roomId !== room.roomId) throw new ProtocolError('STALE_STATE', '房间已变化');
    this.requireShareable(room, o.itemId);
    if (member.presence !== 'ONLINE' || member.readyItemId !== o.itemId) {
      throw new ProtocolError('PERMISSION_DENIED', '只有正常播放当前曲目的成员可以共享音源');
    }
    const state = this.states.get(room.roomId);
    if (!state || state.itemId !== o.itemId || state.waiters.size === 0 || !state.asked.has(member.uuid)) {
      throw new ProtocolError('STALE_STATE', '当前不需要共享音源');
    }
    const grant: Grant = {
      shareId: `sh_${randomBytes(9).toString('hex')}`,
      url: o.streamUrl,
      expiresAtMs: this.opts.now() + o.expiresInMs,
      providerUuid: member.uuid,
      timer: setTimeout(this.opts.safely('streamShareExpiry', () => {
        if (state.grant === grant) this.expireGrant(state);
      }), o.expiresInMs),
    };
    state.grant = grant;
    state.refresh = false;
    for (const uuid of state.waiters) this.deliver(room, state, room.members.get(uuid));
    this.endRound(state);
    return { accepted: true };
  }

  /** 成员健康状态更新后：不再缺 VIP 的等待者失去资格；新的可播成员可能正好满足其余等待者。 */
  onHealth(room: Room, member: MemberState): void {
    const state = this.states.get(room.roomId);
    if (!state) return;
    if (!needsShare(member, state.itemId)) this.dropWaiter(state, member.uuid);
    this.pump(room, state);
  }

  /** 切歌 / 停播立即清空；暂停、Seek、单曲循环重播的 itemId 不变，保留。 */
  onTimeline(room: Room): void {
    const state = this.states.get(room.roomId);
    if (state && state.itemId !== room.timeline.currentItem?.itemId) this.clear(room.roomId);
  }

  onMemberOffline(room: Room, uuid: string): void {
    const state = this.states.get(room.roomId);
    if (!state) return;
    this.dropWaiter(state, uuid);
    // 恢复后重新上报可播即可再次被询问。
    state.asked.delete(uuid);
    if (state.asking?.uuid === uuid) this.stopAsking(state);
    this.pump(room, state);
  }

  /** 恢复连接：重发可能没送达的撤销。 */
  onMemberResumed(room: Room, uuid: string): void {
    const state = this.states.get(room.roomId);
    const held = state?.holders.get(uuid);
    if (state && held?.revoked) this.sendRevoked(room, state, uuid, held);
  }

  /** 成员离房：他提供的直链立即作废，并通知已领取的成员停用。 */
  onMemberGone(room: Room, uuid: string): void {
    const state = this.states.get(room.roomId);
    if (!state) return;
    state.holders.delete(uuid);
    if (state.grant?.providerUuid === uuid) this.dropGrant(state);
    for (const [to, h] of state.holders) if (h.providerUuid === uuid) this.revoke(room, state, to);
    this.onMemberOffline(room, uuid);
  }

  /** 房间不再允许共享（转为公开）：丢弃直链并撤销所有持有者；保留的只有撤销记录（不含地址）。 */
  disable(room: Room): void {
    const state = this.states.get(room.roomId);
    if (!state) return;
    this.dropGrant(state);
    this.endRound(state);
    for (const to of state.holders.keys()) this.revoke(room, state, to);
  }

  clear(roomId: string): void {
    const state = this.states.get(roomId);
    if (!state) return;
    this.dropGrant(state);
    this.stopAsking(state);
    this.states.delete(roomId);
  }

  /** 仅供测试断言内存已清理：返回是否仍持有该房间的直链，不暴露内容。 */
  holds(roomId: string): boolean {
    return !!this.states.get(roomId)?.grant;
  }

  private requireShareable(room: Room, itemId: string | undefined): void {
    if (!room.streamShare) throw new ProtocolError('PERMISSION_DENIED', '当前房间不支持共享音源');
    const current = room.timeline.currentItem;
    if (!itemId || !current || room.timeline.status === 'STOPPED' || current.itemId !== itemId) {
      throw new ProtocolError('STALE_STATE', '当前曲目已变化');
    }
    if (current.track.source !== 'netease') throw new ProtocolError('INVALID_PAYLOAD', '仅网易云曲目支持共享音源');
  }

  private stateFor(room: Room, itemId: string): ShareState {
    const existing = this.states.get(room.roomId);
    if (existing?.itemId === itemId) return existing;
    this.clear(room.roomId);
    const state: ShareState = { itemId, grant: null, waiters: new Set(), holders: new Map(), asked: new Set(), asking: null, refresh: false };
    this.states.set(room.roomId, state);
    return state;
  }

  /** 一次只问一名正常播放的成员，拿到一条直链后供全房复用，避免并发上报。 */
  private pump(room: Room, state: ShareState): void {
    if (state.asking || state.grant || state.waiters.size === 0) return;
    for (const m of room.members.values()) {
      if (m.presence !== 'ONLINE' || m.readyItemId !== state.itemId || state.asked.has(m.uuid)) continue;
      if (!this.askLimiter.tryConsume(m.uuid)) continue;
      state.asked.add(m.uuid);
      const timer = setTimeout(this.opts.safely('streamShareAsk', () => {
        if (state.asking?.timer !== timer) return;
        state.asking = null;
        this.pump(room, state);
      }), this.opts.askTimeoutMs ?? DEFAULT_ASK_TIMEOUT_MS);
      state.asking = { uuid: m.uuid, timer };
      this.opts.send(m.uuid, S2C.STREAM_SHARE_NEEDED, { roomId: room.roomId, itemId: state.itemId, refresh: state.refresh });
      return;
    }
  }

  private liveGrant(state: ShareState): Grant | null {
    if (state.grant && state.grant.expiresAtMs - this.opts.now() < MIN_EXPIRES_MS) this.expireGrant(state);
    return state.grant;
  }

  /** 下发前再次核对资格，直链只给此刻仍缺 VIP 的在线成员。 */
  private deliver(room: Room, state: ShareState, member: MemberState | undefined): void {
    const grant = state.grant;
    if (!grant || !member || !needsShare(member, state.itemId)) return;
    state.holders.set(member.uuid, { shareId: grant.shareId, providerUuid: grant.providerUuid, revoked: false });
    this.opts.send(member.uuid, S2C.STREAM_SHARE_GRANT, {
      roomId: room.roomId,
      itemId: state.itemId,
      shareId: grant.shareId,
      streamUrl: grant.url,
      expiresInMs: grant.expiresAtMs - this.opts.now(),
    });
  }

  private revoke(room: Room, state: ShareState, uuid: string): void {
    const held = state.holders.get(uuid);
    if (!held || held.revoked) return;
    held.revoked = true;
    if (room.members.get(uuid)?.presence === 'ONLINE') this.sendRevoked(room, state, uuid, held);
  }

  private sendRevoked(room: Room, state: ShareState, uuid: string, held: Holding): void {
    this.opts.send(uuid, S2C.STREAM_SHARE_REVOKED, { roomId: room.roomId, itemId: state.itemId, shareId: held.shareId });
  }

  private dropWaiter(state: ShareState, uuid: string): void {
    if (state.waiters.delete(uuid) && state.waiters.size === 0) this.endRound(state);
  }

  /** 本轮询问结束（已拿到直链或已无人等待）：此后的上报一律不收。 */
  private endRound(state: ShareState): void {
    this.stopAsking(state);
    state.waiters.clear();
    state.asked.clear();
  }

  /** 直链失效（到期或持有者报告不可用）：下次询问要求提供者重新解析。 */
  private expireGrant(state: ShareState): void {
    this.dropGrant(state);
    state.refresh = true;
  }

  private dropGrant(state: ShareState): void {
    if (state.grant) clearTimeout(state.grant.timer);
    state.grant = null;
  }

  private stopAsking(state: ShareState): void {
    if (state.asking) clearTimeout(state.asking.timer);
    state.asking = null;
  }
}
