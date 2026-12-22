package com.syncjam.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.NavigationDelegate.LoadRequest
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.lang.ref.WeakReference

/**
 * Manages a singleton Mozilla GeckoRuntime + reusable GeckoSession with bundled uBlock Origin (.xpi)
 * and the built-in SyncJam player WebExtension for ad-free background YouTube Music playback.
 */
object SyncJamGeckoEngine {
    private const val TAG = "SyncJamGecko"
    private const val UBLOCK_ID = "uBlock0@raymondhill.net"
    private const val UBLOCK_ASSET_URI = "resource://android/assets/ublock_origin.xpi"
    private const val BRIDGE_ID = "syncjam-player@syncjam.app"
    private const val BRIDGE_ASSET_URI = "resource://android/assets/syncjam_player/"
    private const val NATIVE_APP_ID = "syncjam"

    private val mainHandler = Handler(Looper.getMainLooper())

    private var runtime: GeckoRuntime? = null
    private var session: GeckoSession? = null
    private var attachedView: WeakReference<BackgroundAudioGeckoView>? = null
    private var activePort: WebExtension.Port? = null
    private var activeGeckoMediaSession: MediaSession? = null
    private var extensionsInitialized = false

    @Volatile
    var uBlockReady: Boolean = false
        private set

    @Volatile
    var engineUnavailable: Boolean = false
        private set

    @Volatile
    var engineError: String? = null
        private set

    private var pendingUrlToLoad: String? = null
    private var lastReportedTitle: String = ""
    private var lastReportedArtist: String = ""
    private var lastReportedPlaying: Boolean = false
    private var lastReportedPositionMs: Long = 0L
    private var lastReportedDurationMs: Long = 0L

    fun isAvailable(): Boolean = !engineUnavailable

    fun init(context: Context) {
        if (engineUnavailable) return
        val appContext = context.applicationContext
        mainHandler.post {
            ensureInitializedOnMain(appContext)
        }
    }

    fun attachView(view: BackgroundAudioGeckoView) {
        if (engineUnavailable) return
        mainHandler.post {
            ensureInitializedOnMain(view.context.applicationContext)
            val s = session ?: return@post
            runCatching {
                val previousView = attachedView?.get()
                if (previousView != null && previousView !== view && previousView.session === s) {
                    runCatching { previousView.releaseSession() }
                }
                if (view.session !== s) {
                    if (view.session != null) {
                        runCatching { view.releaseSession() }
                    }
                    view.setSession(s)
                }
                s.setActive(true)
                s.setPriorityHint(GeckoSession.PRIORITY_HIGH)
                attachedView = WeakReference(view)
            }.onFailure { err ->
                Log.w(TAG, "Failed attaching GeckoView", err)
            }
        }
    }

    fun detachView(view: BackgroundAudioGeckoView) {
        mainHandler.post {
            if (view.session != null) {
                runCatching { view.releaseSession() }
            }
            if (attachedView?.get() === view) {
                attachedView = null
            }
            // Keep GeckoSession active in background while a Host jam is running
            if (HostStreamBus.currentState.active) {
                session?.setActive(true)
                session?.setPriorityHint(GeckoSession.PRIORITY_HIGH)
            }
        }
    }

    fun loadTrack(context: Context, url: String) {
        val appContext = context.applicationContext
        mainHandler.post {
            ensureInitializedOnMain(appContext)
            val s = session
            if (s == null) {
                pendingUrlToLoad = url
                return@post
            }
            lastReportedTitle = ""
            lastReportedArtist = ""
            lastReportedPlaying = false
            lastReportedPositionMs = 0L
            lastReportedDurationMs = 0L
            activeGeckoMediaSession = null
            sendPortCommand("reset")
            s.setActive(true)
            s.setPriorityHint(GeckoSession.PRIORITY_HIGH)
            if (uBlockReady) {
                pendingUrlToLoad = null
                s.loadUri(url)
            } else {
                // Give uBlock Origin a brief window on first cold start before opening the stream URL
                pendingUrlToLoad = url
                mainHandler.postDelayed({
                    if (pendingUrlToLoad == url) {
                        pendingUrlToLoad = null
                        session?.loadUri(url)
                    }
                }, 1200L)
            }
        }
    }

