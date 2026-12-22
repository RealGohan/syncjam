package com.syncjam.app

import android.net.Uri
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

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

/**
 * Resolves song search queries and YouTube / YouTube Music URLs into playable tracks
 * with metadata for SyncJam's built-in GeckoView player and shared queue.
 */
object SongResolver {
    private val VIDEO_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
    private val VIDEO_RENDERER_REGEX =
        Regex(""""videoRenderer":\{"videoId":"([a-zA-Z0-9_-]{11})"""")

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
                    val title = extractRunsText(vr.optJSONObject("title"))
                        ?: vr.optJSONObject("title")?.optString("simpleText").orEmpty()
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
        val runs = obj?.optJSONArray("runs") ?: return null
        if (runs.length() == 0) return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().trim().takeIf { it.isNotEmpty() }
    }
}
