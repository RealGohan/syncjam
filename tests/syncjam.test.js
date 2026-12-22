import test from 'node:test';
import assert from 'node:assert/strict';
import zlib from 'node:zlib';
import { extractYouTubeVideoId, resolveYouTubeVideo, searchYouTube } from '../server/youtube.js';
import { RoomStore } from '../server/roomStore.js';
import { buildIceServers, createSyncJamServer } from '../server/index.js';
import { decodeImaAdpcmPacket, encodeImaAdpcmPacket } from '../web/adpcm.js';

function nextWsMessage(ws, predicate = () => true, timeoutMs = 4000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      ws.removeEventListener('message', onMsg);
      reject(new Error('Timed out waiting for WebSocket message'));
    }, timeoutMs);

    const onMsg = (event) => {
      const parsed = JSON.parse(event.data);
      if (predicate(parsed)) {
        clearTimeout(timer);
        ws.removeEventListener('message', onMsg);
        resolve(parsed);
      }
    };
    ws.addEventListener('message', onMsg);
  });
}

test('extractYouTubeVideoId supports YouTube, YouTube Music, Shorts, youtu.be, and raw IDs', () => {
  assert.equal(extractYouTubeVideoId('dQw4w9WgXcQ'), 'dQw4w9WgXcQ');
  assert.equal(extractYouTubeVideoId('https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s'), 'dQw4w9WgXcQ');
  assert.equal(extractYouTubeVideoId('https://music.youtube.com/watch?v=dQw4w9WgXcQ&si=abc'), 'dQw4w9WgXcQ');
  assert.equal(extractYouTubeVideoId('https://youtu.be/dQw4w9WgXcQ?si=xyz'), 'dQw4w9WgXcQ');
  assert.equal(extractYouTubeVideoId('https://youtube.com/shorts/dQw4w9WgXcQ'), 'dQw4w9WgXcQ');
  assert.equal(extractYouTubeVideoId('https://youtube.com/live/dQw4w9WgXcQ'), 'dQw4w9WgXcQ');
  assert.equal(extractYouTubeVideoId('https://example.com/watch?v=dQw4w9WgXcQ'), null);
  assert.equal(extractYouTubeVideoId('not-a-valid-id'), null);
});

test('resolveYouTubeVideo uses oEmbed metadata and falls back gracefully on failure', async () => {
  const mockSuccess = async () => ({
    ok: true,
    json: async () => ({ title: 'Test Song', author_name: 'Test Artist' }),
  });
  const okVideo = await resolveYouTubeVideo('https://music.youtube.com/watch?v=dQw4w9WgXcQ', mockSuccess);
  assert.equal(okVideo.videoId, 'dQw4w9WgXcQ');
  assert.equal(okVideo.title, 'Test Song');
  assert.equal(okVideo.author, 'Test Artist');

  const mockFail = async () => {
    throw new Error('offline');
  };
  const fallback = await resolveYouTubeVideo('dQw4w9WgXcQ', mockFail);
  assert.equal(fallback.videoId, 'dQw4w9WgXcQ');
  assert.equal(fallback.title, 'YouTube Video (dQw4w9WgXcQ)');
});

test('searchYouTube handles missing key and mocked YouTube Data API results', async () => {
  const disabled = await searchYouTube('lofi beats', '');
  assert.equal(disabled.enabled, false);
  assert.deepEqual(disabled.results, []);

  const mockApi = async () => ({
    ok: true,
    json: async () => ({
      items: [
        {
          id: { videoId: '5qap5aO4i9A' },
          snippet: {
            title: 'lofi hip hop radio',
            channelTitle: 'Lofi Girl',
            thumbnails: { medium: { url: 'https://i.ytimg.com/vi/5qap5aO4i9A/mqdefault.jpg' } },
          },
        },
      ],
    }),
  });
  const enabled = await searchYouTube('lofi', 'fake-key', mockApi);
  assert.equal(enabled.enabled, true);
  assert.equal(enabled.results.length, 1);
  assert.equal(enabled.results[0].videoId, '5qap5aO4i9A');
});