    fun sendCommand(cmd: String) {
        mainHandler.post {
            sendPortCommand(cmd)
            val ms = activeGeckoMediaSession
            when (cmd) {
                "play" -> ms?.play()
                "pause" -> ms?.pause()
                "toggle" -> {
                    if (lastReportedPlaying) ms?.pause() else ms?.play()
                }
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val clamped = maxOf(0L, positionMs)
        mainHandler.post {
            val dur = lastReportedDurationMs
            val targetMs = if (dur > 0L) clamped.coerceAtMost(dur) else clamped
            lastReportedPositionMs = targetMs
            val port = activePort
            if (port != null) {
                sendPortCommand("seek_to") { put("positionMs", targetMs) }
            } else {
                runCatching { activeGeckoMediaSession?.seekTo(targetMs / 1000.0, false) }
            }
        }
    }

    fun seekBy(deltaMs: Long) {
        mainHandler.post {
            val dur = lastReportedDurationMs
            val targetMs = if (dur > 0L) {
                (lastReportedPositionMs + deltaMs).coerceIn(0L, dur)
            } else {
                maxOf(0L, lastReportedPositionMs + deltaMs)
            }
            lastReportedPositionMs = targetMs
            val port = activePort
            if (port != null) {
                sendPortCommand("seek_by") { put("deltaMs", deltaMs) }
            } else {
                runCatching { activeGeckoMediaSession?.seekTo(targetMs / 1000.0, false) }
            }
        }
    }

    fun stopPlayback() {
        mainHandler.post {
            pendingUrlToLoad = null
            sendPortCommand("pause")
            activeGeckoMediaSession?.pause()
            activeGeckoMediaSession = null
            lastReportedTitle = ""
            lastReportedArtist = ""
            lastReportedPlaying = false
            lastReportedPositionMs = 0L
            lastReportedDurationMs = 0L
            session?.loadUri("about:blank")
        }
    }

    private fun sendPortCommand(cmd: String, extras: (JSONObject.() -> Unit)? = null) {
        val port = activePort ?: return
        runCatching {
            port.postMessage(JSONObject().apply {
                put("type", "command")
                put("cmd", cmd)
                extras?.invoke(this)
            })
        }
    }

    private fun ensureInitializedOnMain(appContext: Context) {
        if (engineUnavailable) return
        try {
            if (runtime == null) {
                val settings = GeckoRuntimeSettings.Builder()
                    .consoleOutput(false)
                    .build()
                runtime = GeckoRuntime.create(appContext, settings)
            }
            val rt = runtime ?: return

            if (!extensionsInitialized) {
                extensionsInitialized = true
                setupExtensions(rt)
            }

            if (session == null) {
                val sessionSettings = GeckoSessionSettings.Builder()
                    .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
                    .suspendMediaWhenInactive(false)
                    .useTrackingProtection(false)
                    .allowJavascript(true)
                    .usePrivateMode(false)
                    .build()

                val newSession = GeckoSession(sessionSettings)
                newSession.permissionDelegate = createPermissionDelegate()
                newSession.navigationDelegate = createNavigationDelegate()
                newSession.mediaSessionDelegate = createMediaSessionDelegate()
                newSession.open(rt)
                newSession.setActive(true)
                newSession.setPriorityHint(GeckoSession.PRIORITY_HIGH)
                session = newSession
            }
        } catch (t: Throwable) {
            Log.e(TAG, "GeckoView engine unavailable on this device", t)
            engineUnavailable = true
            engineError = "${t::class.java.simpleName}: ${t.message}"
            session = null
            runtime = null
        }
    }

    private fun setupExtensions(rt: GeckoRuntime) {
        val controller = rt.webExtensionController
        controller.promptDelegate = object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<out String>,
                origins: Array<out String>
            ): GeckoResult<WebExtension.PermissionPromptResponse> {
                return GeckoResult.fromValue(
                    WebExtension.PermissionPromptResponse(true, true)
                )
            }

            @Deprecated("Deprecated in GeckoView")
            override fun onInstallPrompt(extension: WebExtension): GeckoResult<AllowOrDeny> {
                return GeckoResult.allow()
            }

            @Deprecated("Deprecated in GeckoView")
            override fun onInstallPrompt(
                extension: WebExtension,
                permissions: Array<out String>,
                origins: Array<out String>
            ): GeckoResult<AllowOrDeny> {
                return GeckoResult.allow()
            }

            override fun onUpdatePrompt(
                currentlyInstalled: WebExtension,
                updatedExtension: WebExtension,
                newPermissions: Array<out String>,
                newOrigins: Array<out String>
            ): GeckoResult<AllowOrDeny> {
                return GeckoResult.allow()
            }

            override fun onOptionalPrompt(
                extension: WebExtension,
                permissions: Array<out String>,
                origins: Array<out String>
            ): GeckoResult<AllowOrDeny> {
                return GeckoResult.allow()
            }
        }

        controller.ensureBuiltIn(BRIDGE_ASSET_URI, BRIDGE_ID).accept(
            { ext ->
                if (ext != null) {
                    ext.setMessageDelegate(bridgeMessageDelegate, NATIVE_APP_ID)
                    controller.enable(ext, WebExtensionController.EnableSource.APP)
                    controller.setAllowedInPrivateBrowsing(ext, true)
                }
            },
            { err ->
                Log.w(TAG, "Built-in player bridge install warning", err)
            }
        )

        controller.list().accept(
            { existing ->
                val found = existing?.firstOrNull { it.id == UBLOCK_ID }
                if (found != null) {
                    activateUBlock(controller, found)
                } else {
                    controller.install(UBLOCK_ASSET_URI).accept(
                        { installed ->
                            if (installed != null) {
                                activateUBlock(controller, installed)
                            } else {
                                markUBlockFallback("uBlock Origin returned null extension")
                            }
                        },
                        { err ->
                            markUBlockFallback("uBlock Origin install failed: ${err?.message}")
                        }
                    )
                }
            },
            { _ ->
                controller.install(UBLOCK_ASSET_URI).accept(
                    { installed ->
                        if (installed != null) {
                            activateUBlock(controller, installed)
                        }
                    },
                    { err ->
                        markUBlockFallback("uBlock Origin install failed: ${err?.message}")
                    }
                )
            }
        )
    }

