import { WebAudioPcmPlayer } from '/adpcm.js';

const STORAGE_KEYS = {
  clientId: 'syncjam.clientId',
  displayName: 'syncjam.displayName',
  lastRoom: 'syncjam.lastRoom',
};

const state = {
  clientId: loadOrCreateClientId(),
  roomCode: null,
  roomState: null,
  ws: null,
  reconnectTimer: null,
  driftTimer: null,
  clockOffsetMs: 0,
  ytApiReady: false,
  player: null,
  loadedVideoId: null,
  suppressPlayerEventsUntilMs: 0,
  userInteracted: false,
  pendingSharedUrl: null,
  iceServers: [{ urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] }],
  // WebRTC Host Stream state
  localMediaStream: null,
  hostPeerConnections: new Map(), // viewerId -> RTCPeerConnection
  viewerPeerConnection: null,
  activeStreamKey: null,
  pcmPlayer: new WebAudioPcmPlayer(),
};

const el = {
  lobbyView: document.getElementById('lobbyView'),
  roomView: document.getElementById('roomView'),
  displayNameInput: document.getElementById('displayNameInput'),
  createRoomBtn: document.getElementById('createRoomBtn'),
  roomCodeInput: document.getElementById('roomCodeInput'),
  joinRoomBtn: document.getElementById('joinRoomBtn'),
  lobbyError: document.getElementById('lobbyError'),
  pendingShareBanner: document.getElementById('pendingShareBanner'),
  pendingShareText: document.getElementById('pendingShareText'),
  connDot: document.getElementById('connDot'),
  roomCodeLabel: document.getElementById('roomCodeLabel'),
  copyCodeBtn: document.getElementById('copyCodeBtn'),
  syncStatusBadge: document.getElementById('syncStatusBadge'),
  hostStreamBtn: document.getElementById('hostStreamBtn'),
  shareRoomBtn: document.getElementById('shareRoomBtn'),
  leaveRoomBtn: document.getElementById('leaveRoomBtn'),
  lobbyServerSettingsBtn: document.getElementById('lobbyServerSettingsBtn'),
  roomServerSettingsBtn: document.getElementById('roomServerSettingsBtn'),
  streamPlayerWrap: document.getElementById('streamPlayerWrap'),
  remoteStreamVideo: document.getElementById('remoteStreamVideo'),
  hostLocalStreamCard: document.getElementById('hostLocalStreamCard'),
  openChromeYtBtn: document.getElementById('openChromeYtBtn'),
  stopStreamOverlayBtn: document.getElementById('stopStreamOverlayBtn'),
  streamHostLabel: document.getElementById('streamHostLabel'),
  streamUnmuteBtn: document.getElementById('streamUnmuteBtn'),
  emptyPlayerOverlay: document.getElementById('emptyPlayerOverlay'),
  unmuteOverlayBtn: document.getElementById('unmuteOverlayBtn'),
  nowPlayingTitle: document.getElementById('nowPlayingTitle'),
  nowPlayingAuthor: document.getElementById('nowPlayingAuthor'),
  syncNowBtn: document.getElementById('syncNowBtn'),
  nextTrackBtn: document.getElementById('nextTrackBtn'),
  addUrlForm: document.getElementById('addUrlForm'),
  videoInput: document.getElementById('videoInput'),
  pasteBtn: document.getElementById('pasteBtn'),
  roomNotice: document.getElementById('roomNotice'),
  queueCount: document.getElementById('queueCount'),
  peopleCount: document.getElementById('peopleCount'),
  queueList: document.getElementById('queueList'),
  searchForm: document.getElementById('searchForm'),
  searchQueryInput: document.getElementById('searchQueryInput'),
  searchHintText: document.getElementById('searchHintText'),
  searchResultsList: document.getElementById('searchResultsList'),
  controlModeDesc: document.getElementById('controlModeDesc'),
  toggleControlModeBtn: document.getElementById('toggleControlModeBtn'),
  participantsList: document.getElementById('participantsList'),
  chatFeed: document.getElementById('chatFeed'),
  chatForm: document.getElementById('chatForm'),
  chatInput: document.getElementById('chatInput'),
};

function loadOrCreateClientId() {
  const existing = localStorage.getItem(STORAGE_KEYS.clientId);
  if (existing) return existing;
  const fresh = crypto.randomUUID ? crypto.randomUUID() : `c_${Math.random().toString(36).slice(2)}`;
  localStorage.setItem(STORAGE_KEYS.clientId, fresh);
  return fresh;
}

function getPlatformName() {
  if (window.SyncJamAndroidBridge) return 'android-app';
  const ua = navigator.userAgent || '';
  if (/iPhone|iPad|iPod/i.test(ua)) return 'ios';
  if (/Android/i.test(ua)) return 'android-web';
  return 'web';
}

