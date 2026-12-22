package com.syncjam.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class NowPlayingInfo(
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val playerName: String = "",
    val listenerEnabled: Boolean = true,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val positionUpdatedAtMs: Long = 0L
)

fun NowPlayingInfo.livePositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
    val base = maxOf(0L, positionMs)
    val est = if (isPlaying && positionUpdatedAtMs > 0L) {
        base + maxOf(0L, nowElapsedMs - positionUpdatedAtMs)
    } else {
        base
    }
    return if (durationMs > 0L) est.coerceIn(0L, durationMs) else est
}

data class SharedQueueItem(
    val id: String,
    val label: String,
    val url: String,
    val addedBy: String,
    val artist: String = ""
)

data class ResolvedTrack(
    val url: String,
    val label: String,
    val artist: String = ""
)

data class PlaylistSummary(
    val id: String,
    val title: String,
    val subtitle: String = ""
)

data class PlaylistTrackItem(
    val videoId: String,
    val title: String,
    val artist: String = "",
    val url: String = "https://music.youtube.com/watch?v=$videoId"
)

data class YtAuthBundle(
    val cookieHeader: String = "",
    val sapisid: String = "",
    val sapisid1p: String = "",
    val sapisid3p: String = "",
    val apiKey: String = "",
    val clientVersion: String = DEFAULT_CLIENT_VERSION,
    val sessionIndex: Int = 0,
    val delegatedSessionId: String = "",
    val visitorData: String = "",
    val gl: String = "US",
    val userAgent: String = "",
    val accountLabel: String = ""
) {
    fun hasAuthCookies(): Boolean {
        return cookieHeader.isNotBlank() &&
            (sapisid.isNotBlank() || sapisid3p.isNotBlank() || sapisid1p.isNotBlank())
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("cookieHeader", cookieHeader)
        put("sapisid", sapisid)
        put("sapisid1p", sapisid1p)
        put("sapisid3p", sapisid3p)
        put("apiKey", apiKey)
        put("clientVersion", clientVersion)
        put("sessionIndex", sessionIndex)
        put("delegatedSessionId", delegatedSessionId)
        put("visitorData", visitorData)
        put("gl", gl)
        put("userAgent", userAgent)
        put("accountLabel", accountLabel)
    }

    companion object {
        const val DEFAULT_CLIENT_VERSION = "1.20241201.01.00"

        fun fromJson(json: JSONObject?): YtAuthBundle? {
            if (json == null) return null
            val bundle = YtAuthBundle(
                cookieHeader = json.optString("cookieHeader").trim(),
                sapisid = json.optString("sapisid").trim(),
                sapisid1p = json.optString("sapisid1p").trim(),
                sapisid3p = json.optString("sapisid3p").trim(),
                apiKey = json.optString("apiKey").trim(),
                clientVersion = json.optString("clientVersion").trim().ifBlank { DEFAULT_CLIENT_VERSION },
                sessionIndex = json.optInt("sessionIndex", 0),
                delegatedSessionId = json.optString("delegatedSessionId").trim(),
                visitorData = json.optString("visitorData").trim(),
                gl = json.optString("gl").trim().ifBlank { "US" },
                userAgent = json.optString("userAgent").trim(),
                accountLabel = json.optString("accountLabel").trim()
            )
            return bundle.takeIf { it.hasAuthCookies() }
        }
    }
}

object YtAccountBus {
    data class State(
        val signedIn: Boolean = false,
        val accountLabel: String = "",
        val uBlockEnabled: Boolean = true,
        val loadingPlaylists: Boolean = false,
        val loadingTracksPlaylistId: String? = null,
        val canGoBackInPage: Boolean = false,
        val currentPageUrl: String = "",
        val error: String? = null,
        val playlists: List<PlaylistSummary> = emptyList(),
        val selectedPlaylistId: String? = null,
        val selectedPlaylistTitle: String = "",
        val selectedTracks: List<PlaylistTrackItem> = emptyList(),
        val authCompletedSeq: Long = 0L
    )

    private const val PREFS_NAME = "syncjam_prefs"
    private const val KEY_UBLOCK_ENABLED = "ublock_enabled"
    private const val KEY_CACHED_PLAYLISTS = "cached_yt_playlists"
    private const val KEY_CACHED_SIGNED_IN = "cached_yt_signed_in"
    private const val KEY_CACHED_ACCOUNT_LABEL = "cached_yt_label"
    private const val KEY_CACHED_AUTH_BUNDLE = "cached_yt_auth_bundle"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val apiExecutor = Executors.newSingleThreadExecutor()
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @Volatile
    var currentState = State()
        private set

    @Volatile
    private var cachedAuthBundle: YtAuthBundle? = null