    private fun activateUBlock(controller: WebExtensionController, ext: WebExtension) {
        controller.enable(ext, WebExtensionController.EnableSource.APP)
        controller.setAllowedInPrivateBrowsing(ext, true)
        uBlockReady = true
        engineError = null
        val pending = pendingUrlToLoad
        if (pending != null) {
            pendingUrlToLoad = null
            session?.loadUri(pending)
        }
    }

    private fun markUBlockFallback(reason: String) {
        Log.w(TAG, reason)
        engineError = reason
        uBlockReady = true
        val pending = pendingUrlToLoad
        if (pending != null) {
            pendingUrlToLoad = null
            session?.loadUri(pending)
        }
    }

    private val bridgeMessageDelegate = object : WebExtension.MessageDelegate {
        override fun onMessage(
            nativeApp: String,
            message: Any,
            sender: WebExtension.MessageSender
        ): GeckoResult<Any>? {
            handleJsPayload(message)
            return null
        }

        override fun onConnect(port: WebExtension.Port) {
            activePort = port
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    handleJsPayload(message)
                }

                override fun onDisconnect(port: WebExtension.Port) {
                    if (activePort === port) {
                        activePort = null
                    }
                }
            })
        }
    }

    private fun handleJsPayload(message: Any) {
        val json = message as? JSONObject ?: return
        when (json.optString("type")) {
            "playback_update" -> {
                val title = json.optString("title").trim()
                val artist = json.optString("artist").trim()
                val playing = json.optBoolean("playing", false)
                val posMs = json.optLong("positionMs", -1L)
                val durMs = json.optLong("durationMs", -1L)
                if (title.isNotEmpty()) lastReportedTitle = title
                if (artist.isNotEmpty()) lastReportedArtist = artist
                lastReportedPlaying = playing
                if (posMs >= 0L) lastReportedPositionMs = posMs
                if (durMs >= 0L) lastReportedDurationMs = durMs
                HostStreamBus.updateInAppPlayerState(
                    title = title.ifBlank { lastReportedTitle },
                    artist = artist.ifBlank { lastReportedArtist },
                    isPlaying = playing,
                    positionMs = lastReportedPositionMs,
                    durationMs = lastReportedDurationMs
                )
            }
            "track_ended" -> {
                HostStreamBus.notifyInAppTrackEnded()
            }
        }
    }

    private fun createPermissionDelegate(): GeckoSession.PermissionDelegate {
        return object : GeckoSession.PermissionDelegate {
            override fun onAndroidPermissionsRequest(
                session: GeckoSession,
                permissions: Array<out String>?,
                callback: GeckoSession.PermissionDelegate.Callback
            ) {
                callback.grant()
            }

            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: ContentPermission
            ): GeckoResult<Int> {
                val grant = when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
                    GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS ->
                        ContentPermission.VALUE_ALLOW
                    else -> ContentPermission.VALUE_DENY
                }
                return GeckoResult.fromValue(grant)
            }
        }
    }

    private fun createNavigationDelegate(): GeckoSession.NavigationDelegate {
        return object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                session: GeckoSession,
                request: LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uriStr = request.uri
                if (uriStr == "about:blank") return GeckoResult.allow()
                val parsed = runCatching { Uri.parse(uriStr) }.getOrNull()
                    ?: return GeckoResult.deny()
                val scheme = parsed.scheme?.lowercase().orEmpty()
                if (scheme != "http" && scheme != "https") {
                    return GeckoResult.deny()
                }
                val host = parsed.host?.lowercase().orEmpty()
                val allowed = host.endsWith("youtube.com") ||
                    host == "youtu.be" ||
                    host.endsWith("googlevideo.com") ||
                    host.endsWith("ytimg.com") ||
                    host.endsWith("gstatic.com") ||
                    host.endsWith("ggpht.com") ||
                    host.endsWith("googleusercontent.com") ||
                    host.endsWith("accounts.google.com") ||
                    host == "google.com" ||
                    host.endsWith(".google.com")
                return if (allowed) GeckoResult.allow() else GeckoResult.deny()
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession> {
                if (uri.startsWith("https://music.youtube.com") || uri.startsWith("https://accounts.google.com")) {
                    session.loadUri(uri)
                }
                return GeckoResult.fromValue(null)
            }
        }
    }

    private fun createMediaSessionDelegate(): MediaSession.Delegate {
        return object : MediaSession.Delegate {
            override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
                activeGeckoMediaSession = mediaSession
                session.setActive(true)
                session.setPriorityHint(GeckoSession.PRIORITY_HIGH)
            }

            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {
                if (activeGeckoMediaSession === mediaSession) {
                    activeGeckoMediaSession = null
                }
            }

            override fun onMetadata(
                session: GeckoSession,
                mediaSession: MediaSession,
                meta: MediaSession.Metadata
            ) {
                activeGeckoMediaSession = mediaSession
                val t = meta.title?.trim().orEmpty()
                val a = meta.artist?.trim().orEmpty()
                if (t.isNotEmpty()) lastReportedTitle = t
                if (a.isNotEmpty()) lastReportedArtist = a
                HostStreamBus.updateInAppPlayerState(
                    title = lastReportedTitle,
                    artist = lastReportedArtist,
                    isPlaying = lastReportedPlaying,
                    positionMs = lastReportedPositionMs,
                    durationMs = lastReportedDurationMs
                )
            }

            override fun onPositionState(
                session: GeckoSession,
                mediaSession: MediaSession,
                positionState: MediaSession.PositionState
            ) {
                activeGeckoMediaSession = mediaSession
                val durMs = if (positionState.duration.isFinite() && positionState.duration > 0.0) {
                    (positionState.duration * 1000.0).toLong()
                } else {
                    lastReportedDurationMs
                }
                val posMs = if (positionState.position.isFinite() && positionState.position >= 0.0) {
                    (positionState.position * 1000.0).toLong()
                } else {
                    lastReportedPositionMs
                }
                val changed = kotlin.math.abs(durMs - lastReportedDurationMs) >= 500L ||
                    kotlin.math.abs(posMs - lastReportedPositionMs) >= 1500L
                lastReportedDurationMs = durMs
                lastReportedPositionMs = posMs
                if (changed) {
                    HostStreamBus.updateInAppPlayerState(
                        title = lastReportedTitle,
                        artist = lastReportedArtist,
                        isPlaying = lastReportedPlaying,
                        positionMs = posMs,
                        durationMs = durMs
                    )
                }
            }

            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                activeGeckoMediaSession = mediaSession
                lastReportedPlaying = true
                HostStreamBus.updateInAppPlayerState(
                    title = lastReportedTitle,
                    artist = lastReportedArtist,
                    isPlaying = true,
                    positionMs = lastReportedPositionMs,
                    durationMs = lastReportedDurationMs
                )
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                activeGeckoMediaSession = mediaSession
                lastReportedPlaying = false
                HostStreamBus.updateInAppPlayerState(
                    title = lastReportedTitle,
                    artist = lastReportedArtist,
                    isPlaying = false,
                    positionMs = lastReportedPositionMs,
                    durationMs = lastReportedDurationMs
                )
            }

            override fun onStop(session: GeckoSession, mediaSession: MediaSession) {
                lastReportedPlaying = false
                HostStreamBus.updateInAppPlayerState(
                    title = lastReportedTitle,
                    artist = lastReportedArtist,
                    isPlaying = false,
                    positionMs = lastReportedPositionMs,
                    durationMs = lastReportedDurationMs
                )
            }
        }
    }
}