function getDisplayName() {
  const val = el.displayNameInput.value.trim();
  const resolved = val || localStorage.getItem(STORAGE_KEYS.displayName) || 'Listener';
  localStorage.setItem(STORAGE_KEYS.displayName, resolved);
  return resolved;
}

function showNotice(text, durationMs = 4500) {
  el.roomNotice.textContent = text;
  el.roomNotice.hidden = false;
  clearTimeout(showNotice._timer);
  showNotice._timer = setTimeout(() => {
    el.roomNotice.hidden = true;
  }, durationMs);
}

function showLobbyError(text) {
  el.lobbyError.textContent = text;
  el.lobbyError.hidden = !text;
}

function serverNowMs() {
  return Date.now() + state.clockOffsetMs;
}

function expectedRoomPositionSec(room) {
  if (!room || room.currentIndex < 0) return 0;
  if (!room.isPlaying) return room.positionSec || 0;
  const elapsed = Math.max(0, (serverNowMs() - room.updatedAtMs) / 1000);
  return Math.max(0, (room.positionSec || 0) + elapsed);
}

function sendWs(payload) {
  if (!state.ws || state.ws.readyState !== WebSocket.OPEN) return false;
  state.ws.send(JSON.stringify(payload));
  return true;
}

function enterRoomUi(code) {
  state.roomCode = code;
  localStorage.setItem(STORAGE_KEYS.lastRoom, code);
  el.roomCodeLabel.textContent = code;
  el.lobbyView.hidden = true;
  el.roomView.hidden = false;
  const url = new URL(window.location.href);
  url.searchParams.set('room', code);
  window.history.replaceState({}, '', url.toString());
  connectWebSocket(code);
}

function leaveRoomUi() {
  stopWebTabBroadcast(false);
  if (window.SyncJamAndroidBridge && typeof window.SyncJamAndroidBridge.stopHostStream === 'function') {
    window.SyncJamAndroidBridge.stopHostStream();
  }
  closeViewerPeerConnection();
  state.roomCode = null;
  state.roomState = null;
  state.loadedVideoId = null;
  localStorage.removeItem(STORAGE_KEYS.lastRoom);
  clearTimeout(state.reconnectTimer);
  clearInterval(state.driftTimer);
  if (state.ws) {
    state.ws.close(1000);
    state.ws = null;
  }
  if (state.player && typeof state.player.stopVideo === 'function') {
    state.player.stopVideo();
  }
  el.roomView.hidden = true;
  el.lobbyView.hidden = false;
  const url = new URL(window.location.href);
  url.searchParams.delete('room');
  window.history.replaceState({}, '', url.toString());
}

function connectWebSocket(code) {
  clearTimeout(state.reconnectTimer);
  if (state.ws) {
    state.ws.onclose = null;
    state.ws.close();
  }

  const wsProto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
  const wsUrl = `${wsProto}//${window.location.host}/ws`;
  el.connDot.className = 'dot';
  el.syncStatusBadge.textContent = 'Connecting…';

  const ws = new WebSocket(wsUrl);
  state.ws = ws;

  ws.onopen = () => {
    el.connDot.className = 'dot connected';
    sendWs({ type: 'ping', t0: Date.now() });
    sendWs({
      type: 'join',
      code,
      clientId: state.clientId,
      name: getDisplayName(),
      platform: getPlatformName(),
    });
  };

  ws.onmessage = async (event) => {
    let msg;
    try {
      msg = JSON.parse(event.data);
    } catch {
      return;
    }

    if (msg.type === 'pong') {
      const rtt = Math.max(0, Date.now() - Number(msg.t0 || Date.now()));
      state.clockOffsetMs = Number(msg.serverNowMs) - (Date.now() - rtt / 2);
      return;
    }

    if (msg.type === 'error') {
      if (msg.code === 'ROOM_NOT_FOUND') {
        leaveRoomUi();
        showLobbyError(msg.message || 'Room not found.');
      } else {
        showNotice(msg.message || 'Action rejected');
      }
      return;
    }

    if (msg.type === 'joined' || msg.type === 'state') {
      if (Array.isArray(msg.iceServers) && msg.iceServers.length > 0) {
        state.iceServers = msg.iceServers;
      }
      if (msg.state) {
        applyRemoteRoomState(msg.state, msg.reason, msg.actorName);
      }
      if (msg.type === 'joined' && state.pendingSharedUrl) {
        const queued = state.pendingSharedUrl;
        state.pendingSharedUrl = null;
        el.pendingShareBanner.hidden = true;
        sendWs({ type: 'add_video', url: queued });
      }
      return;
    }

    if (msg.type === 'webrtc_viewer_ready') {
      await handleWebRtcViewerReady(msg.viewerId);
      return;
    }

    if (msg.type === 'webrtc_offer') {
      await handleWebRtcOffer(msg.fromId, msg.sdp);
      return;
    }

    if (msg.type === 'webrtc_answer') {
      await handleWebRtcAnswer(msg.fromId, msg.sdp);
      return;
    }

    if (msg.type === 'webrtc_ice') {
      await handleWebRtcIce(msg.fromId, msg.candidate);
      return;
    }

    if (msg.type === 'chat') {
      appendChatMessage(msg.senderName, msg.text);
    }
  };

  ws.onclose = () => {
    el.connDot.className = 'dot disconnected';
    el.syncStatusBadge.textContent = 'Reconnecting…';
    if (state.roomCode === code) {
      state.reconnectTimer = setTimeout(() => connectWebSocket(code), 2000);
    }
  };
}