test('RoomStore manages queue, host handover, permissions, and double-advance protection', () => {
  let fakeNow = 10000;
  const store = new RoomStore(() => fakeNow);
  const room = store.createRoom('Alex');

  store.addParticipant(room.code, 'c1', 'Alex', 'android-app');
  store.addParticipant(room.code, 'c2', 'Sam', 'ios');
  assert.equal(room.hostId, 'c1');

  const v1 = { videoId: 'aaaaaaaaaaa', title: 'Track 1', author: 'A' };
  const v2 = { videoId: 'bbbbbbbbbbb', title: 'Track 2', author: 'B' };
  store.enqueueVideo(room.code, 'c1', v1);
  store.enqueueVideo(room.code, 'c2', v2);

  assert.equal(room.currentIndex, 0);
  assert.equal(room.isPlaying, true);

  fakeNow += 5000;
  assert.equal(store.effectivePosition(room), 5);

  // Restrict to host_only -> c2 cannot pause
  assert.equal(store.setControlMode(room.code, 'c2', 'host_only').ok, false);
  assert.equal(store.setControlMode(room.code, 'c1', 'host_only').ok, true);
  assert.equal(store.updatePlayback(room.code, 'c2', { isPlaying: false, positionSec: 5 }).ok, false);

  // Both clients send 'ended' for index 0 -> only advances once to index 1
  assert.equal(store.advanceNext(room.code, 'c1', 0).ok, true);
  assert.equal(room.currentIndex, 1);
  assert.equal(store.advanceNext(room.code, 'c2', 0).ok, false);
  assert.equal(room.currentIndex, 1);

  // Host leaves -> Sam becomes host
  store.removeParticipant(room.code, 'c1');
  assert.equal(room.hostId, 'c2');
});

test('IMA ADPCM codec round-trips stereo 48kHz audio accurately and rejects invalid packets', () => {
  const sampleRate = 48000;
  const channels = 2;
  const frameCount = 960;
  const input = new Int16Array(frameCount * channels);
  for (let i = 0; i < frameCount; i += 1) {
    input[i * 2] = Math.round(Math.sin((2 * Math.PI * 440 * i) / sampleRate) * 12000);
    input[i * 2 + 1] = Math.round(Math.cos((2 * Math.PI * 660 * i) / sampleRate) * 10000);
  }

  const encoded = encodeImaAdpcmPacket(input, channels, sampleRate);
  assert.equal(encoded[0], 0x53);
  assert.equal(encoded[1], 0x4a);

  const decoded = decodeImaAdpcmPacket(encoded);
  assert.ok(decoded);
  assert.equal(decoded.channels, channels);
  assert.equal(decoded.sampleRate, sampleRate);
  assert.equal(decoded.frameCount, frameCount);

  let totalAbsDiff = 0;
  for (let i = 0; i < input.length; i += 1) {
    totalAbsDiff += Math.abs(decoded.pcm[i] - input[i]);
  }
  const avgDiff = totalAbsDiff / input.length;
  assert.ok(avgDiff < 250, `Expected low quantization error, got ${avgDiff}`);
  assert.equal(decodeImaAdpcmPacket(new Uint8Array([1, 2, 3])), null);

  // Verify sequenced 'S2' packet format emitted by Android host decodes cleanly.
  const seqPacket = new Uint8Array(encoded.length + 4);
  seqPacket.set(encoded.subarray(0, 12), 0);
  seqPacket[1] = 0x32;
  new DataView(seqPacket.buffer).setUint32(12, 42, true);
  seqPacket.set(encoded.subarray(12), 16);
  const decodedSeq = decodeImaAdpcmPacket(seqPacket);
  assert.ok(decodedSeq);
  assert.equal(decodedSeq.frameCount, frameCount);
  assert.deepEqual(decodedSeq.pcm, decoded.pcm);
});