    private var uiListener: ((State) -> Unit)? = null
    private var serviceObserver: ((State) -> Unit)? = null
    private var initializedFromPrefs = false

    fun initFromPrefs(context: Context) {
        if (initializedFromPrefs) return
        initializedFromPrefs = true
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val uBlock = prefs.getBoolean(KEY_UBLOCK_ENABLED, true)
        val cachedSignedIn = prefs.getBoolean(KEY_CACHED_SIGNED_IN, false)
        val cachedLabel = prefs.getString(KEY_CACHED_ACCOUNT_LABEL, "").orEmpty()
        val rawPlaylists = prefs.getString(KEY_CACHED_PLAYLISTS, "").orEmpty()
        val cachedPlaylists = if (rawPlaylists.isNotBlank()) {
            runCatching { SongResolver.parsePlaylistsJson(JSONArray(rawPlaylists)) }.getOrElse { emptyList() }
        } else {
            emptyList()
        }
        val rawAuth = prefs.getString(KEY_CACHED_AUTH_BUNDLE, "").orEmpty()
        cachedAuthBundle = if (rawAuth.isNotBlank()) {
            runCatching { YtAuthBundle.fromJson(JSONObject(rawAuth)) }.getOrNull()
        } else {
            null
        }
        val signedIn = (cachedAuthBundle?.hasAuthCookies() == true) || cachedSignedIn || cachedPlaylists.isNotEmpty()
        update {
            it.copy(
                uBlockEnabled = uBlock,
                signedIn = signedIn,
                accountLabel = cachedLabel.ifBlank { cachedAuthBundle?.accountLabel.orEmpty() },
                playlists = cachedPlaylists
            )
        }
    }

    fun onAuthCaptured(context: Context, bundle: YtAuthBundle) {
        val appContext = context.applicationContext
        initFromPrefs(appContext)
        if (!bundle.hasAuthCookies()) return
        val existingLabel = currentState.accountLabel
        val resolvedLabel = bundle.accountLabel.ifBlank { existingLabel.ifBlank { "YT Music Account" } }
        val updatedBundle = bundle.copy(accountLabel = resolvedLabel)
        cachedAuthBundle = updatedBundle
        persistAuthBundle(appContext, updatedBundle)
        update {
            it.copy(
                signedIn = true,
                accountLabel = resolvedLabel,
                loadingPlaylists = true,
                error = null
            )
        }
        fetchPlaylistsInternal(appContext, updatedBundle)
    }

    fun fetchPlaylistsInBackground(context: Context) {
        val appContext = context.applicationContext
        initFromPrefs(appContext)
        val auth = cachedAuthBundle
        if (auth == null || !auth.hasAuthCookies()) {
            update {
                it.copy(
                    signedIn = false,
                    loadingPlaylists = false,
                    error = "Sign in to YouTube Music first."
                )
            }
            return
        }
        update { it.copy(loadingPlaylists = true, error = null) }
        fetchPlaylistsInternal(appContext, auth)
    }

    private fun fetchPlaylistsInternal(appContext: Context, initialAuth: YtAuthBundle) {
        apiExecutor.execute {
            val result = SongResolver.fetchUserPlaylists(httpClient, initialAuth)
            if (result.authBundle !== initialAuth) {
                cachedAuthBundle = result.authBundle
                persistAuthBundle(appContext, result.authBundle)
            }
            if (result.authExpired) {
                handleExpiredSession(appContext, result.error ?: "Session expired — please sign in again.")
                return@execute
            }
            val label = result.authBundle.accountLabel.ifBlank { currentState.accountLabel.ifBlank { "YT Music Account" } }
            val err = result.error
            if (err == null) {
                persistAccountCache(appContext, true, label, result.items)
            }
            update { state ->
                val playlists = if (result.items.isNotEmpty() || err == null) result.items else state.playlists
                state.copy(
                    signedIn = true,
                    accountLabel = label,
                    loadingPlaylists = false,
                    error = err,
                    playlists = playlists,
                    authCompletedSeq = if (err == null) state.authCompletedSeq + 1L else state.authCompletedSeq
                )
            }
        }
    }