function applyRemoteRoomState(room, reason, actorName) {
  state.roomState = room;
  renderRoomUi(room);
  syncStreamMode(room);

  if (room.stream?.active) {
    el.syncStatusBadge.textContent =
      room.stream.streamerId === state.clientId
        ? 'Streaming Live (Host)'
        : `Watching ${room.stream.streamerName}`;
    return;
  }

  if (reason && actorName && reason !== 'participant_joined' && reason !== 'participant_left') {
    const labels = {
      play: `${actorName} resumed playback`,
      pause: `${actorName} paused playback`,
      seek: `${actorName} sought playback`,
      queue_add: `${actorName} added a track`,
      track_selected: `${actorName} switched track`,
      auto_advance: 'Playing next track in queue',
      stream_stopped: `${actorName} stopped host stream`,
    };
    if (labels[reason]) {
      el.syncStatusBadge.textContent = labels[reason];
    }
  } else {
    el.syncStatusBadge.textContent = room.isPlaying ? 'Synced • Playing' : 'Synced • Paused';
  }

  syncYouTubePlayer(room);
}

/* ==================== WebRTC Host Stream & Viewer ==================== */

function syncStreamMode(room) {
  const stream = room?.stream;
  const isActive = Boolean(stream?.active);

  if (!isActive) {
    el.streamPlayerWrap.hidden = true;
    el.hostLocalStreamCard.hidden = true;
    el.streamUnmuteBtn.hidden = true;
    el.hostStreamBtn.textContent = 'Stream 1 Acct';
    closeViewerPeerConnection();
    return;
  }

  // Pause YouTube IFrame when a Host Stream takes over
  if (state.player && typeof state.player.pauseVideo === 'function') {
    state.suppressPlayerEventsUntilMs = Date.now() + 1500;
    state.player.pauseVideo();
  }

  el.streamPlayerWrap.hidden = false;
  el.emptyPlayerOverlay.hidden = true;
  el.unmuteOverlayBtn.hidden = true;
  el.streamHostLabel.textContent = `${stream.streamerName} • 1-Account Stream`;

  const isLocalHost = stream.streamerId === state.clientId;
  if (isLocalHost) {
    el.hostStreamBtn.textContent = 'Stop Stream';
    el.hostLocalStreamCard.hidden = false;
    el.streamUnmuteBtn.hidden = true;
    closeViewerPeerConnection();
    return;
  }

  el.hostStreamBtn.textContent = 'Live Stream';
  el.hostLocalStreamCard.hidden = true;

  const streamKey = `${stream.streamerId}:${stream.startedAtMs}`;
  if (state.activeStreamKey !== streamKey) {
    state.activeStreamKey = streamKey;
    closeViewerPeerConnection(false);
    sendWs({ type: 'webrtc_join_stream' });
  }
}

function closeViewerPeerConnection(clearKey = true) {
  if (clearKey) state.activeStreamKey = null;
  if (state.viewerPeerConnection) {
    state.viewerPeerConnection.close();
    state.viewerPeerConnection = null;
  }
  el.remoteStreamVideo.srcObject = null;
  state.pcmPlayer.reset();
}

async function handleWebRtcOffer(fromId, sdp) {
  closeViewerPeerConnection(false);
  const pc = new RTCPeerConnection({ iceServers: state.iceServers });
  state.viewerPeerConnection = pc;

  pc.onicecandidate = (event) => {
    if (event.candidate) {
      sendWs({
        type: 'webrtc_ice',
        targetId: fromId,
        candidate: {
          candidate: event.candidate.candidate,
          sdpMid: event.candidate.sdpMid,
          sdpMLineIndex: event.candidate.sdpMLineIndex,
        },
      });
    }
  };

  pc.ontrack = (event) => {
    const [remoteStream] = event.streams;
    if (remoteStream) {
      el.remoteStreamVideo.srcObject = remoteStream;
      el.remoteStreamVideo.muted = !state.userInteracted;
      el.remoteStreamVideo.play().catch(() => {
        el.streamUnmuteBtn.hidden = false;
      });
      if (!state.userInteracted) {
        el.streamUnmuteBtn.hidden = false;
      }
    }
  };

  pc.ondatachannel = (event) => {
    const channel = event.channel;
    if (channel.label === 'audio-pcm') {
      channel.binaryType = 'arraybuffer';
      channel.onmessage = (msgEvent) => {
        if (!state.pcmPlayer.isRunning()) {
          el.streamUnmuteBtn.hidden = false;
        }
        state.pcmPlayer.enqueuePacket(msgEvent.data);
      };
    }
  };

  await pc.setRemoteDescription(new RTCSessionDescription({ type: 'offer', sdp }));
  const answer = await pc.createAnswer();
  await pc.setLocalDescription(answer);
  sendWs({
    type: 'webrtc_answer',
    targetId: fromId,
    sdp: answer.sdp,
  });
}

