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
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.lang.ref.WeakReference

/**
 * Manages a singleton Mozilla GeckoRuntime + self-healing GeckoSession with bundled uBlock Origin (.xpi)
 * and the built-in SyncJam player WebExtension for ad-free background YouTube Music playback.
 */
object SyncJamGeckoEngine {
    private const val TAG = "SyncJamGecko"
    private const val UBLOCK_ID = "uBlock0@raymondhill.net"
    private const val UBLOCK_ASSET_URI = "resource://android/assets/ublock_origin.xpi"
    private const val BRIDGE_ID = "syncjam-player@syncjam.app"
    private const val BRIDGE_ASSET_URI = "resource://android/assets/syncjam_player/"
    private const val NATIVE_APP_ID = "syncjam"
    private const val LOAD_WATCHDOG_MS = 11000L

    private val mainHandler = Handler(Looper.getMainLooper())

    private var runtime: GeckoRuntime? = null
    private var session: GeckoSession? = null
    private var attachedView: WeakReference<BackgroundAudioGeckoView>? = null
    private var activePort: WebExtension.Port? = null
    private var activeGeckoMediaSession: MediaSession? = null
    private var uBlockExtension: WebExtension? = null
    private var extensionsInitialized = false
    private var uBlockEnabledPref: Boolean = true
    private var appContextRef: Context? = null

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
    private var currentTrackUrl: String? = null
    private var trackLoadGen: Long = 0L
    private var retriedCurrentLoad: Boolean = false
    private var sessionDead: Boolean = false
    private var lastAttachedUrl: String = ""
    private var lastReportedTitle: String = ""
    private var lastReportedArtist: String = ""
    private var lastReportedPlaying: Boolean = false
    private var lastReportedPositionMs: Long = 0L
    private var lastReportedDurationMs: Long = 0L

    fun isAvailable(): Boolean = !engineUnavailable

    fun init(context: Context) {
        if (engineUnavailable) return
        val appContext = context.applicationContext
        appContextRef = appContext
        YtAccountBus.initFromPrefs(appContext)
        uBlockEnabledPref = YtAccountBus.currentState.uBlockEnabled
        mainHandler.post {
            ensureInitializedOnMain(appContext)
        }
    }

    fun openSignInPage(context: Context, switchAccount: Boolean = false) {
        val url = if (switchAccount) {
            "https://accounts.google.com/AccountChooser?continue=https%3A%2F%2Fmusic.youtube.com%2F"
        } else {
            "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com%2F"
        }
        loadTrack(context, url, watchdog = false)
    }

    fun pauseAndParkIfIdle() {
        if (HostStreamBus.currentState.active) return
        mainHandler.post {
            if (HostStreamBus.currentState.active) return@post
            closeAndResetSessionLocked()
        }
    }

    fun clearAuthCookies(context: Context) {
        appContextRef = context.applicationContext
        mainHandler.post {
            val storage = runtime?.storageController ?: return@post
            val flags = StorageController.ClearFlags.COOKIES or
                StorageController.ClearFlags.DOM_STORAGES or
                StorageController.ClearFlags.AUTH_SESSIONS
            storage.clearDataFromBaseDomain("youtube.com", flags)
            storage.clearDataFromBaseDomain("google.com", flags)
            storage.clearDataFromBaseDomain("googleusercontent.com", flags)
            YtAccountBus.update { it.copy(currentPageUrl = "", canGoBackInPage = false) }
        }
    }

    fun goBack() {
        mainHandler.post {
            session?.goBack()
        }
    }

