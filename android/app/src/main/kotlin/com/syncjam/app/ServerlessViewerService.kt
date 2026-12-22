package com.syncjam.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

object ViewerStreamBus {
    data class UiState(
        val active: Boolean = false,
        val status: String = "Idle",
        val answerCode: String? = null,
        val connected: Boolean = false,
        val listenerCount: Int = 1,
        val muted: Boolean = false,
        val nowPlaying: NowPlayingInfo = NowPlayingInfo(),
        val activeQueueItem: SharedQueueItem? = null,
        val queue: List<SharedQueueItem> = emptyList(),
        val currentQueueIndex: Int = -1,
        val hostAccountSignedIn: Boolean = false,
        val hostAccountLabel: String = "",
        val hostPlaylists: List<PlaylistSummary> = emptyList(),
        val loadingPlaylistId: String? = null,
        val selectedPlaylistId: String? = null,
        val selectedPlaylistTitle: String = "",
        val selectedPlaylistTracks: List<PlaylistTrackItem> = emptyList(),
        val playlistError: String? = null,
        val audioQualityMode: String = AudioQualityMode.AUTO.id,
        val activeAudioTier: String = AudioQualityTier.HIGH.id,
        val notice: String? = null,
        val error: String? = null
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    var currentState = UiState()
        private set
    private var listener: ((UiState) -> Unit)? = null
    internal var activeService: ServerlessViewerService? = null

    fun setListener(cb: ((UiState) -> Unit)?) {
        listener = cb
        cb?.let { callback ->
            mainHandler.post { callback(currentState) }
        }
    }

    internal fun update(transform: (UiState) -> UiState) {
        val updated = transform(currentState)
        currentState = updated
        listener?.let { callback ->
            mainHandler.post { callback(updated) }
        }
    }

    fun setMuted(muted: Boolean) {
        activeService?.setAudioMuted(muted)
    }

    fun sendTransport(cmd: String) {
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "transport")
            put("cmd", cmd)
        })
    }

    fun seekTo(positionMs: Long) {
        val clamped = maxOf(0L, positionMs)
        val nowMs = SystemClock.elapsedRealtime()
        update { state ->
            val dur = state.nowPlaying.durationMs
            val target = if (dur > 0L) clamped.coerceAtMost(dur) else clamped
            state.copy(
                nowPlaying = state.nowPlaying.copy(
                    positionMs = target,
                    positionUpdatedAtMs = nowMs
                )
            )
        }
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "seek_to")
            put("positionMs", clamped)
        })
    }

    fun seekBy(deltaMs: Long) {
        val nowMs = SystemClock.elapsedRealtime()
        update { state ->
            val cur = state.nowPlaying.livePositionMs(nowMs)
            val dur = state.nowPlaying.durationMs
            val target = if (dur > 0L) (cur + deltaMs).coerceIn(0L, dur) else maxOf(0L, cur + deltaMs)
            state.copy(
                nowPlaying = state.nowPlaying.copy(
                    positionMs = target,
                    positionUpdatedAtMs = nowMs
                )
            )
        }
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "seek_by")
            put("deltaMs", deltaMs)
        })
    }

    fun requestSong(queryOrUrl: String, playNow: Boolean) {
        val trimmed = queryOrUrl.trim()
        if (trimmed.isEmpty()) return
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "open_song")
            put("queryOrUrl", trimmed)
            put("playNow", playNow)
            put("addedBy", "Friend")
        })
    }

    fun playOrQueuePlaylistTrack(track: PlaylistTrackItem, playNow: Boolean) {
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "open_song")
            put("queryOrUrl", track.url)
            put("playNow", playNow)
            put("addedBy", "Friend")
            put("title", track.title)
            put("artist", track.artist)
        })
    }

    fun openHostPlaylist(playlistId: String) {
        val trimmed = playlistId.trim()
        if (trimmed.isEmpty()) return
        val title = currentState.hostPlaylists.firstOrNull { it.id == trimmed }?.title.orEmpty()
        update {
            it.copy(
                loadingPlaylistId = trimmed,
                selectedPlaylistId = trimmed,
                selectedPlaylistTitle = title.ifBlank { it.selectedPlaylistTitle },
                playlistError = null
            )
        }
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "playlist_open")
            put("playlistId", trimmed)
        })
    }

    fun closeHostPlaylist() {
        update {
            it.copy(
                loadingPlaylistId = null,
                selectedPlaylistId = null,
                selectedPlaylistTitle = "",
                selectedPlaylistTracks = emptyList(),
                playlistError = null
            )
        }
    }

    fun queueHostPlaylist(playlistId: String, playNow: Boolean) {
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "playlist_queue_all")
            put("playlistId", playlistId)
            put("playNow", playNow)
        })
    }

    fun playQueueIndex(index: Int) {
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "queue_play")
            put("index", index)
        })
    }

    fun removeQueueIndex(index: Int) {
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "queue_remove")
            put("index", index)
        })
    }

    fun setAudioQualityMode(mode: AudioQualityMode) {
        activeService?.sendControlCommand(JSONObject().apply {
            put("type", "set_audio_quality")
            put("mode", mode.id)
        })
    }
}