async function startWebTabBroadcast() {
  if (!navigator.mediaDevices || typeof navigator.mediaDevices.getDisplayMedia !== 'function') {
    showNotice('Tab streaming requires a desktop browser or the SyncJam Android app.');
    return;
  }
  try {
    const mediaStream = await navigator.mediaDevices.getDisplayMedia({
      video: { frameRate: { ideal: 15, max: 30 }, width: { max: 1280 }, height: { max: 720 } },
      audio: true,
    });
    state.localMediaStream = mediaStream;
    const videoTrack = mediaStream.getVideoTracks()[0];
    if (videoTrack) {
      videoTrack.onended = () => stopWebTabBroadcast(true);
    }
    sendWs({ type: 'stream_start', streamType: 'web-tab', name: getDisplayName() });
  } catch (err) {
    showNotice(err?.message || 'Screen share cancelled.');
  }
}

function stopWebTabBroadcast(notifyServer = true) {
  for (const pc of state.hostPeerConnections.values()) {
    pc.close();
  }
  state.hostPeerConnections.clear();
  if (state.localMediaStream) {
    state.localMediaStream.getTracks().forEach((t) => t.stop());
    state.localMediaStream = null;
  }
  if (notifyServer && state.roomState?.stream?.streamerId === state.clientId) {
    sendWs({ type: 'stream_stop' });
  }
}

async function handleWebRtcViewerReady(viewerId) {
  if (!state.localMediaStream || !viewerId) return;
  const existing = state.hostPeerConnections.get(viewerId);
  if (existing) existing.close();

  const pc = new RTCPeerConnection({ iceServers: state.iceServers });
  state.hostPeerConnections.set(viewerId, pc);

  state.localMediaStream.getTracks().forEach((track) => {
    pc.addTrack(track, state.localMediaStream);
  });

  pc.onicecandidate = (event) => {
    if (event.candidate) {
      sendWs({
        type: 'webrtc_ice',
        targetId: viewerId,
        candidate: {
          candidate: event.candidate.candidate,
          sdpMid: event.candidate.sdpMid,
          sdpMLineIndex: event.candidate.sdpMLineIndex,
        },
      });
    }
  };

  const offer = await pc.createOffer();
  await pc.setLocalDescription(offer);
  sendWs({
    type: 'webrtc_offer',
    targetId: viewerId,
    sdp: offer.sdp,
  });
}

async function handleWebRtcAnswer(fromId, sdp) {
  const pc = state.hostPeerConnections.get(fromId);
  if (!pc) return;
  await pc.setRemoteDescription(new RTCSessionDescription({ type: 'answer', sdp }));
}

async function handleWebRtcIce(fromId, candidate) {
  if (!candidate) return;
  const pc = state.hostPeerConnections.get(fromId) || state.viewerPeerConnection;
  if (!pc) return;
  try {
    await pc.addIceCandidate(new RTCIceCandidate(candidate));
  } catch {
    // Ignore stale ICE candidates
  }
}

/* ==================== Watch2Gether YouTube Player ==================== */

function ensureYouTubePlayer(videoId, startSeconds, shouldPlay) {
  if (!state.ytApiReady || !window.YT || !window.YT.Player) return;

  if (!state.player) {
    state.suppressPlayerEventsUntilMs = Date.now() + 2500;
    state.loadedVideoId = videoId;
    state.player = new window.YT.Player('ytPlayerMount', {
      videoId,
      playerVars: {
        autoplay: shouldPlay ? 1 : 0,
        mute: state.userInteracted ? 0 : 1,
        playsinline: 1,
        enablejsapi: 1,
        rel: 0,
        origin: window.location.origin,
      },
      events: {
        onReady: () => {
          if (!state.roomState?.currentVideo || state.roomState?.stream?.active) return;
          const targetSec = expectedRoomPositionSec(state.roomState);
          state.suppressPlayerEventsUntilMs = Date.now() + 2000;
          if (!state.userInteracted) {
            state.player.mute();
            el.unmuteOverlayBtn.hidden = false;
          }
          if (state.roomState.isPlaying) {
            state.player.loadVideoById({ videoId: state.roomState.currentVideo.videoId, startSeconds: targetSec });
          } else {
            state.player.cueVideoById({ videoId: state.roomState.currentVideo.videoId, startSeconds: targetSec });
          }
        },
        onStateChange: handlePlayerStateChange,
        onError: handlePlayerError,
      },
    });
    return;
  }

  syncYouTubePlayer(state.roomState);
}

