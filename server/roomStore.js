import crypto from 'node:crypto';

const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';

function generateRoomCode(existingRooms) {
  for (let attempt = 0; attempt < 20; attempt += 1) {
    let code = '';
    for (let i = 0; i < 6; i += 1) {
      code += CODE_ALPHABET[crypto.randomInt(0, CODE_ALPHABET.length)];
    }
    if (!existingRooms.has(code)) {
      return code;
    }
  }
  return crypto.randomBytes(3).toString('hex').toUpperCase();
}

function clampPosition(value) {
  const num = Number(value);
  if (!Number.isFinite(num) || num < 0) return 0;
  return Math.round(num * 1000) / 1000;
}

/**
 * In-memory state store for SyncJam rooms, queues, participants, and playback synchronization.
 */
export class RoomStore {
  constructor(nowFn = () => Date.now()) {
    this.rooms = new Map();
    this.nowFn = nowFn;
  }

  createRoom(hostName = 'Host') {
    const now = this.nowFn();
    const code = generateRoomCode(this.rooms);
    const room = {
      code,
      hostId: null,
      controlMode: 'everyone',
      queue: [],
      currentIndex: -1,
      isPlaying: false,
      positionSec: 0,
      updatedAtMs: now,
      lastActiveAtMs: now,
      seq: 1,
      participants: new Map(),
      createdBy: String(hostName || 'Host').slice(0, 32),
      stream: {
        active: false,
        streamerId: null,
        streamerName: null,
        streamType: null,
        startedAtMs: null,
      },
    };
    this.rooms.set(code, room);
    return room;
  }

  getRoom(code) {
    if (typeof code !== 'string') return null;
    return this.rooms.get(code.trim().toUpperCase()) ?? null;
  }

  addParticipant(code, clientId, name, platform = 'web') {
    const room = this.getRoom(code);
    if (!room) return null;

    const now = this.nowFn();
    const cleanName = String(name || 'Listener').trim().slice(0, 32) || 'Listener';
    const cleanPlatform = String(platform || 'web').trim().slice(0, 16) || 'web';

    room.participants.set(clientId, {
      id: clientId,
      name: cleanName,
      platform: cleanPlatform,
      joinedAt: now,
    });
    if (!room.hostId || !room.participants.has(room.hostId)) {
      room.hostId = clientId;
    }
    room.lastActiveAtMs = now;
    room.seq += 1;
    return room;
  }

  removeParticipant(code, clientId) {
    const room = this.getRoom(code);
    if (!room) return null;

    const existed = room.participants.delete(clientId);
    if (!existed) return room;

    if (room.hostId === clientId) {
      const nextParticipant = room.participants.values().next().value;
      room.hostId = nextParticipant ? nextParticipant.id : null;
    }
    if (room.stream.active && room.stream.streamerId === clientId) {
      room.stream = {
        active: false,
        streamerId: null,
        streamerName: null,
        streamType: null,
        startedAtMs: null,
      };
    }
    room.lastActiveAtMs = this.nowFn();
    room.seq += 1;
    return room;
  }

  canControl(room, clientId) {
    if (!room || !clientId) return false;
    if (room.controlMode === 'everyone') return true;
    return room.hostId === clientId;
  }

  effectivePosition(room, nowMs = this.nowFn()) {
    if (!room || room.currentIndex < 0) return 0;
    if (!room.isPlaying) return clampPosition(room.positionSec);
    const elapsedSec = Math.max(0, (nowMs - room.updatedAtMs) / 1000);
    return clampPosition(room.positionSec + elapsedSec);
  }

