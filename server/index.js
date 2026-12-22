import http from 'node:http';
import fs from 'node:fs/promises';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { attachWebSocketServer } from './websocket.js';
import { RoomStore } from './roomStore.js';
import { resolveYouTubeVideo, searchYouTube } from './youtube.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '../web');

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

async function readJsonBody(req, maxBytes = 64 * 1024) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      const err = new Error('Request body too large');
      err.statusCode = 413;
      throw err;
    }
    chunks.push(chunk);
  }
  const raw = Buffer.concat(chunks).toString('utf8').trim();
  if (!raw) return {};
  try {
    return JSON.parse(raw);
  } catch {
    const err = new Error('Invalid JSON payload');
    err.statusCode = 400;
    throw err;
  }
}

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Referrer-Policy': 'strict-origin-when-cross-origin',
  });
  res.end(body);
}

async function serveStaticFile(reqPath, res) {
  const safePath = reqPath === '/' ? '/index.html' : reqPath;
  const resolved = path.resolve(WEB_DIR, `.${safePath}`);
  if (!resolved.startsWith(WEB_DIR)) {
    sendJson(res, 403, { error: 'Forbidden' });
    return;
  }

  try {
    const stat = await fs.stat(resolved);
    if (!stat.isFile()) {
      sendJson(res, 404, { error: 'Not found' });
      return;
    }
    const content = await fs.readFile(resolved);
    const ext = path.extname(resolved).toLowerCase();
    res.writeHead(200, {
      'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
      // YouTube IFrame embeds require a valid Referer (never no-referrer / same-origin).
      'Referrer-Policy': 'strict-origin-when-cross-origin',
      'Cache-Control': ext === '.html' ? 'no-cache' : 'public, max-age=300',
    });
    res.end(content);
  } catch (err) {
    if (err?.code === 'ENOENT' && !reqPath.includes('.')) {
      const indexHtml = await fs.readFile(path.join(WEB_DIR, 'index.html'));
      res.writeHead(200, {
        'Content-Type': 'text/html; charset=utf-8',
        'Referrer-Policy': 'strict-origin-when-cross-origin',
        'Cache-Control': 'no-cache',
      });
      res.end(indexHtml);
      return;
    }
    sendJson(res, 404, { error: 'Not found' });
  }
}

const DEFAULT_STUN_URLS = [
  'stun:stun.l.google.com:19302',
  'stun:stun1.l.google.com:19302',
];

export function buildIceServers(env = process.env) {
  const servers = [{ urls: DEFAULT_STUN_URLS }];
  if (env.TURN_URL) {
    const turnEntry = { urls: env.TURN_URL.split(',').map((s) => s.trim()).filter(Boolean) };
    if (env.TURN_USERNAME) turnEntry.username = env.TURN_USERNAME;
    if (env.TURN_CREDENTIAL) turnEntry.credential = env.TURN_CREDENTIAL;
    if (turnEntry.urls.length > 0) servers.push(turnEntry);
  }
  return servers;
}

/**
 * Create a SyncJam HTTP + WebSocket server instance.
 */
