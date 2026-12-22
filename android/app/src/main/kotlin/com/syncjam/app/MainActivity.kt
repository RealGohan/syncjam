package com.syncjam.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class Panel {
        HOME,
        SERVERLESS_HOST,
        SERVERLESS_VIEWER,
        YT_ACCOUNT,
        SETUP,
        ERROR,
        WEBVIEW
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var homePanel: ScrollView
    private lateinit var homeYtAccountCard: LinearLayout
    private lateinit var homeYtAccountSub: TextView
    private lateinit var homeYtAccountBadge: TextView
    private lateinit var serverlessHostPanel: LinearLayout
    private lateinit var serverlessViewerPanel: LinearLayout
    private lateinit var ytAccountPanel: LinearLayout
    private lateinit var ytAccountBackBtn: ImageButton
    private lateinit var ytAccountStatusText: TextView
    private lateinit var ytToggleUBlockBtn: Button
    private lateinit var ytAccountWebWrap: FrameLayout
    private var ytAuthWebView: BackgroundAudioGeckoView? = null
    private var awaitingSignInCompletion = false
    private lateinit var setupPanel: LinearLayout
    private lateinit var serverUrlInput: EditText
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorDetailText: TextView

    // Optional 5G TURN Relay UI
    private lateinit var relayBox: LinearLayout
    private lateinit var turnUrlInput: EditText
    private lateinit var turnUsernameInput: EditText
    private lateinit var turnCredentialInput: EditText

    // Serverless Host UI
    private lateinit var hostHeaderDot: View
    private lateinit var hostHeaderBadgeText: TextView
    private lateinit var hostStatusText: TextView
    private lateinit var hostErrorText: TextView
    private lateinit var hostPermissionsCard: LinearLayout
    private lateinit var hostPermRowBattery: LinearLayout
    private lateinit var hostBatteryHintText: TextView
    private lateinit var hostBatteryBtn: Button
    private lateinit var hostHandshakeCollapsedBar: LinearLayout
    private lateinit var hostCollapsedStatusText: TextView
    private lateinit var hostToggleHandshakeBtn: Button
    private lateinit var hostHandshakeCard: LinearLayout
    private lateinit var hostInviteTitleText: TextView
    private lateinit var hostOfferPreview: TextView
    private lateinit var hostSendWhatsappBtn: Button
    private lateinit var hostCopyOfferBtn: Button
    private lateinit var hostAnswerInput: EditText
    private lateinit var hostConnectAnswerBtn: Button
    private lateinit var hostNewInviteBtn: Button
    private lateinit var hostQualityBtn: Button
    private lateinit var hostNowPlayingTitle: TextView
    private lateinit var hostNowPlayingSub: TextView
    private lateinit var hostSeekBar: SeekBar
    private lateinit var hostTimeCurrentText: TextView
    private lateinit var hostTimeTotalText: TextView
    private lateinit var hostSeekBackBtn: Button
    private lateinit var hostPlayPauseBtn: ImageButton
    private lateinit var hostSeekForwardBtn: Button
    private lateinit var hostInAppPlayerCard: LinearLayout
    private lateinit var hostPlayerWebWrap: FrameLayout
    private var hostPlayerWebView: BackgroundAudioGeckoView? = null
    private var geckoPlayerFailed = false
    private lateinit var hostTogglePlayerSizeBtn: Button
    private lateinit var hostSongInput: EditText
    private lateinit var hostQueueCountText: TextView
    private lateinit var hostQueueContainer: LinearLayout
    private lateinit var hostPlaylistsSyncBtn: Button
    private lateinit var hostPlaylistsUi: PlaylistUiRefs

    // Serverless Viewer UI (Audio-Only)
    private lateinit var viewerHeaderDot: View
    private lateinit var viewerHeaderBadgeText: TextView
    private lateinit var viewerStatusText: TextView
    private lateinit var viewerErrorText: TextView
    private lateinit var viewerPermissionsCard: LinearLayout
    private lateinit var viewerBatteryHintText: TextView
    private lateinit var viewerBatteryBtn: Button
    private lateinit var viewerHandshakeCollapsedBar: LinearLayout
    private lateinit var viewerToggleHandshakeBtn: Button
    private lateinit var viewerHandshakeCard: LinearLayout
    private lateinit var viewerMuteBtn: ImageButton
    private lateinit var viewerQualityBtn: Button
    private lateinit var viewerNowPlayingTitle: TextView
    private lateinit var viewerNowPlayingSub: TextView
    private lateinit var viewerSeekBar: SeekBar
    private lateinit var viewerTimeCurrentText: TextView
    private lateinit var viewerTimeTotalText: TextView
    private lateinit var viewerSeekBackBtn: Button
    private lateinit var viewerPlayPauseBtn: ImageButton
    private lateinit var viewerSeekForwardBtn: Button
    private lateinit var viewerSongInput: EditText
    private lateinit var viewerQueueCountText: TextView
    private lateinit var viewerQueueContainer: LinearLayout
    private lateinit var viewerPlaylistsUi: PlaylistUiRefs
    private lateinit var viewerOfferInput: EditText
    private lateinit var viewerAnswerPreview: TextView
    private lateinit var viewerSendWhatsappBtn: Button
    private lateinit var viewerCopyAnswerBtn: Button

    private var customFullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pageLoaded = false
    private var pendingSharedText: String? = null
    private var pendingStreamConfig: PendingStreamConfig? = null
    private var activePanel = Panel.HOME
    private var ytAccountReturnPanel = Panel.HOME

    private class PlaylistUiRefs(
        val countText: TextView,
        val hintText: TextView,
        val scroll: HorizontalScrollView,
        val row: LinearLayout,
        val tracksBox: LinearLayout,
        val selectedTitleText: TextView,
        val playAllBtn: Button,
        val queueAllBtn: Button,
        val closeBtn: ImageButton,
        val tracksList: LinearLayout
    )

    private var hostHandshakeExpandedManually = false
    private var viewerHandshakeExpandedManually = false
    private var hostPlayerCompact = false
    private var lastConnectedCount = 0
    private var lastHostNotice: String? = null
    private var lastViewerNotice: String? = null

    private lateinit var hostBlackoutBtn: Button
    private lateinit var viewerBlackoutBtn: Button
    private lateinit var oledBlackoutOverlay: FrameLayout
    private lateinit var oledHintContainer: LinearLayout
    private lateinit var oledTrackText: TextView
    private var isOledBlackout = false
    private var savedWindowBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var lastBlackoutTapMs = 0L
    private val fadeOledHintRunnable = Runnable {
        if (isOledBlackout && ::oledHintContainer.isInitialized) {
            oledHintContainer.animate().alpha(0.05f).setDuration(600L).start()
        }
    }

    private class SeekUiHolder(
        val seekBar: SeekBar,
        val currentText: TextView,
        val totalText: TextView,
        val onSeekTo: (Long) -> Unit,
        val onSeekBy: (Long) -> Unit
    ) {
        var lastInfo: NowPlayingInfo = NowPlayingInfo()
        var isScrubbing: Boolean = false
        var scrubTargetMs: Long = 0L
        var lastLiveSendAtMs: Long = 0L
        var seekGuardUntilMs: Long = 0L
        var lastGuardedTitle: String = ""
    }

    private lateinit var hostSeekUi: SeekUiHolder
    private lateinit var viewerSeekUi: SeekUiHolder
    private val uiHandler = Handler(Looper.getMainLooper())
    private var seekTickerRunning = false
    private val seekProgressTicker = object : Runnable {
        override fun run() {
            val holder = when (activePanel) {
                Panel.SERVERLESS_HOST -> hostSeekUi
                Panel.SERVERLESS_VIEWER -> viewerSeekUi
                else -> null
            }
            if (holder != null && !holder.isScrubbing && holder.lastInfo.isPlaying && holder.lastInfo.durationMs > 0L) {
                renderSeekProgress(holder)
                uiHandler.postDelayed(this, 500L)
            } else {
                seekTickerRunning = false
            }
        }
    }

    private data class PendingStreamConfig(
        val mode: String,
        val serverOrigin: String = "",
        val roomCode: String = "",
        val clientId: String = "",
        val displayName: String = "Host",
        val iceServersJson: String = ""
    )

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val config = pendingStreamConfig
        pendingStreamConfig = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null && config != null) {
            val serviceIntent = Intent(this, HostStreamService::class.java).apply {
                putExtra(HostStreamService.EXTRA_MODE, config.mode)
                putExtra(HostStreamService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(HostStreamService.EXTRA_RESULT_DATA, result.data)
                putExtra(HostStreamService.EXTRA_SERVER_ORIGIN, config.serverOrigin)
                putExtra(HostStreamService.EXTRA_ROOM_CODE, config.roomCode)
                putExtra(HostStreamService.EXTRA_CLIENT_ID, config.clientId)
                putExtra(HostStreamService.EXTRA_DISPLAY_NAME, config.displayName)
                putExtra(HostStreamService.EXTRA_ICE_SERVERS_JSON, config.iceServersJson)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            if (config.mode == HostStreamService.MODE_SERVERLESS) {
                hostHandshakeExpandedManually = false
                showPanel(Panel.SERVERLESS_HOST)
            }
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val audioOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (audioOk && pendingStreamConfig != null) {
            launchMediaProjectionConsent()
        } else if (!audioOk) {
            pendingStreamConfig = null
            Toast.makeText(
                this,
                "Audio capture permission is required to stream playback.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            WindowCompat.setDecorFitsSystemWindows(window, true)
            window.statusBarColor = Color.parseColor("#0B0C10")
            window.navigationBarColor = Color.parseColor("#0B0C10")
        }

        setContentView(R.layout.activity_main)

        YtAccountBus.initFromPrefs(this)

        bindViews()
        runCatching { configureWebView() }
        setupClickHandlers()
        setupBackNavigation()
        observeStreamBuses()

        SyncJamApplication.consumeLastCrash(this)?.let { crashText ->
            AlertDialog.Builder(this)
                .setTitle("Previous Crash Captured")
                .setMessage(crashText.lines().take(8).joinToString("\n"))
                .setPositiveButton("Copy Full Log") { _, _ ->
                    copyToClipboard("Crash Log", crashText)
                }
                .setNegativeButton("Dismiss", null)
                .show()
        }

        val shared = extractSharedText(intent)
        if (shared != null) {
            handleIncomingSharedText(shared)
        } else if (HostStreamBus.currentState.active &&
            HostStreamBus.currentState.mode == HostStreamService.MODE_SERVERLESS
        ) {
            showPanel(Panel.SERVERLESS_HOST)
        } else if (ViewerStreamBus.currentState.active) {
            showPanel(Panel.SERVERLESS_VIEWER)
        } else {
            val savedUrl = prefs.getString(KEY_SERVER_URL, null)
            if (!savedUrl.isNullOrBlank()) {
                loadServerUrl(savedUrl)
            } else {
                serverUrlInput.setText(DEFAULT_EMULATOR_URL)
                showPanel(Panel.HOME)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionButtonStates()
        if (activePanel == Panel.YT_ACCOUNT) {
            attachOrCreateGeckoView(ytAccountWebWrap, ytAuthWebView) { ytAuthWebView = it }?.let { view ->
                view.keepAliveInBackground = HostStreamBus.currentState.active
                SyncJamGeckoEngine.attachView(view)
            }
        } else if (HostStreamBus.currentState.active &&
            HostStreamBus.currentState.activeQueueItem != null
        ) {
            ensureHostPlayerView()?.let { SyncJamGeckoEngine.attachView(it) }
        }
        ensureSeekTickerRunning()
        if (isOledBlackout) {
            applyOledWindowState(true)
        }
    }

    override fun onPause() {
        stopSeekTicker()
        super.onPause()
    }

    override fun onStop() {
        if (HostStreamBus.currentState.active) {
            hostPlayerWebView?.let { playerView ->
                playerView.keepAliveInBackground = true
                SyncJamGeckoEngine.detachView(playerView)
            }
            SyncJamGeckoEngine.reinforceBackgroundPlayback()
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractSharedText(intent)?.let { handleIncomingSharedText(it) }
    }

    override fun onDestroy() {
        stopSeekTicker()
        HostStreamBus.setListener(null)
        ViewerStreamBus.setListener(null)
        YtAccountBus.setUiListener(null)
        ytAuthWebView?.let { authView ->
            authView.keepAliveInBackground = false
            SyncJamGeckoEngine.detachView(authView)
        }
        ytAuthWebView = null
        hostPlayerWebView?.let { playerView ->
            playerView.keepAliveInBackground = HostStreamBus.currentState.active
            SyncJamGeckoEngine.detachView(playerView)
        }
        runCatching { webView.destroy() }
        super.onDestroy()
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        webView = findViewById(R.id.syncJamWebView)
        homePanel = findViewById(R.id.homePanel)
        homeYtAccountCard = findViewById(R.id.homeYtAccountCard)
        homeYtAccountSub = findViewById(R.id.homeYtAccountSub)
        homeYtAccountBadge = findViewById(R.id.homeYtAccountBadge)
        serverlessHostPanel = findViewById(R.id.serverlessHostPanel)
        serverlessViewerPanel = findViewById(R.id.serverlessViewerPanel)
        ytAccountPanel = findViewById(R.id.ytAccountPanel)
        ytAccountBackBtn = findViewById(R.id.ytAccountBackBtn)
        ytAccountStatusText = findViewById(R.id.ytAccountStatusText)
        ytToggleUBlockBtn = findViewById(R.id.ytToggleUBlockBtn)
        ytAccountWebWrap = findViewById(R.id.ytAccountWebWrap)
        setupPanel = findViewById(R.id.setupPanel)
        serverUrlInput = findViewById(R.id.serverUrlInput)
        errorPanel = findViewById(R.id.errorPanel)
        errorDetailText = findViewById(R.id.errorDetailText)

        relayBox = findViewById(R.id.relayBox)
        turnUrlInput = findViewById(R.id.turnUrlInput)
        turnUsernameInput = findViewById(R.id.turnUsernameInput)
        turnCredentialInput = findViewById(R.id.turnCredentialInput)
        turnUrlInput.setText(prefs.getString(KEY_TURN_URL, ""))
        turnUsernameInput.setText(prefs.getString(KEY_TURN_USER, ""))
        turnCredentialInput.setText(prefs.getString(KEY_TURN_CRED, ""))

        hostHeaderDot = findViewById(R.id.hostHeaderDot)
        hostHeaderBadgeText = findViewById(R.id.hostHeaderBadgeText)
        hostBlackoutBtn = findViewById(R.id.hostBlackoutBtn)
        hostStatusText = findViewById(R.id.hostStatusText)
        hostErrorText = findViewById(R.id.hostErrorText)
        hostPermissionsCard = findViewById(R.id.hostPermissionsCard)
        hostPermRowBattery = findViewById(R.id.hostPermRowBattery)
        hostBatteryHintText = findViewById(R.id.hostBatteryHintText)
        hostBatteryBtn = findViewById(R.id.hostBatteryBtn)
        hostHandshakeCollapsedBar = findViewById(R.id.hostHandshakeCollapsedBar)
        hostCollapsedStatusText = findViewById(R.id.hostCollapsedStatusText)
        hostToggleHandshakeBtn = findViewById(R.id.hostToggleHandshakeBtn)
        hostHandshakeCard = findViewById(R.id.hostHandshakeCard)
        hostInviteTitleText = findViewById(R.id.hostInviteTitleText)
        hostOfferPreview = findViewById(R.id.hostOfferPreview)
        hostSendWhatsappBtn = findViewById(R.id.hostSendWhatsappBtn)
        hostCopyOfferBtn = findViewById(R.id.hostCopyOfferBtn)
        hostAnswerInput = findViewById(R.id.hostAnswerInput)
        hostConnectAnswerBtn = findViewById(R.id.hostConnectAnswerBtn)
        hostNewInviteBtn = findViewById(R.id.hostNewInviteBtn)
        hostQualityBtn = findViewById(R.id.hostQualityBtn)
        hostNowPlayingTitle = findViewById(R.id.hostNowPlayingTitle)
        hostNowPlayingSub = findViewById(R.id.hostNowPlayingSub)
        hostSeekBar = findViewById(R.id.hostSeekBar)
        hostTimeCurrentText = findViewById(R.id.hostTimeCurrentText)
        hostTimeTotalText = findViewById(R.id.hostTimeTotalText)
        hostSeekBackBtn = findViewById(R.id.hostSeekBackBtn)
        hostPlayPauseBtn = findViewById(R.id.hostPlayPauseBtn)
        hostSeekForwardBtn = findViewById(R.id.hostSeekForwardBtn)
        hostInAppPlayerCard = findViewById(R.id.hostInAppPlayerCard)
        hostPlayerWebWrap = findViewById(R.id.hostPlayerWebWrap)
        hostTogglePlayerSizeBtn = findViewById(R.id.hostTogglePlayerSizeBtn)
        hostSongInput = findViewById(R.id.hostSongInput)
        hostQueueCountText = findViewById(R.id.hostQueueCountText)
        hostQueueContainer = findViewById(R.id.hostQueueContainer)
        hostPlaylistsSyncBtn = findViewById(R.id.hostPlaylistsSyncBtn)
        hostPlaylistsUi = PlaylistUiRefs(
            countText = findViewById<TextView>(R.id.hostPlaylistsCountText),
            hintText = findViewById<TextView>(R.id.hostPlaylistsHintText),
            scroll = findViewById<HorizontalScrollView>(R.id.hostPlaylistsScroll),
            row = findViewById<LinearLayout>(R.id.hostPlaylistsRow),
            tracksBox = findViewById<LinearLayout>(R.id.hostPlaylistTracksBox),
            selectedTitleText = findViewById<TextView>(R.id.hostPlaylistSelectedTitle),
            playAllBtn = findViewById<Button>(R.id.hostPlaylistPlayAllBtn),
            queueAllBtn = findViewById<Button>(R.id.hostPlaylistQueueAllBtn),
            closeBtn = findViewById<ImageButton>(R.id.hostPlaylistCloseBtn),
            tracksList = findViewById<LinearLayout>(R.id.hostPlaylistTracksList)
        )

        viewerHeaderDot = findViewById(R.id.viewerHeaderDot)
        viewerHeaderBadgeText = findViewById(R.id.viewerHeaderBadgeText)
        viewerStatusText = findViewById(R.id.viewerStatusText)
        viewerErrorText = findViewById(R.id.viewerErrorText)
        viewerPermissionsCard = findViewById(R.id.viewerPermissionsCard)
        viewerBatteryHintText = findViewById(R.id.viewerBatteryHintText)
        viewerBatteryBtn = findViewById(R.id.viewerBatteryBtn)
        viewerHandshakeCollapsedBar = findViewById(R.id.viewerHandshakeCollapsedBar)
        viewerToggleHandshakeBtn = findViewById(R.id.viewerToggleHandshakeBtn)
        viewerHandshakeCard = findViewById(R.id.viewerHandshakeCard)
        viewerBlackoutBtn = findViewById(R.id.viewerBlackoutBtn)
        viewerMuteBtn = findViewById(R.id.viewerMuteBtn)
        viewerQualityBtn = findViewById(R.id.viewerQualityBtn)
        viewerNowPlayingTitle = findViewById(R.id.viewerNowPlayingTitle)
        viewerNowPlayingSub = findViewById(R.id.viewerNowPlayingSub)
        viewerSeekBar = findViewById(R.id.viewerSeekBar)
        viewerTimeCurrentText = findViewById(R.id.viewerTimeCurrentText)
        viewerTimeTotalText = findViewById(R.id.viewerTimeTotalText)
        viewerSeekBackBtn = findViewById(R.id.viewerSeekBackBtn)
        viewerPlayPauseBtn = findViewById(R.id.viewerPlayPauseBtn)
        viewerSeekForwardBtn = findViewById(R.id.viewerSeekForwardBtn)

        hostSeekUi = SeekUiHolder(
            seekBar = hostSeekBar,
            currentText = hostTimeCurrentText,
            totalText = hostTimeTotalText,
            onSeekTo = { posMs -> HostStreamBus.seekTo(posMs) },
            onSeekBy = { deltaMs -> HostStreamBus.seekBy(deltaMs) }
        )
        viewerSeekUi = SeekUiHolder(
            seekBar = viewerSeekBar,
            currentText = viewerTimeCurrentText,
            totalText = viewerTimeTotalText,
            onSeekTo = { posMs -> ViewerStreamBus.seekTo(posMs) },
            onSeekBy = { deltaMs -> ViewerStreamBus.seekBy(deltaMs) }
        )
        viewerSongInput = findViewById(R.id.viewerSongInput)
        viewerQueueCountText = findViewById(R.id.viewerQueueCountText)
        viewerQueueContainer = findViewById(R.id.viewerQueueContainer)
        viewerPlaylistsUi = PlaylistUiRefs(
            countText = findViewById<TextView>(R.id.viewerPlaylistsCountText),
            hintText = findViewById<TextView>(R.id.viewerPlaylistsHintText),
            scroll = findViewById<HorizontalScrollView>(R.id.viewerPlaylistsScroll),
            row = findViewById<LinearLayout>(R.id.viewerPlaylistsRow),
            tracksBox = findViewById<LinearLayout>(R.id.viewerPlaylistTracksBox),
            selectedTitleText = findViewById<TextView>(R.id.viewerPlaylistSelectedTitle),
            playAllBtn = findViewById<Button>(R.id.viewerPlaylistPlayAllBtn),
            queueAllBtn = findViewById<Button>(R.id.viewerPlaylistQueueAllBtn),
            closeBtn = findViewById<ImageButton>(R.id.viewerPlaylistCloseBtn),
            tracksList = findViewById<LinearLayout>(R.id.viewerPlaylistTracksList)
        )
        viewerOfferInput = findViewById(R.id.viewerOfferInput)
        viewerAnswerPreview = findViewById(R.id.viewerAnswerPreview)
        viewerSendWhatsappBtn = findViewById(R.id.viewerSendWhatsappBtn)
        viewerCopyAnswerBtn = findViewById(R.id.viewerCopyAnswerBtn)
        oledBlackoutOverlay = findViewById(R.id.oledBlackoutOverlay)
        oledHintContainer = findViewById(R.id.oledHintContainer)
        oledTrackText = findViewById(R.id.oledTrackText)
    }

    private fun updatePermissionButtonStates() {
        val batteryOk = isBatteryUnrestricted()
        val oemHint = buildBatteryHintText()

        hostBatteryHintText.text = oemHint
        viewerBatteryHintText.text = oemHint

        hostPermRowBattery.visibility = if (batteryOk) View.GONE else View.VISIBLE
        hostPermissionsCard.visibility = if (batteryOk) View.GONE else View.VISIBLE
        viewerPermissionsCard.visibility = if (batteryOk) View.GONE else View.VISIBLE
    }

    private fun isBatteryUnrestricted(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun buildBatteryHintText(): String {
        val mfg = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        return when {
            mfg.contains("oneplus") || mfg.contains("oppo") || mfg.contains("realme") -> {
                "OxygenOS: Set Battery usage → Unrestricted + Allow background activity"
            }
            mfg.contains("nothing") -> {
                "Nothing OS: Set App battery usage → Unrestricted for background jam"
            }
            else -> {
                "Set Battery → Unrestricted so audio stays active in background"
            }
        }
    }

    private fun openBatteryUnrestrictedSettings() {
        val appDetails = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        val opened = runCatching { startActivity(appDetails) }.isSuccess
        if (!opened) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
        Toast.makeText(
            this,
            "Open Battery usage → select Unrestricted (OxygenOS: also enable Allow background activity)",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun observeStreamBuses() {
        HostStreamBus.setListener { state ->
            renderHostState(state)
        }

        ViewerStreamBus.setListener { state ->
            renderViewerState(state)
        }

        YtAccountBus.setUiListener { state ->
            renderYtAccountState(state)
        }
    }

    private fun renderHostState(state: HostStreamBus.UiState) {
        hostStatusText.text = state.status
        hostHeaderDot.setBackgroundResource(
            if (state.connected) R.drawable.bg_dot_connected else R.drawable.bg_dot_waiting
        )
        hostHeaderBadgeText.text = when {
            state.connectedCount > 1 -> "Audio-only • ${state.connectedCount} friends"
            state.connected -> "Audio-only • Live"
            state.answerApplied -> "Audio-only • Linking…"
            else -> "Audio-only • Waiting"
        }

        if (!state.error.isNullOrBlank()) {
            hostErrorText.text = state.error
            hostErrorText.visibility = View.VISIBLE
        } else {
            hostErrorText.visibility = View.GONE
        }

        val offer = state.offerCode
        if (!offer.isNullOrBlank()) {
            hostOfferPreview.text = offer
            hostSendWhatsappBtn.isEnabled = true
            hostCopyOfferBtn.isEnabled = true
        } else {
            hostOfferPreview.text = "Waiting for invite code…"
            hostSendWhatsappBtn.isEnabled = false
            hostCopyOfferBtn.isEnabled = false
        }

        hostInviteTitleText.text = "1. Send Invite #${state.inviteSlotNumber} on WhatsApp"
        hostConnectAnswerBtn.isEnabled = !state.answerApplied && !offer.isNullOrBlank()
        hostConnectAnswerBtn.text = getString(
            if (state.answerApplied) R.string.reply_applied_btn else R.string.connect_friend_btn
        )
        hostNewInviteBtn.visibility =
            if (state.answerApplied || state.connectedCount > 0) View.VISIBLE else View.GONE

        if (state.connectedCount > lastConnectedCount) {
            hostHandshakeExpandedManually = false
        }
        lastConnectedCount = state.connectedCount

        hostCollapsedStatusText.text = if (state.connectedCount == 1) {
            "1 friend linked • Screen stays hidden"
        } else {
            "${state.connectedCount} friends linked • Screen stays hidden"
        }
        hostHandshakeCollapsedBar.visibility = if (state.connected) View.VISIBLE else View.GONE
        hostHandshakeCard.visibility =
            if (!state.connected || hostHandshakeExpandedManually) View.VISIBLE else View.GONE
        hostToggleHandshakeBtn.text = if (hostHandshakeExpandedManually) "Hide" else "+ Add Friend"

        if (!state.active) {
            hostPlayerWebView?.let { playerView ->
                playerView.keepAliveInBackground = false
                SyncJamGeckoEngine.detachView(playerView)
            }
            hostPlayerWebWrap.removeAllViews()
            hostPlayerWebView = null
            hostInAppPlayerCard.visibility = View.GONE
        } else {
            val inAppActive = state.activeQueueItem != null &&
                SyncJamGeckoEngine.isAvailable()
            if (inAppActive && activePanel != Panel.YT_ACCOUNT) {
                if (hostInAppPlayerCard.visibility != View.VISIBLE) {
                    hostInAppPlayerCard.visibility = View.VISIBLE
                    applyHostPlayerSize()
                }
                val playerView = ensureHostPlayerView()
                if (playerView != null) {
                    playerView.keepAliveInBackground = true
                    SyncJamGeckoEngine.attachView(playerView)
                } else {
                    hostInAppPlayerCard.visibility = View.GONE
                }
            } else {
                hostPlayerWebView?.keepAliveInBackground = false
                hostInAppPlayerCard.visibility = View.GONE
            }
        }

        val resolvedMode = if (state.active) {
            state.audioQualityMode
        } else {
            AudioQualityMode.loadPreferred(applicationContext).id
        }
        val resolvedTier = if (state.active) {
            state.activeAudioTier
        } else {
            (AudioQualityTier.fromId(resolvedMode) ?: AudioQualityTier.HIGH).id
        }
        updateQualityChip(hostQualityBtn, resolvedMode, resolvedTier)

        renderNowPlaying(
            info = state.nowPlaying,
            activeItem = state.activeQueueItem,
            titleView = hostNowPlayingTitle,
            subView = hostNowPlayingSub,
            playPauseBtn = hostPlayPauseBtn,
            seekHolder = hostSeekUi,
            isHost = true
        )
        renderSharedQueue(
            container = hostQueueContainer,
            countView = hostQueueCountText,
            queue = state.queue,
            onPlay = { idx -> HostStreamBus.playQueueIndex(idx) },
            onRemove = { idx -> HostStreamBus.removeQueueIndex(idx) }
        )
        if (!state.notice.isNullOrBlank() && state.notice != lastHostNotice) {
            lastHostNotice = state.notice
            Toast.makeText(this, state.notice, Toast.LENGTH_SHORT).show()
        }
        if (isOledBlackout) {
            refreshOledTrackLabel()
        }
    }

    private fun renderViewerState(state: ViewerStreamBus.UiState) {
        viewerStatusText.text = state.status
        viewerHeaderDot.setBackgroundResource(
            if (state.connected) R.drawable.bg_dot_connected else R.drawable.bg_dot_waiting
        )
        viewerHeaderBadgeText.text = when {
            state.connected && state.listenerCount > 1 -> "Audio-only • ${state.listenerCount} listening"
            state.connected -> "Audio-only • Live"
            state.active -> "Audio-only • Connecting…"
            else -> "Audio-only • Not linked"
        }

        viewerMuteBtn.setImageResource(
            if (state.muted) R.drawable.ic_volume_off else R.drawable.ic_volume_on
        )
        viewerMuteBtn.setBackgroundResource(
            if (state.muted) R.drawable.bg_btn_danger_soft else R.drawable.bg_circle_transport
        )
        updateQualityChip(viewerQualityBtn, state.audioQualityMode, state.activeAudioTier)

        if (!state.error.isNullOrBlank()) {
            viewerErrorText.text = state.error
            viewerErrorText.visibility = View.VISIBLE
        } else {
            viewerErrorText.visibility = View.GONE
        }

        val answer = state.answerCode
        if (!answer.isNullOrBlank()) {
            viewerAnswerPreview.text = answer
            viewerSendWhatsappBtn.isEnabled = true
            viewerCopyAnswerBtn.isEnabled = true
        } else {
            viewerAnswerPreview.text = "Reply code will appear here…"
            viewerSendWhatsappBtn.isEnabled = false
            viewerCopyAnswerBtn.isEnabled = false
        }

        viewerHandshakeCollapsedBar.visibility = if (state.connected) View.VISIBLE else View.GONE
        viewerHandshakeCard.visibility =
            if (!state.connected || viewerHandshakeExpandedManually) View.VISIBLE else View.GONE
        viewerToggleHandshakeBtn.text = if (viewerHandshakeExpandedManually) "Hide" else "Codes"

        val resolvedMode = if (state.active) {
            state.audioQualityMode
        } else {
            AudioQualityMode.loadPreferred(applicationContext).id
        }
        val resolvedTier = if (state.active) {
            state.activeAudioTier
        } else {
            (AudioQualityTier.fromId(resolvedMode) ?: AudioQualityTier.HIGH).id
        }
        updateQualityChip(hostQualityBtn, resolvedMode, resolvedTier)

        renderNowPlaying(
            info = state.nowPlaying,
            activeItem = state.activeQueueItem,
            titleView = viewerNowPlayingTitle,
            subView = viewerNowPlayingSub,
            playPauseBtn = viewerPlayPauseBtn,
            seekHolder = viewerSeekUi,
            isHost = false
        )
        renderSharedQueue(
            container = viewerQueueContainer,
            countView = viewerQueueCountText,
            queue = state.queue,
            onPlay = { idx -> ViewerStreamBus.playQueueIndex(idx) },
            onRemove = { idx -> ViewerStreamBus.removeQueueIndex(idx) }
        )
        renderPlaylistsSection(
            ui = viewerPlaylistsUi,
            signedIn = state.hostAccountSignedIn,
            loadingPlaylists = false,
            playlists = state.hostPlaylists,
            loadingTracksId = state.loadingPlaylistId,
            selectedId = state.selectedPlaylistId,
            selectedTitle = state.selectedPlaylistTitle,
            tracks = state.selectedPlaylistTracks,
            error = state.playlistError,
            emptyHint = if (state.hostAccountSignedIn) {
                "No playlists found on Host's YouTube Music account."
            } else {
                "When the Host loads their YouTube Music playlists, you can browse & pick tracks here."
            },
            onSelectPlaylist = { pl -> ViewerStreamBus.openHostPlaylist(pl.id) },
            onPlayAll = { plId, _ -> ViewerStreamBus.queueHostPlaylist(plId, playNow = true) },
            onQueueAll = { plId, _ -> ViewerStreamBus.queueHostPlaylist(plId, playNow = false) },
            onCloseTracks = { ViewerStreamBus.closeHostPlaylist() },
            onPlayTrack = { tr -> ViewerStreamBus.playOrQueuePlaylistTrack(tr, playNow = true) },
            onQueueTrack = { tr -> ViewerStreamBus.playOrQueuePlaylistTrack(tr, playNow = false) }
        )
        if (!state.notice.isNullOrBlank() && state.notice != lastViewerNotice) {
            lastViewerNotice = state.notice
            Toast.makeText(this, state.notice, Toast.LENGTH_SHORT).show()
        }
        if (isOledBlackout) {
            refreshOledTrackLabel()
        }
    }

    private fun renderYtAccountState(state: YtAccountBus.State) {
        val uBlockLabel = if (state.uBlockEnabled) "uBlock: ON" else "uBlock: OFF (Premium)"
        ytToggleUBlockBtn.text = uBlockLabel
        ytToggleUBlockBtn.setTextColor(
            Color.parseColor(if (state.uBlockEnabled) "#DCFCE7" else "#FBBF24")
        )

        val statusSummary = when {
            state.loadingPlaylists -> "Syncing your playlists…"
            !state.error.isNullOrBlank() -> state.error
            state.signedIn && state.playlists.isNotEmpty() ->
                "${state.accountLabel.ifBlank { "Signed in" }} • ${state.playlists.size} playlists ready"
            state.signedIn ->
                "${state.accountLabel.ifBlank { "Signed in" }} • Ready"
            else -> "Sign in once — playlists sync & close automatically"
        }
        ytAccountStatusText.text = statusSummary

        homeYtAccountSub.text = if (state.loadingPlaylists) {
            "Syncing your YouTube Music playlists…"
        } else if (state.signedIn && state.playlists.isNotEmpty()) {
            "${state.playlists.size} playlists synced • $uBlockLabel • Tap to manage"
        } else if (state.signedIn) {
            "Signed in • Tap to manage or refresh playlists"
        } else {
            "Optional Premium sign-in & sync your playlists"
        }
        homeYtAccountBadge.text = when {
            state.loadingPlaylists -> "Syncing"
            state.signedIn && state.playlists.isNotEmpty() -> "${state.playlists.size} Lists"
            state.signedIn -> "Manage"
            else -> "Sign In"
        }

        hostPlaylistsSyncBtn.text = when {
            state.loadingPlaylists -> "Syncing…"
            state.signedIn -> "Refresh"
            else -> "Sign In"
        }
        hostPlaylistsSyncBtn.isEnabled = !state.loadingPlaylists

        renderPlaylistsSection(
            ui = hostPlaylistsUi,
            signedIn = state.signedIn,
            loadingPlaylists = state.loadingPlaylists,
            playlists = state.playlists,
            loadingTracksId = state.loadingTracksPlaylistId,
            selectedId = state.selectedPlaylistId,
            selectedTitle = state.selectedPlaylistTitle,
            tracks = state.selectedTracks,
            error = state.error,
            emptyHint = "Tap Sign In to connect your YouTube Music playlists.",
            onSelectPlaylist = { pl -> YtAccountBus.fetchPlaylistTracksInBackground(applicationContext, pl.id) },
            onPlayAll = { _, tracks ->
                HostStreamBus.queuePlaylistTracks(tracks, playNow = true, playlistTitle = state.selectedPlaylistTitle)
            },
            onQueueAll = { _, tracks ->
                HostStreamBus.queuePlaylistTracks(tracks, playNow = false, playlistTitle = state.selectedPlaylistTitle)
            },
            onCloseTracks = {
                YtAccountBus.update {
                    it.copy(
                        loadingTracksPlaylistId = null,
                        selectedPlaylistId = null,
                        selectedPlaylistTitle = "",
                        selectedTracks = emptyList(),
                        error = null
                    )
                }
            },
            onPlayTrack = { tr ->
                HostStreamBus.addOrPlaySong(tr.url, playNow = true, knownTitle = tr.title, knownArtist = tr.artist)
            },
            onQueueTrack = { tr ->
                HostStreamBus.addOrPlaySong(tr.url, playNow = false, knownTitle = tr.title, knownArtist = tr.artist)
            }
        )

        if (activePanel == Panel.YT_ACCOUNT && awaitingSignInCompletion &&
            state.signedIn && !state.loadingPlaylists && state.error.isNullOrBlank()
        ) {
            awaitingSignInCompletion = false
            val toastText = if (state.playlists.isNotEmpty()) {
                "Signed in • ${state.playlists.size} playlists loaded"
            } else {
                "Signed in to YouTube Music"
            }
            Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()
            closeYtAccountPanel()
        }
    }

    private fun renderPlaylistsSection(
        ui: PlaylistUiRefs,
        signedIn: Boolean,
        loadingPlaylists: Boolean,
        playlists: List<PlaylistSummary>,
        loadingTracksId: String?,
        selectedId: String?,
        selectedTitle: String,
        tracks: List<PlaylistTrackItem>,
        error: String?,
        emptyHint: String,
        onSelectPlaylist: (PlaylistSummary) -> Unit,
        onPlayAll: (String, List<PlaylistTrackItem>) -> Unit,
        onQueueAll: (String, List<PlaylistTrackItem>) -> Unit,
        onCloseTracks: () -> Unit,
        onPlayTrack: (PlaylistTrackItem) -> Unit,
        onQueueTrack: (PlaylistTrackItem) -> Unit
    ) {
        ui.countText.text = when {
            loadingPlaylists -> "Loading…"
            playlists.isNotEmpty() -> "${playlists.size} lists"
            signedIn -> "Empty"
            else -> "Not loaded"
        }

        if (playlists.isEmpty()) {
            ui.scroll.visibility = View.GONE
            ui.row.removeAllViews()
            ui.hintText.visibility = View.VISIBLE
            ui.hintText.text = error?.takeIf { it.isNotBlank() } ?: emptyHint
            ui.tracksBox.visibility = View.GONE
            return
        }

        ui.hintText.visibility = View.GONE
        ui.scroll.visibility = View.VISIBLE
        ui.row.removeAllViews()

        playlists.forEachIndexed { idx, pl ->
            val isSelected = pl.id == selectedId
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundResource(if (isSelected) R.drawable.bg_card_hero_clickable else R.drawable.bg_card_clickable)
                val lp = LinearLayout.LayoutParams(dp(148), ViewGroup.LayoutParams.WRAP_CONTENT)
                if (idx > 0) lp.marginStart = dp(8)
                layoutParams = lp
                setOnClickListener { onSelectPlaylist(pl) }
            }
            val titleTv = TextView(this).apply {
                text = pl.title
                setTextColor(Color.parseColor("#F4F4F6"))
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTv = TextView(this).apply {
                text = pl.subtitle.ifBlank { "Tap to browse tracks" }
                setTextColor(Color.parseColor("#A1A7B8"))
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(titleTv)
            card.addView(subTv)
            ui.row.addView(card)
        }

        if (selectedId.isNullOrBlank()) {
            ui.tracksBox.visibility = View.GONE
            return
        }

        ui.tracksBox.visibility = View.VISIBLE
        val isLoadingTracks = loadingTracksId == selectedId
        val resolvedTitle = selectedTitle.ifBlank {
            playlists.firstOrNull { it.id == selectedId }?.title ?: "Playlist"
        }
        ui.selectedTitleText.text = if (tracks.isNotEmpty()) {
            "$resolvedTitle (${tracks.size})"
        } else {
            resolvedTitle
        }
        ui.closeBtn.setOnClickListener { onCloseTracks() }
        ui.playAllBtn.isEnabled = tracks.isNotEmpty()
        ui.queueAllBtn.isEnabled = tracks.isNotEmpty()
        ui.playAllBtn.setOnClickListener { onPlayAll(selectedId, tracks) }
        ui.queueAllBtn.setOnClickListener { onQueueAll(selectedId, tracks) }

        ui.tracksList.removeAllViews()
        if (isLoadingTracks && tracks.isEmpty()) {
            val loadingTv = TextView(this).apply {
                text = "Loading tracks from playlist…"
                setTextColor(Color.parseColor("#A1A7B8"))
                textSize = 12f
                setPadding(dp(4), dp(6), dp(4), dp(4))
            }
            ui.tracksList.addView(loadingTv)
            return
        }

        if (tracks.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = error?.takeIf { it.isNotBlank() } ?: "No tracks loaded yet."
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 12f
                setPadding(dp(4), dp(6), dp(4), dp(4))
            }
            ui.tracksList.addView(emptyTv)
            return
        }

        tracks.forEachIndexed { idx, track ->
            val trackRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(8), dp(8))
                setBackgroundResource(R.drawable.bg_queue_row)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                if (idx > 0) lp.topMargin = dp(6)
                layoutParams = lp
            }

            val textWrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { onPlayTrack(track) }
            }
            val titleTv = TextView(this).apply {
                text = track.title
                setTextColor(Color.parseColor("#F4F4F6"))
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artistTv = TextView(this).apply {
                text = track.artist.ifBlank { "Tap to play now" }
                setTextColor(Color.parseColor("#A1A7B8"))
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textWrap.addView(titleTv)
            textWrap.addView(artistTv)

            val queueBtn = Button(this).apply {
                text = "+"
                setTextColor(Color.parseColor("#F4F4F6"))
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, 0)
                minWidth = 0
                minHeight = 0
                stateListAnimator = null
                setBackgroundResource(R.drawable.bg_btn_secondary)
                val lp = LinearLayout.LayoutParams(dp(34), dp(30))
                lp.marginStart = dp(8)
                layoutParams = lp
                setOnClickListener { onQueueTrack(track) }
            }

            val playBtn = Button(this).apply {
                text = "Play"
                isAllCaps = false
                setTextColor(Color.parseColor("#FF8FA3"))
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10), 0, dp(10), 0)
                minWidth = 0
                minHeight = 0
                stateListAnimator = null
                setBackgroundResource(R.drawable.bg_pill_coral)
                val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30))
                lp.marginStart = dp(6)
                layoutParams = lp
                setOnClickListener { onPlayTrack(track) }
            }

            trackRow.addView(textWrap)
            trackRow.addView(queueBtn)
            trackRow.addView(playBtn)
            ui.tracksList.addView(trackRow)
        }
    }

    private fun ensureHostPlayerView(): BackgroundAudioGeckoView? {
        return attachOrCreateGeckoView(hostPlayerWebWrap, hostPlayerWebView) { hostPlayerWebView = it }
    }

    private fun attachOrCreateGeckoView(
        container: FrameLayout,
        existing: BackgroundAudioGeckoView?,
        onCreated: (BackgroundAudioGeckoView?) -> Unit
    ): BackgroundAudioGeckoView? {
        if (geckoPlayerFailed || !SyncJamGeckoEngine.isAvailable()) return null
        if (existing != null) {
            if (existing.parent !== container) {
                existing.keepAliveInBackground = HostStreamBus.currentState.active
                (existing.parent as? ViewGroup)?.removeView(existing)
                container.removeAllViews()
                container.addView(existing)
            }
            return existing
        }
        return runCatching {
            BackgroundAudioGeckoView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }.also { created ->
                container.removeAllViews()
                container.addView(created)
                onCreated(created)
            }
        }.onFailure { err ->
            geckoPlayerFailed = true
            Toast.makeText(
                this,
                "In-app player unavailable (${err.javaClass.simpleName}).",
                Toast.LENGTH_LONG
            ).show()
        }.getOrNull()
    }

    private fun applyHostPlayerSize() {
        val lp = hostPlayerWebWrap.layoutParams
        lp.height = dp(if (hostPlayerCompact) 48 else 176)
        hostPlayerWebWrap.layoutParams = lp
        hostTogglePlayerSizeBtn.text = if (hostPlayerCompact) "Expand" else "Compact"
    }

    private fun renderNowPlaying(
        info: NowPlayingInfo,
        activeItem: SharedQueueItem?,
        titleView: TextView,
        subView: TextView,
        playPauseBtn: ImageButton,
        seekHolder: SeekUiHolder,
        isHost: Boolean
    ) {
        playPauseBtn.setImageResource(if (info.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        updateSeekUiFromState(seekHolder, info)

        when {
            info.title.isNotBlank() -> {
                titleView.text = info.title
                val stateLabel = if (info.isPlaying) "Playing" else "Paused"
                val artistPart = if (info.artist.isNotBlank()) "${info.artist} • " else ""
                val playerPart = if (info.playerName.isNotBlank()) "${info.playerName} • " else ""
                subView.text = "$artistPart$playerPart$stateLabel"
            }
            activeItem != null -> {
                titleView.text = activeItem.label
                val artistPart = if (activeItem.artist.isNotBlank()) "${activeItem.artist} • " else ""
                subView.text = "${artistPart}Queued by ${activeItem.addedBy} • SyncJam Player"
            }
            else -> {
                titleView.text = if (isHost) "Queue a Song Below" else "Connected Audio Stream"
                subView.text = if (isHost) {
                    "Add songs below or pick from your playlists"
                } else {
                    "Add songs to Up Next below — only SyncJam music is streamed"
                }
            }
        }
    }

    private fun renderSharedQueue(
        container: LinearLayout,
        countView: TextView,
        queue: List<SharedQueueItem>,
        onPlay: (Int) -> Unit,
        onRemove: (Int) -> Unit
    ) {
        countView.text = when (queue.size) {
            0 -> "Empty"
            1 -> "1 up next"
            else -> "${queue.size} up next"
        }
        container.removeAllViews()

        if (queue.isEmpty()) {
            val emptyText = TextView(this).apply {
                text = "Nothing queued yet. Add a song above — tapping Skip auto-plays it inside SyncJam."
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 12f
                setPadding(dp(4), dp(4), dp(4), dp(2))
            }
            container.addView(emptyText)
            return
        }

        queue.forEachIndexed { index, item ->
            val isNext = index == 0
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(10), dp(10))
                setBackgroundResource(if (isNext) R.drawable.bg_queue_row_active else R.drawable.bg_queue_row)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.topMargin = if (index == 0) 0 else dp(8)
                layoutParams = lp
            }

            val badge = TextView(this).apply {
                text = if (isNext) "NEXT" else "${index + 1}"
                setTextColor(Color.parseColor(if (isNext) "#FF8FA3" else "#A1A7B8"))
                textSize = if (isNext) 10f else 12f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setBackgroundResource(if (isNext) R.drawable.bg_pill_coral else R.drawable.bg_pill_status)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = dp(10)
                layoutParams = lp
            }

            val labelWrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { onPlay(index) }
            }
            val titleTv = TextView(this).apply {
                text = item.label
                setTextColor(Color.parseColor("#F4F4F6"))
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artistPrefix = if (item.artist.isNotBlank()) "${item.artist} • " else ""
            val metaTv = TextView(this).apply {
                text = "${artistPrefix}Added by ${item.addedBy} • Tap to play"
                setTextColor(Color.parseColor("#A1A7B8"))
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            labelWrap.addView(titleTv)
            labelWrap.addView(metaTv)

            val removeBtn = ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                contentDescription = "Remove from queue"
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setBackgroundResource(R.drawable.bg_btn_danger_soft)
                val lp = LinearLayout.LayoutParams(dp(34), dp(34))
                lp.marginStart = dp(10)
                layoutParams = lp
                setOnClickListener { onRemove(index) }
            }

            row.addView(badge)
            row.addView(labelWrap)
            row.addView(removeBtn)
            container.addView(row)
        }
    }

    private fun bindSeekControls(holder: SeekUiHolder, backBtn: Button, forwardBtn: Button) {
        backBtn.setOnClickListener { triggerDeltaSeek(holder, -10_000L) }
        forwardBtn.setOnClickListener { triggerDeltaSeek(holder, 10_000L) }
        holder.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                holder.isScrubbing = true
                holder.lastLiveSendAtMs = 0L
            }

            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = holder.lastInfo.durationMs
                if (dur <= 0L) return
                val targetMs = (progress.toLong() * dur) / 1000L
                holder.scrubTargetMs = targetMs
                holder.currentText.text = formatDurationMs(targetMs)
                val now = SystemClock.elapsedRealtime()
                if (now - holder.lastLiveSendAtMs >= 280L) {
                    holder.lastLiveSendAtMs = now
                    holder.seekGuardUntilMs = now + 1500L
                    holder.lastGuardedTitle = holder.lastInfo.title
                    holder.lastInfo = holder.lastInfo.copy(positionMs = targetMs, positionUpdatedAtMs = now)
                    holder.onSeekTo(targetMs)
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val dur = holder.lastInfo.durationMs
                if (dur > 0L && seekBar != null) {
                    val targetMs = (seekBar.progress.toLong() * dur) / 1000L
                    val now = SystemClock.elapsedRealtime()
                    holder.scrubTargetMs = targetMs
                    holder.seekGuardUntilMs = now + 1500L
                    holder.lastGuardedTitle = holder.lastInfo.title
                    holder.lastInfo = holder.lastInfo.copy(positionMs = targetMs, positionUpdatedAtMs = now)
                    holder.currentText.text = formatDurationMs(targetMs)
                    holder.onSeekTo(targetMs)
                }
                holder.isScrubbing = false
                ensureSeekTickerRunning()
            }
        })
    }

    private fun triggerDeltaSeek(holder: SeekUiHolder, deltaMs: Long) {
        val now = SystemClock.elapsedRealtime()
        val dur = holder.lastInfo.durationMs
        val cur = holder.lastInfo.livePositionMs(now)
        val est = if (dur > 0L) (cur + deltaMs).coerceIn(0L, dur) else maxOf(0L, cur + deltaMs)
        holder.scrubTargetMs = est
        holder.seekGuardUntilMs = now + 1500L
        holder.lastGuardedTitle = holder.lastInfo.title
        holder.lastInfo = holder.lastInfo.copy(positionMs = est, positionUpdatedAtMs = now)
        renderSeekProgress(holder)
        holder.onSeekBy(deltaMs)
    }

    private fun updateSeekUiFromState(holder: SeekUiHolder, incoming: NowPlayingInfo) {
        val now = SystemClock.elapsedRealtime()
        if (incoming.title.isNotBlank() && incoming.title != holder.lastGuardedTitle) {
            holder.seekGuardUntilMs = 0L
        }
        val guardActive = now < holder.seekGuardUntilMs
        val effective = if (holder.isScrubbing || guardActive) {
            val incomingPos = incoming.livePositionMs(now)
            if (!holder.isScrubbing && kotlin.math.abs(incomingPos - holder.scrubTargetMs) <= 2000L) {
                holder.seekGuardUntilMs = 0L
                incoming
            } else {
                incoming.copy(
                    positionMs = holder.lastInfo.livePositionMs(now),
                    positionUpdatedAtMs = now
                )
            }
        } else {
            incoming
        }
        holder.lastInfo = effective
        renderSeekProgress(holder)
        ensureSeekTickerRunning()
        if (isOledBlackout) {
            applyOledWindowState(true)
        }
    }

    private fun renderSeekProgress(holder: SeekUiHolder) {
        val info = holder.lastInfo
        val dur = info.durationMs
        if (dur > 0L) {
            holder.seekBar.isEnabled = true
            holder.seekBar.alpha = 1.0f
            holder.totalText.text = formatDurationMs(dur)
            if (!holder.isScrubbing) {
                val pos = info.livePositionMs()
                holder.seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                holder.currentText.text = formatDurationMs(pos)
            }
        } else {
            holder.seekBar.isEnabled = false
            holder.seekBar.alpha = 0.45f
            holder.seekBar.progress = 0
            holder.currentText.text = "0:00"
            holder.totalText.text = "0:00"
        }
    }

    private fun ensureSeekTickerRunning() {
        val holder = when (activePanel) {
            Panel.SERVERLESS_HOST -> if (::hostSeekUi.isInitialized) hostSeekUi else null
            Panel.SERVERLESS_VIEWER -> if (::viewerSeekUi.isInitialized) viewerSeekUi else null
            else -> null
        }
        if (holder != null && !holder.isScrubbing && holder.lastInfo.isPlaying && holder.lastInfo.durationMs > 0L) {
            if (!seekTickerRunning) {
                seekTickerRunning = true
                uiHandler.postDelayed(seekProgressTicker, 500L)
            }
        } else {
            stopSeekTicker()
        }
    }

    private fun stopSeekTicker() {
        seekTickerRunning = false
        uiHandler.removeCallbacks(seekProgressTicker)
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = maxOf(0L, ms / 1000L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%d:%02d", mins, secs)
        }
    }

    private fun showPanel(panel: Panel) {
        activePanel = panel
        homePanel.visibility = if (panel == Panel.HOME) View.VISIBLE else View.GONE
        serverlessHostPanel.visibility = if (panel == Panel.SERVERLESS_HOST) View.VISIBLE else View.GONE
        serverlessViewerPanel.visibility = if (panel == Panel.SERVERLESS_VIEWER) View.VISIBLE else View.GONE
        ytAccountPanel.visibility = if (panel == Panel.YT_ACCOUNT) View.VISIBLE else View.GONE
        setupPanel.visibility = if (panel == Panel.SETUP) View.VISIBLE else View.GONE
        errorPanel.visibility = if (panel == Panel.ERROR) View.VISIBLE else View.GONE
        webView.visibility = if (panel == Panel.WEBVIEW) View.VISIBLE else View.GONE
        ensureSeekTickerRunning()
        if (isOledBlackout) {
            applyOledWindowState(true)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.setBackgroundColor(Color.parseColor("#0B0C10"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadsImagesAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.addJavascriptInterface(SyncJamAndroidBridge(), "SyncJamAndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                if (request?.isForMainFrame == false) {
                    return false
                }
                val targetUri = request?.url ?: return false
                val activeBase = prefs.getString(KEY_SERVER_URL, "") ?: ""
                val activeHost = runCatching { Uri.parse(activeBase).host }.getOrNull()

                if (targetUri.host == activeHost) {
                    return false
                }

                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, targetUri))
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                if (activePanel == Panel.SETUP || activePanel == Panel.ERROR) {
                    showPanel(Panel.WEBVIEW)
                }
                deliverPendingShareToWebApp()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    pageLoaded = false
                    errorDetailText.text =
                        "Could not connect to server (${error?.description ?: "network error"}). " +
                            "Verify SyncJam is running or switch back to Home."
                    showPanel(Panel.ERROR)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customFullscreenView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customFullscreenView = view
                customViewCallback = callback
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                hideSystemBars()
                rootContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                webView.visibility = View.GONE
            }

            override fun onHideCustomView() {
                exitFullscreenVideo()
            }
        }
    }

    private fun setupClickHandlers() {
        // Home Screen Cards
        findViewById<View>(R.id.hostServerlessBtn).setOnClickListener {
            if (HostStreamBus.currentState.active &&
                HostStreamBus.currentState.mode == HostStreamService.MODE_SERVERLESS
            ) {
                showPanel(Panel.SERVERLESS_HOST)
            } else {
                requestHostStreamStart(
                    PendingStreamConfig(
                        mode = HostStreamService.MODE_SERVERLESS,
                        iceServersJson = buildCustomIceServersJson()
                    )
                )
            }
        }
        findViewById<View>(R.id.joinServerlessBtn).setOnClickListener {
            showPanel(Panel.SERVERLESS_VIEWER)
        }
        homeYtAccountCard.setOnClickListener {
            handleHomeYtAccountClick()
        }
        ytAccountBackBtn.setOnClickListener {
            closeYtAccountPanel()
        }
        ytToggleUBlockBtn.setOnClickListener {
            val next = !YtAccountBus.currentState.uBlockEnabled
            SyncJamGeckoEngine.setUBlockEnabled(applicationContext, next)
        }
        findViewById<Button>(R.id.openServerSetupBtn).setOnClickListener {
            serverUrlInput.setText(prefs.getString(KEY_SERVER_URL, DEFAULT_EMULATOR_URL))
            showPanel(Panel.SETUP)
        }
        findViewById<Button>(R.id.toggleRelayBtn).setOnClickListener {
            relayBox.visibility = if (relayBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        findViewById<Button>(R.id.saveRelayBtn).setOnClickListener {
            prefs.edit()
                .putString(KEY_TURN_URL, turnUrlInput.text.toString().trim())
                .putString(KEY_TURN_USER, turnUsernameInput.text.toString().trim())
                .putString(KEY_TURN_CRED, turnCredentialInput.text.toString().trim())
                .apply()
            relayBox.visibility = View.GONE
            Toast.makeText(this, "Relay settings saved", Toast.LENGTH_SHORT).show()
        }

        // Serverless Host Controls
        findViewById<ImageButton>(R.id.hostBackBtn).setOnClickListener { showPanel(Panel.HOME) }
        hostToggleHandshakeBtn.setOnClickListener {
            hostHandshakeExpandedManually = !hostHandshakeExpandedManually
            if (hostHandshakeExpandedManually &&
                HostStreamBus.currentState.connected &&
                HostStreamBus.currentState.answerApplied
            ) {
                hostAnswerInput.setText("")
                HostStreamBus.createNextFriendInvite()
            } else {
                renderHostState(HostStreamBus.currentState)
            }
        }
        hostNewInviteBtn.setOnClickListener {
            hostAnswerInput.setText("")
            hostHandshakeExpandedManually = true
            HostStreamBus.createNextFriendInvite()
        }
        hostSendWhatsappBtn.setOnClickListener {
            HostStreamBus.currentState.offerCode?.let { code ->
                shareTextToWhatsApp("Join my SyncJam stream:\n$code", "Send Invite Code")
            }
        }
        hostCopyOfferBtn.setOnClickListener {
            HostStreamBus.currentState.offerCode?.let { code ->
                copyToClipboard("SyncJam Invite", code)
            }
        }
        findViewById<Button>(R.id.hostPasteAnswerBtn).setOnClickListener {
            pasteClipboardInto(hostAnswerInput)
        }
        hostConnectAnswerBtn.setOnClickListener {
            val err = HostStreamBus.applyServerlessAnswer(hostAnswerInput.text.toString())
            if (err != null) {
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            } else {
                hostAnswerInput.setText("")
            }
        }
        hostPlaylistsSyncBtn.setOnClickListener {
            if (YtAccountBus.currentState.signedIn) {
                YtAccountBus.fetchPlaylistsInBackground(applicationContext)
            } else {
                openYtAccountPanel(returnTo = Panel.SERVERLESS_HOST)
            }
        }
        hostTogglePlayerSizeBtn.setOnClickListener {
            hostPlayerCompact = !hostPlayerCompact
            applyHostPlayerSize()
        }
        hostBatteryBtn.setOnClickListener {
            openBatteryUnrestrictedSettings()
        }
        findViewById<ImageButton>(R.id.hostPrevBtn).setOnClickListener { HostStreamBus.sendTransport("prev") }
        hostPlayPauseBtn.setOnClickListener { HostStreamBus.sendTransport("toggle") }
        findViewById<ImageButton>(R.id.hostNextBtn).setOnClickListener { HostStreamBus.sendTransport("next") }
        hostQualityBtn.setOnClickListener { showAudioQualityDialog(isHost = true) }
        bindSeekControls(hostSeekUi, hostSeekBackBtn, hostSeekForwardBtn)
        findViewById<Button>(R.id.hostPlaySongBtn).setOnClickListener {
            val text = hostSongInput.text.toString().trim()
            if (text.isNotEmpty()) {
                HostStreamBus.addOrPlaySong(text, playNow = true)
                hostSongInput.setText("")
            }
        }
        findViewById<Button>(R.id.hostQueueSongBtn).setOnClickListener {
            val text = hostSongInput.text.toString().trim()
            if (text.isNotEmpty()) {
                HostStreamBus.addOrPlaySong(text, playNow = false)
                hostSongInput.setText("")
            }
        }
        findViewById<Button>(R.id.hostStopBtn).setOnClickListener {
            exitOledBlackout()
            hostHandshakeExpandedManually = false
            startService(
                Intent(this, HostStreamService::class.java).apply {
                    action = HostStreamService.ACTION_STOP
                }
            )
            showPanel(Panel.HOME)
        }
        hostBlackoutBtn.setOnClickListener { enterOledBlackout() }
        viewerBlackoutBtn.setOnClickListener { enterOledBlackout() }
        setupOledOverlayTouch()

        // Serverless Viewer Controls
        viewerBatteryBtn.setOnClickListener {
            openBatteryUnrestrictedSettings()
        }
        findViewById<ImageButton>(R.id.viewerBackBtn).setOnClickListener { showPanel(Panel.HOME) }
        viewerToggleHandshakeBtn.setOnClickListener {
            viewerHandshakeExpandedManually = !viewerHandshakeExpandedManually
            renderViewerState(ViewerStreamBus.currentState)
        }
        findViewById<Button>(R.id.viewerPasteOfferBtn).setOnClickListener {
            pasteClipboardInto(viewerOfferInput)
        }
        findViewById<Button>(R.id.viewerGenerateReplyBtn).setOnClickListener {
            val raw = viewerOfferInput.text.toString().trim()
            if (raw.isEmpty()) {
                Toast.makeText(this, "Paste your friend's SJ-OFFER code first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewerHandshakeExpandedManually = false
            val intent = Intent(this, ServerlessViewerService::class.java).apply {
                putExtra(ServerlessViewerService.EXTRA_OFFER_CODE, raw)
                putExtra(ServerlessViewerService.EXTRA_ICE_SERVERS_JSON, buildCustomIceServersJson())
            }
            ContextCompat.startForegroundService(this, intent)
        }
        viewerSendWhatsappBtn.setOnClickListener {
            ViewerStreamBus.currentState.answerCode?.let { code ->
                shareTextToWhatsApp("My SyncJam reply code:\n$code", "Send Reply Code")
            }
        }
        viewerCopyAnswerBtn.setOnClickListener {
            ViewerStreamBus.currentState.answerCode?.let { code ->
                copyToClipboard("SyncJam Reply", code)
            }
        }
        viewerMuteBtn.setOnClickListener {
            ViewerStreamBus.setMuted(!ViewerStreamBus.currentState.muted)
        }
        viewerQualityBtn.setOnClickListener { showAudioQualityDialog(isHost = false) }
        findViewById<ImageButton>(R.id.viewerPrevBtn).setOnClickListener { ViewerStreamBus.sendTransport("prev") }
        viewerPlayPauseBtn.setOnClickListener { ViewerStreamBus.sendTransport("toggle") }
        findViewById<ImageButton>(R.id.viewerNextBtn).setOnClickListener { ViewerStreamBus.sendTransport("next") }
        bindSeekControls(viewerSeekUi, viewerSeekBackBtn, viewerSeekForwardBtn)
        findViewById<Button>(R.id.viewerPlaySongBtn).setOnClickListener {
            val text = viewerSongInput.text.toString().trim()
            if (text.isNotEmpty()) {
                ViewerStreamBus.requestSong(text, playNow = true)
                viewerSongInput.setText("")
            }
        }
        findViewById<Button>(R.id.viewerQueueSongBtn).setOnClickListener {
            val text = viewerSongInput.text.toString().trim()
            if (text.isNotEmpty()) {
                ViewerStreamBus.requestSong(text, playNow = false)
                viewerSongInput.setText("")
            }
        }
        findViewById<Button>(R.id.viewerStopBtn).setOnClickListener {
            exitOledBlackout()
            viewerHandshakeExpandedManually = false
            startService(
                Intent(this, ServerlessViewerService::class.java).apply {
                    action = ServerlessViewerService.ACTION_STOP
                }
            )
            showPanel(Panel.HOME)
        }

        // Optional Server Mode Controls
        findViewById<Button>(R.id.connectBtn).setOnClickListener {
            val normalized = normalizeServerUrl(serverUrlInput.text.toString())
            if (normalized != null) {
                prefs.edit().putString(KEY_SERVER_URL, normalized).apply()
                loadServerUrl(normalized)
            } else {
                serverUrlInput.error = "Enter http:// or https:// server URL"
            }
        }
        findViewById<Button>(R.id.presetEmulatorBtn).setOnClickListener {
            serverUrlInput.setText(DEFAULT_EMULATOR_URL)
        }
        findViewById<Button>(R.id.setupBackHomeBtn).setOnClickListener {
            showPanel(Panel.HOME)
        }
        findViewById<Button>(R.id.retryBtn).setOnClickListener {
            val saved = prefs.getString(KEY_SERVER_URL, null)
            if (saved.isNullOrBlank()) {
                showPanel(Panel.SETUP)
            } else {
                loadServerUrl(saved)
            }
        }
        findViewById<Button>(R.id.changeServerBtn).setOnClickListener {
            serverUrlInput.setText(prefs.getString(KEY_SERVER_URL, DEFAULT_EMULATOR_URL))
            showPanel(Panel.SETUP)
        }
        findViewById<Button>(R.id.errorBackHomeBtn).setOnClickListener {
            showPanel(Panel.HOME)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isOledBlackout -> exitOledBlackout()
                    customFullscreenView != null -> exitFullscreenVideo()
                    activePanel == Panel.YT_ACCOUNT -> {
                        if (YtAccountBus.currentState.canGoBackInPage) {
                            SyncJamGeckoEngine.goBack()
                        } else {
                            closeYtAccountPanel()
                        }
                    }
                    activePanel == Panel.WEBVIEW && webView.canGoBack() -> webView.goBack()
                    activePanel != Panel.HOME -> showPanel(Panel.HOME)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun handleIncomingSharedText(shared: String) {
        val signal = ServerlessSignalCodec.decodeSignal(shared)
        if (signal != null) {
            if (signal.isOffer) {
                viewerOfferInput.setText(shared)
                showPanel(Panel.SERVERLESS_VIEWER)
            } else {
                hostAnswerInput.setText(shared)
                showPanel(Panel.SERVERLESS_HOST)
            }
            return
        }

        if (ViewerStreamBus.currentState.active) {
            ViewerStreamBus.requestSong(shared, playNow = false)
            showPanel(Panel.SERVERLESS_VIEWER)
            return
        }
        if (HostStreamBus.currentState.active &&
            HostStreamBus.currentState.mode == HostStreamService.MODE_SERVERLESS
        ) {
            HostStreamBus.addOrPlaySong(shared, playNow = false)
            showPanel(Panel.SERVERLESS_HOST)
            return
        }

        pendingSharedText = shared
        val savedUrl = prefs.getString(KEY_SERVER_URL, null)
        if (!savedUrl.isNullOrBlank()) {
            if (pageLoaded) {
                showPanel(Panel.WEBVIEW)
                deliverPendingShareToWebApp()
            } else {
                loadServerUrl(savedUrl)
            }
        } else {
            showPanel(Panel.SETUP)
        }
    }

    private fun loadServerUrl(url: String) {
        pageLoaded = false
        showPanel(Panel.WEBVIEW)
        val headers = mapOf("Referer" to url)
        webView.loadUrl(url, headers)
    }

    private fun deliverPendingShareToWebApp() {
        val text = pendingSharedText ?: return
        pendingSharedText = null
        val quoted = JSONObject.quote(text)
        webView.evaluateJavascript("window.SyncJamNative && window.SyncJamNative.onSharedUrl($quoted);", null)
    }

    private fun extractSharedText(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        return intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun normalizeServerUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
        return if (!uri.host.isNullOrBlank()) "$withScheme/" else null
    }

    private fun requestHostStreamStart(config: PendingStreamConfig) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(
                this,
                "Internal audio capture requires Android 10 or newer.",
                Toast.LENGTH_LONG
            ).show()
        }
        pendingStreamConfig = config
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            audioPermissionLauncher.launch(needed.toTypedArray())
        } else {
            launchMediaProjectionConsent()
        }
    }

    private fun buildCustomIceServersJson(): String {
        val arr = JSONArray()
        arr.put(
            JSONObject().apply {
                put("urls", JSONArray(WebRtcIceHelper.DEFAULT_STUN_URLS))
            }
        )
        val turnUrl = prefs.getString(KEY_TURN_URL, "").orEmpty().trim()
        if (turnUrl.isNotEmpty()) {
            arr.put(
                JSONObject().apply {
                    put("urls", turnUrl)
                    val user = prefs.getString(KEY_TURN_USER, "").orEmpty().trim()
                    val cred = prefs.getString(KEY_TURN_CRED, "").orEmpty().trim()
                    if (user.isNotEmpty()) put("username", user)
                    if (cred.isNotEmpty()) put("credential", cred)
                }
            )
        }
        return arr.toString()
    }

    private fun updateQualityChip(btn: Button, modeId: String, activeTierId: String) {
        val mode = AudioQualityMode.fromId(modeId)
        val tier = AudioQualityTier.fromId(activeTierId) ?: AudioQualityTier.HIGH
        val text = if (mode == AudioQualityMode.AUTO) {
            "Audio: Auto (${tier.label})"
        } else {
            "Audio: ${tier.label}"
        }
        btn.text = text
        val textColor = when (tier) {
            AudioQualityTier.LOW -> "#FDE68A"
            AudioQualityTier.MEDIUM -> "#BAE6FD"
            AudioQualityTier.HIGH -> "#E2E8F0"
        }
        btn.setTextColor(Color.parseColor(textColor))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupOledOverlayTouch() {
        oledBlackoutOverlay.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastBlackoutTapMs <= 380L) {
                    lastBlackoutTapMs = 0L
                    exitOledBlackout()
                } else {
                    lastBlackoutTapMs = now
                    revealOledHintTemporarily()
                }
            }
            true
        }
    }

    private fun enterOledBlackout() {
        if (isOledBlackout) return
        savedWindowBrightness = window.attributes.screenBrightness
        isOledBlackout = true
        lastBlackoutTapMs = 0L
        refreshOledTrackLabel()
        oledBlackoutOverlay.visibility = View.VISIBLE
        oledHintContainer.alpha = 0.72f
        applyOledWindowState(true)
        uiHandler.removeCallbacks(fadeOledHintRunnable)
        uiHandler.postDelayed(fadeOledHintRunnable, 2500L)
    }

    private fun exitOledBlackout() {
        if (!isOledBlackout) return
        isOledBlackout = false
        lastBlackoutTapMs = 0L
        uiHandler.removeCallbacks(fadeOledHintRunnable)
        oledHintContainer.animate().cancel()
        oledBlackoutOverlay.visibility = View.GONE
        applyOledWindowState(false)
    }

    private fun revealOledHintTemporarily() {
        uiHandler.removeCallbacks(fadeOledHintRunnable)
        oledHintContainer.animate().cancel()
        oledHintContainer.animate().alpha(0.65f).setDuration(150L).start()
        uiHandler.postDelayed(fadeOledHintRunnable, 2200L)
    }

    private fun refreshOledTrackLabel() {
        if (!::oledTrackText.isInitialized) return
        val hostTitle = HostStreamBus.currentState.nowPlaying.title.ifBlank {
            HostStreamBus.currentState.activeQueueItem?.label.orEmpty()
        }
        val viewerTitle = ViewerStreamBus.currentState.nowPlaying.title.ifBlank {
            ViewerStreamBus.currentState.activeQueueItem?.label.orEmpty()
        }
        val title = when (activePanel) {
            Panel.SERVERLESS_HOST -> hostTitle
            Panel.SERVERLESS_VIEWER -> viewerTitle
            else -> hostTitle.ifBlank { viewerTitle }
        }
        oledTrackText.text = if (title.isNotBlank()) "♪ $title" else "SyncJam OLED Blackout"
    }

    private fun applyOledWindowState(blackout: Boolean) {
        runCatching {
            val lp = window.attributes
            lp.screenBrightness = if (blackout) 0.004f else savedWindowBrightness
            window.attributes = lp
            WindowCompat.setDecorFitsSystemWindows(window, !blackout)
            window.statusBarColor = if (blackout) Color.BLACK else Color.parseColor("#0B0C10")
            window.navigationBarColor = if (blackout) Color.BLACK else Color.parseColor("#0B0C10")
            val controller = WindowInsetsControllerCompat(window, rootContainer)
            if (blackout) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun showAudioQualityDialog(isHost: Boolean) {
        if (!isHost && !ViewerStreamBus.currentState.connected) {
            Toast.makeText(
                this,
                "Join the jam first — then either you or Host can switch quality live.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val currentMode = if (isHost) {
            val hostState = HostStreamBus.currentState
            if (hostState.active) AudioQualityMode.fromId(hostState.audioQualityMode)
            else AudioQualityMode.loadPreferred(applicationContext)
        } else {
            AudioQualityMode.fromId(ViewerStreamBus.currentState.audioQualityMode)
        }
        val modes = AudioQualityMode.entries
        val labels = modes.map { mode ->
            val prefix = if (mode == currentMode) "✓ " else "   "
            "$prefix${mode.menuLabel}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Audio Bandwidth & Quality")
            .setItems(labels) { _, which ->
                val chosen = modes[which]
                if (isHost) {
                    HostStreamBus.setAudioQualityMode(applicationContext, chosen)
                    renderHostState(HostStreamBus.currentState)
                } else {
                    ViewerStreamBus.setAudioQualityMode(chosen)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun handleHomeYtAccountClick() {
        val state = YtAccountBus.currentState
        if (!state.signedIn) {
            openYtAccountPanel(returnTo = Panel.HOME)
            return
        }
        val uBlockLabel = if (state.uBlockEnabled) "Adblock (uBlock Origin): ON" else "Adblock (uBlock Origin): OFF"
        val items = arrayOf(
            "Refresh Playlists",
            uBlockLabel,
            "Switch Google Account",
            "Sign Out"
        )
        AlertDialog.Builder(this)
            .setTitle(state.accountLabel.ifBlank { "YouTube Music Account" })
            .setItems(items) { _, which ->
                when (which) {
                    0 -> YtAccountBus.fetchPlaylistsInBackground(applicationContext)
                    1 -> SyncJamGeckoEngine.setUBlockEnabled(applicationContext, !state.uBlockEnabled)
                    2 -> openYtAccountPanel(returnTo = Panel.HOME, switchAccount = true)
                    3 -> {
                        YtAccountBus.signOut(applicationContext)
                        SyncJamGeckoEngine.clearAuthCookies(applicationContext)
                        Toast.makeText(this, "Signed out of YouTube Music", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openYtAccountPanel(returnTo: Panel, switchAccount: Boolean = false) {
        if (!SyncJamGeckoEngine.isAvailable()) {
            Toast.makeText(this, "Sign-in is unavailable on this device CPU.", Toast.LENGTH_SHORT).show()
            return
        }
        ytAccountReturnPanel = returnTo
        awaitingSignInCompletion = true
        showPanel(Panel.YT_ACCOUNT)
        val view = attachOrCreateGeckoView(ytAccountWebWrap, ytAuthWebView) { ytAuthWebView = it } ?: return
        view.keepAliveInBackground = HostStreamBus.currentState.active
        SyncJamGeckoEngine.attachView(view)
        SyncJamGeckoEngine.openSignInPage(applicationContext, switchAccount = switchAccount)
    }

    private fun closeYtAccountPanel() {
        awaitingSignInCompletion = false
        ytAuthWebView?.let { authView ->
            authView.keepAliveInBackground = false
            SyncJamGeckoEngine.detachView(authView)
        }
        ytAccountWebWrap.removeAllViews()
        ytAuthWebView = null

        val target = ytAccountReturnPanel
        showPanel(target)
        val hostState = HostStreamBus.currentState
        if (target == Panel.SERVERLESS_HOST && hostState.active) {
            renderHostState(hostState)
        } else if (!hostState.active) {
            SyncJamGeckoEngine.pauseAndParkIfIdle()
        }
    }

    private fun launchMediaProjectionConsent() {
        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        mediaProjectionLauncher.launch(intent)
    }

    private fun shareTextToWhatsApp(text: String, title: String) {
        val whatsappIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage("com.whatsapp")
        }
        val launchedWhatsApp = runCatching { startActivity(whatsappIntent) }.isSuccess
        if (!launchedWhatsApp) {
            val generic = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(generic, title))
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "Copied $label", Toast.LENGTH_SHORT).show()
    }

    private fun pasteClipboardInto(target: EditText) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            target.setText(text)
        } else {
            Toast.makeText(this, "Clipboard is empty.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun exitFullscreenVideo() {
        val view = customFullscreenView ?: return
        rootContainer.removeView(view)
        customFullscreenView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        showSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, rootContainer)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showSystemBars() {
        val controller = WindowInsetsControllerCompat(window, rootContainer)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private inner class SyncJamAndroidBridge {
        @JavascriptInterface
        fun openServerSettings() {
            runOnUiThread {
                serverUrlInput.setText(prefs.getString(KEY_SERVER_URL, DEFAULT_EMULATOR_URL))
                showPanel(Panel.SETUP)
            }
        }

        @JavascriptInterface
        fun startHostStream(
            serverOrigin: String,
            roomCode: String,
            clientId: String,
            displayName: String,
            iceServersJson: String
        ) {
            runOnUiThread {
                requestHostStreamStart(
                    PendingStreamConfig(
                        mode = HostStreamService.MODE_SERVER,
                        serverOrigin = serverOrigin,
                        roomCode = roomCode,
                        clientId = clientId,
                        displayName = displayName,
                        iceServersJson = iceServersJson
                    )
                )
            }
        }

        @JavascriptInterface
        fun stopHostStream() {
            runOnUiThread {
                startService(
                    Intent(this@MainActivity, HostStreamService::class.java).apply {
                        action = HostStreamService.ACTION_STOP
                    }
                )
            }
        }

        @JavascriptInterface
        fun openInFirefox(url: String) {
            runOnUiThread {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
        }

        @JavascriptInterface
        fun openInChrome(url: String) {
            runOnUiThread {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "syncjam_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_TURN_URL = "turn_url"
        private const val KEY_TURN_USER = "turn_user"
        private const val KEY_TURN_CRED = "turn_cred"
        private const val DEFAULT_EMULATOR_URL = "http://10.0.2.2:3000"
    }
}