function syncYouTubePlayer(room) {
  if (!room || room.stream?.active) return;
  if (!room.currentVideo) {
    el.emptyPlayerOverlay.hidden = false;
    el.unmuteOverlayBtn.hidden = true;
    state.loadedVideoId = null;
    if (state.player && typeof state.player.stopVideo === 'function') {
      state.suppressPlayerEventsUntilMs = Date.now() + 1500;
      state.player.stopVideo();
    }
    return;
  }

  el.emptyPlayerOverlay.hidden = true;
  const targetVideoId = room.currentVideo.videoId;
  const targetSec = expectedRoomPositionSec(room);

  if (!state.player) {
    ensureYouTubePlayer(targetVideoId, targetSec, room.isPlaying);
    return;
  }

  if (typeof state.player.getPlayerState !== 'function') return;

  if (state.loadedVideoId !== targetVideoId) {
    state.loadedVideoId = targetVideoId;
    state.suppressPlayerEventsUntilMs = Date.now() + 2500;
    if (!state.userInteracted) {
      state.player.mute();
      el.unmuteOverlayBtn.hidden = false;
    }
    if (room.isPlaying) {
      state.player.loadVideoById({ videoId: targetVideoId, startSeconds: targetSec });
    } else {
      state.player.cueVideoById({ videoId: targetVideoId, startSeconds: targetSec });
    }
    return;
  }

  const ytState = state.player.getPlayerState();
  const localPos = typeof state.player.getCurrentTime === 'function' ? state.player.getCurrentTime() : targetSec;
  const drift = Math.abs(localPos - targetSec);

  if (drift > 2.2) {
    state.suppressPlayerEventsUntilMs = Date.now() + 1500;
    state.player.seekTo(targetSec, true);
  }

  if (room.isPlaying && ytState !== window.YT.PlayerState.PLAYING && ytState !== window.YT.PlayerState.BUFFERING) {
    state.suppressPlayerEventsUntilMs = Date.now() + 1500;
    if (!state.userInteracted && typeof state.player.mute === 'function') {
      state.player.mute();
      el.unmuteOverlayBtn.hidden = false;
    }
    state.player.playVideo();
  } else if (!room.isPlaying && ytState === window.YT.PlayerState.PLAYING) {
    state.suppressPlayerEventsUntilMs = Date.now() + 1500;
    state.player.pauseVideo();
  }
}

function handlePlayerStateChange(event) {
  if (!state.roomState || !state.roomState.currentVideo || state.roomState.stream?.active) return;

  if (event.data === window.YT.PlayerState.PLAYING && state.player.isMuted() && !state.userInteracted) {
    el.unmuteOverlayBtn.hidden = false;
  }

  if (event.data === window.YT.PlayerState.ENDED) {
    sendWs({ type: 'ended', expectedIndex: state.roomState.currentIndex });
    return;
  }

  if (Date.now() < state.suppressPlayerEventsUntilMs) return;

  const canControl =
    state.roomState.controlMode === 'everyone' || state.roomState.hostId === state.clientId;
  if (!canControl) {
    syncYouTubePlayer(state.roomState);
    return;
  }

  const currentSec = typeof state.player.getCurrentTime === 'function' ? state.player.getCurrentTime() : 0;
  if (event.data === window.YT.PlayerState.PLAYING) {
    state.userInteracted = true;
    el.unmuteOverlayBtn.hidden = true;
    sendWs({ type: 'play', positionSec: currentSec });
  } else if (event.data === window.YT.PlayerState.PAUSED) {
    sendWs({ type: 'pause', positionSec: currentSec });
  }
}

function handlePlayerError(event) {
  const code = event?.data;
  if (code === 101 || code === 150) {
    showNotice('This uploader disabled external embeds. Tap Next or use Stream 1 Acct.', 7000);
  } else if (code === 153) {
    showNotice('YouTube embed configuration error (153). Reload or check Referrer-Policy.', 7000);
  } else {
    showNotice(`YouTube player error (${code}). Try another video or skip.`, 6000);
  }
}

function startDriftMonitor() {
  clearInterval(state.driftTimer);
  state.driftTimer = setInterval(() => {
    if (!state.roomState || state.roomState.stream?.active || !state.roomState.isPlaying || !state.player) return;
    if (typeof state.player.getCurrentTime !== 'function') return;
    if (Date.now() < state.suppressPlayerEventsUntilMs) return;

    const expected = expectedRoomPositionSec(state.roomState);
    const local = state.player.getCurrentTime();
    const drift = Math.abs(local - expected);
    if (drift > 2.2) {
      state.suppressPlayerEventsUntilMs = Date.now() + 1500;
      state.player.seekTo(expected, true);
      el.syncStatusBadge.textContent = `Re-synced (±${drift.toFixed(1)}s)`;
    } else {
      el.syncStatusBadge.textContent = `In sync • ±${drift.toFixed(1)}s`;
    }
  }, 2500);
}

