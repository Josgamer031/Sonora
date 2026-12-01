package com.example.data.remote

import android.util.Log
import com.example.data.local.AudioQuality
import com.example.data.model.AudioStreamInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.abs

class FallbackAudioResolver(private val httpClient: OkHttpClient) {

    private val clientIdMutex = Mutex()
    @Volatile
    private var cachedSoundCloudClientId: String? = null
    @Volatile
    private var cachedClientIdAtMs: Long = 0L

    suspend fun resolveAudio(
        videoId: String,
        rawTitle: String,
        rawArtist: String,
        durationSeconds: Long,
        quality: AudioQuality
    ): AudioStreamInfo? = withContext(Dispatchers.IO) {
        var title = rawTitle.trim()
        var artist = rawArtist.trim()

        if (title.isBlank() && videoId.isNotBlank()) {
            val oembed = fetchYouTubeOEmbed(videoId)
            if (oembed != null) {
                title = oembed.first
                if (artist.isBlank()) artist = oembed.second
            }
        }

        val cleanTitle = cleanTrackText(title)
        val cleanArtist = cleanArtistText(artist)
        val primaryQuery = buildQuery(cleanArtist, cleanTitle)
        if (primaryQuery.isBlank()) return@withContext null

        val scStream = resolveViaSoundCloud(
            primaryQuery = primaryQuery,
            fallbackQuery = cleanTitle,
            targetTitle = cleanTitle,
            targetArtist = cleanArtist,
            targetDurationSec = durationSeconds,
            quality = quality
        )
        if (scStream != null) return@withContext scStream

        val audiusStream = resolveViaAudius(
            query = primaryQuery,
            fallbackQuery = cleanTitle,
            targetTitle = cleanTitle,
            targetArtist = cleanArtist,
            targetDurationSec = durationSeconds
        )
        if (audiusStream != null) return@withContext audiusStream

        null
    }

