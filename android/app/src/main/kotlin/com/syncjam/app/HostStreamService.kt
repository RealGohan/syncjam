package com.syncjam.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaMetadata
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioDeviceModule
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object HostStreamBus {
    data class UiState(
        val active: Boolean = false,
        val mode: String = HostStreamService.MODE_SERVER,
        val status: String = "Idle",
        val offerCode: String? = null,
        val answerApplied: Boolean = false,
        val connected: Boolean = false,
        val connectedCount: Int = 0,
        val inviteSlotNumber: Int = 1,
        val playRequestSeq: Long = 0L,
        val inAppCommandSeq: Long = 0L,
        val inAppCommand: String = "",
        val nowPlaying: NowPlayingInfo = NowPlayingInfo(),
        val activeQueueItem: SharedQueueItem? = null,
        val queue: List<SharedQueueItem> = emptyList(),
        val currentQueueIndex: Int = -1,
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
    internal var activeService: HostStreamService? = null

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

    fun applyServerlessAnswer(answerText: String): String? {
        val decoded = ServerlessSignalCodec.decodeSignal(answerText)
            ?: return "Invalid reply code. Paste the full SJ-ANSWER:... message from WhatsApp."
        if (decoded.isOffer) {
            return "That looks like a host invite (SJ-OFFER). Paste your friend's reply (SJ-ANSWER)."
        }
        val service = activeService ?: return "Host stream is not running."
        service.applyServerlessAnswerSdp(decoded.sdp)
        return null
    }

    fun createNextFriendInvite() {
        activeService?.createServerlessOffer()
    }

    fun sendTransport(cmd: String) {
        activeService?.handleTransportCommand(cmd, fromRemote = false)
    }

    fun seekTo(positionMs: Long) {
        activeService?.handleSeekTo(positionMs, fromRemote = false)
    }

    fun seekBy(deltaMs: Long) {
        activeService?.handleSeekBy(deltaMs, fromRemote = false)
    }

    fun addOrPlaySong(
        queryOrUrl: String,
        playNow: Boolean,
        knownTitle: String? = null,
        knownArtist: String? = null
    ) {
        activeService?.handleOpenOrQueueSong(
            queryOrUrl = queryOrUrl,
            playNow = playNow,
            addedBy = "Host",
            knownTitle = knownTitle,
            knownArtist = knownArtist
        )
    }

    fun queuePlaylistTracks(
        tracks: List<PlaylistTrackItem>,
        playNow: Boolean,
        playlistTitle: String
    ) {
        activeService?.handleQueuePlaylistTracks(
            tracks = tracks,
            playNow = playNow,
            addedBy = "Host",
            playlistTitle = playlistTitle
        )
    }

    fun playQueueIndex(index: Int) {
        activeService?.handleQueuePlay(index)
    }

    fun removeQueueIndex(index: Int) {
        activeService?.handleQueueRemove(index)
    }

    fun updateInAppPlayerState(
        title: String,
        artist: String,
        isPlaying: Boolean,
        positionMs: Long = -1L,
        durationMs: Long = -1L
    ) {
        activeService?.onInAppPlayerState(title, artist, isPlaying, positionMs, durationMs)
    }

    fun notifyInAppTrackEnded(hasPageNext: Boolean = false) {
        activeService?.onInAppTrackEnded(hasPageNext)
    }

    fun setAudioQualityMode(context: android.content.Context, mode: AudioQualityMode) {
        AudioQualityMode.savePreferred(context, mode)
        val service = activeService
        if (service != null) {
            service.handleSetAudioQualityMode(mode, actor = "Host")
        } else {
            val tier = AudioQualityTier.fromId(mode.id) ?: AudioQualityTier.HIGH
            update { it.copy(audioQualityMode = mode.id, activeAudioTier = tier.id) }
        }
    }
}

class HostStreamService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var keepAliveThread: HandlerThread? = null
    private var keepAliveImageReader: ImageReader? = null
    private var keepAliveVirtualDisplay: VirtualDisplay? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var platformMediaSession: MediaSession? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioDeviceModule: AudioDeviceModule? = null

    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val captureLock = Any()
    @Volatile
    private var forceAdpcmFallback: Boolean = false
    @Volatile
    private var latestOpusConfigPacket: ByteArray? = null
    @Volatile
    private var opusConfigVersion: Int = 0
    private val peerOpusConfigVersion = ConcurrentHashMap<String, Int>()
    private val isStreaming = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var serverlessSeq = 0
    @Volatile
    private var currentInvitePeerId: String? = null
    @Volatile
    private var currentInviteSlotNumber: Int = 1
    private val connectedPeers = ConcurrentHashMap.newKeySet<String>()
    private val appliedAnswersByPeer = ConcurrentHashMap<String, String>()

    private var inAppNowPlaying: NowPlayingInfo = NowPlayingInfo()
    private var playRequestSeq: Long = 0L
    private var inAppCommandSeq: Long = 0L
    private var lastInAppSeekAtMs: Long = 0L
    private var lastPlaylistsPayloadKey: String = ""
    private var lastPlaylistTracksPayloadKey: String = ""
    @Volatile
    private var requestedQualityMode: AudioQualityMode = AudioQualityMode.AUTO
    @Volatile
    private var activeAudioTier: AudioQualityTier = AudioQualityTier.HIGH
    @Volatile
    private var lastBackpressureAtMs: Long = 0L
    @Volatile
    private var lastDegradeAtMs: Long = 0L
    @Volatile
    private var lastUpgradeAtMs: Long = 0L
    @Volatile
    private var autoCooldownUntilMs: Long = 0L
    @Volatile
    private var lastListenerLossAtMs: Long = 0L
    private var screenStateReceiver: BroadcastReceiver? = null

    // Accessed strictly on mainHandler for predictable queue ordering
    private val upNextQueue = mutableListOf<SharedQueueItem>()
    private val playedHistory = ArrayDeque<SharedQueueItem>()
    private var activeQueueItem: SharedQueueItem? = null
    private var queueSessionEpoch = 0

    private val songResolverExecutor = Executors.newSingleThreadExecutor()
    private val resolveHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val okHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(25, TimeUnit.SECONDS)
            .build()
    }
    private var signalingSocket: WebSocket? = null
    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val audioChannels = ConcurrentHashMap<String, DataChannel>()
    private val controlChannels = ConcurrentHashMap<String, DataChannel>()

    private var mode: String = MODE_SERVER
    private var roomCode: String = ""
    private var clientId: String = ""
    private var displayName: String = "Host"
    private var iceServers: List<PeerConnection.IceServer> = WebRtcIceHelper.defaultIceServers()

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
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData = extractResultData(intent)
        mode = intent?.getStringExtra(EXTRA_MODE).orEmpty().ifBlank { MODE_SERVER }
        val serverOrigin = intent?.getStringExtra(EXTRA_SERVER_ORIGIN).orEmpty()
        roomCode = intent?.getStringExtra(EXTRA_ROOM_CODE).orEmpty()
        clientId = intent?.getStringExtra(EXTRA_CLIENT_ID).orEmpty()
        displayName = intent?.getStringExtra(EXTRA_DISPLAY_NAME).orEmpty().ifBlank { "Host" }
        iceServers = WebRtcIceHelper.parseIceServers(intent?.getStringExtra(EXTRA_ICE_SERVERS_JSON))

        val missingServerArgs = mode == MODE_SERVER && (serverOrigin.isBlank() || roomCode.isBlank())
        if (resultCode != Activity.RESULT_OK || resultData == null || missingServerArgs) {
            stopSelf()
            return START_NOT_STICKY
        }

        startBroadcastPipeline(resultCode, resultData, serverOrigin)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanupResources(sendStopSignal = true)
        songResolverExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun onInAppPlayerState(
        title: String,
        artist: String,
        isPlaying: Boolean,
        positionMs: Long = -1L,
        durationMs: Long = -1L
    ) {
        mainHandler.post {
            if (!isStreaming.get()) return@post
            val nowMs = SystemClock.elapsedRealtime()
            val resolvedTitle = title.trim().ifBlank { activeQueueItem?.label.orEmpty() }
            val resolvedArtist = artist.trim().ifBlank { activeQueueItem?.artist.orEmpty() }
            val prev = inAppNowPlaying
            val resolvedDur = if (durationMs > 0L) durationMs else prev.durationMs
            val currentLivePos = prev.livePositionMs(nowMs)
            val staleAfterSeek = nowMs - lastInAppSeekAtMs < 900L &&
                positionMs >= 0L &&
                kotlin.math.abs(positionMs - currentLivePos) > 1500L
            val resolvedPos = when {
                staleAfterSeek -> currentLivePos
                positionMs >= 0L -> if (resolvedDur > 0L) positionMs.coerceIn(0L, resolvedDur) else positionMs
                else -> currentLivePos
            }
            val info = NowPlayingInfo(
                title = resolvedTitle,
                artist = resolvedArtist,
                isPlaying = isPlaying,
                playerName = "SyncJam Player • uBlock",
                listenerEnabled = true,
                positionMs = resolvedPos,
                durationMs = resolvedDur,
                positionUpdatedAtMs = nowMs
            )
            inAppNowPlaying = info
            activateInAppMediaHold(info)
            HostStreamBus.update { it.copy(nowPlaying = info) }
            broadcastNowPlaying(info)
        }
    }

    fun onInAppTrackEnded(hasPageNext: Boolean = false) {
        mainHandler.post {
            if (!isStreaming.get()) return@post
            if (upNextQueue.isNotEmpty()) {
                handleTransportCommand("next", fromRemote = false)
            } else if (!hasPageNext) {
                val nowMs = SystemClock.elapsedRealtime()
                val stopped = inAppNowPlaying.copy(
                    isPlaying = false,
                    positionMs = inAppNowPlaying.livePositionMs(nowMs),
                    positionUpdatedAtMs = nowMs
                )
                inAppNowPlaying = stopped
                activateInAppMediaHold(stopped)
                HostStreamBus.update { it.copy(nowPlaying = stopped) }
                broadcastNowPlaying(stopped)
                emitNotice("Queue finished — add another song below.", sendToRemote = true)
            }
        }
    }

    fun handleSeekTo(positionMs: Long, fromRemote: Boolean, remoteLabel: String = "Friend") {
        mainHandler.post {
            if (!isStreaming.get()) return@post
            val nowMs = SystemClock.elapsedRealtime()
            val dur = inAppNowPlaying.durationMs
            val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else maxOf(0L, positionMs)
            lastInAppSeekAtMs = nowMs
            val updated = inAppNowPlaying.copy(
                positionMs = clamped,
                positionUpdatedAtMs = nowMs
            )
            inAppNowPlaying = updated
            SyncJamGeckoEngine.seekTo(clamped)
            activateInAppMediaHold(updated)
            HostStreamBus.update { it.copy(nowPlaying = updated) }
            broadcastNowPlaying(updated)
        }
    }

    fun handleSeekBy(deltaMs: Long, fromRemote: Boolean, remoteLabel: String = "Friend") {
        mainHandler.post {
            if (!isStreaming.get()) return@post
            val nowMs = SystemClock.elapsedRealtime()
            val cur = inAppNowPlaying.livePositionMs(nowMs)
            val dur = inAppNowPlaying.durationMs
            val target = if (dur > 0L) (cur + deltaMs).coerceIn(0L, dur) else maxOf(0L, cur + deltaMs)
            lastInAppSeekAtMs = nowMs
            val updated = inAppNowPlaying.copy(
                positionMs = target,
                positionUpdatedAtMs = nowMs
            )
            inAppNowPlaying = updated
            SyncJamGeckoEngine.seekTo(target)
            activateInAppMediaHold(updated)
            HostStreamBus.update { it.copy(nowPlaying = updated) }
            broadcastNowPlaying(updated)
        }
    }

    fun handleTransportCommand(cmd: String, fromRemote: Boolean, remoteLabel: String = "Friend") {
        if (cmd == "next") {
            if (upNextQueue.isNotEmpty()) {
                activeQueueItem?.let { pushPlayedHistory(it) }
                val nextItem = upNextQueue.removeAt(0)
                startQueuedTrackInApp(nextItem, if (fromRemote) "$remoteLabel skipped ->" else "Up Next:")
            } else {
                emitNotice("Up Next is empty — add a song below.", sendToRemote = fromRemote)
            }
            return
        }

        if (cmd == "prev") {
            if (playedHistory.isNotEmpty()) {
                activeQueueItem?.let { upNextQueue.add(0, it) }
                val prevItem = playedHistory.removeLast()
                startQueuedTrackInApp(prevItem, if (fromRemote) "$remoteLabel -> Prev:" else "Previous:")
            } else {
                handleSeekTo(0L, fromRemote = fromRemote, remoteLabel = remoteLabel)
            }
            return
        }

        if (cmd in listOf("play", "pause", "toggle")) {
            val nextPlaying = when (cmd) {
                "play" -> true
                "pause" -> false
                else -> !inAppNowPlaying.isPlaying
            }
            val nowMs = SystemClock.elapsedRealtime()
            val updated = inAppNowPlaying.copy(
                isPlaying = nextPlaying,
                positionMs = inAppNowPlaying.livePositionMs(nowMs),
                positionUpdatedAtMs = nowMs
            )
            inAppNowPlaying = updated
            inAppCommandSeq += 1
            SyncJamGeckoEngine.sendCommand(cmd)
            activateInAppMediaHold(updated)
            HostStreamBus.update {
                it.copy(
                    inAppCommandSeq = inAppCommandSeq,
                    inAppCommand = cmd,
                    nowPlaying = updated
                )
            }
            broadcastNowPlaying(updated)
        }
    }

    fun handleOpenOrQueueSong(
        queryOrUrl: String,
        playNow: Boolean,
        addedBy: String,
        knownTitle: String? = null,
        knownArtist: String? = null
    ) {
        val trimmed = queryOrUrl.trim()
        if (trimmed.isEmpty()) return

        if (!knownTitle.isNullOrBlank() && SongResolver.extractYouTubeVideoId(trimmed) != null) {
            val directId = SongResolver.extractYouTubeVideoId(trimmed)!!
            val item = SharedQueueItem(
                id = UUID.randomUUID().toString(),
                label = knownTitle.trim(),
                url = "https://music.youtube.com/watch?v=$directId",
                addedBy = addedBy,
                artist = knownArtist.orEmpty().trim()
            )
            mainHandler.post {
                if (!isStreaming.get()) return@post
                if (playNow) {
                    activeQueueItem?.let { pushPlayedHistory(it) }
                    startQueuedTrackInApp(item, "$addedBy playing:")
                } else {
                    upNextQueue.add(item)
                    syncQueueToBusAndPeers()
                    emitNotice("$addedBy added \"${item.label}\" to queue", sendToRemote = true)
                }
            }
            return
        }

        val epochAtRequest = queueSessionEpoch
        emitNotice(
            text = if (playNow) "Loading \"$trimmed\"…" else "Adding \"$trimmed\" to Up Next…",
            sendToRemote = true
        )

        songResolverExecutor.execute {
            val resolved = SongResolver.resolveSongInput(resolveHttpClient, trimmed)
            mainHandler.post {
                if (!isStreaming.get() || epochAtRequest != queueSessionEpoch) return@post
                val item = SharedQueueItem(
                    id = UUID.randomUUID().toString(),
                    label = resolved.label,
                    url = resolved.url,
                    addedBy = addedBy,
                    artist = resolved.artist
                )
                if (playNow) {
                    activeQueueItem?.let { pushPlayedHistory(it) }
                    startQueuedTrackInApp(item, "$addedBy playing:")
                } else {
                    upNextQueue.add(item)
                    syncQueueToBusAndPeers()
                    emitNotice("$addedBy added \"${item.label}\" to queue", sendToRemote = true)
                }
            }
        }
    }

    fun handleQueuePlay(index: Int) {
        if (index !in upNextQueue.indices) return
        activeQueueItem?.let { pushPlayedHistory(it) }
        val item = upNextQueue.removeAt(index)
        startQueuedTrackInApp(item, "Playing:")
    }

    fun handleQueueRemove(index: Int) {
        if (index !in upNextQueue.indices) return
        upNextQueue.removeAt(index)
        syncQueueToBusAndPeers()
    }

    fun handleQueuePlaylistTracks(
        tracks: List<PlaylistTrackItem>,
        playNow: Boolean,
        addedBy: String,
        playlistTitle: String
    ) {
        val subset = tracks.take(50)
        if (subset.isEmpty()) return
        mainHandler.post {
            if (!isStreaming.get()) return@post
            val items = subset.map { track ->
                SharedQueueItem(
                    id = UUID.randomUUID().toString(),
                    label = track.title,
                    url = track.url,
                    addedBy = addedBy,
                    artist = track.artist
                )
            }
            val label = playlistTitle.ifBlank { "playlist" }
            if (playNow) {
                val first = items.first()
                if (items.size > 1) {
                    upNextQueue.addAll(0, items.drop(1))
                }
                activeQueueItem?.let { pushPlayedHistory(it) }
                startQueuedTrackInApp(first, "$addedBy playing $label:")
            } else {
                upNextQueue.addAll(items)
                syncQueueToBusAndPeers()
                emitNotice("$addedBy queued ${items.size} songs from \"$label\"", sendToRemote = true)
            }
        }
    }

    private fun startQueuedTrackInApp(item: SharedQueueItem, actorPrefix: String) {
        if (!SyncJamGeckoEngine.isAvailable()) {
            emitNotice("In-app player is unavailable on this device CPU.", sendToRemote = true)
            return
        }

        lastInAppSeekAtMs = 0L
        activeQueueItem = item
        playRequestSeq += 1

        val info = NowPlayingInfo(
            title = item.label,
            artist = item.artist,
            isPlaying = true,
            playerName = "SyncJam Player • uBlock",
            listenerEnabled = true,
            positionMs = 0L,
            durationMs = 0L,
            positionUpdatedAtMs = SystemClock.elapsedRealtime()
        )
        inAppNowPlaying = info
        activateInAppMediaHold(info)
        SyncJamGeckoEngine.loadTrack(applicationContext, item.url)

        val list = upNextQueue.toList()
        HostStreamBus.update {
            it.copy(
                playRequestSeq = playRequestSeq,
                activeQueueItem = item,
                nowPlaying = info,
                queue = list,
                currentQueueIndex = if (list.isEmpty()) -1 else 0
            )
        }
        broadcastNowPlaying(info)
        broadcastQueueState(list, item)
        emitNotice("$actorPrefix \"${item.label}\"", sendToRemote = true)
    }

    private fun pushPlayedHistory(item: SharedQueueItem) {
        playedHistory.addLast(item)
        while (playedHistory.size > 25) {
            playedHistory.removeFirst()
        }
    }

    private fun emitNotice(text: String, sendToRemote: Boolean) {
        HostStreamBus.update { it.copy(notice = text) }
        if (sendToRemote) {
            broadcastControlJson(JSONObject().apply {
                put("type", "notice")
                put("text", text)
            })
        }
    }

    fun applyServerlessAnswerSdp(sdp: String) {
        val peerId = currentInvitePeerId
        val slotNum = currentInviteSlotNumber
        val pc = peerId?.let { peerConnections[it] }
        if (peerId == null || pc == null) {
            HostStreamBus.update {
                it.copy(error = "Invite slot is not ready yet. Wait for the invite code first.")
            }
            return
        }

        val currentState = pc.signalingState()
        val alreadyApplied = appliedAnswersByPeer[peerId]
        if (currentState == PeerConnection.SignalingState.STABLE || alreadyApplied != null) {
            if (alreadyApplied == sdp) {
                HostStreamBus.update {
                    it.copy(
                        answerApplied = true,
                        error = null,
                        status = "Reply active for Friend #$slotNum (ICE: ${pc.iceConnectionState()}). Tap '+ Invite Another Friend' to add more."
                    )
                }
            } else {
                HostStreamBus.update {
                    it.copy(
                        error = "Invite #$slotNum already used. Tap '+ Invite Another Friend' to create a new invite code."
                    )
                }
            }
            return
        }

        HostStreamBus.update { it.copy(status = "Connecting Friend #$slotNum…", error = null) }
        pc.setRemoteDescription(
            object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    appliedAnswersByPeer[peerId] = sdp
                    HostStreamBus.update {
                        it.copy(
                            answerApplied = true,
                            error = null,
                            status = "Reply accepted — linking Friend #$slotNum (${pc.iceConnectionState()})…"
                        )
                    }
                }

                override fun onSetFailure(error: String?) {
                    HostStreamBus.update {
                        it.copy(error = "Failed to apply reply for Friend #$slotNum: ${error ?: "unknown"}")
                    }
                }
            },
            SessionDescription(SessionDescription.Type.ANSWER, sdp)
        )
    }

    private fun startBroadcastPipeline(resultCode: Int, resultData: Intent, serverOrigin: String) {
        cleanupResources(sendStopSignal = false)
        isStreaming.set(true)
        acquireBackgroundLocks()
        SyncJamGeckoEngine.init(applicationContext)
        registerScreenStateReceiver()
        HostStreamBus.activeService = this
        val initialMode = AudioQualityMode.loadPreferred(applicationContext)
        val initialTier = AudioQualityTier.fromId(initialMode.id) ?: AudioQualityTier.HIGH
        requestedQualityMode = initialMode
        activeAudioTier = initialTier
        lastBackpressureAtMs = 0L
        lastDegradeAtMs = 0L
        lastUpgradeAtMs = 0L
        autoCooldownUntilMs = 0L
        lastListenerLossAtMs = 0L
        forceAdpcmFallback = false
        latestOpusConfigPacket = null
        opusConfigVersion = 0
        peerOpusConfigVersion.clear()

        HostStreamBus.update {
            HostStreamBus.UiState(
                active = true,
                mode = mode,
                status = if (mode == MODE_SERVERLESS) "Creating WhatsApp invite…" else "Connecting to server…",
                audioQualityMode = initialMode.id,
                activeAudioTier = initialTier.id
            )
        }

        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            shutdownAndStop()
            return
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                shutdownAndStop()
            }
        }, mainHandler)

        initWebRtcFactoryOnly()
        startKeepAliveDummyDisplay(projection)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startAudioPlaybackCapture(projection)
        }

        YtAccountBus.initFromPrefs(applicationContext)
        YtAccountBus.setServiceObserver { state ->
            syncAccountPlaylistsToPeers(state)
        }

        if (mode == MODE_SERVERLESS) {
            createServerlessOffer()
            scheduleAutoBitrateMonitor()
        } else {
            connectSignaling(serverOrigin)
        }
    }

    private fun initWebRtcFactoryOnly() {
        val (factory, adm) = WebRtcIceHelper.createMediaPeerConnectionFactory(applicationContext)
        peerConnectionFactory = factory
        audioDeviceModule = adm
    }

    /**
     * Maintains a tiny 16x16 offscreen ImageReader VirtualDisplay so Android 14/15
     * (especially OxygenOS and Nothing OS) never marks the MediaProjection idle and pauses audio.
     * Frames are immediately discarded locally and never encoded or sent over WebRTC.
     */
    private fun startKeepAliveDummyDisplay(projection: MediaProjection) {
        runCatching {
            val thread = HandlerThread("SyncJamProjectionKeepAlive").apply { start() }
            keepAliveThread = thread
            val handler = Handler(thread.looper)

            val reader = ImageReader.newInstance(16, 16, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r ->
                runCatching { r.acquireLatestImage()?.close() }
            }, handler)
            keepAliveImageReader = reader

            keepAliveVirtualDisplay = projection.createVirtualDisplay(
                "SyncJamAudioKeepAlive",
                16,
                16,
                resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startAudioPlaybackCapture(projection: MediaProjection) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val sampleRate = 48000
        val channels = 2
        val channelMask = AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val frameSamples = 960 * channels // 20ms @ 48kHz stereo
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding)
        val bufferBytes = maxOf(minBuf * 6, frameSamples * 16)

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUid(Process.myUid())
            .build()

        val recorder = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
            .build()

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return
        }

        audioRecord = recorder
        recorder.startRecording()

        audioThread = Thread {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val pcmBuffer = ShortArray(frameSamples)
            val accumBuffer = ShortArray(frameSamples * 2) // up to 40ms @ 48kHz stereo for ADPCM fallback
            var accumSamples = 0
            var accumReads = 0
            var currentBatchTier = activeAudioTier
            var packetSeq = 0
            var silentFrameStreak = 30
            var silentZeroTailSent = 0
            var rampSamplesRemaining = 0
            val totalRampSamples = 288 // ~6ms @ 48kHz to prevent decoder startup pops
            var highBackpressureStreak = 0
            var lastAutoUpgradeCheckMs = 0L
            var opusEncoder: OpusStreamEncoder? = if (mode == MODE_SERVERLESS) {
                OpusStreamEncoder(activeAudioTier).takeUnless { it.failed }?.also { enc ->
                    enc.latestConfigPacket()?.let { cfg ->
                        latestOpusConfigPacket = cfg
                        opusConfigVersion += 1
                        mainHandler.post { broadcastOpusConfigControl(cfg) }
                    }
                }
            } else {
                null
            }

            try {
                while (isStreaming.get()) {
                    val read = try {
                        recorder.read(pcmBuffer, 0, pcmBuffer.size, AudioRecord.READ_BLOCKING)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (read <= 0 || audioChannels.isEmpty()) {
                        silentFrameStreak = (silentFrameStreak + 1).coerceAtMost(100)
                        accumSamples = 0
                        accumReads = 0
                        if (read <= 0) {
                            SystemClock.sleep(10)
                        }
                        continue
                    }

                    var maxAbs = 0
                    for (i in 0 until read) {
                        val v = kotlin.math.abs(pcmBuffer[i].toInt())
                        if (v > maxAbs) maxAbs = v
                        if (maxAbs >= 12) break
                    }

                    if (maxAbs < 12) {
                        silentFrameStreak = (silentFrameStreak + 1).coerceAtMost(100)
                    } else {
                        if (silentFrameStreak >= 6) {
                            rampSamplesRemaining = totalRampSamples * channels
                        }
                        silentFrameStreak = 0
                        silentZeroTailSent = 0
                    }

                    if (rampSamplesRemaining > 0) {
                        val stepTotal = totalRampSamples * channels
                        for (i in 0 until read) {
                            if (rampSamplesRemaining <= 0) break
                            val done = stepTotal - rampSamplesRemaining
                            val gain = done.toFloat() / stepTotal.toFloat()
                            pcmBuffer[i] = (pcmBuffer[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
                            rampSamplesRemaining -= 1
                        }
                    }

                    val targetTier = activeAudioTier

                    // Pause sending completely once true digital silence persists >= 600ms (after 2 clean zero tail frames)
                    if (silentFrameStreak >= 30) {
                        if (silentZeroTailSent >= 2) {
                            accumSamples = 0
                            accumReads = 0
                            continue
                        }
                        Arrays.fill(pcmBuffer, 0, read, 0.toShort())
                        silentZeroTailSent += 1
                    }

                    val useOpus = mode == MODE_SERVERLESS && !forceAdpcmFallback
                    if (useOpus) {
                        if (opusEncoder == null || opusEncoder.failed) {
                            opusEncoder?.release()
                            opusEncoder = OpusStreamEncoder(targetTier).takeUnless { it.failed }?.also { enc ->
                                enc.latestConfigPacket()?.let { cfg ->
                                    latestOpusConfigPacket = cfg
                                    opusConfigVersion += 1
                                    mainHandler.post { broadcastOpusConfigControl(cfg) }
                                }
                            }
                        }
                        val enc = opusEncoder
                        if (enc != null && !enc.failed) {
                            if (enc.ensureTier(targetTier)) {
                                enc.latestConfigPacket()?.let { cfg ->
                                    latestOpusConfigPacket = cfg
                                    opusConfigVersion += 1
                                    mainHandler.post { broadcastOpusConfigControl(cfg) }
                                }
                            }
                            val encoded = enc.encodeFrame20ms(pcmBuffer, read)
                            encoded.configPacket?.let { cfg ->
                                latestOpusConfigPacket = cfg
                                opusConfigVersion += 1
                                mainHandler.post { broadcastOpusConfigControl(cfg) }
                            }
                            if (!enc.failed) {
                                val encodedFrames = encoded.frames
                                val baseSeq = packetSeq
                                if (encodedFrames.isNotEmpty()) {
                                    packetSeq += encodedFrames.size
                                }
                                var maxBuffered = 0L
                                val cfgPacket = latestOpusConfigPacket
                                val cfgVer = opusConfigVersion
                                val frameCount = read / channels
                                val periodicConfigRefresh = baseSeq < 4 || (baseSeq % 100 == 0)
                                for ((peerId, dc) in audioChannels) {
                                    if (dc.state() != DataChannel.State.OPEN) continue
                                    val buffered = dc.bufferedAmount()
                                    if (buffered > maxBuffered) maxBuffered = buffered
                                    if (buffered >= 262144L) continue

                                    if (cfgPacket != null && (peerOpusConfigVersion[peerId] != cfgVer || periodicConfigRefresh)) {
                                        val sentCfg = sendAudioPacketOnChannel(dc, cfgPacket)
                                        if (sentCfg) {
                                            peerOpusConfigVersion[peerId] = cfgVer
                                        }
                                    }
                                    for (frameIdx in encodedFrames.indices) {
                                        val seq = baseSeq + frameIdx
                                        val framed = OpusPacketFormat.buildFramePacket(
                                            channels = channels,
                                            tierOrdinal = targetTier.ordinal,
                                            seq = seq,
                                            frameCount = frameCount,
                                            opusPayload = encodedFrames[frameIdx]
                                        )
                                        sendAudioPacketOnChannel(dc, framed)
                                    }
                                }

                                if (requestedQualityMode == AudioQualityMode.AUTO && connectedPeers.isNotEmpty()) {
                                    val now = SystemClock.elapsedRealtime()
                                    if (maxBuffered >= 24576L) {
                                        lastBackpressureAtMs = now
                                        highBackpressureStreak += 1
                                        if (highBackpressureStreak >= 20 || maxBuffered >= 98304L) {
                                            highBackpressureStreak = 0
                                            stepDownAutoTier("slow network")
                                        }
                                    } else {
                                        highBackpressureStreak = 0
                                        if (now - lastAutoUpgradeCheckMs >= 8000L) {
                                            lastAutoUpgradeCheckMs = now
                                            maybeStepUpAutoTier(now, maxBuffered)
                                        }
                                    }
                                }
                                continue
                            } else {
                                forceAdpcmFallback = true
                                opusEncoder?.release()
                                opusEncoder = null
                            }
                        } else {
                            forceAdpcmFallback = true
                            opusEncoder?.release()
                            opusEncoder = null
                        }
                    }

                    if (targetTier != currentBatchTier) {
                        currentBatchTier = targetTier
                        accumSamples = 0
                        accumReads = 0
                    }

                    val toCopy = minOf(read, accumBuffer.size - accumSamples)
                    if (toCopy > 0) {
                        System.arraycopy(pcmBuffer, 0, accumBuffer, accumSamples, toCopy)
                        accumSamples += toCopy
                        accumReads += 1
                    }
                    if (accumReads < currentBatchTier.captureReadsPerPacket) {
                        continue
                    }

                    val downsampled = ImaAdpcmCodec.downsample48kStereo(accumBuffer, accumSamples, currentBatchTier)
                    accumSamples = 0
                    accumReads = 0
                    if (downsampled.isEmpty()) continue

                    val seq = packetSeq++
                    val encoded = ImaAdpcmCodec.encodePacket(
                        pcmInterleaved = downsampled,
                        sampleCount = downsampled.size,
                        channels = currentBatchTier.channels,
                        sampleRate = currentBatchTier.sampleRate,
                        sequenceNumber = seq
                    )

                    var maxBuffered = 0L
                    for (dc in audioChannels.values) {
                        if (dc.state() != DataChannel.State.OPEN) continue
                        val buffered = dc.bufferedAmount()
                        if (buffered > maxBuffered) maxBuffered = buffered
                        if (buffered < 262144L) {
                            sendAudioPacketOnChannel(dc, encoded)
                        }
                    }

                    if (requestedQualityMode == AudioQualityMode.AUTO && connectedPeers.isNotEmpty()) {
                        val now = SystemClock.elapsedRealtime()
                        if (maxBuffered >= 20480L) {
                            lastBackpressureAtMs = now
                            highBackpressureStreak += 1
                            if (highBackpressureStreak >= 12 || maxBuffered >= 81920L) {
                                highBackpressureStreak = 0
                                stepDownAutoTier("slow network")
                            }
                        } else {
                            highBackpressureStreak = 0
                            if (now - lastAutoUpgradeCheckMs >= 5000L) {
                                lastAutoUpgradeCheckMs = now
                                maybeStepUpAutoTier(now, maxBuffered)
                            }
                        }
                    }
                }
            } finally {
                opusEncoder?.release()
            }
        }.apply {
            name = "SyncJamAudioCapture"
            start()
        }
    }

    private fun sendAudioPacketOnChannel(dc: DataChannel, payload: ByteArray): Boolean {
        return runCatching {
            val directBuf = ByteBuffer.allocateDirect(payload.size).apply {
                put(payload)
                flip()
            }
            dc.send(DataChannel.Buffer(directBuf, true))
        }.getOrDefault(false)
    }

    private fun attachControlChannel(peerId: String, pc: PeerConnection, peerLabel: String = "Friend") {
        val controlInit = DataChannel.Init().apply { ordered = true }
        val controlChannel = pc.createDataChannel("control", controlInit)
        controlChannels[peerId] = controlChannel
        controlChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                if (controlChannel.state() == DataChannel.State.OPEN) {
                    mainHandler.post {
                        latestOpusConfigPacket?.let { cfg ->
                            val b64 = Base64.encodeToString(cfg, Base64.NO_WRAP)
                            val msg = JSONObject().apply {
                                put("type", "opus_config")
                                put("data", b64)
                            }.toString().toByteArray(Charsets.UTF_8)
                            val direct = ByteBuffer.allocateDirect(msg.size).apply {
                                put(msg)
                                flip()
                            }
                            runCatching { controlChannel.send(DataChannel.Buffer(direct, false)) }
                        }
                        broadcastNowPlaying(HostStreamBus.currentState.nowPlaying)
                        syncQueueToBusAndPeers()
                        broadcastAudioQuality()
                        val acct = YtAccountBus.currentState
                        broadcastPlaylistsState(acct)
                        if (!acct.selectedPlaylistId.isNullOrBlank() && acct.selectedTracks.isNotEmpty()) {
                            broadcastPlaylistTracks(acct)
                        }
                    }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val text = bytes.toString(Charsets.UTF_8)
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                mainHandler.post { handleRemoteControlJson(json, peerLabel) }
            }
        })
    }

    private fun handleRemoteControlJson(msg: JSONObject, peerLabel: String) {
        when (msg.optString("type")) {
            "transport" -> handleTransportCommand(
                cmd = msg.optString("cmd"),
                fromRemote = true,
                remoteLabel = peerLabel
            )
            "seek_to" -> {
                val posMs = msg.optLong("positionMs", -1L)
                if (posMs >= 0L) {
                    handleSeekTo(posMs, fromRemote = true, remoteLabel = peerLabel)
                }
            }
            "seek_by" -> {
                val deltaMs = msg.optLong("deltaMs", 0L)
                if (deltaMs != 0L) {
                    handleSeekBy(deltaMs, fromRemote = true, remoteLabel = peerLabel)
                }
            }
            "open_song" -> {
                val rawAddedBy = msg.optString("addedBy").trim()
                val addedBy = if (rawAddedBy.isEmpty() || rawAddedBy == "Friend") peerLabel else rawAddedBy
                handleOpenOrQueueSong(
                    queryOrUrl = msg.optString("queryOrUrl"),
                    playNow = msg.optBoolean("playNow", true),
                    addedBy = addedBy,
                    knownTitle = msg.optString("title").trim().takeIf { it.isNotEmpty() },
                    knownArtist = msg.optString("artist").trim().takeIf { it.isNotEmpty() }
                )
            }
            "playlist_open" -> {
                val plId = msg.optString("playlistId").trim()
                if (plId.isNotEmpty()) {
                    val acct = YtAccountBus.currentState
                    if (acct.selectedPlaylistId == plId && acct.selectedTracks.isNotEmpty()) {
                        broadcastPlaylistTracks(acct)
                    } else {
                        YtAccountBus.fetchPlaylistTracksInBackground(applicationContext, plId)
                    }
                }
            }
            "playlist_queue_all" -> {
                val plId = msg.optString("playlistId").trim()
                val playNow = msg.optBoolean("playNow", false)
                val acct = YtAccountBus.currentState
                if (plId.isNotEmpty() && acct.selectedPlaylistId == plId && acct.selectedTracks.isNotEmpty()) {
                    handleQueuePlaylistTracks(
                        tracks = acct.selectedTracks,
                        playNow = playNow,
                        addedBy = peerLabel,
                        playlistTitle = acct.selectedPlaylistTitle
                    )
                }
            }
            "queue_play" -> handleQueuePlay(msg.optInt("index", -1))
            "queue_remove" -> handleQueueRemove(msg.optInt("index", -1))
            "set_audio_quality" -> {
                val mode = AudioQualityMode.fromId(msg.optString("mode"))
                handleSetAudioQualityMode(mode, actor = peerLabel)
            }
            "net_health" -> {
                val losses = msg.optInt("losses", 0)
                if (losses > 0) {
                    val now = SystemClock.elapsedRealtime()
                    lastListenerLossAtMs = now
                    if (requestedQualityMode == AudioQualityMode.AUTO && losses >= 5) {
                        stepDownAutoTier("4G packet loss")
                    }
                }
            }
            "audio_codec_fallback" -> {
                if (!forceAdpcmFallback) {
                    forceAdpcmFallback = true
                    emitNotice("$peerLabel requested ADPCM compatibility fallback.", sendToRemote = true)
                }
            }
        }
    }

    fun handleSetAudioQualityMode(mode: AudioQualityMode, actor: String) {
        AudioQualityMode.savePreferred(applicationContext, mode)
        requestedQualityMode = mode
        val nextTier = when (mode) {
            AudioQualityMode.AUTO -> activeAudioTier
            else -> AudioQualityTier.fromId(mode.id) ?: AudioQualityTier.HIGH
        }
        activeAudioTier = nextTier
        HostStreamBus.update {
            it.copy(audioQualityMode = mode.id, activeAudioTier = nextTier.id)
        }
        broadcastAudioQuality()
        val label = if (mode == AudioQualityMode.AUTO) {
            "Auto (${nextTier.label})"
        } else {
            nextTier.label
        }
        emitNotice("$actor set audio quality to $label", sendToRemote = true)
    }

    private fun stepDownAutoTier(reason: String) {
        if (requestedQualityMode != AudioQualityMode.AUTO) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDegradeAtMs < 2500L) return
        val downgraded = when (activeAudioTier) {
            AudioQualityTier.HIGH -> AudioQualityTier.MEDIUM
            AudioQualityTier.MEDIUM -> AudioQualityTier.LOW
            AudioQualityTier.LOW -> return
        }
        val bouncedSoonAfterUpgrade = lastUpgradeAtMs > 0L && (now - lastUpgradeAtMs) < 12000L
        lastDegradeAtMs = now
        autoCooldownUntilMs = now + if (bouncedSoonAfterUpgrade) 40000L else 20000L
        activeAudioTier = downgraded
        mainHandler.post {
            if (!isStreaming.get() || requestedQualityMode != AudioQualityMode.AUTO) return@post
            HostStreamBus.update { it.copy(activeAudioTier = downgraded.id) }
            broadcastAudioQuality()
            emitNotice("Auto switched audio to ${downgraded.label} ($reason)", sendToRemote = true)
        }
    }

    private fun maybeStepUpAutoTier(now: Long, maxBuffered: Long) {
        if (requestedQualityMode != AudioQualityMode.AUTO) return
        val upgraded = when (activeAudioTier) {
            AudioQualityTier.LOW -> AudioQualityTier.MEDIUM
            AudioQualityTier.MEDIUM -> AudioQualityTier.HIGH
            AudioQualityTier.HIGH -> return
        }
        if (now <= autoCooldownUntilMs ||
            (now - lastDegradeAtMs) < 45000L ||
            (now - lastBackpressureAtMs) < 30000L ||
            (now - lastListenerLossAtMs) < 40000L ||
            maxBuffered >= 4096L
        ) {
            return
        }
        lastUpgradeAtMs = now
        autoCooldownUntilMs = now + 20000L
        activeAudioTier = upgraded
        mainHandler.post {
            if (!isStreaming.get() || requestedQualityMode != AudioQualityMode.AUTO) return@post
            HostStreamBus.update { it.copy(activeAudioTier = upgraded.id) }
            broadcastAudioQuality()
        }
    }

    private fun broadcastOpusConfigControl(cfgPacket: ByteArray) {
        val b64 = Base64.encodeToString(cfgPacket, Base64.NO_WRAP)
        broadcastControlJson(JSONObject().apply {
            put("type", "opus_config")
            put("data", b64)
        })
    }

    private fun scheduleAutoBitrateMonitor() {
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!isStreaming.get() || mode != MODE_SERVERLESS) return
                if (requestedQualityMode == AudioQualityMode.AUTO && connectedPeers.isNotEmpty()) {
                    val now = SystemClock.elapsedRealtime()
                    maybeStepUpAutoTier(now, 0L)
                }
                mainHandler.postDelayed(this, 4000L)
            }
        }, 4000L)
    }

    private fun broadcastAudioQuality() {
        broadcastControlJson(JSONObject().apply {
            put("type", "audio_quality")
            put("mode", requestedQualityMode.id)
            put("tier", activeAudioTier.id)
        })
    }

    private fun syncAccountPlaylistsToPeers(state: YtAccountBus.State) {
        val plKey = "${state.signedIn}|${state.accountLabel}|${state.playlists.size}|${state.playlists.firstOrNull()?.id.orEmpty()}"
        if (plKey != lastPlaylistsPayloadKey) {
            lastPlaylistsPayloadKey = plKey
            broadcastPlaylistsState(state)
        }
        val trKey = "${state.selectedPlaylistId.orEmpty()}|${state.loadingTracksPlaylistId.orEmpty()}|${state.selectedTracks.size}|${state.selectedTracks.firstOrNull()?.videoId.orEmpty()}|${state.error.orEmpty()}"
        if (trKey != lastPlaylistTracksPayloadKey) {
            lastPlaylistTracksPayloadKey = trKey
            broadcastPlaylistTracks(state)
        }
    }

    private fun broadcastPlaylistsState(state: YtAccountBus.State) {
        broadcastControlJson(JSONObject().apply {
            put("type", "playlists_state")
            put("signedIn", state.signedIn)
            put("accountLabel", state.accountLabel)
            put("playlists", SongResolver.playlistsToJsonArray(state.playlists))
        })
    }

    private fun broadcastPlaylistTracks(state: YtAccountBus.State) {
        val plId = state.selectedPlaylistId ?: return
        broadcastControlJson(JSONObject().apply {
            put("type", "playlist_tracks")
            put("playlistId", plId)
            put("title", state.selectedPlaylistTitle)
            put("loading", state.loadingTracksPlaylistId == plId)
            put("error", state.error.orEmpty())
            put("tracks", SongResolver.tracksToJsonArray(state.selectedTracks))
        })
    }

    private fun broadcastNowPlaying(info: NowPlayingInfo) {
        broadcastControlJson(JSONObject().apply {
            put("type", "now_playing")
            put("title", info.title)
            put("artist", info.artist)
            put("isPlaying", info.isPlaying)
            put("playerName", info.playerName)
            put("listenerEnabled", info.listenerEnabled)
            put("positionMs", info.livePositionMs())
            put("durationMs", info.durationMs)
        })
    }

    private fun syncQueueToBusAndPeers() {
        val list = upNextQueue.toList()
        val activeItem = activeQueueItem
        HostStreamBus.update {
            it.copy(
                queue = list,
                activeQueueItem = activeItem,
                currentQueueIndex = if (list.isEmpty()) -1 else 0
            )
        }
        broadcastQueueState(list, activeItem)
    }

    private fun broadcastQueueState(list: List<SharedQueueItem>, activeItem: SharedQueueItem?) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(queueItemToJson(item))
        }
        broadcastControlJson(JSONObject().apply {
            put("type", "queue_state")
            put("queue", arr)
            put("currentIndex", if (list.isEmpty()) -1 else 0)
            put("listenerCount", maxOf(1, connectedPeers.size))
            if (activeItem != null) {
                put("activeItem", queueItemToJson(activeItem))
            }
        })
    }

    private fun queueItemToJson(item: SharedQueueItem): JSONObject {
        return JSONObject().apply {
            put("id", item.id)
            put("label", item.label)
            put("url", item.url)
            put("addedBy", item.addedBy)
            put("artist", item.artist)
        }
    }

    private fun broadcastControlJson(json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        for (dc in controlChannels.values) {
            if (dc.state() == DataChannel.State.OPEN) {
                val direct = ByteBuffer.allocateDirect(bytes.size).apply {
                    put(bytes)
                    flip()
                }
                dc.send(DataChannel.Buffer(direct, false))
            }
        }
    }

    private fun buildConnectedStatus(total: Int): String {
        return if (total <= 1) {
            "Live Audio-Only Jam — your screen is private."
        } else {
            "Live Audio-Only Jam — $total friends listening!"
        }
    }

    fun createServerlessOffer() {
        val factory = peerConnectionFactory ?: return

        // Close an earlier unanswered invite slot so repeated invite clicks never leak sockets
        val prevPeerId = currentInvitePeerId
        if (prevPeerId != null &&
            !connectedPeers.contains(prevPeerId) &&
            !appliedAnswersByPeer.containsKey(prevPeerId)
        ) {
            peerOpusConfigVersion.remove(prevPeerId)
            runCatching { audioChannels.remove(prevPeerId)?.close() }
            runCatching { controlChannels.remove(prevPeerId)?.close() }
            runCatching { peerConnections.remove(prevPeerId)?.close() }
        }

        serverlessSeq += 1
        val slotNum = serverlessSeq
        val peerId = "serverless_$slotNum"
        val peerLabel = "Friend #$slotNum"
        currentInvitePeerId = peerId
        currentInviteSlotNumber = slotNum

        val offerPublished = AtomicBoolean(false)
        var peerConn: PeerConnection? = null

        HostStreamBus.update {
            it.copy(
                offerCode = null,
                answerApplied = false,
                inviteSlotNumber = slotNum,
                connected = connectedPeers.isNotEmpty(),
                connectedCount = connectedPeers.size,
                error = null,
                status = "Creating Invite #$slotNum…"
            )
        }

        fun publishOfferNow() {
            if (!offerPublished.compareAndSet(false, true)) return
            val sdp = peerConn?.localDescription?.description
            if (sdp.isNullOrBlank()) {
                HostStreamBus.update { it.copy(error = "Could not build invite #$slotNum.") }
                return
            }
            val code = ServerlessSignalCodec.encodeOffer(sdp)
            HostStreamBus.update {
                it.copy(
                    status = "Invite #$slotNum ready — send on WhatsApp, then paste $peerLabel's reply.",
                    offerCode = code
                )
            }
        }

        val rtcConfig = WebRtcIceHelper.buildRtcConfig(iceServers)
        var candidateCount = 0
        peerConn = factory.createPeerConnection(rtcConfig, object : SimplePeerConnectionObserver() {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null) {
                    candidateCount += 1
                    if (!offerPublished.get()) {
                        HostStreamBus.update {
                            it.copy(status = "Finding network route for Invite #$slotNum ($candidateCount)…")
                        }
                    }
                }
            }

            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
                if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                    publishOfferNow()
                }
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                when (newState) {
                    PeerConnection.IceConnectionState.CHECKING -> {
                        HostStreamBus.update { it.copy(status = "Linking $peerLabel over 5G / Wi-Fi…") }
                    }
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        connectedPeers.add(peerId)
                        val total = connectedPeers.size
                        HostStreamBus.update {
                            it.copy(
                                connected = true,
                                connectedCount = total,
                                error = null,
                                status = buildConnectedStatus(total)
                            )
                        }
                        mainHandler.post {
                            syncQueueToBusAndPeers()
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        connectedPeers.remove(peerId)
                        val total = connectedPeers.size
                        HostStreamBus.update {
                            it.copy(
                                connected = total > 0,
                                connectedCount = total,
                                status = if (total > 0) {
                                    "$peerLabel 5G P2P blocked ($total still live)"
                                } else {
                                    "Direct 5G link blocked — use Wi-Fi/Hotspot or 5G Relay"
                                },
                                error = "Both on 5G CGNAT? Put 1 phone on Wi-Fi/Hotspot, OR enter the same 5G Relay (TURN) on Home screen on both phones."
                            )
                        }
                    }
                    else -> {}
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        connectedPeers.add(peerId)
                        val total = connectedPeers.size
                        HostStreamBus.update {
                            it.copy(
                                connected = true,
                                connectedCount = total,
                                error = null,
                                status = buildConnectedStatus(total)
                            )
                        }
                        mainHandler.post {
                            syncQueueToBusAndPeers()
                        }
                    }
                    PeerConnection.PeerConnectionState.FAILED -> {
                        connectedPeers.remove(peerId)
                        val total = connectedPeers.size
                        HostStreamBus.update {
                            it.copy(
                                connected = total > 0,
                                connectedCount = total,
                                status = if (total > 0) {
                                    "$peerLabel 5G P2P blocked ($total still live)"
                                } else {
                                    "Direct 5G link blocked — use Wi-Fi/Hotspot or 5G Relay"
                                },
                                error = "Both on 5G CGNAT? Put 1 phone on Wi-Fi/Hotspot, OR enter the same 5G Relay (TURN) on Home screen on both phones."
                            )
                        }
                    }
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.CLOSED -> {
                        connectedPeers.remove(peerId)
                        if (newState == PeerConnection.PeerConnectionState.CLOSED) {
                            peerOpusConfigVersion.remove(peerId)
                            runCatching { audioChannels.remove(peerId)?.close() }
                            runCatching { controlChannels.remove(peerId)?.close() }
                            peerConnections.remove(peerId)
                        }
                        val total = connectedPeers.size
                        HostStreamBus.update {
                            it.copy(
                                connected = total > 0,
                                connectedCount = total,
                                status = if (total == 0) {
                                    "$peerLabel disconnected."
                                } else {
                                    "$peerLabel left • $total still live"
                                }
                            )
                        }
                        mainHandler.post { syncQueueToBusAndPeers() }
                    }
                    else -> {}
                }
            }
        }) ?: return

        peerConnections[peerId] = peerConn

        WebRtcIceHelper.createAudioDataChannel(peerConn, ordered = false)?.let { audioChannels[peerId] = it }
        attachControlChannel(peerId, peerConn, peerLabel = "Friend $slotNum")

        peerConn.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                peerConn.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        mainHandler.postDelayed({ publishOfferNow() }, 8000)
                    }

                    override fun onSetFailure(error: String?) {
                        HostStreamBus.update { it.copy(error = "Local offer failed: ${error ?: "unknown"}") }
                    }
                }, desc)
            }

            override fun onCreateFailure(error: String?) {
                HostStreamBus.update { it.copy(error = "Offer failed: ${error ?: "unknown"}") }
            }
        }, MediaConstraints())
    }

    private fun connectSignaling(serverOrigin: String) {
        val uri = Uri.parse(serverOrigin)
        val wsScheme = if (uri.scheme == "https") "wss" else "ws"
        val wsUrl = "$wsScheme://${uri.authority}/ws"
        val request = Request.Builder().url(wsUrl).build()

        signalingSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendWsJson(
                    JSONObject().apply {
                        put("type", "attach_stream_host")
                        put("code", roomCode)
                        put("clientId", clientId)
                        put("name", displayName)
                    }
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (msg.optString("type")) {
                    "stream_host_attached" -> {
                        sendWsJson(
                            JSONObject().apply {
                                put("type", "stream_start")
                                put("streamType", "android-host")
                                put("name", displayName)
                            }
                        )
                    }
                    "webrtc_viewer_ready" -> {
                        val viewerId = msg.optString("viewerId")
                        if (viewerId.isNotBlank()) {
                            createOfferForViewer(viewerId)
                        }
                    }
                    "webrtc_answer" -> {
                        val fromId = msg.optString("fromId")
                        val sdp = msg.optString("sdp")
                        peerConnections[fromId]?.setRemoteDescription(
                            SimpleSdpObserver(),
                            SessionDescription(SessionDescription.Type.ANSWER, sdp)
                        )
                    }
                    "webrtc_ice" -> {
                        val fromId = msg.optString("fromId")
                        val cand = msg.optJSONObject("candidate") ?: return
                        peerConnections[fromId]?.addIceCandidate(
                            IceCandidate(
                                cand.optString("sdpMid"),
                                cand.optInt("sdpMLineIndex"),
                                cand.optString("candidate")
                            )
                        )
                    }
                }
            }
        })
    }

    private fun createOfferForViewer(viewerId: String) {
        val factory = peerConnectionFactory ?: return
        peerConnections.remove(viewerId)?.close()
        audioChannels.remove(viewerId)?.close()
        controlChannels.remove(viewerId)?.close()

        val rtcConfig = WebRtcIceHelper.buildRtcConfig(iceServers)
        val pc = factory.createPeerConnection(rtcConfig, object : SimplePeerConnectionObserver() {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                sendWsJson(
                    JSONObject().apply {
                        put("type", "webrtc_ice")
                        put("targetId", viewerId)
                        put(
                            "candidate",
                            JSONObject().apply {
                                put("candidate", candidate.sdp)
                                put("sdpMid", candidate.sdpMid)
                                put("sdpMLineIndex", candidate.sdpMLineIndex)
                            }
                        )
                    }
                )
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                if (newState == PeerConnection.PeerConnectionState.FAILED ||
                    newState == PeerConnection.PeerConnectionState.CLOSED
                ) {
                    peerConnections.remove(viewerId)?.close()
                    audioChannels.remove(viewerId)?.close()
                    controlChannels.remove(viewerId)?.close()
                }
            }
        }) ?: return

        peerConnections[viewerId] = pc

        WebRtcIceHelper.createAudioDataChannel(pc, ordered = true)?.let { audioChannels[viewerId] = it }
        attachControlChannel(viewerId, pc)

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                pc.setLocalDescription(SimpleSdpObserver(), desc)
                sendWsJson(
                    JSONObject().apply {
                        put("type", "webrtc_offer")
                        put("targetId", viewerId)
                        put("sdp", desc.description)
                    }
                )
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) {}
            override fun onSetFailure(error: String?) {}
        }, MediaConstraints())
    }

    private fun sendWsJson(json: JSONObject) {
        signalingSocket?.send(json.toString())
    }

    private fun shutdownAndStop() {
        cleanupResources(sendStopSignal = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupResources(sendStopSignal: Boolean) {
        isStreaming.set(false)
        serverlessSeq = 0
        currentInvitePeerId = null
        currentInviteSlotNumber = 1
        connectedPeers.clear()
        appliedAnswersByPeer.clear()
        queueSessionEpoch += 1
        mainHandler.removeCallbacksAndMessages(null)
        YtAccountBus.setServiceObserver(null)
        lastPlaylistsPayloadKey = ""
        lastPlaylistTracksPayloadKey = ""
        unregisterScreenStateReceiver()
        SyncJamGeckoEngine.stopPlayback()
        releaseInAppMediaHold()
        releaseBackgroundLocks()
        upNextQueue.clear()
        playedHistory.clear()
        activeQueueItem = null
        inAppNowPlaying = NowPlayingInfo()
        playRequestSeq = 0L
        inAppCommandSeq = 0L
        forceAdpcmFallback = false
        latestOpusConfigPacket = null
        opusConfigVersion = 0
        peerOpusConfigVersion.clear()

        if (HostStreamBus.activeService === this) {
            HostStreamBus.activeService = null
        }
        HostStreamBus.update { HostStreamBus.UiState() }

        if (sendStopSignal && mode == MODE_SERVER) {
            sendWsJson(JSONObject().apply { put("type", "stream_stop") })
        }
        signalingSocket?.close(1000, "stopped")
        signalingSocket = null

        val rec = synchronized(captureLock) {
            val r = audioRecord
            audioRecord = null
            r
        }
        runCatching { rec?.stop() }

        audioChannels.values.forEach { runCatching { it.close() } }
        audioChannels.clear()
        controlChannels.values.forEach { runCatching { it.close() } }
        controlChannels.clear()
        peerConnections.values.forEach { runCatching { it.close() } }
        peerConnections.clear()

        audioThread?.let { t ->
            t.interrupt()
            if (t !== Thread.currentThread()) {
                runCatching { t.join(400) }
            }
        }
        audioThread = null

        runCatching { peerConnectionFactory?.dispose() }
        peerConnectionFactory = null
        runCatching { audioDeviceModule?.release() }
        audioDeviceModule = null
        runCatching { rec?.release() }
        runCatching { keepAliveVirtualDisplay?.release() }
        keepAliveVirtualDisplay = null
        runCatching { keepAliveImageReader?.setOnImageAvailableListener(null, null) }
        runCatching { keepAliveImageReader?.close() }
        keepAliveImageReader = null
        runCatching { keepAliveThread?.quitSafely() }
        keepAliveThread = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireBackgroundLocks() {
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            if (pm != null) {
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SyncJam::HostWakeLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                wakeLock = wl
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
                val wifi = wm.createWifiLock(lockMode, "SyncJamHostWifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                wifiLock = wifi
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

    private fun activateInAppMediaHold(info: NowPlayingInfo) {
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
                    .setOnAudioFocusChangeListener {}
                    .build()
                am.requestAudioFocus(req)
                audioFocusRequest = req
            }
        }
        runCatching {
            val ms = platformMediaSession ?: MediaSession(this, "SyncJamPlayer").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() = handleTransportCommand("play", fromRemote = false)
                    override fun onPause() = handleTransportCommand("pause", fromRemote = false)
                    override fun onSkipToNext() = handleTransportCommand("next", fromRemote = false)
                    override fun onSkipToPrevious() = handleTransportCommand("prev", fromRemote = false)
                    override fun onSeekTo(pos: Long) = handleSeekTo(pos, fromRemote = false)
                }, mainHandler)
                platformMediaSession = this
            }
            val metaBuilder = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, info.title.ifBlank { "SyncJam Queue" })
                .putString(MediaMetadata.METADATA_KEY_ARTIST, info.artist)
            if (info.durationMs > 0L) {
                metaBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, info.durationMs)
            }
            ms.setMetadata(metaBuilder.build())
            val stateCode = if (info.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SEEK_TO
            ms.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(
                        stateCode,
                        info.livePositionMs(),
                        if (info.isPlaying) 1.0f else 0f
                    )
                    .build()
            )
            ms.isActive = true
        }
    }

    private fun releaseInAppMediaHold() {
        runCatching {
            platformMediaSession?.isActive = false
            platformMediaSession?.release()
        }
        platformMediaSession = null
        runCatching {
            val req = audioFocusRequest
            if (req != null) {
                val am = getSystemService(AUDIO_SERVICE) as? AudioManager
                am?.abandonAudioFocusRequest(req)
            }
        }
        audioFocusRequest = null
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!isStreaming.get()) return
                val action = intent?.action ?: return
                if (action == Intent.ACTION_SCREEN_OFF || action == Intent.ACTION_SCREEN_ON) {
                    SyncJamGeckoEngine.reinforceBackgroundPlayback()
                    if (inAppNowPlaying.isPlaying || activeQueueItem != null) {
                        activateInAppMediaHold(inAppNowPlaying)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenStateReceiver = receiver
        }
    }

    private fun unregisterScreenStateReceiver() {
        val receiver = screenStateReceiver ?: return
        screenStateReceiver = null
        runCatching { unregisterReceiver(receiver) }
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
            1,
            Intent(this, HostStreamService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stream_notification)
            .setContentTitle("SyncJam In-App Audio Jam Active")
            .setContentText("Streaming only SyncJam music — other apps stay private")
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stream_notification, "End Jam", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SyncJam Live Stream",
                NotificationManager.IMPORTANCE_HIGH
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun extractResultData(intent: Intent?): Intent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    companion object {
        const val ACTION_STOP = "com.syncjam.app.ACTION_STOP_STREAM"
        const val MODE_SERVER = "server"
        const val MODE_SERVERLESS = "serverless"

        const val EXTRA_MODE = "mode"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SERVER_ORIGIN = "server_origin"
        const val EXTRA_ROOM_CODE = "room_code"
        const val EXTRA_CLIENT_ID = "client_id"
        const val EXTRA_DISPLAY_NAME = "display_name"
        const val EXTRA_ICE_SERVERS_JSON = "ice_servers_json"

        private const val CHANNEL_ID = "syncjam_stream_channel"
        private const val NOTIFICATION_ID = 4012
    }
}