function renderRoomUi(room) {
  if (room.stream?.active) {
    el.nowPlayingTitle.textContent = `Live Host Stream • ${room.stream.streamerName}`;
    el.nowPlayingAuthor.textContent = 'Streaming 1 account output over WebRTC';
  } else {
    const current = room.currentVideo;
    el.nowPlayingTitle.textContent = current ? current.title : 'No track selected';
    el.nowPlayingAuthor.textContent = current
      ? `${current.author} • added by ${current.addedBy}`
      : 'Paste a YouTube link or tap Stream 1 Acct';
  }

  el.queueCount.textContent = String(room.queue.length);
  el.peopleCount.textContent = String(room.participants.length);

  el.queueList.innerHTML = '';
  if (room.queue.length === 0) {
    const empty = document.createElement('li');
    empty.className = 'card muted-card';
    empty.textContent = 'Queue is empty. Paste a YouTube or YouTube Music URL above.';
    el.queueList.appendChild(empty);
  } else {
    room.queue.forEach((item, index) => {
      const li = document.createElement('li');
      li.className = `queue-item${index === room.currentIndex ? ' is-active' : ''}`;

      const img = document.createElement('img');
      img.className = 'queue-thumb';
      img.src = item.thumbnail;
      img.alt = item.title;
      img.onclick = () => {
        state.userInteracted = true;
        sendWs({ type: 'select_index', index });
      };

      const info = document.createElement('div');
      info.className = 'queue-info';
      info.onclick = () => {
        state.userInteracted = true;
        sendWs({ type: 'select_index', index });
      };

      const title = document.createElement('div');
      title.className = 'queue-title';
      title.textContent = item.title;

      const sub = document.createElement('div');
      sub.className = 'queue-sub';
      sub.textContent = `${item.author} • ${item.addedBy}`;

      info.append(title, sub);

      const actions = document.createElement('div');
      actions.className = 'queue-actions';

      const removeBtn = document.createElement('button');
      removeBtn.className = 'mini-icon-btn';
      removeBtn.type = 'button';
      removeBtn.textContent = '✕';
      removeBtn.title = 'Remove from queue';
      removeBtn.onclick = () => sendWs({ type: 'remove_item', uid: item.uid });

      actions.appendChild(removeBtn);
      li.append(img, info, actions);
      el.queueList.appendChild(li);
    });
  }

  const isHost = room.hostId === state.clientId;
  el.toggleControlModeBtn.hidden = !isHost;
  el.toggleControlModeBtn.textContent =
    room.controlMode === 'everyone' ? 'Switch to Host Only' : 'Allow Everyone';
  el.controlModeDesc.textContent =
    room.controlMode === 'everyone'
      ? 'Anyone in the room can queue & control playback'
      : 'Only the host can change tracks or pause/seek';

  el.participantsList.innerHTML = '';
  room.participants.forEach((p) => {
    const li = document.createElement('li');
    li.className = 'participant-row';
    const nameSpan = document.createElement('span');
    nameSpan.textContent = p.id === state.clientId ? `${p.name} (You)` : p.name;
    const tag = document.createElement('span');
    tag.className = 'badge-tag';
    tag.textContent = p.id === room.hostId ? `Host • ${p.platform}` : p.platform;
    li.append(nameSpan, tag);
    el.participantsList.appendChild(li);
  });
}

function appendChatMessage(sender, text) {
  const row = document.createElement('div');
  row.className = 'chat-line';
  const nameEl = document.createElement('span');
  nameEl.className = 'chat-sender';
  nameEl.textContent = sender;
  const msgEl = document.createElement('span');
  msgEl.textContent = text;
  row.append(nameEl, msgEl);
  el.chatFeed.appendChild(row);
  el.chatFeed.scrollTop = el.chatFeed.scrollHeight;
}

window.onYouTubeIframeAPIReady = () => {
  state.ytApiReady = true;
  if (state.roomState?.currentVideo && !state.roomState?.stream?.active && !state.player) {
    ensureYouTubePlayer(
      state.roomState.currentVideo.videoId,
      expectedRoomPositionSec(state.roomState),
      state.roomState.isPlaying,
    );
  }
};

window.SyncJamNative = {
  onSharedUrl(sharedText) {
    if (!sharedText || typeof sharedText !== 'string') return;
    const match = sharedText.match(/https?:\/\/\S+/i);
    const cleaned = match ? match[0] : sharedText.trim();
    if (state.roomCode && state.ws?.readyState === WebSocket.OPEN) {
      el.videoInput.value = cleaned;
      sendWs({ type: 'add_video', url: cleaned });
      el.videoInput.value = '';
      showNotice('Added shared YouTube link to queue');
    } else {
      state.pendingSharedUrl = cleaned;
      el.pendingShareText.textContent = cleaned;
      el.pendingShareBanner.hidden = false;
    }
  },
};

