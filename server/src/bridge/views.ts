import type { PlaybackStatus, RoomVisibility, TrackRef } from '../protocol.js';
import type { RoomManager } from '../room/room-manager.js';
import type { Room } from '../room/room.js';

/**
 * MC 服务端插件桥接视图：只含房间 / 曲目的公开展示元数据。
 * 绝不包含网易云 Cookie、音频直链或封面以外的任何 URL（精简 TrackRef 连封面也不带）。
 */

/** 精简 TrackRef：插件播报 / PlaceholderAPI 只需要这些字段。 */
export interface BridgeTrackView {
  source: TrackRef['source'];
  trackId: string;
  title: string;
  artists: string[];
  durationMs: number;
}

/** 官方频道视图；未启用时仍字段齐全（`enabled: false`，标识类字段为 null）。 */
export interface BridgeChannelView {
  enabled: boolean;
  roomId: string | null;
  roomCode: string | null;
  name: string | null;
  memberCount: number;
  status: PlaybackStatus;
  currentTrack: BridgeTrackView | null;
  /** 当前曲目来自兜底歌单。 */
  isIdle: boolean;
  /** 待播条数（不含当前曲目）。 */
  queueLength: number;
}

/** `BRIDGE_CHANNEL_TRACK` 负载：频道视图 + 当前曲目点歌人。 */
export interface BridgeChannelTrackEvent extends BridgeChannelView {
  /** 当前曲目点歌人展示名（兜底曲为 `YUISYNC_CHANNEL_IDLE_REQUESTER`）；无曲目时 null。 */
  addedByName: string | null;
}

/** 某玩家此刻「正在听」的状态；只对在线（非断线宽限）成员给出。 */
export interface PlayerListeningView {
  /** 32 位小写无连字符，与会话内一致。 */
  uuid: string;
  username: string;
  roomId: string;
  roomCode: string;
  roomName: string;
  visibility: RoomVisibility;
  isOfficial: boolean;
  status: PlaybackStatus;
  currentTrack: BridgeTrackView | null;
}

export interface BridgeStatus {
  officialChannel: BridgeChannelView;
  listeningPlayers: PlayerListeningView[];
}

export interface BridgeRoomView {
  roomId: string;
  roomCode: string;
  name: string;
  visibility: RoomVisibility;
  isOfficial: boolean;
  memberCount: number;
  maxMembers: number;
  status: PlaybackStatus;
  currentTrack: BridgeTrackView | null;
}

export function trackView(track: TrackRef | null | undefined): BridgeTrackView | null {
  if (!track) return null;
  return {
    source: track.source,
    trackId: track.trackId,
    title: track.title,
    artists: [...track.artists],
    durationMs: track.durationMs,
  };
}

export function channelView(rooms: RoomManager): BridgeChannelView {
  const room = rooms.officialRoom();
  if (!room) {
    return {
      enabled: false,
      roomId: null,
      roomCode: null,
      name: null,
      memberCount: 0,
      status: 'STOPPED',
      currentTrack: null,
      isIdle: false,
      queueLength: 0,
    };
  }
  const current = room.timeline.currentItem;
  return {
    enabled: true,
    roomId: room.roomId,
    roomCode: room.roomCode,
    name: room.name,
    memberCount: room.onlineCount(),
    status: room.timeline.status,
    currentTrack: trackView(current?.track),
    isIdle: current?.isIdle === true,
    queueLength: room.queue.length,
  };
}

export function channelTrackEvent(rooms: RoomManager): BridgeChannelTrackEvent {
  return {
    ...channelView(rooms),
    addedByName: rooms.officialRoom()?.timeline.currentItem?.addedByName ?? null,
  };
}

function listeningOf(room: Room, uuid: string): PlayerListeningView | null {
  const member = room.members.get(uuid);
  // 断线宽限期内的成员本地已停播：不算「正在听」，ROOM_RESUME 后恢复。
  if (!member || member.presence !== 'ONLINE') return null;
  return {
    uuid: member.uuid,
    username: member.username,
    roomId: room.roomId,
    roomCode: room.roomCode,
    roomName: room.name,
    visibility: room.visibility,
    isOfficial: room.isOfficial,
    status: room.timeline.status,
    currentTrack: trackView(room.timeline.currentItem?.track),
  };
}

export function listeningView(rooms: RoomManager, uuid: string): PlayerListeningView | null {
  const room = rooms.roomOf(uuid);
  return room ? listeningOf(room, uuid) : null;
}

export function bridgeStatus(rooms: RoomManager): BridgeStatus {
  const listeningPlayers: PlayerListeningView[] = [];
  for (const room of rooms.activeRooms()) {
    for (const uuid of room.members.keys()) {
      const view = listeningOf(room, uuid);
      if (view) listeningPlayers.push(view);
    }
  }
  return { officialChannel: channelView(rooms), listeningPlayers };
}

export function roomView(rooms: RoomManager, room: Room): BridgeRoomView {
  return {
    roomId: room.roomId,
    roomCode: room.roomCode,
    name: room.name,
    visibility: room.visibility,
    isOfficial: room.isOfficial,
    memberCount: room.onlineCount(),
    maxMembers: rooms.memberCapOf(room),
    status: room.timeline.status,
    currentTrack: trackView(room.timeline.currentItem?.track),
  };
}