    fun fetchPlaylistTracksInBackground(context: Context, playlistId: String) {
        val trimmed = playlistId.trim()
        if (trimmed.isEmpty()) return
        val appContext = context.applicationContext
        initFromPrefs(appContext)
        val title = currentState.playlists.firstOrNull { it.id == trimmed }?.title.orEmpty()
        update {
            it.copy(
                loadingTracksPlaylistId = trimmed,
                selectedPlaylistId = trimmed,
                selectedPlaylistTitle = title.ifBlank { it.selectedPlaylistTitle },
                selectedTracks = if (it.selectedPlaylistId == trimmed) it.selectedTracks else emptyList(),
                error = null
            )
        }
        val auth = cachedAuthBundle
        if (auth == null || !auth.hasAuthCookies()) {
            update {
                it.copy(
                    loadingTracksPlaylistId = null,
                    error = "Sign in to YouTube Music first."
                )
            }
            return
        }
        apiExecutor.execute {
            val result = SongResolver.fetchPlaylistTracks(httpClient, auth, trimmed)
            if (result.authBundle !== auth) {
                cachedAuthBundle = result.authBundle
                persistAuthBundle(appContext, result.authBundle)
            }
            if (result.authExpired) {
                handleExpiredSession(appContext, result.error ?: "Session expired — please sign in again.")
                return@execute
            }
            val resolvedTitle = result.headerTitle.ifBlank { title }
            update { state ->
                state.copy(
                    loadingTracksPlaylistId = null,
                    error = result.error,
                    selectedPlaylistId = trimmed,
                    selectedPlaylistTitle = resolvedTitle.ifBlank { state.selectedPlaylistTitle },
                    selectedTracks = if (result.tracks.isNotEmpty() || result.error != null) {
                        result.tracks
                    } else {
                        state.selectedTracks
                    }
                )
            }
        }
    }

    private fun handleExpiredSession(appContext: Context, message: String) {
        cachedAuthBundle = null
        clearAccountStorage(appContext)
        update {
            it.copy(
                signedIn = false,
                accountLabel = "",
                loadingPlaylists = false,
                loadingTracksPlaylistId = null,
                playlists = emptyList(),
                selectedPlaylistId = null,
                selectedPlaylistTitle = "",
                selectedTracks = emptyList(),
                error = message
            )
        }
    }

    fun signOut(context: Context) {
        val appContext = context.applicationContext
        cachedAuthBundle = null
        clearAccountStorage(appContext)
        update { state ->
            State(uBlockEnabled = state.uBlockEnabled)
        }
    }

    private fun clearAccountStorage(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(KEY_CACHED_SIGNED_IN)
            .remove(KEY_CACHED_ACCOUNT_LABEL)
            .remove(KEY_CACHED_PLAYLISTS)
            .remove(KEY_CACHED_AUTH_BUNDLE)
            .apply()
    }

    private fun persistAuthBundle(context: Context, bundle: YtAuthBundle) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CACHED_AUTH_BUNDLE, bundle.toJson().toString()).apply()
    }

    fun persistAccountCache(context: Context, signedIn: Boolean, accountLabel: String, playlists: List<PlaylistSummary>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_CACHED_SIGNED_IN, signedIn)
            .putString(KEY_CACHED_ACCOUNT_LABEL, accountLabel)
            .putString(KEY_CACHED_PLAYLISTS, SongResolver.playlistsToJsonArray(playlists).toString())
            .apply()
    }

    fun persistUBlockSetting(context: Context, enabled: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_UBLOCK_ENABLED, enabled).apply()
    }

    fun setUiListener(cb: ((State) -> Unit)?) {
        uiListener = cb
        cb?.let { callback ->
            mainHandler.post { callback(currentState) }
        }
    }

    internal fun setServiceObserver(cb: ((State) -> Unit)?) {
        serviceObserver = cb
    }

    internal fun update(transform: (State) -> State) {
        val updated = transform(currentState)
        currentState = updated
        uiListener?.let { callback ->
            mainHandler.post { callback(updated) }
        }
        serviceObserver?.let { observer ->
            mainHandler.post { observer(updated) }
        }
    }
}

/**
 * Resolves song search queries, YouTube Music URLs, and authenticated YouTube Music
 * library playlists / tracks via native HTTPS so no WebExtension origin mismatch occurs.
 */
object SongResolver {
    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
    private val VIDEO_RENDERER_REGEX =
        Regex(""""videoRenderer":\{"videoId":"([a-zA-Z0-9_-]{11})"""")
    private val DURATION_REGEX = Regex("^\\d+:\\d{2}(:\\d{2})?$")
    private const val YT_MUSIC_ORIGIN = "https://music.youtube.com"
    private const val DEFAULT_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    data class PlaylistsFetchResult(
        val items: List<PlaylistSummary>,
        val authBundle: YtAuthBundle,
        val authExpired: Boolean = false,
        val error: String? = null
    )

    data class TracksFetchResult(
        val headerTitle: String,
        val tracks: List<PlaylistTrackItem>,
        val authBundle: YtAuthBundle,
        val authExpired: Boolean = false,
        val error: String? = null
    )

    private data class BrowseHttpResult(
        val statusCode: Int,
        val root: JSONObject? = null,
        val error: String? = null
    )

    fun extractYouTubeVideoId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        if (VIDEO_ID_REGEX.matches(trimmed)) return trimmed

        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val parsed = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
        val host = parsed.host?.lowercase()?.removePrefix("www.") ?: return null
        val candidate = when {
            host == "youtu.be" -> parsed.pathSegments.firstOrNull()
            host in listOf(
                "youtube.com",
                "m.youtube.com",
                "music.youtube.com",
                "youtube-nocookie.com"
            ) -> {
                parsed.getQueryParameter("v")
                    ?: parsed.pathSegments
                        .takeIf { it.size >= 2 && it[0] in listOf("embed", "shorts", "live", "v") }
                        ?.get(1)
            }
            else -> null
        }
        return candidate?.takeIf { VIDEO_ID_REGEX.matches(it) }
    }