class ServerlessViewerService : Service() {

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioDeviceModule: AudioDeviceModule? = null
    private var peerConnection: PeerConnection? = null
    @Volatile
    private var remoteAudioTrack: AudioTrack? = null
    private var controlChannel: DataChannel? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val isMuted = AtomicBoolean(false)
    private val isDucked = AtomicBoolean(false)
    private val isRunning = AtomicBoolean(false)
    private var prevPacketsLost = 0
    private var warnedLegacyAdpcmHost = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val restartPlayoutRunnable = Runnable {
        if (!isRunning.get()) return@Runnable
        val pc = peerConnection ?: return@Runnable
        runCatching { pc.setAudioPlayout(false) }
        runCatching { pc.setAudioPlayout(true) }
        applyViewerOutputState()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdownAndStop()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val offerRaw = intent?.getStringExtra(EXTRA_OFFER_CODE).orEmpty()
        val iceServersJson = intent?.getStringExtra(EXTRA_ICE_SERVERS_JSON)
        val decoded = ServerlessSignalCodec.decodeSignal(offerRaw)
        if (decoded == null || !decoded.isOffer) {
            ViewerStreamBus.update {
                ViewerStreamBus.UiState(
                    active = false,
                    error = "Invalid invite code. Paste the full SJ-OFFER:... message from WhatsApp."
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startViewerPeerConnection(decoded.sdp, WebRtcIceHelper.parseIceServers(iceServersJson))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanupResources()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun setAudioMuted(muted: Boolean) {
        isMuted.set(muted)
        applyViewerOutputState()
        ViewerStreamBus.update { it.copy(muted = muted) }
    }

    private fun applyViewerOutputState() {
        val muted = isMuted.get()
        val duck = isDucked.get()
        runCatching { audioDeviceModule?.setSpeakerMute(muted) }
        runCatching {
            remoteAudioTrack?.let { track ->
                track.setEnabled(!muted)
                track.setVolume(if (muted) 0.0 else if (duck) 0.25 else 1.0)
            }
        }
    }

    private fun schedulePlayoutRestart() {
        if (!isRunning.get()) return
        mainHandler.removeCallbacks(restartPlayoutRunnable)
        mainHandler.postDelayed(restartPlayoutRunnable, 250L)
    }

    fun sendControlCommand(json: JSONObject) {
        val dc = controlChannel
        if (dc == null || dc.state() != DataChannel.State.OPEN) {
            ViewerStreamBus.update {
                it.copy(notice = "Controls not ready yet — wait until Connected.")
            }
            return
        }
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val direct = ByteBuffer.allocateDirect(bytes.size).apply {
            put(bytes)
            flip()
        }
        dc.send(DataChannel.Buffer(direct, false))
    }

    private fun startViewerPeerConnection(
        offerSdp: String,
        iceServers: List<PeerConnection.IceServer>
    ) {
        cleanupResources()
        isRunning.set(true)
        prevPacketsLost = 0
        warnedLegacyAdpcmHost = false
        acquireBackgroundLocks()
        requestMediaAudioFocus()
        scheduleHealthReport()
        ViewerStreamBus.activeService = this

        val trackErrorCallback = object : JavaAudioDeviceModule.AudioTrackErrorCallback {
            override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
                schedulePlayoutRestart()
            }

            override fun onWebRtcAudioTrackStartError(
                errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
                errorMessage: String?
            ) {
                schedulePlayoutRestart()
            }

            override fun onWebRtcAudioTrackError(errorMessage: String?) {
                schedulePlayoutRestart()
            }
        }
        val (factory, adm) = WebRtcIceHelper.createMediaPeerConnectionFactory(
            context = applicationContext,
            audioTrackErrorCallback = trackErrorCallback,
            disableMicAudioRecord = true
        )
        peerConnectionFactory = factory
        audioDeviceModule = adm
        adm?.setSpeakerMute(isMuted.get())

        ViewerStreamBus.update {
            ViewerStreamBus.UiState(
                active = true,
                status = "Creating reply code…",
                muted = isMuted.get()
            )
        }

        val answerPublished = AtomicBoolean(false)
        fun publishAnswerNow() {
            if (!answerPublished.compareAndSet(false, true)) return
            val localSdp = peerConnection?.localDescription?.description
            if (localSdp.isNullOrBlank()) {
                ViewerStreamBus.update { it.copy(error = "Could not build reply code.") }
                return
            }
            val answerCode = ServerlessSignalCodec.encodeAnswer(localSdp)
            ViewerStreamBus.update {
                it.copy(
                    status = "Reply ready — send it back on WhatsApp so the host can link.",
                    answerCode = answerCode
                )
            }
        }

        val rtcConfig = WebRtcIceHelper.buildRtcConfig(iceServers)
        var candidateCount = 0
        val pc = factory.createPeerConnection(rtcConfig, object : SimplePeerConnectionObserver() {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null) {
                    candidateCount += 1
                    if (!answerPublished.get()) {
                        ViewerStreamBus.update {
                            it.copy(status = "Finding best network route ($candidateCount found)…")
                        }
                    }
                }
            }

            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
                if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                    publishAnswerNow()
                }
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                when (newState) {
                    PeerConnection.IceConnectionState.CHECKING -> {
                        ViewerStreamBus.update { it.copy(status = "Connecting to host over 5G / Wi-Fi…") }
                    }
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        ViewerStreamBus.update {
                            it.copy(connected = true, error = null, status = "Live Audio Jam — listening together!")
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        ViewerStreamBus.update {
                            it.copy(
                                connected = false,
                                status = "Direct 5G link blocked — use Wi-Fi/Hotspot or 5G Relay",
                                error = "Both on 5G CGNAT? Put 1 phone on Wi-Fi/Hotspot, OR enter the same 5G Relay (TURN) on Home screen on both phones."
                            )
                        }
                    }
                    else -> {}
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track() as? AudioTrack ?: return
                remoteAudioTrack = track
                applyViewerOutputState()
            }

            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                val track = receiver?.track() as? AudioTrack ?: return
                remoteAudioTrack = track
                applyViewerOutputState()
            }

            override fun onDataChannel(dataChannel: DataChannel?) {
                if (dataChannel == null) return
                when (dataChannel.label()) {
                    "audio-pcm" -> {
                        if (!warnedLegacyAdpcmHost) {
                            warnedLegacyAdpcmHost = true
                            ViewerStreamBus.update {
                                it.copy(
                                    notice = "Host is on an older SyncJam version — update both phones to v1.5.7+ for Opus audio."
                                )
                            }
                        }
                    }
                    "control" -> {
                        controlChannel = dataChannel
                        dataChannel.registerObserver(object : DataChannel.Observer {
                            override fun onBufferedAmountChange(previousAmount: Long) {}
                            override fun onStateChange() {}
                            override fun onMessage(buffer: DataChannel.Buffer?) {
                                if (buffer == null) return
                                val bytes = ByteArray(buffer.data.remaining())
                                buffer.data.get(bytes)
                                val json = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
                                    ?: return
                                mainHandler.post { handleIncomingControlJson(json) }
                            }
                        })
                    }
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        applyViewerOutputState()
                        ViewerStreamBus.update {
                            it.copy(connected = true, error = null, status = "Live Audio Jam — listening together!")
                        }
                    }
                    PeerConnection.PeerConnectionState.FAILED -> {
                        ViewerStreamBus.update {
                            it.copy(
                                connected = false,
                                status = "Direct 5G link blocked — use Wi-Fi/Hotspot or 5G Relay",
                                error = "Both on 5G CGNAT? Put 1 phone on Wi-Fi/Hotspot, OR enter the same 5G Relay (TURN) on Home screen on both phones."
                            )
                        }
                    }
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.CLOSED -> {
                        ViewerStreamBus.update { it.copy(connected = false, status = "Host jam ended.") }
                    }
                    else -> {}
                }
            }
        }) ?: return

        peerConnection = pc
        pc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    pc.createAnswer(object : SimpleSdpObserver() {
                        override fun onCreateSuccess(desc: SessionDescription?) {
                            if (desc == null) return
                            val tunedSdp = WebRtcIceHelper.tuneOpusSdp(
                                sdp = desc.description,
                                maxAverageBitrateBps = 96_000,
                                stereo = true
                            )
                            val tunedDesc = SessionDescription(desc.type, tunedSdp)
                            pc.setLocalDescription(object : SimpleSdpObserver() {
                                override fun onSetSuccess() {
                                    mainHandler.postDelayed({ publishAnswerNow() }, 8000)
                                }
                            }, tunedDesc)
                        }

                        override fun onCreateFailure(error: String?) {
                            ViewerStreamBus.update { it.copy(error = "Answer failed: ${error ?: "unknown"}") }
                        }
                    }, MediaConstraints())
                }

                override fun onSetFailure(error: String?) {
                    ViewerStreamBus.update { it.copy(error = "Invalid offer SDP: ${error ?: "unknown"}") }
                }
            },
            SessionDescription(SessionDescription.Type.OFFER, offerSdp)
        )
    }

    private fun handleIncomingControlJson(msg: JSONObject) {
        when (msg.optString("type")) {
            "now_playing" -> {
                val nowMs = SystemClock.elapsedRealtime()
                val info = NowPlayingInfo(
                    title = msg.optString("title"),
                    artist = msg.optString("artist"),
                    isPlaying = msg.optBoolean("isPlaying", false),
                    playerName = msg.optString("playerName"),
                    listenerEnabled = msg.optBoolean("listenerEnabled", false),
                    positionMs = maxOf(0L, msg.optLong("positionMs", 0L)),
                    durationMs = maxOf(0L, msg.optLong("durationMs", 0L)),
                    positionUpdatedAtMs = nowMs
                )
                ViewerStreamBus.update { it.copy(nowPlaying = info) }
            }
            "queue_state" -> {
                val arr = msg.optJSONArray("queue")
                val list = mutableListOf<SharedQueueItem>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        list.add(parseQueueItem(obj))
                    }
                }
                val activeObj = msg.optJSONObject("activeItem")
                val activeItem = activeObj?.let { parseQueueItem(it) }
                val idx = msg.optInt("currentIndex", -1)
                val listenerCount = msg.optInt("listenerCount", 1).coerceAtLeast(1)
                ViewerStreamBus.update {
                    it.copy(
                        queue = list,
                        activeQueueItem = activeItem,
                        currentQueueIndex = idx,
                        listenerCount = listenerCount
                    )
                }
            }
            "playlists_state" -> {
                val signedIn = msg.optBoolean("signedIn", false)
                val label = msg.optString("accountLabel").trim()
                val playlists = SongResolver.parsePlaylistsJson(msg.optJSONArray("playlists"))
                ViewerStreamBus.update {
                    it.copy(
                        hostAccountSignedIn = signedIn,
                        hostAccountLabel = label,
                        hostPlaylists = playlists
                    )
                }
            }
            "playlist_tracks" -> {
                val plId = msg.optString("playlistId").trim()
                val title = msg.optString("title").trim()
                val loading = msg.optBoolean("loading", false)
                val err = msg.optString("error").trim().takeIf { it.isNotEmpty() }
                val tracks = SongResolver.parseTracksJson(msg.optJSONArray("tracks"))
                ViewerStreamBus.update { state ->
                    if (!state.selectedPlaylistId.isNullOrBlank() && state.selectedPlaylistId != plId) {
                        state
                    } else {
                        state.copy(
                            loadingPlaylistId = if (loading) plId else null,
                            selectedPlaylistId = plId.ifBlank { state.selectedPlaylistId },
                            selectedPlaylistTitle = title.ifBlank { state.selectedPlaylistTitle },
                            selectedPlaylistTracks = if (tracks.isNotEmpty() || !loading) tracks else state.selectedPlaylistTracks,
                            playlistError = err
                        )
                    }
                }
            }
            "audio_quality" -> {
                val modeId = msg.optString("mode", AudioQualityMode.AUTO.id)
                val tierId = msg.optString("tier", AudioQualityTier.HIGH.id)
                ViewerStreamBus.update {
                    it.copy(audioQualityMode = modeId, activeAudioTier = tierId)
                }
            }
            "notice" -> {
                val text = msg.optString("text")
                if (text.isNotBlank()) {
                    ViewerStreamBus.update { it.copy(notice = text) }
                }
            }
        }
    }

    private fun parseQueueItem(obj: JSONObject): SharedQueueItem {
        return SharedQueueItem(
            id = obj.optString("id"),
            label = obj.optString("label"),
            url = obj.optString("url"),
            addedBy = obj.optString("addedBy"),
            artist = obj.optString("artist")
        )
    }

    private fun scheduleHealthReport() {
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!isRunning.get()) return
                val pc = peerConnection
                val dc = controlChannel
                if (pc != null && dc != null && dc.state() == DataChannel.State.OPEN) {
                    pc.getStats { report ->
                        if (!isRunning.get()) return@getStats
                        var totalLost = 0
                        for (stat in report.statsMap.values) {
                            if (stat.type == "inbound-rtp") {
                                val kind = stat.members["kind"] as? String
                                    ?: stat.members["mediaType"] as? String
                                if (kind == "audio") {
                                    val lost = (stat.members["packetsLost"] as? Number)?.toInt() ?: 0
                                    if (lost > 0) totalLost += lost
                                }
                            }
                        }
                        val deltaLosses = if (totalLost > prevPacketsLost) {
                            totalLost - prevPacketsLost
                        } else {
                            0
                        }
                        prevPacketsLost = totalLost
                        val activeDc = controlChannel
                        if (activeDc != null && activeDc.state() == DataChannel.State.OPEN) {
                            val payload = JSONObject().apply {
                                put("type", "net_health")
                                put("losses", deltaLosses)
                            }.toString().toByteArray(Charsets.UTF_8)
                            val direct = ByteBuffer.allocateDirect(payload.size).apply {
                                put(payload)
                                flip()
                            }
                            runCatching { activeDc.send(DataChannel.Buffer(direct, false)) }
                        }
                    }
                }
                mainHandler.postDelayed(this, 2000L)
            }
        }, 2000L)
    }

    private fun requestMediaAudioFocus() {
        runCatching {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return@runCatching
            if (audioFocusRequest == null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { change ->
                        val duck = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
                        isDucked.set(duck)
                        applyViewerOutputState()
                    }
                    .build()
                am.requestAudioFocus(req)
                audioFocusRequest = req
            }
        }
    }

    private fun abandonMediaAudioFocus() {
        runCatching {
            val req = audioFocusRequest
            audioFocusRequest = null
            if (req != null) {
                val am = getSystemService(AUDIO_SERVICE) as? AudioManager
                am?.abandonAudioFocusRequest(req)
            }
        }
    }

    private fun shutdownAndStop() {
        cleanupResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupResources() {
        isRunning.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        abandonMediaAudioFocus()
        releaseBackgroundLocks()
        if (ViewerStreamBus.activeService === this) {
            ViewerStreamBus.activeService = null
        }
        ViewerStreamBus.update { ViewerStreamBus.UiState() }

        remoteAudioTrack = null
        runCatching { peerConnection?.setAudioPlayout(false) }
        runCatching { controlChannel?.close() }
        controlChannel = null
        runCatching { peerConnection?.close() }
        peerConnection = null

        runCatching { peerConnectionFactory?.dispose() }
        peerConnectionFactory = null
        runCatching { audioDeviceModule?.release() }
        audioDeviceModule = null
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireBackgroundLocks() {
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SyncJam::ViewerWakeLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockMode, "SyncJamViewerWifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseBackgroundLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ServerlessViewerService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stream_notification)
            .setContentTitle("SyncJam Listener Active")
            .setContentText("Playing shared audio & queue")
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stream_notification, "Leave Jam", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SyncJam Listener",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_STOP = "com.syncjam.app.ACTION_STOP_VIEWER"
        const val EXTRA_OFFER_CODE = "offer_code"
        const val EXTRA_ICE_SERVERS_JSON = "ice_servers_json"
        private const val CHANNEL_ID = "syncjam_viewer_channel"
        private const val NOTIFICATION_ID = 4013
    }
}