test('Serverless WhatsApp GZIP+Base64 signal code stays compact and extracts cleanly from chat text', () => {
  const sampleSdp = [
    'v=0',
    'o=- 123456789 2 IN IP4 127.0.0.1',
    's=-',
    't=0 0',
    'a=group:BUNDLE 0 1',
    'm=video 9 UDP/TLS/RTP/SAVPF 96',
    'a=candidate:1 1 UDP 2130706431 192.168.1.50 54321 typ host',
    'a=candidate:2 1 UDP 1694498815 203.0.113.10 54322 typ srflx raddr 192.168.1.50 rport 54321',
  ].join('\r\n');

  const jsonBytes = Buffer.from(JSON.stringify({ v: 1, sdp: sampleSdp }), 'utf8');
  const compressed = zlib.gzipSync(jsonBytes);
  const b64 = compressed.toString('base64url');
  const whatsappMessage = `Join my SyncJam stream:\nSJ-OFFER:${b64}\nTap Copy and paste in SyncJam!`;

  const match = whatsappMessage.match(/(SJ-(?:OFFER|ANSWER):[A-Za-z0-9_=-]+)/);
  assert.ok(match);
  assert.ok(match[1].length < 500);

  const token = match[1].replace(/^SJ-OFFER:/, '');
  const decodedJson = JSON.parse(zlib.gunzipSync(Buffer.from(token, 'base64url')).toString('utf8'));
  assert.equal(decodedJson.v, 1);
  assert.equal(decodedJson.sdp, sampleSdp);
});

test('buildIceServers includes default STUN and optional TURN configuration', () => {
  const defaultIce = buildIceServers({});
  assert.equal(defaultIce.length, 1);
  assert.ok(defaultIce[0].urls.includes('stun:stun.l.google.com:19302'));

  const withTurn = buildIceServers({
    TURN_URL: 'turn:relay.example.com:3478,turns:relay.example.com:5349',
    TURN_USERNAME: 'u1',
    TURN_CREDENTIAL: 'p1',
  });
  assert.equal(withTurn.length, 2);
  assert.deepEqual(withTurn[1].urls, ['turn:relay.example.com:3478', 'turns:relay.example.com:5349']);
  assert.equal(withTurn[1].username, 'u1');
  assert.equal(withTurn[1].credential, 'p1');
});

test('RoomStore manages host stream lock and clears stream when host disconnects', () => {
  const store = new RoomStore(() => 5000);
  const room = store.createRoom('Alex');
  store.addParticipant(room.code, 'c1', 'Alex', 'android-app');
  store.addParticipant(room.code, 'c2', 'Sam', 'android-app');

  const started = store.startHostStream(room.code, 'c1', 'android-host');
  assert.equal(started.ok, true);
  assert.equal(room.stream.active, true);
  assert.equal(room.stream.streamerId, 'c1');

  const hijacked = store.startHostStream(room.code, 'c2', 'android-host');
  assert.equal(hijacked.ok, false);
  assert.equal(hijacked.reason, 'stream_already_active');

  store.removeParticipant(room.code, 'c1');
  assert.equal(room.stream.active, false);
  assert.equal(room.stream.streamerId, null);
});