export function createSyncJamServer(options = {}) {
  const youtubeApiKey = options.youtubeApiKey ?? process.env.YOUTUBE_API_KEY ?? '';
  const fetchImpl = options.fetchImpl ?? fetch;
  const store = options.store ?? new RoomStore();
  const iceServers = options.iceServers ?? buildIceServers(process.env);
  const roomSockets = new Map(); // roomCode -> Map(clientId -> ws)
  const streamHostSockets = new Map(); // roomCode -> { clientId, ws }

  function getStreamHostSocket(room) {
    if (!room?.stream?.active) return null;
    const dedicated = streamHostSockets.get(room.code);
    if (dedicated && dedicated.clientId === room.stream.streamerId) {
      return dedicated.ws;
    }
    return roomSockets.get(room.code)?.get(room.stream.streamerId) || null;
  }

  function broadcastRoom(room, reason, actorId = null, actorName = null) {
    const clients = roomSockets.get(room.code);
    if (!clients || clients.size === 0) return;
    const message = {
      type: 'state',
      state: store.serializeRoom(room),
      reason,
      actorId,
      actorName,
    };
    for (const ws of clients.values()) {
      ws.sendJson(message);
    }
  }

  function broadcastToRoom(roomCode, payload) {
    const clients = roomSockets.get(roomCode);
    if (!clients) return;
    for (const ws of clients.values()) {
      ws.sendJson(payload);
    }
  }

  const httpServer = http.createServer(async (req, res) => {
    try {
      const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
      const pathname = url.pathname;

      if (req.method === 'GET' && pathname === '/api/health') {
        sendJson(res, 200, {
          ok: true,
          roomsCount: store.rooms.size,
          youtubeSearchEnabled: Boolean(youtubeApiKey),
        });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/ice-config') {
        sendJson(res, 200, { iceServers });
        return;
      }

      if (req.method === 'POST' && pathname === '/api/rooms') {
        const body = await readJsonBody(req);
        const room = store.createRoom(body?.name);
        sendJson(res, 201, { code: room.code, state: store.serializeRoom(room) });
        return;
      }

      const roomMatch = pathname.match(/^\/api\/rooms\/([a-zA-Z0-9]{4,10})$/);
      if (req.method === 'GET' && roomMatch) {
        const room = store.getRoom(roomMatch[1]);
        if (!room) {
          sendJson(res, 404, { error: 'Room not found. Double-check the 6-character code.' });
          return;
        }
        sendJson(res, 200, { state: store.serializeRoom(room) });
        return;
      }

      if (pathname === '/api/resolve' && (req.method === 'GET' || req.method === 'POST')) {
        const rawInput =
          req.method === 'GET'
            ? url.searchParams.get('url') || ''
            : (await readJsonBody(req))?.url || '';
        const video = await resolveYouTubeVideo(rawInput, fetchImpl);
        sendJson(res, 200, { video });
        return;
      }

      if (req.method === 'GET' && pathname === '/api/search') {
        const query = url.searchParams.get('q') || '';
        const result = await searchYouTube(query, youtubeApiKey, fetchImpl);
        sendJson(res, 200, result);
        return;
      }

      if (req.method === 'GET' || req.method === 'HEAD') {
        await serveStaticFile(pathname, res);
        return;
      }

      sendJson(res, 405, { error: 'Method not allowed' });
    } catch (err) {
      const status = Number.isInteger(err?.statusCode) ? err.statusCode : 500;
      sendJson(res, status, { error: err?.message || 'Internal server error' });
    }
  });

  attachWebSocketServer(httpServer, (ws) => {
    let activeCode = null;
    let activeClientId = null;
    let isDedicatedStreamHost = false;

    const cleanup = () => {
      if (!activeCode || !activeClientId) return;
      const hostEntry = streamHostSockets.get(activeCode);
      if (hostEntry && hostEntry.ws === ws) {
        streamHostSockets.delete(activeCode);
        const stopRes = store.stopHostStream(activeCode, activeClientId);
        if (stopRes.ok) {
          broadcastRoom(stopRes.room, 'stream_stopped', activeClientId, null);
        }
      }

      if (!isDedicatedStreamHost) {
        const clients = roomSockets.get(activeCode);
        if (clients) {
          clients.delete(activeClientId);
          if (clients.size === 0) roomSockets.delete(activeCode);
        }
        const participantName = store.getRoom(activeCode)?.participants.get(activeClientId)?.name || null;
        const room = store.removeParticipant(activeCode, activeClientId);
        if (room) {
          broadcastRoom(room, 'participant_left', activeClientId, participantName);
        }
      }
      activeCode = null;
      activeClientId = null;
      isDedicatedStreamHost = false;
    };

    ws.onClose(cleanup);

    ws.onMessage(async (rawText) => {
      let msg;
      try {
        msg = JSON.parse(rawText);
      } catch {
        ws.sendJson({ type: 'error', message: 'Invalid message JSON' });
        return;
      }

      if (msg?.type === 'ping') {
        ws.sendJson({ type: 'pong', t0: msg.t0 ?? Date.now(), serverNowMs: Date.now() });
        return;
      }

      if (msg?.type === 'join') {
        const code = String(msg.code || '').trim().toUpperCase();
        const existingRoom = store.getRoom(code);
        if (!existingRoom) {
          ws.sendJson({ type: 'error', code: 'ROOM_NOT_FOUND', message: 'Room not found.' });
          return;
        }
        if (activeCode && activeClientId) {
          cleanup();
        }
        activeClientId =
          typeof msg.clientId === 'string' && msg.clientId.trim()
            ? msg.clientId.trim().slice(0, 64)
            : crypto.randomUUID();
        activeCode = existingRoom.code;

        let clients = roomSockets.get(activeCode);
        if (!clients) {
          clients = new Map();
          roomSockets.set(activeCode, clients);
        }
        const previousSocket = clients.get(activeClientId);
        if (previousSocket && previousSocket !== ws) {
          previousSocket.close(1000);
        }
        clients.set(activeClientId, ws);

        const room = store.addParticipant(activeCode, activeClientId, msg.name, msg.platform);
        ws.sendJson({
          type: 'joined',
          clientId: activeClientId,
          iceServers,
          state: store.serializeRoom(room),
        });
        broadcastRoom(
          room,
          'participant_joined',
          activeClientId,
          room.participants.get(activeClientId)?.name || 'Listener',
        );
        return;
      }

      if (msg?.type === 'attach_stream_host') {
        const code = String(msg.code || '').trim().toUpperCase();
        const existingRoom = store.getRoom(code);
        if (!existingRoom) {
          ws.sendJson({ type: 'error', code: 'ROOM_NOT_FOUND', message: 'Room not found.' });
          return;
        }
        if (activeCode && activeClientId) {
          cleanup();
        }
        activeCode = existingRoom.code;
        activeClientId =
          typeof msg.clientId === 'string' && msg.clientId.trim()
            ? msg.clientId.trim().slice(0, 64)
            : crypto.randomUUID();
        isDedicatedStreamHost = true;

        if (!existingRoom.participants.has(activeClientId)) {
          store.addParticipant(activeCode, activeClientId, msg.name || 'Host', 'android-host');
        }
        streamHostSockets.set(activeCode, { clientId: activeClientId, ws });
        ws.sendJson({
          type: 'stream_host_attached',
          code: activeCode,
          clientId: activeClientId,
          iceServers,
          state: store.serializeRoom(existingRoom),
        });
        return;
      }

      if (!activeCode || !activeClientId) {
        ws.sendJson({ type: 'error', message: 'Join a room first.' });
        return;
      }

      const room = store.getRoom(activeCode);
      if (!room) {
        ws.sendJson({ type: 'error', code: 'ROOM_NOT_FOUND', message: 'Room no longer exists.' });
        return;
      }
      const actorName = room.participants.get(activeClientId)?.name || 'Listener';

      if (msg.type === 'play' || msg.type === 'pause' || msg.type === 'seek') {
        const isPlaying = msg.type === 'play' ? true : msg.type === 'pause' ? false : room.isPlaying;
        const result = store.updatePlayback(activeCode, activeClientId, {
          isPlaying,
          positionSec: msg.positionSec,
        });
        if (!result.ok) {
          ws.sendJson({ type: 'error', message: 'Only the host can control playback right now.' });
          return;
        }
        broadcastRoom(result.room, msg.type, activeClientId, actorName);
        return;
      }

      if (msg.type === 'add_video') {
        if (!store.canControl(room, activeClientId)) {
          ws.sendJson({ type: 'error', message: 'Only the host can add videos right now.' });
          return;
        }
        try {
          const video = msg.video?.videoId
            ? msg.video
            : await resolveYouTubeVideo(msg.url || msg.videoId || '', fetchImpl);
          const result = store.enqueueVideo(activeCode, activeClientId, video);
          if (!result.ok) {
            ws.sendJson({ type: 'error', message: 'Unable to add video to queue.' });
            return;
          }
          broadcastRoom(result.room, 'queue_add', activeClientId, actorName);
        } catch (err) {
          ws.sendJson({ type: 'error', message: err?.message || 'Invalid YouTube link.' });
        }
        return;
      }

      if (msg.type === 'select_index') {
        const result = store.selectQueueIndex(activeCode, activeClientId, Number(msg.index));
        if (!result.ok) {
          ws.sendJson({ type: 'error', message: 'Unable to switch track.' });
          return;
        }
        broadcastRoom(result.room, 'track_selected', activeClientId, actorName);
        return;
      }

      if (msg.type === 'remove_item') {
        const result = store.removeQueueItem(activeCode, activeClientId, String(msg.uid || ''));
        if (result.ok) {
          broadcastRoom(result.room, 'queue_remove', activeClientId, actorName);
        }
        return;
      }

      if (msg.type === 'move_item') {
        const result = store.moveQueueItem(
          activeCode,
          activeClientId,
          Number(msg.fromIndex),
          Number(msg.toIndex),
        );
        if (result.ok) {
          broadcastRoom(result.room, 'queue_move', activeClientId, actorName);
        }
        return;
      }

      if (msg.type === 'ended') {
        const result = store.advanceNext(
          activeCode,
          activeClientId,
          msg.expectedIndex !== undefined ? Number(msg.expectedIndex) : undefined,
        );
        if (result.ok) {
          broadcastRoom(result.room, 'auto_advance', activeClientId, actorName);
        }
        return;
      }

      if (msg.type === 'set_control_mode') {
        const result = store.setControlMode(activeCode, activeClientId, msg.mode);
        if (!result.ok) {
          ws.sendJson({ type: 'error', message: 'Only the host can change room permissions.' });
          return;
        }
        broadcastRoom(result.room, 'control_mode_changed', activeClientId, actorName);
        return;
      }

      if (msg.type === 'stream_start') {
        const result = store.startHostStream(activeCode, activeClientId, msg.streamType, msg.name || actorName);
        if (!result.ok) {
          ws.sendJson({ type: 'error', message: 'A host stream is already active or you lack permission.' });
          return;
        }
        streamHostSockets.set(activeCode, { clientId: activeClientId, ws });
        broadcastRoom(result.room, 'stream_started', activeClientId, result.room.stream.streamerName);
        return;
      }

      if (msg.type === 'stream_stop') {
        const result = store.stopHostStream(activeCode, activeClientId);
        if (result.ok) {
          const hostEntry = streamHostSockets.get(activeCode);
          if (hostEntry && hostEntry.clientId === activeClientId) {
            streamHostSockets.delete(activeCode);
          }
          broadcastRoom(result.room, 'stream_stopped', activeClientId, actorName);
        }
        return;
      }

      if (msg.type === 'webrtc_join_stream') {
        const hostWs = getStreamHostSocket(room);
        if (!hostWs) {
          ws.sendJson({ type: 'error', message: 'No active host stream right now.' });
          return;
        }
        hostWs.sendJson({
          type: 'webrtc_viewer_ready',
          viewerId: activeClientId,
          viewerName: actorName,
        });
        return;
      }

      if (msg.type === 'webrtc_offer') {
        const targetWs = roomSockets.get(activeCode)?.get(String(msg.targetId || ''));
        if (targetWs) {
          targetWs.sendJson({
            type: 'webrtc_offer',
            fromId: activeClientId,
            fromName: actorName,
            sdp: msg.sdp,
          });
        }
        return;
      }

      if (msg.type === 'webrtc_answer') {
        const hostWs = getStreamHostSocket(room);
        const targetWs = hostWs || roomSockets.get(activeCode)?.get(String(msg.targetId || ''));
        if (targetWs) {
          targetWs.sendJson({
            type: 'webrtc_answer',
            fromId: activeClientId,
            sdp: msg.sdp,
          });
        }
        return;
      }

      if (msg.type === 'webrtc_ice') {
        const targetId = String(msg.targetId || '');
        const hostEntry = streamHostSockets.get(activeCode);
        const isSenderHost = hostEntry?.ws === ws || room.stream.streamerId === activeClientId;
        const targetWs = isSenderHost
          ? roomSockets.get(activeCode)?.get(targetId)
          : getStreamHostSocket(room) || roomSockets.get(activeCode)?.get(targetId);

        if (targetWs) {
          targetWs.sendJson({
            type: 'webrtc_ice',
            fromId: activeClientId,
            candidate: msg.candidate,
          });
        }
        return;
      }

      if (msg.type === 'chat') {
        const text = String(msg.text || '').trim().slice(0, 240);
        if (!text) return;
        broadcastToRoom(activeCode, {
          type: 'chat',
          id: crypto.randomUUID(),
          senderId: activeClientId,
          senderName: actorName,
          text,
          sentAtMs: Date.now(),
        });
      }
    });
  });

  const cleanupTimer = setInterval(() => {
    store.pruneEmptyRooms();
  }, 15 * 60 * 1000);
  cleanupTimer.unref();

  const pingTimer = setInterval(() => {
    for (const clients of roomSockets.values()) {
      for (const ws of clients.values()) {
        ws.ping();
      }
    }
  }, 30 * 1000);
  pingTimer.unref();

  return { httpServer, store };
}

const isMainModule =
  process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url;

if (isMainModule) {
  const port = Number(process.env.PORT || 3000);
  const host = process.env.HOST || '0.0.0.0';
  const { httpServer } = createSyncJamServer();
  httpServer.listen(port, host, () => {
    console.log(`SyncJam server listening on http://${host}:${port}`);
  });
}