    fun setUBlockEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        appContextRef = appContext
        uBlockEnabledPref = enabled
        YtAccountBus.persistUBlockSetting(appContext, enabled)
        YtAccountBus.update { it.copy(uBlockEnabled = enabled) }
        mainHandler.post {
            val rt = runtime ?: return@post
            val controller = rt.webExtensionController
            val ext = uBlockExtension
            if (ext != null) {
                val op = if (enabled) {
                    controller.enable(ext, WebExtensionController.EnableSource.APP)
                } else {
                    controller.disable(ext, WebExtensionController.EnableSource.APP)
                }
                op.accept(
                    { updated ->
                        if (updated != null) {
                            uBlockExtension = updated
                        }
                        uBlockReady = true
                    },
                    { err ->
                        Log.w(TAG, "uBlock toggle warning", err)
                        uBlockReady = true
                    }
                )
            } else {
                controller.list().accept(
                    { existing ->
                        val found = existing?.firstOrNull { it.id == UBLOCK_ID }
                        if (found != null) {
                            activateUBlock(controller, found)
                        }
                    },
                    { _ -> }
                )
            }
        }
    }

    fun attachView(view: BackgroundAudioGeckoView) {
        if (engineUnavailable) return
        val currentSession = session
        if (currentSession != null && !sessionDead && currentSession.isOpen &&
            attachedView?.get() === view && view.session === currentSession
        ) {
            mainHandler.post {
                currentSession.setActive(true)
                currentSession.setPriorityHint(GeckoSession.PRIORITY_HIGH)
            }
            return
        }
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
            if (HostStreamBus.currentState.active) {
                reinforceBackgroundPlayback()
            }
        }
    }

    /**
     * Re-asserts session activity and high process priority AFTER SurfaceView/Display
     * teardown fires setActive(false) on screen lock or background transitions.
     */
    fun reinforceBackgroundPlayback() {
        val checks = longArrayOf(0L, 200L, 700L)
        for (delayMs in checks) {
            mainHandler.postDelayed({
                if (!HostStreamBus.currentState.active) return@postDelayed
                val s = session ?: return@postDelayed
                if (!s.isOpen || sessionDead) return@postDelayed
                s.setActive(true)
                s.setPriorityHint(GeckoSession.PRIORITY_HIGH)
                if (HostStreamBus.currentState.nowPlaying.isPlaying || lastReportedPlaying) {
                    sendPortCommand("resume_if_active")
                    activeGeckoMediaSession?.play()
                }
            }, delayMs)
        }
    }

    fun loadTrack(context: Context, url: String, watchdog: Boolean = true) {
        val appContext = context.applicationContext
        appContextRef = appContext
        mainHandler.post {
            ensureInitializedOnMain(appContext)
            val s = session
            if (s == null || !s.isOpen || sessionDead) {
                pendingUrlToLoad = url
                currentTrackUrl = url
                return@post
            }
            val gen = ++trackLoadGen
            currentTrackUrl = url
            retriedCurrentLoad = !watchdog
            lastReportedTitle = ""
            lastReportedArtist = ""
            lastReportedPlaying = false
            lastReportedPositionMs = 0L
            lastReportedDurationMs = 0L
            lastAttachedUrl = ""
            activeGeckoMediaSession = null
            sendPortCommand("reset")
            s.setActive(true)
            s.setPriorityHint(GeckoSession.PRIORITY_HIGH)

            if (uBlockReady) {
                pendingUrlToLoad = null
                s.loadUri(url)
            } else {
                pendingUrlToLoad = url
                mainHandler.postDelayed({
                    if (pendingUrlToLoad == url) {
                        pendingUrlToLoad = null
                        val curSession = session
                        if (curSession != null && curSession.isOpen) {
                            curSession.loadUri(url)
                        }
                    }
                }, 1200L)
            }

            if (watchdog) {
                scheduleStuckLoadWatchdog(appContext, url, gen)
            }
        }
    }

    private fun scheduleStuckLoadWatchdog(appContext: Context, url: String, gen: Long) {
        mainHandler.postDelayed({
            if (trackLoadGen != gen || retriedCurrentLoad) return@postDelayed
            if (!HostStreamBus.currentState.active || currentTrackUrl != url) return@postDelayed
            if (lastReportedPlaying || lastReportedPositionMs > 0L || lastReportedDurationMs > 0L) {
                return@postDelayed
            }
            retriedCurrentLoad = true
            Log.w(TAG, "Player stuck at 0:00 for $url — recreating GeckoSession and retrying")
            recreateSessionAndReload(appContext, url)
        }, LOAD_WATCHDOG_MS)
    }

    private fun recreateSessionAndReload(appContext: Context, url: String) {
        val currentAttached = attachedView?.get()
        closeAndResetSessionLocked()
        ensureInitializedOnMain(appContext)
        val fresh = session ?: return
        if (currentAttached != null && HostStreamBus.currentState.active) {
            runCatching {
                currentAttached.keepAliveInBackground = true
                currentAttached.setSession(fresh)
                attachedView = WeakReference(currentAttached)
            }
        }
        fresh.setActive(true)
        fresh.setPriorityHint(GeckoSession.PRIORITY_HIGH)
        fresh.loadUri(url)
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
            closeAndResetSessionLocked()
        }
    }

    private fun closeAndResetSessionLocked() {
        trackLoadGen += 1
        pendingUrlToLoad = null
        currentTrackUrl = null
        retriedCurrentLoad = false
        sendPortCommand("pause")
        activeGeckoMediaSession?.pause()
        activeGeckoMediaSession = null
        activePort = null
        lastReportedTitle = ""
        lastReportedArtist = ""
        lastReportedPlaying = false
        lastReportedPositionMs = 0L
        lastReportedDurationMs = 0L
        lastAttachedUrl = ""
        sessionDead = false

        attachedView?.get()?.let { view ->
            view.keepAliveInBackground = false
            if (view.session != null) {
                runCatching { view.releaseSession() }
            }
        }
        attachedView = null

        val oldSession = session
        session = null
        if (oldSession != null) {
            runCatching { oldSession.loadUri("about:blank") }
            runCatching { oldSession.setActive(false) }
            runCatching { oldSession.close() }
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

            val existing = session
            if (existing == null || !existing.isOpen || sessionDead) {
                if (existing != null) {
                    runCatching { existing.close() }
                    session = null
                }
                sessionDead = false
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
                newSession.historyDelegate = createHistoryDelegate()
                newSession.mediaSessionDelegate = createMediaSessionDelegate()
                newSession.contentDelegate = createContentDelegate()
                newSession.progressDelegate = createProgressDelegate()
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
        uBlockExtension = ext
        val op = if (uBlockEnabledPref) {
            controller.enable(ext, WebExtensionController.EnableSource.APP)
        } else {
            controller.disable(ext, WebExtensionController.EnableSource.APP)
        }
        op.accept(
            { updated ->
                if (updated != null) uBlockExtension = updated
                finishUBlockInit(controller)
            },
            { _ ->
                finishUBlockInit(controller)
            }
        )
    }

    private fun finishUBlockInit(controller: WebExtensionController) {
        uBlockExtension?.let { ext ->
            runCatching { controller.setAllowedInPrivateBrowsing(ext, true) }
        }
        uBlockReady = true
        engineError = null
        val pending = pendingUrlToLoad
        if (pending != null) {
            pendingUrlToLoad = null
            session?.takeIf { it.isOpen }?.loadUri(pending)
        }
    }

    private fun markUBlockFallback(reason: String) {
        Log.w(TAG, reason)
        engineError = reason
        uBlockReady = true
        val pending = pendingUrlToLoad
        if (pending != null) {
            pendingUrlToLoad = null
            session?.takeIf { it.isOpen }?.loadUri(pending)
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
            "page_attached" -> {
                val pageUrl = json.optString("url")
                lastAttachedUrl = pageUrl
                if (!pageUrl.startsWith("https://music.youtube.com/watch")) {
                    YtAccountBus.update { it.copy(currentPageUrl = pageUrl) }
                }
            }
            "auth_bundle" -> {
                val bundle = YtAuthBundle.fromJson(json) ?: return
                appContextRef?.let { ctx ->
                    YtAccountBus.onAuthCaptured(ctx, bundle)
                }
            }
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
                val hasPageNext = json.optBoolean("hasPageNext", false)
                HostStreamBus.notifyInAppTrackEnded(hasPageNext)
            }
        }
    }

    private fun createContentDelegate(): GeckoSession.ContentDelegate {
        return object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) {
                Log.w(TAG, "Gecko content process crashed — recovering session")
                handleDeadSession(session)
            }

            override fun onKill(session: GeckoSession) {
                Log.w(TAG, "Gecko content process killed by OS — recovering session")
                handleDeadSession(session)
            }
        }
    }

    private fun handleDeadSession(deadSession: GeckoSession) {
        mainHandler.post {
            if (session !== deadSession) return@post
            sessionDead = true
            val urlToResume = currentTrackUrl
            val ctx = appContextRef
            if (ctx != null && HostStreamBus.currentState.active && !urlToResume.isNullOrBlank()) {
                recreateSessionAndReload(ctx, urlToResume)
            } else {
                closeAndResetSessionLocked()
            }
        }
    }

    private fun createProgressDelegate(): GeckoSession.ProgressDelegate {
        return object : GeckoSession.ProgressDelegate {
            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (!HostStreamBus.currentState.active) return
                val isWatch = currentTrackUrl?.startsWith("https://music.youtube.com/watch") == true ||
                    lastAttachedUrl.startsWith("https://music.youtube.com/watch")
                if (success) {
                    if (isWatch) {
                        sendPortCommand("resume_if_active")
                        activeGeckoMediaSession?.play()
                    }
                } else {
                    val url = currentTrackUrl
                    val ctx = appContextRef
                    if (ctx != null && !url.isNullOrBlank() && url != "about:blank" && !retriedCurrentLoad) {
                        retriedCurrentLoad = true
                        recreateSessionAndReload(ctx, url)
                    }
                }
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

    private fun isAllowedUri(uriStr: String): Boolean {
        if (uriStr == "about:blank") return true
        val parsed = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val host = parsed.host?.lowercase().orEmpty()
        return host.endsWith("youtube.com") ||
            host == "youtu.be" ||
            host.endsWith("googlevideo.com") ||
            host.endsWith("ytimg.com") ||
            host.endsWith("gstatic.com") ||
            host.endsWith("ggpht.com") ||
            host.endsWith("googleusercontent.com") ||
            host.endsWith("googleapis.com") ||
            host.endsWith("accounts.google.com") ||
            host == "google.com" ||
            host.endsWith(".google.com")
    }

    private fun createHistoryDelegate(): GeckoSession.HistoryDelegate {
        return object : GeckoSession.HistoryDelegate {
            override fun onHistoryStateChange(
                session: GeckoSession,
                historyList: GeckoSession.HistoryDelegate.HistoryList
            ) {
                if (!lastAttachedUrl.startsWith("https://music.youtube.com/watch")) {
                    val idx = historyList.currentIndex
                    val prevUri = if (idx > 0) historyList[idx - 1].uri else ""
                    val canGoBack = idx > 0 && prevUri != "about:blank"
                    YtAccountBus.update {
                        it.copy(canGoBackInPage = canGoBack)
                    }
                }
            }
        }
    }

    private fun createNavigationDelegate(): GeckoSession.NavigationDelegate {
        return object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                session: GeckoSession,
                request: LoadRequest
            ): GeckoResult<AllowOrDeny> {
                return if (isAllowedUri(request.uri)) GeckoResult.allow() else GeckoResult.deny()
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String
            ): GeckoResult<GeckoSession> {
                if (isAllowedUri(uri)) {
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
