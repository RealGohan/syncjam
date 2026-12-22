# SyncJam

Listen to YouTube Music together across Android phones with **zero central servers**, **zero ads**, **private screen & app-isolated audio**, **multi-friend rooms**, and **real-time shared playback & seeking** — synced directly over WhatsApp and WebRTC.

> **Built with the help of AI:** SyncJam was designed, architected, and implemented with the assistance of AI ([Google Antigravity](https://antigravity.google)), evolving from a listen-together concept into a fully native, serverless Android P2P music jam app.

---

## Features

- **Zero-Server WhatsApp P2P (`SJ-OFFER` / `SJ-ANSWER`):** Connect directly phone-to-phone over 5G or Wi-Fi with no hosted backend, no cloud rooms, and no user accounts required.
- **Multi-Friend Jams:** Start with one friend and tap **+ Add Friend** anytime (without pausing the music) to invite Friend #2, Friend #3, and more into the same jam.
- **Strict App-Only Audio Capture (Private Screen & Apps):** Captures `48 kHz` stereo internal audio compressed 4:1 via `ImaAdpcmCodec` over WebRTC DataChannels, locked strictly to SyncJam's own UID (`AudioPlaybackCaptureConfiguration.Builder.addMatchingUid(Process.myUid())`). Screen video is never transmitted, and other apps on the host phone (Instagram Reels, WhatsApp voice notes, notifications, games) stay completely silent to listeners.
- **Built-In GeckoView (Firefox) Player + Optional uBlock Origin:** Embeds Mozilla GeckoView (`arm64-v8a`) with the official **uBlock Origin (`1.78.0`)** extension (toggleable on/off if you have YouTube Premium) and background-play visibility spoofing so queued YouTube Music songs keep playing ad-free even when your screen is off.
- **Native YouTube Music Account & Shared Playlists (`v1.5.2`):** Optionally sign into Google once from Home (or Host Jam): SyncJam saves your session cleanly, auto-closes the sign-in sheet, and fetches your playlists natively via Kotlin `OkHttpClient` (no browser UI exposed). Connected **Friends** also see the Host's synced playlist chips and can pick tracks, **Play All**, or **+ Queue All** right from their phone.
- **Shared Queue, Adaptive Audio Bandwidth & Real-Time SeekBar Sync:** Both Host and connected Friends can:
  - Switch live audio bandwidth (**Low 4G** `16 kHz Mono ~75 kbps`, **Medium** `24 kHz Stereo ~200 kbps`, **High** `48 kHz Stereo ~400 kbps`, or **Auto** adaptive mode) directly from the **Audio** chip inside **Now Playing** — manual selections lock immediately and persist across jams.
  - Search songs by name or paste YouTube / YouTube Music links (**Play Now** or **+ Add to Queue**) without any YouTube API key.
  - Pick songs directly from synced **Host Playlists** or open **YT Music Home** inside the host player.
  - Control **Play / Pause**, **Previous / Next**, scrub the live **SeekBar** in real time, or jump **`-10s` / `+10s`** together.
- **OEM & 5G Ready:** Includes `PARTIAL_WAKE_LOCK`, `WifiLock`, `AudioFocus`, lock-screen `MediaSession` controls, lazy GeckoRuntime startup, OxygenOS 15 safe initialization & crash reporting, `adjustResize` keyboard handling, Studio-Dark adaptive & round app icon, optional custom **5G Relay (TURN)** settings for strict symmetric carrier NATs, plus an optional Node.js Watch2Gether mode (`server/` & `web/`).

---

## How to Use & Join Each Other's Jams

Install the same `SyncJam` APK (`arm64-v8a`, Android 8.0+ / Hosting requires Android 10+) on your phone and your friends' phones from the **[Releases](../../releases)** page (or build from source below).

> **Tip for first launch:** On OnePlus (`OxygenOS`), `Nothing OS`, and Android 14/15 phones, tap the **Battery** button inside SyncJam (or open *App Info → Battery usage*) and set it to **Unrestricted** (+ *Allow background activity*) so audio continues uninterrupted when the screen turns off.

### 1. Host a Jam (Music Player Phone)
1. Open **SyncJam** and tap **Host a Jam**.
2. Approve microphone/notification prompts if asked, then tap **Start now** on Android's capture prompt *(if your phone asks between "Entire screen" and "A single app", choose **"Entire screen"** — SyncJam discards all screen pixels locally and only streams sound from SyncJam itself)*.
3. Wait a few seconds for **Invite #1 (`SJ-OFFER:...`)** to appear, then tap **Send on WhatsApp** and send it to your friend.

### 2. Join a Jam (Friend Phone)
1. Copy the Host's **`SJ-OFFER:...`** message from WhatsApp.
2. Open **SyncJam** and tap **Join a Friend**.
3. Tap **Paste**, then tap **Generate Reply Code**.
4. Once **`SJ-ANSWER:...`** is generated, tap **Send on WhatsApp** and send your reply back to the Host.

### 3. Complete the Link & Add More Friends
1. Back on the **Host** phone, copy the friend's **`SJ-ANSWER:...`** reply, tap **Paste**, and tap **Connect to Friend**.
2. Within a couple of seconds, status turns **Live**!
3. Want more friends in the same room? Tap **+ Add Friend** on the Host screen to generate **Invite #2**, **#3**, etc. and repeat Steps 2–3 without stopping playback.

### 4. Queue, Playlists, and Real-Time Seeking
- **(Optional) Sync Host Playlists & Premium:** Tap **YouTube Music Account** on Home (or **Sign In** inside Host Jam) to log into Google once. After signing in, SyncJam syncs your playlists automatically and closes the login sheet. Once signed in, tapping **YouTube Music Account** opens native options (**Refresh Playlists**, **Adblock (uBlock Origin)** toggle, **Switch Google Account**, **Sign Out**).
- Anyone in the jam (**Host or Friend**) can tap synced playlist chips to load songs, queue/play individual tracks, or tap **Play All** / **+ Queue All**.
- Or type any song name / paste a YouTube or YouTube Music link on **either phone**, then tap **Play Now** or **+ Add to Queue**.
- Anyone in the jam can tap **Play/Pause**, **Prev/Next**, **-10s / +10s**, or drag the **SeekBar** to jump anywhere in the track in real time.

---

## Recent Changes (`v1.5.6`)

- **Screen-Off Playback & Stuck-`0:00` Self-Healing (`SyncJamGeckoEngine.kt`, `BackgroundAudioGeckoView.kt`, `HostStreamService.kt`, `MainActivity.kt`):**
  - Prevented screen lock (`onSurfaceDestroyed` -> `GeckoSession.setActive(false)`) from halting background music: `MainActivity.onStop()` cleanly detaches the surface view and `HostStreamService` listens to `Intent.ACTION_SCREEN_OFF` / `ON` to reinforce `session.setActive(true)`, `PRIORITY_HIGH`, and automatic playback resume (`resume_if_active`).
  - Added `ContentDelegate` (`onCrash`/`onKill`) + `ProgressDelegate` + a `11s` stuck-load watchdog so killed content processes or stalled `0:00` tracks recover cleanly with a fresh `GeckoSession`.
  - Fixed `stopPlayback()` / `pauseAndParkIfIdle()` and `setUBlockEnabled()` so closing an idle `GeckoSession` or toggling **uBlock Origin** on/off updates the active `WebExtension` cleanly without leaving stale `about:blank` sessions on rejoin.

### Earlier in `v1.5.5` – `v1.5.2`

- **Fixed `AudioTrack` Pointer Crash on Android 16 (`v1.5.3`):** Synchronized `AudioTrack` lifecycle & writes, guaranteed ordered teardown before `release()`, added `STATE_INITIALIZED` checks and automatic recovery on Bluetooth route switches (`Nothing A001T` / Android 16), sequenced `'S2'` ADPCM framing + packet-loss concealment, and `USAGE_MEDIA` `JavaAudioDeviceModule` configuration.
- **Native InnerTube Playlist Sync & Fast Startup (`v1.5.2`):** Moved playlist/track calls into Kotlin `OkHttpClient` (fixing `HTTP 403`), removed eager background browser startup, auto-closed login, and added Studio-Dark adaptive app icons.

### Strict 5G NAT Troubleshooting
- Most Wi-Fi and mobile connections connect directly peer-to-peer.
- If **both** phones are behind strict symmetric 5G carrier NATs that block direct P2P:
  - Put **one** phone on Wi-Fi/Hotspot, **or**
  - Open **5G Relay (TURN)** on the Home screen on all phones and enter the same TURN relay URL, username, and credential (e.g., a free tier relay from Metered or self-hosted `coturn`).

---

## Architecture Deep Dive

Read **[HOW_IT_WORKS.md](./HOW_IT_WORKS.md)** for diagrams, WebRTC SDP/ICE compression details, IMA ADPCM packet framing, GeckoView + uBlock integration, and the complete project file map.

---

## Optional: Server / Browser Mode (`server/` & `web/`)

An optional zero-dependency Node.js `>= 20` Watch2Gether room sync server & mobile PWA client for desktop/iOS browsers is also included:

```bash
npm test
npm start
```

Optional environment variables: `PORT` (default `3000`), `YOUTUBE_API_KEY`, `TURN_URL`, `TURN_USERNAME`, `TURN_CREDENTIAL`.

---

## Building the Android APK from Source (`android/`)

### Prerequisites
- **JDK 17**
- **Android SDK** (`compileSdk = 34`, Build-Tools `34.0.0`, `minSdk = 26`, target ABI `arm64-v8a`)
- **Gradle 8.9** (or Android Studio Koala / Ladybug+)
- Internet connection on first build to fetch dependencies from Google, Maven Central, and Mozilla Maven (`https://maven.mozilla.org/maven2/`).

### Command Line Build
Create `android/local.properties` pointing to your Android SDK (`sdk.dir=/path/to/Android/Sdk`), then run:

```bash
gradle -p android assembleRelease --no-daemon
```

Output APK:
- `android/app/build/outputs/apk/release/app-release.apk`

---

## Credits & AI Disclosure

- Developed with the help of **AI ([Google Antigravity](https://antigravity.google))**.
- Powered by open-source technologies: [Mozilla GeckoView](https://firefox-source-docs.mozilla.org/mobile/android/geckoview/), [uBlock Origin](https://github.com/gorhill/uBlock), and [WebRTC Android SDK](https://github.com/webrtc-sdk/android).