  enqueueVideo(code, clientId, video) {
    const room = this.getRoom(code);
    if (!room || !this.canControl(room, clientId)) return { ok: false, reason: 'forbidden' };

    const now = this.nowFn();
    const participant = room.participants.get(clientId);
    const item = {
      uid: crypto.randomUUID(),
      videoId: video.videoId,
      title: String(video.title || `YouTube Video (${video.videoId})`).slice(0, 140),
      author: String(video.author || 'YouTube').slice(0, 80),
      thumbnail: video.thumbnail || `https://i.ytimg.com/vi/${video.videoId}/hqdefault.jpg`,
      addedBy: participant ? participant.name : 'Listener',
    };

    room.queue.push(item);
    if (room.currentIndex === -1) {
      room.currentIndex = 0;
      room.isPlaying = true;
      room.positionSec = 0;
      room.updatedAtMs = now;
    }
    room.lastActiveAtMs = now;
    room.seq += 1;
    return { ok: true, room, item };
  }

  removeQueueItem(code, clientId, uid) {
    const room = this.getRoom(code);
    if (!room || !this.canControl(room, clientId)) return { ok: false, reason: 'forbidden' };

    const idx = room.queue.findIndex((entry) => entry.uid === uid);
    if (idx === -1) return { ok: false, reason: 'not_found' };

    const now = this.nowFn();
    room.queue.splice(idx, 1);

    if (room.queue.length === 0) {
      room.currentIndex = -1;
      room.isPlaying = false;
      room.positionSec = 0;
      room.updatedAtMs = now;
    } else if (idx < room.currentIndex) {
      room.currentIndex -= 1;
    } else if (idx === room.currentIndex) {
      room.currentIndex = Math.min(idx, room.queue.length - 1);
      room.positionSec = 0;
      room.updatedAtMs = now;
    }

    room.lastActiveAtMs = now;
    room.seq += 1;
    return { ok: true, room };
  }

  moveQueueItem(code, clientId, fromIndex, toIndex) {
    const room = this.getRoom(code);
    if (!room || !this.canControl(room, clientId)) return { ok: false, reason: 'forbidden' };
    if (
      !Number.isInteger(fromIndex) ||
      !Number.isInteger(toIndex) ||
      fromIndex < 0 ||
      toIndex < 0 ||
      fromIndex >= room.queue.length ||
      toIndex >= room.queue.length
    ) {
      return { ok: false, reason: 'invalid_index' };
    }
    if (fromIndex === toIndex) return { ok: true, room };

    const currentUid = room.currentIndex >= 0 ? room.queue[room.currentIndex]?.uid : null;
    const [moved] = room.queue.splice(fromIndex, 1);
    room.queue.splice(toIndex, 0, moved);
    if (currentUid) {
      room.currentIndex = room.queue.findIndex((item) => item.uid === currentUid);
    }

    room.lastActiveAtMs = this.nowFn();
    room.seq += 1;
    return { ok: true, room };
  }

  selectQueueIndex(code, clientId, index) {
    const room = this.getRoom(code);
    if (!room || !this.canControl(room, clientId)) return { ok: false, reason: 'forbidden' };
    if (!Number.isInteger(index) || index < 0 || index >= room.queue.length) {
      return { ok: false, reason: 'invalid_index' };
    }

    const now = this.nowFn();
    room.currentIndex = index;
    room.isPlaying = true;
    room.positionSec = 0;
    room.updatedAtMs = now;
    room.lastActiveAtMs = now;
    room.seq += 1;
    return { ok: true, room };
  }

  advanceNext(code, clientId, expectedIndex) {
    const room = this.getRoom(code);
    if (!room) return { ok: false, reason: 'not_found' };
    if (expectedIndex !== undefined && expectedIndex !== room.currentIndex) {
      return { ok: false, reason: 'stale_index' };
    }
    if (room.currentIndex < 0 || room.queue.length === 0) {
      return { ok: false, reason: 'empty' };
    }

    const now = this.nowFn();
    if (room.currentIndex + 1 < room.queue.length) {
      room.currentIndex += 1;
      room.isPlaying = true;
      room.positionSec = 0;
    } else {
      room.isPlaying = false;
      room.positionSec = 0;
    }
    room.updatedAtMs = now;
    room.lastActiveAtMs = now;
    room.seq += 1;
    return { ok: true, room };
  }