    fun resolveSongInput(httpClient: OkHttpClient, queryOrUrl: String): ResolvedTrack {
        val trimmed = queryOrUrl.trim()
        val directId = extractYouTubeVideoId(trimmed)
        if (directId != null) {
            val (title, artist) = fetchOEmbedMetadata(httpClient, directId)
            return ResolvedTrack(
                url = "https://music.youtube.com/watch?v=$directId",
                label = title ?: "YouTube Track ($directId)",
                artist = artist.orEmpty()
            )
        }

        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return ResolvedTrack(url = trimmed, label = trimmed)
        }

        searchFirstYouTubeTrack(httpClient, trimmed)?.let { return it }

        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return ResolvedTrack(
            url = "https://music.youtube.com/search?q=$encoded",
            label = trimmed,
            artist = "SyncJam Search"
        )
    }

    fun fetchUserPlaylists(httpClient: OkHttpClient, auth: YtAuthBundle): PlaylistsFetchResult {
        val (primaryResp, updatedAuth) = browseWithAuthRetry(httpClient, auth, "FEmusic_liked_playlists")
        if (primaryResp.statusCode == 401 || primaryResp.statusCode == 403) {
            return PlaylistsFetchResult(
                items = emptyList(),
                authBundle = updatedAuth,
                authExpired = true,
                error = "YouTube session expired — please sign in again."
            )
        }
        if (primaryResp.root == null) {
            return PlaylistsFetchResult(
                items = emptyList(),
                authBundle = updatedAuth,
                error = primaryResp.error ?: "Could not load playlists."
            )
        }
        var playlists = extractPlaylistSummaries(primaryResp.root)
        if (playlists.isEmpty()) {
            val (fallbackResp, _) = browseWithAuthRetry(httpClient, updatedAuth, "FEmusic_library_landing")
            fallbackResp.root?.let { root ->
                playlists = extractPlaylistSummaries(root)
            }
        }
        return PlaylistsFetchResult(
            items = playlists,
            authBundle = updatedAuth,
            error = if (playlists.isEmpty()) "No playlists found on this account." else null
        )
    }

    fun fetchPlaylistTracks(
        httpClient: OkHttpClient,
        auth: YtAuthBundle,
        rawPlaylistId: String
    ): TracksFetchResult {
        val trimmed = rawPlaylistId.trim()
        val browseId = if (trimmed.startsWith("VL") || trimmed.startsWith("FE")) trimmed else "VL$trimmed"
        val (resp, updatedAuth) = browseWithAuthRetry(httpClient, auth, browseId)
        if (resp.statusCode == 401 || resp.statusCode == 403) {
            return TracksFetchResult(
                headerTitle = "",
                tracks = emptyList(),
                authBundle = updatedAuth,
                authExpired = true,
                error = "YouTube session expired — please sign in again."
            )
        }
        val root = resp.root ?: return TracksFetchResult(
            headerTitle = "",
            tracks = emptyList(),
            authBundle = updatedAuth,
            error = resp.error ?: "Could not load playlist tracks."
        )
        val (headerTitle, tracks) = extractPlaylistTracks(root)
        return TracksFetchResult(
            headerTitle = headerTitle,
            tracks = tracks,
            authBundle = updatedAuth,
            error = if (tracks.isEmpty()) "Playlist is empty or private." else null
        )
    }

    private fun browseWithAuthRetry(
        httpClient: OkHttpClient,
        auth: YtAuthBundle,
        browseId: String
    ): Pair<BrowseHttpResult, YtAuthBundle> {
        var activeAuth = auth
        if (activeAuth.apiKey.isBlank()) {
            activeAuth = refreshYtConfigViaHttp(httpClient, activeAuth) ?: activeAuth
        }
        var result = executeInnerTubeBrowse(httpClient, activeAuth, browseId)
        if (result.statusCode == 401 || result.statusCode == 403) {
            val refreshed = refreshYtConfigViaHttp(httpClient, activeAuth)
            if (refreshed != null) {
                activeAuth = refreshed
                result = executeInnerTubeBrowse(httpClient, activeAuth, browseId)
            }
        }
        return result to activeAuth
    }

    private fun refreshYtConfigViaHttp(httpClient: OkHttpClient, auth: YtAuthBundle): YtAuthBundle? {
        val req = Request.Builder()
            .url("$YT_MUSIC_ORIGIN/library/playlists")
            .header("Cookie", auth.cookieHeader)
            .header("User-Agent", auth.userAgent.ifBlank { DEFAULT_DESKTOP_UA })
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val html = resp.body?.string().orEmpty()
                val loggedIn = Regex(""""LOGGED_IN":(true|false)""").find(html)?.groupValues?.getOrNull(1)
                if (loggedIn == "false") return@use null
                val apiKey = Regex(""""INNERTUBE_API_KEY":"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                val clientVer = Regex(""""INNERTUBE_CLIENT_VERSION":"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                val visitor = Regex(""""VISITOR_DATA":"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                val sessIdx = Regex(""""SESSION_INDEX":"?(\d+)"?""").find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val delegated = Regex(""""DELEGATED_SESSION_ID":"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                val gl = Regex(""""GL":"([A-Z]{2})"""").find(html)?.groupValues?.getOrNull(1)
                val mergedCookies = mergeCookieHeader(auth.cookieHeader, resp.headers("Set-Cookie"))
                auth.copy(
                    cookieHeader = mergedCookies,
                    apiKey = apiKey ?: auth.apiKey,
                    clientVersion = clientVer ?: auth.clientVersion,
                    visitorData = visitor ?: auth.visitorData,
                    sessionIndex = sessIdx ?: auth.sessionIndex,
                    delegatedSessionId = delegated ?: auth.delegatedSessionId,
                    gl = gl ?: auth.gl
                )
            }
        }.getOrNull()
    }

    private fun mergeCookieHeader(existingHeader: String, setCookieHeaders: List<String>): String {
        if (setCookieHeaders.isEmpty()) return existingHeader
        val map = LinkedHashMap<String, String>()
        for (part in existingHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = part.substring(0, eq).trim()
                val v = part.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
            }
        }
        for (raw in setCookieHeaders) {
            val kv = raw.substringBefore(';')
            val eq = kv.indexOf('=')
            if (eq > 0) {
                val k = kv.substring(0, eq).trim()
                val v = kv.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty() && !v.equals("EXPIRED", ignoreCase = true) && !v.equals("deleted", ignoreCase = true)) {
                    map[k] = v
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun executeInnerTubeBrowse(
        httpClient: OkHttpClient,
        auth: YtAuthBundle,
        browseId: String
    ): BrowseHttpResult {
        val authHeader = buildSapisidAuthorizationHeader(auth)
            ?: return BrowseHttpResult(statusCode = 401, error = "Sign in to YouTube Music first.")

        val bodyJson = JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", auth.clientVersion.ifBlank { YtAuthBundle.DEFAULT_CLIENT_VERSION })
                    put("hl", "en")
                    put("gl", auth.gl.ifBlank { "US" })
                })
                put("user", JSONObject().apply {
                    put("lockedSafetyMode", false)
                })
            })
            put("browseId", browseId)
        }

        val url = buildString {
            append("$YT_MUSIC_ORIGIN/youtubei/v1/browse?")
            if (auth.apiKey.isNotBlank()) {
                append("key=")
                append(URLEncoder.encode(auth.apiKey, "UTF-8"))
                append('&')
            }
            append("prettyPrint=false")
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Origin", YT_MUSIC_ORIGIN)
            .header("Referer", "$YT_MUSIC_ORIGIN/")
            .header("X-Origin", YT_MUSIC_ORIGIN)
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("User-Agent", auth.userAgent.ifBlank { DEFAULT_DESKTOP_UA })
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", auth.clientVersion.ifBlank { YtAuthBundle.DEFAULT_CLIENT_VERSION })
            .header("X-Goog-AuthUser", auth.sessionIndex.toString())
            .header("X-YouTube-Bootstrap-Logged-In", "true")
            .header("Authorization", authHeader)
            .header("Cookie", auth.cookieHeader)

        if (auth.visitorData.isNotBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", auth.visitorData)
        }
        if (auth.delegatedSessionId.isNotBlank()) {
            reqBuilder.header("X-Goog-PageId", auth.delegatedSessionId)
        }

        return runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@use BrowseHttpResult(
                        statusCode = resp.code,
                        error = "YouTube returned HTTP ${resp.code}."
                    )
                }
                val parsed = runCatching { JSONObject(raw) }.getOrNull()
                if (parsed == null) {
                    BrowseHttpResult(statusCode = resp.code, error = "Invalid playlist response.")
                } else {
                    BrowseHttpResult(statusCode = resp.code, root = parsed)
                }
            }
        }.getOrElse { err ->
            BrowseHttpResult(
                statusCode = -1,
                error = "Network error (${err.javaClass.simpleName})."
            )
        }
    }

    private fun buildSapisidAuthorizationHeader(auth: YtAuthBundle): String? {
        val ts = System.currentTimeMillis() / 1000L
        val parts = mutableListOf<String>()
        val primary = auth.sapisid.ifBlank { auth.sapisid3p.ifBlank { auth.sapisid1p } }
        if (primary.isNotBlank()) {
            parts.add("SAPISIDHASH ${ts}_${sha1Hex("$ts $primary $YT_MUSIC_ORIGIN")}")
        }
        if (auth.sapisid1p.isNotBlank()) {
            parts.add("SAPISID1PHASH ${ts}_${sha1Hex("$ts ${auth.sapisid1p} $YT_MUSIC_ORIGIN")}")
        }
        if (auth.sapisid3p.isNotBlank()) {
            parts.add("SAPISID3PHASH ${ts}_${sha1Hex("$ts ${auth.sapisid3p} $YT_MUSIC_ORIGIN")}")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun collectJsonNodes(
        node: Any?,
        targetKeys: Set<String>,
        out: MutableList<Pair<String, JSONObject>>
    ) {
        when (node) {
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectJsonNodes(node.opt(i), targetKeys, out)
                }
            }
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = node.opt(key)
                    if (key in targetKeys && child is JSONObject) {
                        out.add(key to child)
                    }
                    if (child is JSONObject || child is JSONArray) {
                        collectJsonNodes(child, targetKeys, out)
                    }
                }
            }
        }
    }

    private fun findFirstStringValue(node: Any?, targetKey: String): String? {
        return when (node) {
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    findFirstStringValue(node.opt(i), targetKey)?.let { return it }
                }
                null
            }
            is JSONObject -> {
                val direct = node.opt(targetKey)
                if (direct is String && direct.isNotBlank()) return direct.trim()
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = node.opt(key)
                    if (child is JSONObject || child is JSONArray) {
                        findFirstStringValue(child, targetKey)?.let { return it }
                    }
                }
                null
            }
            else -> null
        }
    }

    private fun extractPlaylistSummaries(root: JSONObject): List<PlaylistSummary> {
        val collected = mutableListOf<Pair<String, JSONObject>>()
        collectJsonNodes(root, setOf("musicTwoRowItemRenderer", "musicResponsiveListItemRenderer"), collected)
        val seen = HashSet<String>()
        val playlists = mutableListOf<PlaylistSummary>()

        for ((rendererType, item) in collected) {
            val nav = item.optJSONObject("navigationEndpoint")
            val browseEp = nav?.optJSONObject("browseEndpoint")
            val rawBrowseId = browseEp?.optString("browseId").orEmpty().trim()
            val pageType = browseEp
                ?.optJSONObject("browseEndpointContextSupportedConfigs")
                ?.optJSONObject("musicBrowseEndpointContextConfig")
                ?.optString("pageType").orEmpty()
            val watchPlaylistId = nav?.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId").orEmpty().trim()

            val isPlaylist = rawBrowseId.startsWith("VL") ||
                rawBrowseId.startsWith("FE") ||
                pageType == "MUSIC_PAGE_TYPE_PLAYLIST" ||
                watchPlaylistId.isNotEmpty()
            if (!isPlaylist) continue

            val id = rawBrowseId.ifBlank {
                if (watchPlaylistId.startsWith("VL")) watchPlaylistId else "VL$watchPlaylistId"
            }
            if (id.isEmpty() || id == "VL" || !seen.add(id)) continue

            val title: String
            val subtitle: String
            if (rendererType == "musicResponsiveListItemRenderer") {
                val cols = item.optJSONArray("flexColumns")
                title = extractRunsText(cols?.optJSONObject(0)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")).orEmpty()
                subtitle = cleanArtistRuns(cols?.optJSONObject(1)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text"))
            } else {
                title = extractRunsText(item.optJSONObject("title")).orEmpty()
                subtitle = cleanArtistRuns(item.optJSONObject("subtitle"))
            }
            if (title.isEmpty() || title.equals("New playlist", ignoreCase = true)) continue

            playlists.add(PlaylistSummary(id = id, title = title, subtitle = subtitle))
            if (playlists.size >= 40) break
        }
        return playlists
    }

    private fun extractPlaylistTracks(root: JSONObject): Pair<String, List<PlaylistTrackItem>> {
        val collected = mutableListOf<Pair<String, JSONObject>>()
        collectJsonNodes(
            root,
            setOf("musicResponsiveListItemRenderer", "musicTwoColumnItemRenderer", "playlistPanelVideoRenderer"),
            collected
        )
        val seen = HashSet<String>()
        val tracks = mutableListOf<PlaylistTrackItem>()

        for ((rendererType, item) in collected) {
            val title: String
            val artist: String
            val videoId: String

            when (rendererType) {
                "playlistPanelVideoRenderer" -> {
                    title = extractRunsText(item.optJSONObject("title")).orEmpty()
                    artist = cleanArtistRuns(item.optJSONObject("shortBylineText"))
                        .ifBlank { cleanArtistRuns(item.optJSONObject("longBylineText")) }
                    videoId = item.optString("videoId").trim().ifBlank {
                        item.optJSONObject("navigationEndpoint")
                            ?.optJSONObject("watchEndpoint")
                            ?.optString("videoId").orEmpty().trim()
                    }
                }
                "musicTwoColumnItemRenderer" -> {
                    title = extractRunsText(item.optJSONObject("title")).orEmpty()
                    artist = cleanArtistRuns(item.optJSONObject("subtitle"))
                    videoId = item.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optString("videoId").orEmpty().trim()
                        .ifBlank { findFirstStringValue(item.opt("thumbnailOverlay"), "videoId").orEmpty() }
                        .ifBlank { findFirstStringValue(item, "videoId").orEmpty() }
                }
                else -> {
                    val cols = item.optJSONArray("flexColumns")
                    val col0Text = cols?.optJSONObject(0)
                        ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")
                    val col1Text = cols?.optJSONObject(1)
                        ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")
                    title = extractRunsText(col0Text).orEmpty()
                    artist = cleanArtistRuns(col1Text)
                    videoId = item.optJSONObject("playlistItemData")?.optString("videoId").orEmpty().trim()
                        .ifBlank {
                            col0Text?.optJSONArray("runs")?.optJSONObject(0)
                                ?.optJSONObject("navigationEndpoint")
                                ?.optJSONObject("watchEndpoint")
                                ?.optString("videoId").orEmpty().trim()
                        }
                        .ifBlank { findFirstStringValue(item.opt("overlay"), "videoId").orEmpty() }
                        .ifBlank { findFirstStringValue(item.opt("navigationEndpoint"), "videoId").orEmpty() }
                }
            }

            if (title.isEmpty() || !VIDEO_ID_REGEX.matches(videoId) || !seen.add(videoId)) continue
            tracks.add(
                PlaylistTrackItem(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    url = "https://music.youtube.com/watch?v=$videoId"
                )
            )
            if (tracks.size >= 80) break
        }

        val header = root.optJSONObject("header")
        val editableInner = header?.optJSONObject("musicEditablePlaylistDetailHeaderRenderer")?.optJSONObject("header")
        val headerTitle = extractRunsText(header?.optJSONObject("musicResponsiveHeaderRenderer")?.optJSONObject("title"))
            ?: extractRunsText(editableInner?.optJSONObject("musicResponsiveHeaderRenderer")?.optJSONObject("title"))
            ?: extractRunsText(header?.optJSONObject("musicDetailHeaderRenderer")?.optJSONObject("title"))
            ?: extractRunsText(header?.optJSONObject("musicVisualHeaderRenderer")?.optJSONObject("title"))
            ?: ""

        return headerTitle to tracks
    }

    private fun fetchOEmbedMetadata(
        httpClient: OkHttpClient,
        videoId: String
    ): Pair<String?, String?> {
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        val oembedUrl =
            "https://www.youtube.com/oembed?url=${URLEncoder.encode(watchUrl, "UTF-8")}&format=json"
        val request = Request.Builder()
            .url(oembedUrl)
            .header("Accept", "application/json")
            .build()
        return runCatching {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null to null
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                val title = json.optString("title").trim().takeIf { it.isNotEmpty() }
                val author = json.optString("author_name").trim().takeIf { it.isNotEmpty() }
                title to author
            }
        }.getOrElse { null to null }
    }

    private fun searchFirstYouTubeTrack(
        httpClient: OkHttpClient,
        query: String
    ): ResolvedTrack? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "https://www.youtube.com/results?search_query=$encoded&sp=EgIQAQ%3D%3D"
        val request = Request.Builder()
            .url(searchUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            )
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val html = runCatching {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull() ?: return null

        extractTrackFromYtInitialData(html)?.let { return it }

        val fallbackId = VIDEO_RENDERER_REGEX.find(html)?.groupValues?.getOrNull(1)
        if (fallbackId != null && VIDEO_ID_REGEX.matches(fallbackId)) {
            val (title, artist) = fetchOEmbedMetadata(httpClient, fallbackId)
            return ResolvedTrack(
                url = "https://music.youtube.com/watch?v=$fallbackId",
                label = title ?: query,
                artist = artist.orEmpty()
            )
        }
        return null
    }

    private fun extractTrackFromYtInitialData(html: String): ResolvedTrack? {
        val marker = "var ytInitialData = "
        val startIdx = html.indexOf(marker).takeIf { it >= 0 }
            ?: html.indexOf("ytInitialData = ").takeIf { it >= 0 }?.let { it + "ytInitialData = ".length - marker.length }
            ?: return null
        val jsonStart = html.indexOf('{', startIdx)
        if (jsonStart < 0) return null
        val scriptEnd = html.indexOf(";</script>", jsonStart)
        if (scriptEnd <= jsonStart) return null
        val rawJson = html.substring(jsonStart, scriptEnd)

        return runCatching {
            val root = JSONObject(rawJson)
            val sections = root
                .optJSONObject("contents")
                ?.optJSONObject("twoColumnSearchResultsRenderer")
                ?.optJSONObject("primaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: JSONArray()

            for (i in 0 until sections.length()) {
                val items = sections.optJSONObject(i)
                    ?.optJSONObject("itemSectionRenderer")
                    ?.optJSONArray("contents") ?: continue
                for (j in 0 until items.length()) {
                    val vr = items.optJSONObject(j)?.optJSONObject("videoRenderer") ?: continue
                    val videoId = vr.optString("videoId")
                    if (!VIDEO_ID_REGEX.matches(videoId)) continue
                    val title = extractRunsText(vr.optJSONObject("title")).orEmpty()
                    val artist = extractRunsText(vr.optJSONObject("ownerText"))
                        ?: extractRunsText(vr.optJSONObject("longBylineText"))
                        ?: ""
                    return@runCatching ResolvedTrack(
                        url = "https://music.youtube.com/watch?v=$videoId",
                        label = title.ifBlank { "YouTube Track ($videoId)" },
                        artist = artist
                    )
                }
            }
            null
        }.getOrNull()
    }

    private fun extractRunsText(obj: JSONObject?): String? {
        if (obj == null) return null
        val simple = obj.optString("simpleText").trim()
        if (simple.isNotEmpty()) return simple
        val runs = obj.optJSONArray("runs") ?: return null
        if (runs.length() == 0) return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun cleanArtistRuns(obj: JSONObject?): String {
        if (obj == null) return ""
        val runs = obj.optJSONArray("runs")
        if (runs != null) {
            val parts = mutableListOf<String>()
            for (i in 0 until runs.length()) {
                val txt = runs.optJSONObject(i)?.optString("text")?.trim().orEmpty()
                if (txt.isEmpty() || txt == "•" || txt == "·" || DURATION_REGEX.matches(txt)) continue
                parts.add(txt)
                if (parts.size >= 2) break
            }
            if (parts.isNotEmpty()) return parts.joinToString(", ")
        }
        return extractRunsText(obj).orEmpty()
    }

    fun playlistsToJsonArray(list: List<PlaylistSummary>): JSONArray {
        val arr = JSONArray()
        for (p in list.take(40)) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("title", p.title)
                put("subtitle", p.subtitle)
            })
        }
        return arr
    }

    fun parsePlaylistsJson(arr: JSONArray?): List<PlaylistSummary> {
        if (arr == null) return emptyList()
        val list = mutableListOf<PlaylistSummary>()
        for (i in 0 until minOf(arr.length(), 40)) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val title = obj.optString("title").trim()
            if (id.isEmpty() || title.isEmpty()) continue
            list.add(
                PlaylistSummary(
                    id = id,
                    title = title,
                    subtitle = obj.optString("subtitle").trim()
                )
            )
        }
        return list
    }

    fun tracksToJsonArray(tracks: List<PlaylistTrackItem>): JSONArray {
        val arr = JSONArray()
        for (t in tracks.take(80)) {
            arr.put(JSONObject().apply {
                put("videoId", t.videoId)
                put("title", t.title)
                put("artist", t.artist)
                put("url", t.url)
            })
        }
        return arr
    }

    fun parseTracksJson(arr: JSONArray?): List<PlaylistTrackItem> {
        if (arr == null) return emptyList()
        val list = mutableListOf<PlaylistTrackItem>()
        for (i in 0 until minOf(arr.length(), 80)) {
            val obj = arr.optJSONObject(i) ?: continue
            val videoId = obj.optString("videoId").trim()
            val title = obj.optString("title").trim()
            if (videoId.isEmpty() || title.isEmpty()) continue
            val url = obj.optString("url").trim()
                .ifBlank { "https://music.youtube.com/watch?v=$videoId" }
            list.add(
                PlaylistTrackItem(
                    videoId = videoId,
                    title = title,
                    artist = obj.optString("artist").trim(),
                    url = url
                )
            )
        }
        return list
    }
}