el.createRoomBtn.addEventListener('click', async () => {
  state.userInteracted = true;
  await state.pcmPlayer.resume().catch(() => {});
  showLobbyError('');
  try {
    const res = await fetch('/api/rooms', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: getDisplayName() }),
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || 'Could not create room');
    enterRoomUi(data.code);
  } catch (err) {
    showLobbyError(err.message || 'Server error');
  }
});

el.joinRoomBtn.addEventListener('click', async () => {
  state.userInteracted = true;
  await state.pcmPlayer.resume().catch(() => {});
  showLobbyError('');
  const code = el.roomCodeInput.value.trim().toUpperCase();
  if (code.length < 4) {
    showLobbyError('Enter a valid 6-character room code.');
    return;
  }
  try {
    const res = await fetch(`/api/rooms/${encodeURIComponent(code)}`);
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || 'Room not found');
    enterRoomUi(data.state.code);
  } catch (err) {
    showLobbyError(err.message || 'Unable to join room');
  }
});

el.hostStreamBtn.addEventListener('click', async () => {
  state.userInteracted = true;
  await state.pcmPlayer.resume().catch(() => {});
  if (!state.roomCode) return;

  const stream = state.roomState?.stream;
  if (stream?.active) {
    if (stream.streamerId === state.clientId) {
      if (window.SyncJamAndroidBridge && typeof window.SyncJamAndroidBridge.stopHostStream === 'function') {
        window.SyncJamAndroidBridge.stopHostStream();
      } else {
        stopWebTabBroadcast(true);
      }
    } else {
      showNotice(`${stream.streamerName} is currently streaming.`);
    }
    return;
  }

  if (window.SyncJamAndroidBridge && typeof window.SyncJamAndroidBridge.startHostStream === 'function') {
    window.SyncJamAndroidBridge.startHostStream(
      window.location.origin,
      state.roomCode,
      state.clientId,
      getDisplayName(),
      JSON.stringify(state.iceServers),
    );
    return;
  }

  await startWebTabBroadcast();
});

el.openChromeYtBtn.addEventListener('click', () => {
  const url = 'https://music.youtube.com';
  if (window.SyncJamAndroidBridge && typeof window.SyncJamAndroidBridge.openInFirefox === 'function') {
    window.SyncJamAndroidBridge.openInFirefox(url);
  } else if (window.SyncJamAndroidBridge && typeof window.SyncJamAndroidBridge.openInChrome === 'function') {
    window.SyncJamAndroidBridge.openInChrome(url);
  } else {
    window.open(url, '_blank', 'noopener,noreferrer');
  }
});

el.stopStreamOverlayBtn.addEventListener('click', () => {
  if (window.SyncJamAndroidBridge && typeof window.SyncJamAndroidBridge.stopHostStream === 'function') {
    window.SyncJamAndroidBridge.stopHostStream();
  } else {
    stopWebTabBroadcast(true);
  }
});

el.streamUnmuteBtn.addEventListener('click', async () => {
  state.userInteracted = true;
  await state.pcmPlayer.resume().catch(() => {});
  el.remoteStreamVideo.muted = false;
  el.remoteStreamVideo.play().catch(() => {});
  el.streamUnmuteBtn.hidden = true;
});

el.addUrlForm.addEventListener('submit', (e) => {
  e.preventDefault();
  state.userInteracted = true;
  const raw = el.videoInput.value.trim();
  if (!raw) return;
  sendWs({ type: 'add_video', url: raw });
  el.videoInput.value = '';
});

el.pasteBtn.addEventListener('click', async () => {
  try {
    const text = await navigator.clipboard.readText();
    if (text) el.videoInput.value = text.trim();
  } catch {
    el.videoInput.focus();
    showNotice('Long-press the box to paste your link.');
  }
});

el.unmuteOverlayBtn.addEventListener('click', () => {
  state.userInteracted = true;
  el.unmuteOverlayBtn.hidden = true;
  if (state.player && typeof state.player.unMute === 'function') {
    state.player.unMute();
    state.player.setVolume(100);
    if (state.roomState?.isPlaying) {
      const target = expectedRoomPositionSec(state.roomState);
      state.suppressPlayerEventsUntilMs = Date.now() + 1200;
      state.player.seekTo(target, true);
      state.player.playVideo();
    }
  }
});

el.syncNowBtn.addEventListener('click', () => {
  state.userInteracted = true;
  if (state.roomState?.stream?.active) {
    closeViewerPeerConnection(false);
    sendWs({ type: 'webrtc_join_stream' });
    el.syncStatusBadge.textContent = 'Reconnecting stream…';
    return;
  }
  if (!state.roomState?.currentVideo || !state.player) return;
  const target = expectedRoomPositionSec(state.roomState);
  state.suppressPlayerEventsUntilMs = Date.now() + 1500;
  state.player.seekTo(target, true);
  if (state.roomState.isPlaying) state.player.playVideo();
  el.syncStatusBadge.textContent = 'Synced now';
});

