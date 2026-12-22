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
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioDeviceModule
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    private sealed class QueuedAudioPacket(
        val seq: Int,
        val tier: AudioQualityTier,
        val durationMs: Long
    ) {
        class OpusPacket(
            seq: Int,
            tier: AudioQualityTier,
            val frameCount: Int,
            val payload: ByteArray
        ) : QueuedAudioPacket(seq, tier, (frameCount * 1000L / 48000L).coerceAtLeast(10L))

        class AdpcmPacket(
            seq: Int,
            tier: AudioQualityTier,
            val decoded: ImaAdpcmCodec.DecodedPcm
        ) : QueuedAudioPacket(
            seq,
            tier,
            (decoded.frameCount * 1000L / decoded.sampleRate.coerceAtLeast(8000)).coerceAtLeast(10L)
        )
    }

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioDeviceModule: AudioDeviceModule? = null
    private var peerConnection: PeerConnection? = null
    private var audioDataChannel: DataChannel? = null
    private var controlChannel: DataChannel? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val isMuted = AtomicBoolean(false)
    private val isDucked = AtomicBoolean(false)
    private val isRunning = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val audioTrackLock = Any()
    private var audioTrack: AudioTrack? = null
    private var audioTrackSampleRate: Int = 0
    private var audioTrackChannels: Int = 0

    private val jitterLock = Object()
    private val jitterBuffer = TreeMap<Int, QueuedAudioPacket>()
    private var legacySeqFallback = 0
    private var playoutThread: Thread? = null
    @Volatile
    private var pendingOpusConfig: OpusPacketFormat.ParsedConfig? = null
    @Volatile
    private var pendingOpusConfigVersion: Int = 0
    private val sentOpusFallback = AtomicBoolean(false)
    private val networkLossCount = AtomicInteger(0)
    @Volatile
    private var currentReceiveTier: AudioQualityTier = AudioQualityTier.HIGH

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
        val volume = if (muted) 0.0f else if (duck) 0.25f else 1.0f
        synchronized(audioTrackLock) {
            runCatching { audioTrack?.setVolume(volume) }
        }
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
        sentOpusFallback.set(false)
        networkLossCount.set(0)
        currentReceiveTier = AudioQualityTier.HIGH
        pendingOpusConfig = null
        pendingOpusConfigVersion = 0
        synchronized(jitterLock) {
            jitterBuffer.clear()
            legacySeqFallback = 0
        }
        acquireBackgroundLocks()
        requestMediaAudioFocus()
        startPlayoutThread()
        scheduleHealthReport()
        ViewerStreamBus.activeService = this

        val (factory, adm) = WebRtcIceHelper.createMediaPeerConnectionFactory(applicationContext)
        peerConnectionFactory = factory
        audioDeviceModule = adm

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

            override fun onDataChannel(dataChannel: DataChannel?) {
                if (dataChannel == null) return
                when (dataChannel.label()) {
                    "audio-pcm" -> {
                        audioDataChannel = dataChannel
                        dataChannel.registerObserver(object : DataChannel.Observer {
                            override fun onBufferedAmountChange(previousAmount: Long) {}
                            override fun onStateChange() {}
                            override fun onMessage(buffer: DataChannel.Buffer?) {
                                if (buffer == null || !isRunning.get()) return
                                val bytes = ByteArray(buffer.data.remaining())
                                buffer.data.get(bytes)
                                enqueueAudioPacket(bytes)
                            }
                        })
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
                            pc.setLocalDescription(object : SimpleSdpObserver() {
                                override fun onSetSuccess() {
                                    mainHandler.postDelayed({ publishAnswerNow() }, 8000)
                                }
                            }, desc)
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
            "opus_config" -> {
                val b64 = msg.optString("data")
                if (b64.isNotEmpty()) {
                    val cfgBytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    if (cfgBytes != null) {
                        handleOpusConfigPacket(cfgBytes)
                    }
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
                val losses = networkLossCount.getAndSet(0)
                val dc = controlChannel
                if (dc != null && dc.state() == DataChannel.State.OPEN) {
                    val payload = JSONObject().apply {
                        put("type", "net_health")
                        put("losses", losses)
                    }.toString().toByteArray(Charsets.UTF_8)
                    val direct = ByteBuffer.allocateDirect(payload.size).apply {
                        put(payload)
                        flip()
                    }
                    runCatching { dc.send(DataChannel.Buffer(direct, false)) }
                }
                mainHandler.postDelayed(this, 2000L)
            }
        }, 2000L)
    }

    private fun handleOpusConfigPacket(bytes: ByteArray) {
        if (!isRunning.get()) return
        val cfg = OpusPacketFormat.parseConfigPacket(bytes) ?: return
        val tier = AudioQualityTier.entries.getOrNull(cfg.tierOrdinal) ?: AudioQualityTier.HIGH
        currentReceiveTier = tier
        synchronized(jitterLock) {
            val prev = pendingOpusConfig
            if (prev != null && prev.tierOrdinal == cfg.tierOrdinal && prev.csd0.contentEquals(cfg.csd0)) {
                return
            }
            pendingOpusConfig = cfg
            pendingOpusConfigVersion += 1
            jitterLock.notifyAll()
        }
    }

    private fun enqueueAudioPacket(bytes: ByteArray) {
        if (!isRunning.get() || bytes.isEmpty()) return

        if (OpusPacketFormat.isOpusConfig(bytes)) {
            handleOpusConfigPacket(bytes)
            return
        }

        val packet: QueuedAudioPacket = if (OpusPacketFormat.isOpusFrame(bytes)) {
            val frame = OpusPacketFormat.parseFramePacket(bytes) ?: return
            val tier = AudioQualityTier.entries.getOrNull(frame.tierOrdinal) ?: AudioQualityTier.HIGH
            currentReceiveTier = tier
            QueuedAudioPacket.OpusPacket(
                seq = frame.seq,
                tier = tier,
                frameCount = frame.frameCount,
                payload = frame.payload
            )
        } else {
            val decoded = ImaAdpcmCodec.decodePacket(bytes) ?: return
            val tier = AudioQualityTier.inferFromStream(decoded.sampleRate, decoded.channels)
            currentReceiveTier = tier
            val seq = synchronized(jitterLock) {
                if (decoded.sequenceNumber >= 0) decoded.sequenceNumber else legacySeqFallback++
            }
            QueuedAudioPacket.AdpcmPacket(seq = seq, tier = tier, decoded = decoded)
        }

        synchronized(jitterLock) {
            if (!isRunning.get()) return
            val existingMax = jitterBuffer.lastEntry()?.key
            if (existingMax != null && existingMax - packet.seq > 60) {
                jitterBuffer.clear()
            }
            jitterBuffer[packet.seq] = packet
            while (jitterBuffer.size > 48) {
                val oldest = jitterBuffer.firstKey() ?: break
                jitterBuffer.remove(oldest)
            }
            jitterLock.notifyAll()
        }
    }

    private fun startPlayoutThread() {
        val existing = playoutThread
        if (existing != null && existing.isAlive) return
        playoutThread = Thread {
            runPlayoutLoop()
        }.apply {
            name = "SyncJamAudioPlayout"
            start()
        }
    }

    private fun queuedDurationMsLocked(): Long {
        var total = 0L
        for (pkt in jitterBuffer.values) {
            total += pkt.durationMs
        }
        return total
    }

    private fun runPlayoutLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var opusDecoder: OpusStreamDecoder? = null
        var appliedConfigVersion = -1
        var expectedSeq = -1
        var bufferedPlaying = false
        var bufferStartMs = 0L
        var missingSinceMs = 0L
        var emptySinceMs = 0L
        var resumeWaitStartMs = 0L
        var prefillRemainingMs = 0L
        var nextPaceAtMs = 0L
        var lastLeft: Short = 0
        var lastRight: Short = 0
        var fadedOutSilence = true
        var needSoftFadeIn = false

        try {
            while (isRunning.get() && !Thread.currentThread().isInterrupted) {
                var packetToPlay: QueuedAudioPacket? = null
                var emitFadeOut = false

                synchronized(jitterLock) {
                    if (!isRunning.get()) return@synchronized
                    val now = SystemClock.elapsedRealtime()

                    if (!bufferedPlaying) {
                        if (jitterBuffer.isEmpty()) {
                            bufferStartMs = 0L
                            runCatching { jitterLock.wait(25L) }
                            return@synchronized
                        }
                        if (bufferStartMs == 0L) {
                            bufferStartMs = now
                        }
                        val queuedMs = queuedDurationMsLocked()
                        val targetPrebuffer = currentReceiveTier.targetPrebufferMs
                        if (queuedMs < targetPrebuffer && !(now - bufferStartMs >= 240L && queuedMs >= 100L)) {
                            runCatching { jitterLock.wait(10L) }
                            return@synchronized
                        }
                        bufferedPlaying = true
                        bufferStartMs = 0L
                        emptySinceMs = 0L
                        resumeWaitStartMs = 0L
                        missingSinceMs = 0L
                        // Fill 120ms quickly into AudioTrack for A2DP stability, leaving ~120ms+ inside jitterBuffer
                        prefillRemainingMs = 120L
                        nextPaceAtMs = now
                        val firstSeq = jitterBuffer.firstKey()
                        if (expectedSeq < 0 || !jitterBuffer.containsKey(expectedSeq)) {
                            expectedSeq = firstSeq
                        }
                    }

                    if (jitterBuffer.isEmpty()) {
                        missingSinceMs = 0L
                        resumeWaitStartMs = 0L
                        if (emptySinceMs == 0L) {
                            emptySinceMs = now
                        }
                        val emptyElapsed = now - emptySinceMs
                        if (emptyElapsed >= 140L && !fadedOutSilence) {
                            fadedOutSilence = true
                            needSoftFadeIn = true
                            emitFadeOut = true
                            return@synchronized
                        }
                        if (emptyElapsed >= 1200L) {
                            bufferedPlaying = false
                            bufferStartMs = 0L
                            needSoftFadeIn = true
                            expectedSeq = -1
                            prefillRemainingMs = 0L
                            nextPaceAtMs = 0L
                            runCatching { jitterLock.wait(25L) }
                        } else {
                            runCatching { jitterLock.wait(10L) }
                        }
                        return@synchronized
                    }

                    // If we faded cleanly during a micro-hiccup (< 1200ms), cushion up to 60ms before resuming
                    if (fadedOutSilence && emptySinceMs > 0L) {
                        if (resumeWaitStartMs == 0L) {
                            resumeWaitStartMs = now
                        }
                        val queuedMs = queuedDurationMsLocked()
                        if (queuedMs < 60L && (now - resumeWaitStartMs) < 80L) {
                            runCatching { jitterLock.wait(8L) }
                            return@synchronized
                        }
                        prefillRemainingMs = 40L
                        nextPaceAtMs = now
                    }
                    emptySinceMs = 0L
                    resumeWaitStartMs = 0L

                    while (jitterBuffer.size > 38) {
                        val oldest = jitterBuffer.firstKey() ?: break
                        jitterBuffer.remove(oldest)
                        if (expectedSeq < jitterBuffer.firstKey()) {
                            expectedSeq = jitterBuffer.firstKey()
                        }
                    }

                    // Wall-clock + queue-depth pacing (immune to Bluetooth A2DP playbackHeadPosition bursts)
                    if (prefillRemainingMs <= 0L && jitterBuffer.size in 4..10 && nextPaceAtMs > now) {
                        val paceWait = (nextPaceAtMs - now).coerceIn(1L, 16L)
                        runCatching { jitterLock.wait(paceWait) }
                        return@synchronized
                    }

                    if (expectedSeq < 0) {
                        expectedSeq = jitterBuffer.firstKey()
                    }
                    while (jitterBuffer.isNotEmpty()) {
                        val firstSeq = jitterBuffer.firstKey()
                        if (firstSeq >= expectedSeq) break
                        if (expectedSeq - firstSeq > 60) {
                            expectedSeq = firstSeq
                            break
                        }
                        jitterBuffer.remove(firstSeq)
                    }

                    if (jitterBuffer.isEmpty()) {
                        runCatching { jitterLock.wait(10L) }
                        return@synchronized
                    }

                    val direct = jitterBuffer.remove(expectedSeq)
                    if (direct != null) {
                        expectedSeq += 1
                        missingSinceMs = 0L
                        packetToPlay = direct
                        if (prefillRemainingMs > 0L) {
                            prefillRemainingMs = (prefillRemainingMs - direct.durationMs).coerceAtLeast(0L)
                            nextPaceAtMs = now
                        } else if (jitterBuffer.size > 10) {
                            nextPaceAtMs = minOf(nextPaceAtMs, now) + (direct.durationMs - 4L).coerceAtLeast(10L)
                        } else if (jitterBuffer.size < 4) {
                            nextPaceAtMs = now + direct.durationMs
                        } else {
                            val baseTime = if (nextPaceAtMs > 0L) maxOf(nextPaceAtMs, now - 40L) else now
                            nextPaceAtMs = baseTime + direct.durationMs
                        }
                        return@synchronized
                    }

                    val firstSeq = jitterBuffer.firstKey()
                    if (missingSinceMs == 0L) {
                        missingSinceMs = now
                    }
                    val waitedMs = now - missingSinceMs
                    val queuedMs = queuedDurationMsLocked()
                    if (waitedMs < currentReceiveTier.missingWaitMs && queuedMs < 300L) {
                        runCatching { jitterLock.wait(6L) }
                        return@synchronized
                    }

                    networkLossCount.incrementAndGet()
                    if (firstSeq - expectedSeq > 8 || jitterBuffer.size >= 15) {
                        missingSinceMs = 0L
                        expectedSeq = firstSeq
                        packetToPlay = jitterBuffer.remove(expectedSeq)
                        expectedSeq += 1
                        nextPaceAtMs = now + (packetToPlay?.durationMs ?: 20L)
                        needSoftFadeIn = true
                    } else {
                        expectedSeq += 1
                        val immediateNext = jitterBuffer.remove(expectedSeq)
                        if (immediateNext != null) {
                            missingSinceMs = 0L
                            expectedSeq += 1
                            packetToPlay = immediateNext
                            nextPaceAtMs = now + immediateNext.durationMs
                            needSoftFadeIn = true
                        } else {
                            missingSinceMs = now - (currentReceiveTier.missingWaitMs - 25L).coerceAtLeast(0L)
                            nextPaceAtMs = now + 15L
                            needSoftFadeIn = true
                            if (!fadedOutSilence) {
                                fadedOutSilence = true
                                emitFadeOut = true
                            }
                        }
                    }
                }

                if (!isRunning.get()) break

                if (emitFadeOut) {
                    val ch = if (audioTrackChannels == 1) 1 else 2
                    val sr = if (audioTrackSampleRate > 0) audioTrackSampleRate else 48000
                    val fadeFrames = (sr * 8 / 1000).coerceIn(64, 480)
                    val fadeBuf = ShortArray(fadeFrames * ch)
                    for (i in 0 until fadeFrames) {
                        val gain = 1.0f - (i + 1).toFloat() / fadeFrames.toFloat()
                        fadeBuf[i * ch] = (lastLeft * gain).toInt().coerceIn(-32768, 32767).toShort()
                        if (ch == 2) {
                            fadeBuf[i * ch + 1] = (lastRight * gain).toInt().coerceIn(-32768, 32767).toShort()
                        }
                    }
                    lastLeft = 0
                    lastRight = 0
                    writePcmSafely(fadeBuf, sr, ch)
                    continue
                }

                val pkt = packetToPlay ?: continue
                when (pkt) {
                    is QueuedAudioPacket.OpusPacket -> {
                        var dec = opusDecoder
                        if (dec == null) {
                            dec = OpusStreamDecoder()
                            opusDecoder = dec
                        }
                        if (!dec.failed && pendingOpusConfigVersion != appliedConfigVersion) {
                            val cfg = pendingOpusConfig
                            if (cfg != null) {
                                dec.configure(cfg)
                            }
                            appliedConfigVersion = pendingOpusConfigVersion
                        }
                        val pcm = if (!dec.failed) dec.decodeFrame(pkt.payload) else null
                        if (pcm == null || dec.failed) {
                            dec.release()
                            opusDecoder = null
                            if (sentOpusFallback.compareAndSet(false, true)) {
                                mainHandler.post {
                                    sendControlCommand(JSONObject().apply {
                                        put("type", "audio_codec_fallback")
                                    })
                                    ViewerStreamBus.update {
                                        it.copy(notice = "Switching to compatibility audio stream…")
                                    }
                                }
                            }
                            continue
                        }
                        if (pcm.isEmpty()) continue
                        if (needSoftFadeIn) {
                            applySoftFadeIn(pcm, channels = 2, sampleRate = 48000)
                            needSoftFadeIn = false
                        }
                        val n = pcm.size
                        if (n >= 2) {
                            lastLeft = pcm[n - 2]
                            lastRight = pcm[n - 1]
                        } else if (n == 1) {
                            lastLeft = pcm[0]
                            lastRight = pcm[0]
                        }
                        fadedOutSilence = (lastLeft.toInt() == 0 && lastRight.toInt() == 0)
                        writePcmSafely(pcm, sampleRate = 48000, channels = 2)
                    }

                    is QueuedAudioPacket.AdpcmPacket -> {
                        val d = pkt.decoded
                        if (d.pcm.isEmpty()) continue
                        if (needSoftFadeIn) {
                            applySoftFadeIn(d.pcm, channels = d.channels, sampleRate = d.sampleRate)
                            needSoftFadeIn = false
                        }
                        val n = d.pcm.size
                        if (d.channels == 1) {
                            lastLeft = d.pcm[n - 1]
                            lastRight = lastLeft
                        } else if (n >= 2) {
                            lastLeft = d.pcm[n - 2]
                            lastRight = d.pcm[n - 1]
                        }
                        fadedOutSilence = (lastLeft.toInt() == 0 && lastRight.toInt() == 0)
                        writePcmSafely(d.pcm, sampleRate = d.sampleRate, channels = d.channels)
                    }
                }
            }
        } finally {
            runCatching { opusDecoder?.release() }
            releaseAudioTrackLocked()
        }
    }

    private fun applySoftFadeIn(pcm: ShortArray, channels: Int, sampleRate: Int) {
        val ch = channels.coerceIn(1, 2)
        val rampFrames = (sampleRate * 4 / 1000).coerceIn(32, 240)
        val totalSamples = minOf(pcm.size, rampFrames * ch)
        if (totalSamples <= 0) return
        for (i in 0 until totalSamples) {
            val gain = i.toFloat() / totalSamples.toFloat()
            pcm[i] = (pcm[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun writePcmSafely(pcm: ShortArray, sampleRate: Int, channels: Int) {
        if (!isRunning.get() || pcm.isEmpty()) return
        val track = ensureAudioTrackLocked(sampleRate, channels) ?: return
        val written = runCatching {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
        }.getOrElse { -1 }
        if (written < 0) {
            releaseAudioTrackLocked()
            SystemClock.sleep(30L)
        }
    }

    private fun ensureAudioTrackLocked(sampleRate: Int, channels: Int): AudioTrack? {
        val ch = channels.coerceIn(1, 2)
        synchronized(audioTrackLock) {
            val existing = audioTrack
            if (existing != null &&
                audioTrackSampleRate == sampleRate &&
                audioTrackChannels == ch &&
                existing.state == AudioTrack.STATE_INITIALIZED
            ) {
                return existing
            }
            releaseAudioTrackLockedInternal()

            val channelOut = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelOut, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return null

            val frameBytes = ch * 2
            val targetMsBytes = (sampleRate.toLong() * frameBytes * 280L / 1000L).toInt()
            val rawBufBytes = maxOf(minBuf * 3, targetMsBytes)
            val alignedBufBytes = ((rawBufBytes + frameBytes - 1) / frameBytes) * frameBytes

            val created = runCatching {
                val attrsBuilder = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    attrsBuilder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                }
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelOut)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
                AudioTrack.Builder()
                    .setAudioAttributes(attrsBuilder.build())
                    .setAudioFormat(fmt)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(alignedBufBytes)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                    .build()
            }.getOrNull() ?: return null

            if (created.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { created.release() }
                return null
            }

            val volume = if (isMuted.get()) 0.0f else if (isDucked.get()) 0.25f else 1.0f
            runCatching {
                created.setVolume(volume)
                created.play()
            }
            audioTrack = created
            audioTrackSampleRate = sampleRate
            audioTrackChannels = ch
            return created
        }
    }

    private fun releaseAudioTrackLocked() {
        synchronized(audioTrackLock) {
            releaseAudioTrackLockedInternal()
        }
    }

    private fun releaseAudioTrackLockedInternal() {
        val t = audioTrack
        audioTrack = null
        audioTrackSampleRate = 0
        audioTrackChannels = 0
        if (t != null) {
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.release() }
        }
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

        synchronized(jitterLock) {
            jitterBuffer.clear()
            jitterLock.notifyAll()
        }
        playoutThread?.let { t ->
            t.interrupt()
            if (t !== Thread.currentThread()) {
                runCatching { t.join(400) }
            }
        }
        playoutThread = null
        releaseAudioTrackLocked()

        runCatching { audioDataChannel?.close() }
        audioDataChannel = null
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