test('End-to-end WebSocket WebRTC signaling for dedicated Android HostStreamService and Android viewer', async () => {
  const { httpServer } = createSyncJamServer();
  await new Promise((resolve) => httpServer.listen(0, '127.0.0.1', resolve));
  const { port } = httpServer.address();
  const baseHttp = `http://127.0.0.1:${port}`;
  const baseWs = `ws://127.0.0.1:${port}/ws`;

  let hostWebViewWs;
  let hostServiceWs;
  let friendWs;

  try {
    const iceRes = await fetch(`${baseHttp}/api/ice-config`);
    assert.equal(iceRes.status, 200);
    const iceData = await iceRes.json();
    assert.ok(Array.isArray(iceData.iceServers));

    const createRes = await fetch(`${baseHttp}/api/rooms`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: 'Alex' }),
    });
    const { code } = await createRes.json();

    hostWebViewWs = new WebSocket(baseWs);
    hostServiceWs = new WebSocket(baseWs);
    friendWs = new WebSocket(baseWs);
    await Promise.all([
      new Promise((resolve) => hostWebViewWs.addEventListener('open', resolve)),
      new Promise((resolve) => hostServiceWs.addEventListener('open', resolve)),
      new Promise((resolve) => friendWs.addEventListener('open', resolve)),
    ]);

    const hostWebJoinedP = nextWsMessage(hostWebViewWs, (m) => m.type === 'joined');
    hostWebViewWs.send(JSON.stringify({ type: 'join', code, name: 'Alex', platform: 'android-app', clientId: 'host-1' }));
    await hostWebJoinedP;

    const friendJoinedP = nextWsMessage(friendWs, (m) => m.type === 'joined');
    friendWs.send(JSON.stringify({ type: 'join', code, name: 'Sam', platform: 'android-app', clientId: 'friend-1' }));
    await friendJoinedP;

    // Dedicated HostStreamService attaches to the same clientId without duplicating participants
    const attachedP = nextWsMessage(hostServiceWs, (m) => m.type === 'stream_host_attached');
    hostServiceWs.send(JSON.stringify({ type: 'attach_stream_host', code, clientId: 'host-1', name: 'Alex' }));
    const attached = await attachedP;
    assert.equal(attached.state.participants.length, 2);

    // HostService starts streaming -> friend receives state with stream.active === true
    const friendSawStartP = nextWsMessage(friendWs, (m) => m.type === 'state' && m.reason === 'stream_started');
    hostServiceWs.send(JSON.stringify({ type: 'stream_start', streamType: 'android-host', name: 'Alex' }));
    const startState = await friendSawStartP;
    assert.equal(startState.state.stream.active, true);
    assert.equal(startState.state.stream.streamerId, 'host-1');

    // Friend sends webrtc_join_stream -> routed to HostService socket (not WebView)
    const hostSawViewerReadyP = nextWsMessage(hostServiceWs, (m) => m.type === 'webrtc_viewer_ready');
    friendWs.send(JSON.stringify({ type: 'webrtc_join_stream' }));
    const viewerReady = await hostSawViewerReadyP;
    assert.equal(viewerReady.viewerId, 'friend-1');

    // Offer / Answer / ICE relay
    const friendSawOfferP = nextWsMessage(friendWs, (m) => m.type === 'webrtc_offer');
    hostServiceWs.send(JSON.stringify({ type: 'webrtc_offer', targetId: 'friend-1', sdp: 'v=0-offer' }));
    const offer = await friendSawOfferP;
    assert.equal(offer.sdp, 'v=0-offer');

    const hostSawAnswerP = nextWsMessage(hostServiceWs, (m) => m.type === 'webrtc_answer');
    friendWs.send(JSON.stringify({ type: 'webrtc_answer', targetId: 'host-1', sdp: 'v=0-answer' }));
    const answer = await hostSawAnswerP;
    assert.equal(answer.sdp, 'v=0-answer');

    const friendSawIceP = nextWsMessage(friendWs, (m) => m.type === 'webrtc_ice');
    hostServiceWs.send(JSON.stringify({ type: 'webrtc_ice', targetId: 'friend-1', candidate: { candidate: 'cand-1' } }));
    const iceToFriend = await friendSawIceP;
    assert.equal(iceToFriend.candidate.candidate, 'cand-1');

    const hostSawIceP = nextWsMessage(hostServiceWs, (m) => m.type === 'webrtc_ice');
    friendWs.send(JSON.stringify({ type: 'webrtc_ice', targetId: 'host-1', candidate: { candidate: 'cand-2' } }));
    const iceToHost = await hostSawIceP;
    assert.equal(iceToHost.candidate.candidate, 'cand-2');

    // Closing HostService socket automatically stops stream for friend
    const friendSawStopP = nextWsMessage(friendWs, (m) => m.type === 'state' && m.reason === 'stream_stopped');
    hostServiceWs.close();
    const stoppedState = await friendSawStopP;
    assert.equal(stoppedState.state.stream.active, false);
  } finally {
    hostWebViewWs?.close();
    hostServiceWs?.close();
    friendWs?.close();
    await new Promise((resolve) => httpServer.close(resolve));
  }
});