  updatePlayback(code, clientId, { isPlaying, positionSec }) {
    const room = this.getRoom(code);
    if (!room || !this.canControl(room, clientId)) return { ok: false, reason: 'forbidden' };
    if (room.currentIndex < 0) return { ok: false, reason: 'no_track' };

    const now = this.nowFn();
    if (typeof isPlaying === 'boolean') {
      room.isPlaying = isPlaying;
    }
    if (positionSec !== undefined && positionSec !== null) {
      room.positionSec = clampPosition(positionSec);
    } else {
      room.positionSec = this.effectivePosition(room, now);
    }
    room.updatedAtMs = now;
    room.lastActiveAtMs = now;
    room.seq += 1;
    return { ok: true, room };
  }

  setControlMode(code, clientId, mode) {
    const room = this.getRoom(code);
    if (!room || room.hostId !== clientId) return { ok: false, reason: 'host_only' };
    if (mode !== 'everyone' && mode !== 'host_only') {
      return { ok: false, reason: 'invalid_mode' };
    }
    room.controlMode = mode;
    room.lastActiveAtMs = this.nowFn();
    room.seq += 1;
    return { ok: true, room };
  }

  startHostStream(code, clientId, streamType = 'android-host', streamerName = null) {
    const room = this.getRoom(code);
    if (!room || !this.canControl(room, clientId)) {
      return { ok: false, reason: 'forbidden' };
    }
    if (room.stream.active && room.stream.streamerId !== clientId) {
      return { ok: false, reason: 'stream_already_active' };
    }
    const now = this.nowFn();
    const participant = room.participants.get(clientId);
    const resolvedName = String(streamerName || participant?.name || 'Host').slice(0, 32);
    room.stream = {
      active: true,
      streamerId: clientId,
      streamerName: resolvedName,
      streamType: String(streamType || 'android-host').slice(0, 24),
      startedAtMs: now,
    };
    room.isPlaying = false;
    room.lastActiveAtMs = now;
    room.seq += 1;
    return { ok: true, room };
  }

  stopHostStream(code, clientId) {
    const room = this.getRoom(code);
    if (!room || !room.stream.active) {
      return { ok: false, reason: 'not_streaming' };
    }
    if (room.stream.streamerId !== clientId && room.hostId !== clientId) {
      return { ok: false, reason: 'forbidden' };
    }
    room.stream = {
      active: false,
      streamerId: null,
      streamerName: null,
      streamType: null,
      startedAtMs: null,
    };
    room.lastActiveAtMs = this.nowFn();
    room.seq += 1;
    return { ok: true, room };
  }

  pruneEmptyRooms(maxIdleMs = 2 * 60 * 60 * 1000) {
    const now = this.nowFn();
    let removed = 0;
    for (const [code, room] of this.rooms.entries()) {
      if (room.participants.size === 0 && now - room.lastActiveAtMs > maxIdleMs) {
        this.rooms.delete(code);
        removed += 1;
      }
    }
    return removed;
  }

  serializeRoom(room, nowMs = this.nowFn()) {
    const currentVideo =
      room.currentIndex >= 0 && room.currentIndex < room.queue.length
        ? room.queue[room.currentIndex]
        : null;

    return {
      code: room.code,
      hostId: room.hostId,
      controlMode: room.controlMode,
      queue: room.queue,
      currentIndex: room.currentIndex,
      currentVideo,
      isPlaying: room.isPlaying,
      positionSec: clampPosition(room.positionSec),
      effectivePositionSec: this.effectivePosition(room, nowMs),
      updatedAtMs: room.updatedAtMs,
      serverNowMs: nowMs,
      seq: room.seq,
      participants: Array.from(room.participants.values()),
      stream: { ...room.stream },
    };
  }
}