    private fun fetchYouTubeOEmbed(videoId: String): Pair<String, String>? {
        return runCatching {
            val url = "https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v=$videoId&format=json"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val json = JSONObject(resp.body?.string().orEmpty())
                val title = json.optString("title", "").trim()
                val author = json.optString("author_name", "").trim()
                if (title.isBlank()) null else (title to author)
            }
        }.getOrNull()
    }

    private suspend fun resolveViaSoundCloud(
        primaryQuery: String,
        fallbackQuery: String,
        targetTitle: String,
        targetArtist: String,
        targetDurationSec: Long,
        quality: AudioQuality
    ): AudioStreamInfo? {
        val clientId = getSoundCloudClientId(forceRefresh = false) ?: return null
        val queries = listOf(primaryQuery, fallbackQuery).filter { it.isNotBlank() }.distinct()

        for (q in queries) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val searchUrl = "https://api-v2.soundcloud.com/search/tracks?q=$encoded&client_id=$clientId&limit=10"
            val body = executeGet(searchUrl)
            if (body == null) {
                // Invalidate client_id once if rejected and retry
                val refreshed = getSoundCloudClientId(forceRefresh = true) ?: return null
                val retryBody = executeGet(
                    "https://api-v2.soundcloud.com/search/tracks?q=$encoded&client_id=$refreshed&limit=10"
                ) ?: continue
                pickBestSoundCloudStream(retryBody, refreshed, targetTitle, targetArtist, targetDurationSec, quality)
                    ?.let { return it }
            } else {
                pickBestSoundCloudStream(body, clientId, targetTitle, targetArtist, targetDurationSec, quality)
                    ?.let { return it }
            }
        }
        return null
    }

    private data class SoundCloudCandidate(
        val title: String,
        val uploader: String,
        val durationSec: Long,
        val transcodingUrl: String,
        val protocol: String,
        val mimeType: String,
        val score: Int
    )

    private fun pickBestSoundCloudStream(
        searchJson: String,
        clientId: String,
        targetTitle: String,
        targetArtist: String,
        targetDurationSec: Long,
        quality: AudioQuality
    ): AudioStreamInfo? {
        val collection = runCatching { JSONObject(searchJson).optJSONArray("collection") }.getOrNull()
            ?: return null
        val candidates = mutableListOf<SoundCloudCandidate>()

        for (i in 0 until collection.length()) {
            val item = collection.optJSONObject(i) ?: continue
            val scTitle = item.optString("title", "").trim()
            if (scTitle.isBlank()) continue
            val scUser = item.optJSONObject("user")?.optString("username", "").orEmpty().trim()
            val durSec = item.optLong("duration", 0L) / 1000L
            if (durSec in 1L..34L && (targetDurationSec == 0L || targetDurationSec > 45L)) continue

            val transcodings = item.optJSONObject("media")?.optJSONArray("transcodings") ?: continue
            var chosenUrl = ""
            var chosenProto = ""
            var chosenMime = "audio/mpeg"
            var bestTransScore = Int.MIN_VALUE

            for (t in 0 until transcodings.length()) {
                val tr = transcodings.optJSONObject(t) ?: continue
                if (tr.optBoolean("snipped", false)) continue
                val format = tr.optJSONObject("format") ?: continue
                val proto = format.optString("protocol", "")
                val mime = format.optString("mime_type", "audio/mpeg")
                val tUrl = tr.optString("url", "")
                if (tUrl.isBlank()) continue

                // Only pick unencrypted progressive or standard HLS (skip cbc/ctr encrypted DRM streams)
                if (proto != "progressive" && proto != "hls") continue

                val transScore = when {
                    proto == "progressive" -> 100
                    mime.contains("mp4", ignoreCase = true) && quality != AudioQuality.SAVER -> 80
                    mime.contains("mpeg", ignoreCase = true) -> 60
                    else -> 40
                }
                if (transScore > bestTransScore) {
                    bestTransScore = transScore
                    chosenUrl = tUrl
                    chosenProto = proto
                    chosenMime = mime.substringBefore(";").ifBlank {
                        if (proto == "progressive") "audio/mpeg" else "application/x-mpegURL"
                    }
                }
            }

            if (chosenUrl.isBlank()) continue

            val matchScore = scoreCandidate(
                candidateTitle = scTitle,
                candidateArtist = scUser,
                candidateDurationSec = durSec,
                targetTitle = targetTitle,
                targetArtist = targetArtist,
                targetDurationSec = targetDurationSec
            ) + (if (chosenProto == "progressive") 12 else 0)

            candidates.add(
                SoundCloudCandidate(
                    title = scTitle,
                    uploader = scUser,
                    durationSec = durSec,
                    transcodingUrl = chosenUrl,
                    protocol = chosenProto,
                    mimeType = chosenMime,
                    score = matchScore
                )
            )
        }

        val sorted = candidates.sortedByDescending { it.score }
        for (cand in sorted.take(4)) {
            val sep = if ('?' in cand.transcodingUrl) "&" else "?"
            val resolveUrl = "${cand.transcodingUrl}${sep}client_id=$clientId"
            val resolvedJson = executeGet(resolveUrl) ?: continue
            val streamUrl = runCatching { JSONObject(resolvedJson).optString("url", "") }.getOrDefault("")
            if (streamUrl.isBlank()) continue
            if (verifyStreamReachable(streamUrl)) {
                val isHls = cand.protocol == "hls"
                val finalMime = when {
                    !isHls -> cand.mimeType
                    cand.mimeType.contains("mp4", ignoreCase = true) -> "audio/mp4"
                    else -> "audio/mpeg"
                }
                val bitrate = if (finalMime == "audio/mp4") 160_000 else 128_000
                return AudioStreamInfo(
                    url = streamUrl,
                    mimeType = finalMime,
                    bitrateBps = bitrate,
                    isHls = isHls,
                    userAgent = DESKTOP_UA,
                    headers = mapOf("User-Agent" to DESKTOP_UA)
                )
            }
        }
        return null
    }

    private fun resolveViaAudius(
        query: String,
        fallbackQuery: String,
        targetTitle: String,
        targetArtist: String,
        targetDurationSec: Long
    ): AudioStreamInfo? {
        val queries = listOf(query, fallbackQuery).filter { it.isNotBlank() }.distinct()
        for (q in queries) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val body = executeGet("https://api.audius.co/v1/tracks/search?query=$encoded&limit=8") ?: continue
            val data = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull() ?: continue
            data class AudiusCandidate(val id: String, val score: Int)
            val candidates = mutableListOf<AudiusCandidate>()

            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                if (!obj.optBoolean("is_streamable", true)) continue
                val id = obj.optString("id", "")
                val title = obj.optString("title", "").trim()
                if (id.isBlank() || title.isBlank()) continue
                val artist = obj.optJSONObject("user")?.optString("name", "").orEmpty().trim()
                val durSec = obj.optLong("duration", 0L)
                if (durSec in 1L..34L && (targetDurationSec == 0L || targetDurationSec > 45L)) continue

                val score = scoreCandidate(
                    candidateTitle = title,
                    candidateArtist = artist,
                    candidateDurationSec = durSec,
                    targetTitle = targetTitle,
                    targetArtist = targetArtist,
                    targetDurationSec = targetDurationSec
                )
                candidates.add(AudiusCandidate(id = id, score = score))
            }

            for (cand in candidates.sortedByDescending { it.score }.take(3)) {
                val streamUrl = "https://discoveryprovider.audius.co/v1/tracks/${cand.id}/stream"
                if (verifyStreamReachable(streamUrl)) {
                    return AudioStreamInfo(
                        url = streamUrl,
                        mimeType = "audio/mpeg",
                        bitrateBps = 192_000,
                        isHls = false,
                        userAgent = DESKTOP_UA,
                        headers = mapOf("User-Agent" to DESKTOP_UA)
                    )
                }
            }
        }
        return null
    }

    private suspend fun getSoundCloudClientId(forceRefresh: Boolean): String? = clientIdMutex.withLock {
        val now = System.currentTimeMillis()
        val current = cachedSoundCloudClientId
        if (!forceRefresh && !current.isNullOrBlank() && (now - cachedClientIdAtMs) < CLIENT_ID_TTL_MS) {
            return@withLock current
        }

        val fetched = runCatching {
            val homeHtml = executeGet("https://soundcloud.com/") ?: return@runCatching null
            val scriptUrls = Regex("""https://a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
                .findAll(homeHtml)
                .map { it.value }
                .toList()
                .distinct()
            for (scriptUrl in scriptUrls.takeLast(8).asReversed()) {
                val js = executeGet(scriptUrl) ?: continue
                val match = Regex("""client_id\s*:\s*["']([a-zA-Z0-9]{32})["']""").find(js)
                if (match != null) {
                    return@runCatching match.groupValues[1]
                }
            }
            null
        }.getOrNull()

        if (!fetched.isNullOrBlank()) {
            cachedSoundCloudClientId = fetched
            cachedClientIdAtMs = now
        }
        return@withLock cachedSoundCloudClientId
    }

    private fun scoreCandidate(
        candidateTitle: String,
        candidateArtist: String,
        candidateDurationSec: Long,
        targetTitle: String,
        targetArtist: String,
        targetDurationSec: Long
    ): Int {
        var score = 0
        val candLower = "$candidateTitle $candidateArtist".lowercase()
        val targetLower = "$targetTitle $targetArtist".lowercase()

        val titleTokens = tokenize(targetTitle)
        val artistTokens = tokenize(targetArtist)

        for (tok in titleTokens) {
            if (candLower.contains(tok)) score += 25
        }
        for (tok in artistTokens) {
            if (candLower.contains(tok)) score += 20
        }

        val penalties = listOf(
            "remix", "cover", "sped up", "slowed", "reverb", "nightcore",
            "karaoke", "instrumental", "8d audio", "mashup", "teaser", "snippet", "preview", "bootleg"
        )
        for (kw in penalties) {
            if (candLower.contains(kw) && !targetLower.contains(kw)) {
                score -= 38
            }
        }

        if (targetDurationSec > 0L && candidateDurationSec > 0L) {
            val diff = abs(candidateDurationSec - targetDurationSec)
            score += when {
                diff <= 10L -> 55
                diff <= 25L -> 35
                diff <= 50L -> 10
                diff > 150L -> -40
                else -> -15
            }
        }
        return score
    }

    private fun tokenize(text: String): List<String> {
        return text.lowercase()
            .replace(Regex("[^\\p{L}\\p{Nd}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
    }

    private fun cleanTrackText(raw: String): String {
        return raw
            .replace(Regex("""\((?:official|video|audio|lyric|lyrics|visualizer|hd|4k|en vivo)[^)]*\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\[(?:official|video|audio|lyric|lyrics|visualizer|hd|4k)[^\]]*]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\((?:feat\.|ft\.|con)\s+[^)]+\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun cleanArtistText(raw: String): String {
        return raw
            .replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "")
            .split(",", "•", "&", "feat.", "ft.", " x ")
            .firstOrNull()
            ?.trim()
            .orEmpty()
    }

    private fun buildQuery(artist: String, title: String): String {
        if (artist.isBlank()) return title
        if (title.isBlank()) return artist
        return if (title.lowercase().contains(artist.lowercase())) title else "$artist $title"
    }

    private fun executeGet(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "application/json, text/plain, */*")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else {
                    Log.d(TAG, "GET $url -> HTTP ${resp.code}")
                    null
                }
            }
        }.getOrNull()
    }

    private fun verifyStreamReachable(url: String): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Range", "bytes=0-1")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                resp.isSuccessful || resp.code == 206
            }
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "FallbackAudioResolver"
        private const val CLIENT_ID_TTL_MS = 6 * 60 * 60 * 1000L
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        private val STOP_WORDS = setOf("the", "and", "of", "in", "on", "to", "la", "el", "de", "en", "con", "ft", "feat")
    }
}
