# How SyncJam Works (Without Any Central Server)

Most listen-together apps (Spotify Jam, Discord, Rave) rely on cloud servers for **three** jobs:
1. Finding and introducing two users' phones ("signaling / matchmaking").
2. Relaying audio/video traffic through cloud media servers.
3. Hosting shared rooms, accounts, and playback state.

SyncJam replaces all three so multiple friends can listen and control music together directly phone-to-phone with **zero hosted backend**.

> SyncJam was designed and built with the help of AI ([Google Antigravity](https://antigravity.google)).

---

## 1. High-Level Architecture (`v1.5.7`)

```text
  [Host Phone]                                           [Friend Phones #1, #2, ...]
  ------------                                           ---------------------------
  Built-in GeckoView + uBlock Origin                     WebRTC NetEq + Opus FEC/PLC -> 4x Buffer AudioTrack
  (music.youtube.com, background-play ext)               (USAGE_MEDIA A2DP) & Live Track / Queue / Playlists
         |
         +--- Native OkHttp InnerTube client (authenticated YouTube Music playlists)
         |
         v  Android AudioPlaybackCapture (-60 dBFS silence gate + 6ms fade-in)
            (USAGE_MEDIA + addMatchingUid(myUid))
            48 kHz stereo PCM -> other apps excluded -> WebRTC AudioBufferCallback (no mic)
         |
         v  LibWebRTC 48 kHz Stereo Opus Encoder (DTX + In-Band FEC, DSP bypassed)
            High: ~64 kbps | Balanced: ~36 kbps | Low 4G: ~20 kbps | Auto: 20-64 kbps
         |
         +--- WebRTC RTP Audio Track (SEND_ONLY -> RECV_ONLY Opus) --> Bluetooth A2DP / Speaker
         |
         +--- WebRTC DataChannel "control" (ordered) <--> Play/Pause/Skip, SeekBar, net_health,
                                                          set_audio_quality, Queue & Playlists JSON
```

---

## 2. How Phones Connect Without a Matchmaking Server

When phones sit behind 5G cellular NATs or home routers, neither initially knows the other's reachable IP/port. SyncJam avoids a signaling server in two steps:
1. **STUN candidate discovery (`WebRtcIceHelper.kt`):**
   Each phone briefly queries Google's public STUN servers (`stun.l.google.com:19302`, `stun1.l.google.com:19302`) to gather ICE network candidates, then talks directly peer-to-peer.
2. **WhatsApp as the signaling channel (`ServerlessSignalCodec.kt`):**
   - **Host** creates a `PeerConnection` (`serverless_1`, `serverless_2`, ...), compresses the SDP Offer with GZIP + Base64 into an `SJ-OFFER:...` invite, and shares it over WhatsApp.
   - **Friend** pastes `SJ-OFFER:...`, generates an `SJ-ANSWER:...` reply, and sends it back over WhatsApp.
   - **Host** pastes `SJ-ANSWER:...` into the active invite slot and finishes linking (`RTCPeerConnection` state $\rightarrow$ `CONNECTED`). Once connected, tapping **+ Add Friend** allocates the next invite slot without interrupting existing peers.

*(Fallback for symmetric carrier NATs: both phones can configure identical external relay credentials in **5G Relay (TURN)** on the Home screen via `WebRtcIceHelper.kt`.)*

---

## 3. App-Isolated Audio Capture & Low-Bandwidth Opus Streaming

1. **App-UID Locked Internal Audio Capture (`HostStreamService.kt`):**
   Android 10+ exposes `AudioPlaybackCaptureConfiguration`:
   - SyncJam configures `.addMatchingUsage(AudioAttributes.USAGE_MEDIA)` paired with `.addMatchingUid(Process.myUid())` (and `android:allowAudioPlaybackCapture="true"` in `AndroidManifest.xml`), capturing **only** audio emitted by SyncJam itself at **48,000 Hz stereo 16-bit PCM**.
   - Every other app on the Host phone (Instagram Reels, WhatsApp audio messages, calls, games) uses a different UID and is ignored by Android's audio mixer.
   - Instead of opening the device microphone, `HostStreamService` calls `audioInput.setUseAudioRecord(false)` and feeds 10 ms capture frames into WebRTC via `JavaAudioDeviceModule.AudioBufferCallback` with a `-60 dBFS` silence gate (clean digital zeros -> Opus DTX `~0–1 kbps` idle) and `6 ms` soft wake-up fade-in.
   - **Zero screen pixels leave the phone:** On Android 14+, `MainActivity` passes `MediaProjectionConfig.createConfigForDefaultDisplay()` and `HostStreamService` creates a tiny local `16x16` `ImageReader` `VirtualDisplay` that discards every dummy frame immediately (`acquireLatestImage()?.close()`). This prevents OxygenOS / Nothing OS from idling the `MediaProjection` when switching apps or locking the screen while keeping capture alive in background.
2. **48 kHz Stereo Opus RTP + NetEq Jitter Control (`WebRtcIceHelper.kt`, `ServerlessViewerService.kt`):**
   - Host streams over a `SEND_ONLY` Unified Plan RTP audio transceiver configured with `stereo=1;sprop-stereo=1;useinbandfec=1;usedtx=1`, software voice DSP filters disabled (`googEchoCancellation/AGC/NS/HPF = false`), and dynamic `RtpSender.setParameters` bitrate scaling (`Low 4G` ~20 kbps, `Balanced` ~36 kbps, `High` ~64 kbps, or `Auto` adapted via `inbound-rtp` `packetsLost` telemetry).
   - Friend's phone (`RECV_ONLY`) uses WebRTC's adaptive `NetEq` jitter buffer (`audioJitterBufferMaxPackets = 120`, `audioJitterBufferFastAccelerate = false`, `OpusGeneratePlc`), feeding a `4×` buffered `USAGE_MEDIA` / `CONTENT_TYPE_MUSIC` `WebRtcAudioTrack` with automatic `AudioTrackErrorCallback` recovery on Bluetooth HAL route changes.
   - `"control"` (`ordered = true` DataChannel): bidirectional JSON sync for `now_playing` (including live `positionMs` and `durationMs`), `transport`, `seek_to`, `seek_by`, `open_song`, `queue_play`, `queue_remove`, `queue_state` (including `listenerCount`), `playlists_state`, `playlist_open`, `playlist_tracks`, `playlist_queue_all`, `audio_quality`, `net_health`, and `notice`.

---

## 4. Built-In GeckoView Player, uBlock Origin, Playlists & Real-Time Seek

- **Keyless Song Search & Native Authenticated Playlists (`SongResolver.kt`):**
  - Direct YouTube / YouTube Music / Shorts / `youtu.be` links extract the video ID and fetch track metadata via YouTube's public oEmbed endpoint.
  - Text queries fetch `https://www.youtube.com/results?search_query=...&sp=EgIQAQ%3D%3D` and parse `ytInitialData` `videoRenderer` entries in Kotlin, resolving straight to `https://music.youtube.com/watch?v=<videoId>`.
  - **Authenticated Playlist Sync (`YtAccountBus` + `OkHttpClient`):** Once the host signs into Google inside `ytAccountPanel`, the WebExtension captures session cookies (`browser.cookies.getAll`), `SAPISID` / `__Secure-1PAPISID` / `__Secure-3PAPISID`, and `ytcfg` tokens once and stores a `YtAuthBundle`. All playlist/track fetches (`FEmusic_liked_playlists` / `VL...`) run directly in native Kotlin `OkHttpClient` with explicit `Origin: https://music.youtube.com`, `Referer`, matching `User-Agent`, and `SAPISIDHASH` headers — avoiding Firefox WebExtension `moz-extension://` `HTTP 403` errors and auto-refreshing session config when needed.
- **Real Firefox Engine (`SyncJamGeckoEngine.kt` & `BackgroundAudioGeckoView.kt`):**
  - Clean session lifecycle: `GeckoRuntime` initializes lazily when entering Sign-In or Hosting a Jam, closes idle `GeckoSession` instances via `stopPlayback()` / `pauseAndParkIfIdle()` so stale tabs aren't killed by OS memory pressure between jams, and uses `ContentDelegate` (`onCrash`/`onKill`), `ProgressDelegate`, and an `11s` `0:00` stuck-load watchdog to recreate crashed sessions automatically.
  - **Screen-off keep-alive:** `MainActivity.onStop()` detaches the window `SurfaceView`, and `HostStreamService` registers `ACTION_SCREEN_OFF` / `ACTION_SCREEN_ON` to call `reinforceBackgroundPlayback()`, re-asserting `GeckoSession.setActive(true)` and `PRIORITY_HIGH` after Android surface teardown.
  - Embeds `org.mozilla.geckoview:geckoview-arm64-v8a` with official signed `assets/ublock_origin.xpi` (`uBlock0@raymondhill.net`, toggleable on/off with live `WebExtension` handle refresh) installed via `WebExtensionController`.
  - Installs the built-in WebExtension `assets/syncjam_player/` (`manifest.json`, `background.js`, `content.js`):
    - Spoofs `document.hidden = false`, `visibilityState = 'visible'`, `hasFocus() = true`, and stops visibility/blur events at `document_start` so music keeps playing offscreen, while skipping account checks on `/watch` URLs so song switching has zero fetch delay.
    - Bridges `seek_to` / `seek_by` commands directly onto `<video>.currentTime` (with `MediaSession.seekTo` fallback) and emits `positionMs` / `durationMs` on `seeked`, `loadedmetadata`, and periodic drift ticks, paired with `MediaSession.Delegate.onPositionState`.
    - Runs `StripGeckoWebRtcAarTransform` in `android/app/build.gradle.kts` to remove overlapping `org/webrtc/*.class` entries inside GeckoView's AAR while preserving `Dav1dDecoder` and `org/webrtc/videoengine/*`.
- **Real-Time Client Seek UI (`MainActivity.kt`):**
  - Both Host and Friend cards interpolate local elapsed playback time smoothly every `500 ms` via `SystemClock.elapsedRealtime()`, throttle scrub drags (`280 ms`), and guard against stale in-flight `now_playing` packets right after a seek.

---

## 5. Background & OEM Compatibility Hardening

- **Foreground Services & Locks:** `mediaProjection` (`HostStreamService`) and `mediaPlayback` (`ServerlessViewerService`) acquire `PowerManager.PARTIAL_WAKE_LOCK` and `WifiManager.WifiLock`.
- **Media Focus & Lock-Screen Controls:** `HostStreamService` holds `AUDIOFOCUS_GAIN` (`USAGE_MEDIA`, `CONTENT_TYPE_MUSIC`) and updates a native Android `MediaSession` supporting play/pause/skip/seek (`ACTION_SEEK_TO`, `METADATA_KEY_DURATION`).
- **OxygenOS 15 Safety:** `BackgroundAudioGeckoView` is inflated lazily (never statically in `activity_main.xml` at cold start), `useLegacyPackaging = true` packages Gecko native libraries cleanly, and `SyncJamApplication` + `:crash` (`CrashReportActivity.kt`) capture unhandled startup errors cleanly.
- **Play Protect Clean Footprint:** External browser helpers and `BIND_NOTIFICATION_LISTENER_SERVICE` / `SYSTEM_ALERT_WINDOW` were removed completely since all playback runs inside SyncJam.

---

## 6. Project File Map

### Android App (`android/app/src/main/`)
- `kotlin/com/syncjam/app/MainActivity.kt` — Studio-Dark UI, WhatsApp share/paste flows, multi-friend invite controls, auto-closing Google Sign-In sheet + native YT Account dialog, shared Host/Friend playlist pickers, shared `SeekBar` + `±10s` logic, OEM battery prompt, separate `hostPlayerWebView` / `ytAuthWebView` containers, optional Server WebView.
- `kotlin/com/syncjam/app/HostStreamService.kt` — Host service: UID-locked `AudioPlaybackCapture` -> WebRTC `AudioBufferCallback` (no mic), `16x16` local keep-alive `VirtualDisplay`, `SEND_ONLY` Opus RTP broadcast + optional `MODE_SERVER` DataChannel fallback, multi-peer rooms, shared queue, synced Host playlists over WebRTC, `AudioFocus`/`MediaSession`.
- `kotlin/com/syncjam/app/ServerlessViewerService.kt` — Friend listener service: `RECV_ONLY` Opus RTP audio via WebRTC `NetEq` + `4×` `USAGE_MEDIA` `WebRtcAudioTrack` with auto BT recovery + `"control"` DataChannel, `AudioFocusRequest`, WakeLock/WifiLock, optimistic seek sync, shared Host playlist browsing & queue control.
- `kotlin/com/syncjam/app/SyncJamGeckoEngine.kt` — Lazy singleton `GeckoRuntime` + `GeckoSession`, uBlock Origin `.xpi` + `syncjam_player` installer, native messaging bridge, idle parking, cookie sign-out cleanup, `MediaSession.Delegate`.
- `kotlin/com/syncjam/app/BackgroundAudioGeckoView.kt` — `GeckoView` subclass keeping active session priority alive offscreen.
- `kotlin/com/syncjam/app/SongResolver.kt` — `NowPlayingInfo` (`livePositionMs`), `SharedQueueItem`, `YtAccountBus`, `YtAuthBundle`, YouTube URL parser, oEmbed + `ytInitialData` search, and native Kotlin `OkHttpClient` InnerTube playlist/track fetcher.
- `kotlin/com/syncjam/app/ServerlessSignalCodec.kt` — `SJ-OFFER:` / `SJ-ANSWER:` GZIP + Base64 codec.
- `kotlin/com/syncjam/app/ImaAdpcmCodec.kt` — `AudioQualityTier` (`20–64 kbps` Opus), `AudioQualityMode`, and IMA ADPCM codec retained for optional Server Mode (`web/adpcm.js`).
- `kotlin/com/syncjam/app/WebRtcIceHelper.kt` — STUN/TURN configuration parser, `USAGE_MEDIA` `PeerConnectionFactory` / `JavaAudioDeviceModule` (`4×` playout buffer, `AudioBufferCallback`, music DSP bypass), Opus SDP tuner (`stereo=1`, `usedtx=1`, `useinbandfec=1`), `RtpSender` bitrate scaler, optional `maxRetransmitTimeMs = 180` Server Mode DataChannel helper, and `SimplePeerConnectionObserver` / `SimpleSdpObserver`.
- `kotlin/com/syncjam/app/SyncJamApplication.kt` & `CrashReportActivity.kt` — Global exception logger and isolated `:crash` diagnostic dialog.
- `assets/syncjam_player/{manifest.json,background.js,content.js}` — Built-in WebExtension handling visibility spoofing, prompt dismissal, metadata/duration sync, and seeking.
- `assets/ublock_origin.xpi` — Official signed uBlock Origin (`1.78.0`) package.

### Optional Server & Browser Client (`server/`, `web/`, `tests/`)
- `server/{index.js,websocket.js,roomStore.js,youtube.js}` — Zero-dependency Node HTTP + WebSocket signaling/room server.
- `web/{index.html,app.js,adpcm.js,styles.css,manifest.webmanifest}` — Mobile PWA / browser Watch2Gether client.
- `tests/syncjam.test.js` — Unit and WebSocket integration test suite (`npm test`).