el.nextTrackBtn.addEventListener('click', () => {
  state.userInteracted = true;
  if (!state.roomState) return;
  sendWs({ type: 'ended', expectedIndex: state.roomState.currentIndex });
});

el.copyCodeBtn.addEventListener('click', async () => {
  if (!state.roomCode) return;
  try {
    await navigator.clipboard.writeText(state.roomCode);
    showNotice(`Copied room code ${state.roomCode}`);
  } catch {
    showNotice(`Room code: ${state.roomCode}`);
  }
});

el.shareRoomBtn.addEventListener('click', async () => {
  if (!state.roomCode) return;
  const inviteUrl = `${window.location.origin}/?room=${state.roomCode}`;
  if (navigator.share) {
    try {
      await navigator.share({
        title: `Join SyncJam Room ${state.roomCode}`,
        text: `Watch & listen with me in SyncJam room ${state.roomCode}`,
        url: inviteUrl,
      });
      return;
    } catch {
      // Fallback to clipboard
    }
  }
  try {
    await navigator.clipboard.writeText(inviteUrl);
    showNotice('Invite link copied!');
  } catch {
    showNotice(inviteUrl);
  }
});

el.leaveRoomBtn.addEventListener('click', leaveRoomUi);

el.toggleControlModeBtn.addEventListener('click', () => {
  if (!state.roomState) return;
  const next = state.roomState.controlMode === 'everyone' ? 'host_only' : 'everyone';
  sendWs({ type: 'set_control_mode', mode: next });
});

el.searchForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  const q = el.searchQueryInput.value.trim();
  if (!q) return;
  try {
    const res = await fetch(`/api/search?q=${encodeURIComponent(q)}`);
    const data = await res.json();
    el.searchResultsList.innerHTML = '';
    if (!data.enabled) {
      el.searchHintText.textContent =
        data.message || 'Set YOUTUBE_API_KEY on the server for direct search, or open YT Music and share a song link.';
      return;
    }
    if (!data.results.length) {
      el.searchHintText.textContent = 'No embeddable videos found for that search.';
      return;
    }
    data.results.forEach((video) => {
      const li = document.createElement('li');
      li.className = 'queue-item';
      const img = document.createElement('img');
      img.className = 'queue-thumb';
      img.src = video.thumbnail;
      img.alt = video.title;
      const info = document.createElement('div');
      info.className = 'queue-info';
      const title = document.createElement('div');
      title.className = 'queue-title';
      title.textContent = video.title;
      const sub = document.createElement('div');
      sub.className = 'queue-sub';
      sub.textContent = video.author;
      info.append(title, sub);
      const addBtn = document.createElement('button');
      addBtn.className = 'btn btn-primary small-btn';
      addBtn.type = 'button';
      addBtn.textContent = 'Add';
      addBtn.onclick = () => {
        state.userInteracted = true;
        sendWs({ type: 'add_video', video });
        showNotice(`Added "${video.title}"`);
      };
      li.append(img, info, addBtn);
      el.searchResultsList.appendChild(li);
    });
  } catch {
    showNotice('Search request failed.');
  }
});

el.chatForm.addEventListener('submit', (e) => {
  e.preventDefault();
  const text = el.chatInput.value.trim();
  if (!text) return;
  sendWs({ type: 'chat', text });
  el.chatInput.value = '';
});

document.querySelectorAll('.tab-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    const target = btn.dataset.tab;
    document.querySelectorAll('.tab-btn').forEach((b) => b.classList.toggle('active', b === btn));
    document.getElementById('tabQueue').hidden = target !== 'queue';
    document.getElementById('tabSearch').hidden = target !== 'search';
    document.getElementById('tabPeople').hidden = target !== 'people';
  });
});

(function init() {
  const savedName = localStorage.getItem(STORAGE_KEYS.displayName);
  if (savedName) el.displayNameInput.value = savedName;

  if (window.SyncJamAndroidBridge && typeof window.SyncJamAndroidBridge.openServerSettings === 'function') {
    el.lobbyServerSettingsBtn.hidden = false;
    el.roomServerSettingsBtn.hidden = false;
    const openNativeSettings = () => window.SyncJamAndroidBridge.openServerSettings();
    el.lobbyServerSettingsBtn.addEventListener('click', openNativeSettings);
    el.roomServerSettingsBtn.addEventListener('click', openNativeSettings);
  }

  const params = new URLSearchParams(window.location.search);
  const urlRoom = params.get('room');
  const urlShare = params.get('share');
  if (urlShare) {
    window.SyncJamNative.onSharedUrl(urlShare);
  }
  if (urlRoom) {
    el.roomCodeInput.value = urlRoom.toUpperCase();
    enterRoomUi(urlRoom.toUpperCase());
  }
  startDriftMonitor();
})();