test('End-to-end HTTP + WebSocket room sync between Android and iOS clients', async () => {
  const mockFetch = async () => ({
    ok: true,
    json: async () => ({ title: 'Synced Song', author_name: 'Sync Artist' }),
  });
  const { httpServer } = createSyncJamServer({ fetchImpl: mockFetch });

  await new Promise((resolve) => httpServer.listen(0, '127.0.0.1', resolve));
  const { port } = httpServer.address();
  const baseHttp = `http://127.0.0.1:${port}`;
  const baseWs = `ws://127.0.0.1:${port}/ws`;

  let wsAndroid;
  let wsIos;

  try {
    // Static page serves Referrer-Policy required by YouTube IFrame embeds
    const pageRes = await fetch(`${baseHttp}/`);
    assert.equal(pageRes.status, 200);
    assert.equal(pageRes.headers.get('referrer-policy'), 'strict-origin-when-cross-origin');

    // Create room via REST
    const createRes = await fetch(`${baseHttp}/api/rooms`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: 'Alex' }),
    });
    assert.equal(createRes.status, 201);
    const { code } = await createRes.json();
    assert.match(code, /^[A-Z0-9]{6}$/);

    // Missing room returns 404
    const missingRes = await fetch(`${baseHttp}/api/rooms/ZZZZZZ`);
    assert.equal(missingRes.status, 404);

    // Connect two WebSocket clients
    wsAndroid = new WebSocket(baseWs);
    wsIos = new WebSocket(baseWs);
    await Promise.all([
      new Promise((resolve) => wsAndroid.addEventListener('open', resolve)),
      new Promise((resolve) => wsIos.addEventListener('open', resolve)),
    ]);

    // Join room
    const androidJoinedP = nextWsMessage(wsAndroid, (m) => m.type === 'joined');
    wsAndroid.send(JSON.stringify({ type: 'join', code, name: 'Alex', platform: 'android-app', clientId: 'a1' }));
    await androidJoinedP;

    const iosJoinedP = nextWsMessage(wsIos, (m) => m.type === 'joined');
    const androidSawJoinP = nextWsMessage(wsAndroid, (m) => m.type === 'state' && m.reason === 'participant_joined');
    wsIos.send(JSON.stringify({ type: 'join', code, name: 'Sam', platform: 'ios', clientId: 'i1' }));
    const iosJoined = await iosJoinedP;
    await androidSawJoinP;
    assert.equal(iosJoined.state.participants.length, 2);

    // Android adds a YouTube Music video -> iOS receives synced track state
    const iosSawTrackP = nextWsMessage(wsIos, (m) => m.type === 'state' && m.reason === 'queue_add');
    wsAndroid.send(JSON.stringify({ type: 'add_video', url: 'https://music.youtube.com/watch?v=dQw4w9WgXcQ' }));
    const iosState = await iosSawTrackP;
    assert.equal(iosState.state.currentVideo.videoId, 'dQw4w9WgXcQ');
    assert.equal(iosState.state.currentVideo.title, 'Synced Song');
    assert.equal(iosState.state.isPlaying, true);

    // iOS pauses at 42.5s -> Android receives pause state
    const androidSawPauseP = nextWsMessage(wsAndroid, (m) => m.type === 'state' && m.reason === 'pause');
    wsIos.send(JSON.stringify({ type: 'pause', positionSec: 42.5 }));
    const pauseBroadcast = await androidSawPauseP;
    assert.equal(pauseBroadcast.state.isPlaying, false);
    assert.equal(pauseBroadcast.state.positionSec, 42.5);

    // Chat broadcast works
    const iosSawChatP = nextWsMessage(wsIos, (m) => m.type === 'chat');
    wsAndroid.send(JSON.stringify({ type: 'chat', text: 'Great track!' }));
    const chatMsg = await iosSawChatP;
    assert.equal(chatMsg.senderName, 'Alex');
    assert.equal(chatMsg.text, 'Great track!');
  } finally {
    wsAndroid?.close();
    wsIos?.close();
    await new Promise((resolve) => httpServer.close(resolve));
  }
});
