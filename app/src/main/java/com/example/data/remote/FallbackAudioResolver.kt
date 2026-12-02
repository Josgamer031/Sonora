package com.example.data.remote

import android.util.Log
import com.example.data.local.AudioQuality
import com.example.data.model.AudioStreamInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil

class FallbackAudioResolver(private val httpClient: OkHttpClient) {

    private val fastClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val clientIdMutex = Mutex()
    @Volatile
    private var cachedSoundCloudClientId: String? = null
    @Volatile
    private var cachedClientIdAtMs: Long = 0L

    private val audiusMutex = Mutex()
    @Volatile
    private var cachedAudiusHosts: List<String> = emptyList()
    @Volatile
    private var cachedAudiusAtMs: Long = 0L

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
        val asciiTitle = cleanTitle
            .replace(Regex("[:/•|]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val artistVariants = extractArtistVariants(title, artist)
        val primaryArtist = artistVariants.firstOrNull().orEmpty()
        val primaryQuery = buildQuery(primaryArtist, cleanTitle)
        if (primaryQuery.isBlank()) return@withContext null

        val queries = buildList {
            add(primaryQuery)
            if (asciiTitle.isNotBlank() && asciiTitle != cleanTitle) {
                add(buildQuery(primaryArtist, asciiTitle))
            }
            if (primaryArtist.isNotBlank() && cleanTitle.isNotBlank()) {
                add("$cleanTitle $primaryArtist")
                add(cleanTitle)
            }
        }.filter { it.isNotBlank() }.distinct()

        val scStream = resolveViaSoundCloud(
            queries = queries,
            targetTitle = cleanTitle,
            targetArtists = artistVariants,
            targetDurationSec = durationSeconds,
            quality = quality
        )
        if (scStream != null) return@withContext scStream

        val audiusStream = resolveViaAudius(
            queries = queries,
            targetTitle = cleanTitle,
            targetArtists = artistVariants,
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
        queries: List<String>,
        targetTitle: String,
        targetArtists: List<String>,
        targetDurationSec: Long,
        quality: AudioQuality
    ): AudioStreamInfo? {
        val clientId = getSoundCloudClientId(forceRefresh = false) ?: return null

        for (q in queries) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val searchUrl = "https://api-v2.soundcloud.com/search/tracks?q=$encoded&client_id=$clientId&limit=25"
            val body = executeGet(searchUrl)
            if (body == null) {
                val refreshed = getSoundCloudClientId(forceRefresh = true) ?: return null
                val retryBody = executeGet(
                    "https://api-v2.soundcloud.com/search/tracks?q=$encoded&client_id=$refreshed&limit=25"
                ) ?: continue
                pickBestSoundCloudStream(retryBody, refreshed, targetTitle, targetArtists, targetDurationSec, quality)
                    ?.let { return it }
            } else {
                pickBestSoundCloudStream(body, clientId, targetTitle, targetArtists, targetDurationSec, quality)
                    ?.let { return it }
            }
        }
        return null
    }

    private data class TranscodingOption(
        val url: String,
        val protocol: String,
        val mimeType: String,
        val priority: Int
    )

    private data class SoundCloudCandidate(
        val title: String,
        val uploader: String,
        val durationSec: Long,
        val transcodings: List<TranscodingOption>,
        val score: Int,
        val hasProgressive: Boolean
    )

    private fun pickBestSoundCloudStream(
        searchJson: String,
        clientId: String,
        targetTitle: String,
        targetArtists: List<String>,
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

            val transcodingsArr = item.optJSONObject("media")?.optJSONArray("transcodings") ?: continue
            val options = mutableListOf<TranscodingOption>()

            for (t in 0 until transcodingsArr.length()) {
                val tr = transcodingsArr.optJSONObject(t) ?: continue
                if (tr.optBoolean("snipped", false)) continue
                val format = tr.optJSONObject("format") ?: continue
                val proto = format.optString("protocol", "")
                val mime = format.optString("mime_type", "audio/mpeg")
                val tUrl = tr.optString("url", "")
                if (tUrl.isBlank()) continue

                // Skip DRM encrypted streams (cbc-encrypted-hls, ctr-encrypted-hls)
                if (proto != "progressive" && proto != "hls") continue

                val priority = when {
                    proto == "progressive" -> 100
                    mime.contains("mp4", ignoreCase = true) && quality != AudioQuality.SAVER -> 80
                    mime.contains("mpeg", ignoreCase = true) -> 60
                    else -> 40
                }
                options.add(
                    TranscodingOption(
                        url = tUrl,
                        protocol = proto,
                        mimeType = mime.substringBefore(";").ifBlank {
                            if (proto == "progressive") "audio/mpeg" else "application/x-mpegURL"
                        },
                        priority = priority
                    )
                )
            }

            if (options.isEmpty()) continue

            val matchScore = scoreCandidateStrict(
                candidateTitle = scTitle,
                candidateArtist = scUser,
                candidateDurationSec = durSec,
                targetTitle = targetTitle,
                targetArtists = targetArtists,
                targetDurationSec = targetDurationSec
            ) ?: continue

            val sortedOptions = options.sortedByDescending { it.priority }
            val hasProgressive = sortedOptions.any { it.protocol == "progressive" }

            candidates.add(
                SoundCloudCandidate(
                    title = scTitle,
                    uploader = scUser,
                    durationSec = durSec,
                    transcodings = sortedOptions,
                    score = matchScore,
                    hasProgressive = hasProgressive
                )
            )
        }

        val sorted = candidates.sortedWith(
            compareByDescending<SoundCloudCandidate> { it.score }
                .thenByDescending { it.hasProgressive }
        )
        for (cand in sorted.take(8)) {
            for (opt in cand.transcodings) {
                val sep = if ('?' in opt.url) "&" else "?"
                val resolveUrl = "${opt.url}${sep}client_id=$clientId"
                val resolvedJson = executeGet(resolveUrl) ?: continue
                val streamUrl = runCatching { JSONObject(resolvedJson).optString("url", "") }.getOrDefault("")
                if (streamUrl.isBlank()) continue

                val isHls = opt.protocol == "hls"
                val reachable = if (isHls) {
                    verifyHlsStreamReachable(streamUrl)
                } else {
                    verifyDirectStreamReachable(streamUrl)
                }

                if (reachable) {
                    val finalMime = when {
                        !isHls -> opt.mimeType
                        opt.mimeType.contains("mp4", ignoreCase = true) -> "audio/mp4"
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
        }
        return null
    }

    private suspend fun resolveViaAudius(
        queries: List<String>,
        targetTitle: String,
        targetArtists: List<String>,
        targetDurationSec: Long
    ): AudioStreamInfo? {
        val hosts = getAudiusDiscoveryHosts()

        for (q in queries) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            var body: String? = null
            for (host in hosts.take(3)) {
                body = executeGet("$host/v1/tracks/search?query=$encoded&limit=16")
                if (!body.isNullOrBlank()) break
            }
            if (body.isNullOrBlank()) continue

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

                val score = scoreCandidateStrict(
                    candidateTitle = title,
                    candidateArtist = artist,
                    candidateDurationSec = durSec,
                    targetTitle = targetTitle,
                    targetArtists = targetArtists,
                    targetDurationSec = targetDurationSec
                ) ?: continue
                candidates.add(AudiusCandidate(id = id, score = score))
            }

            for (cand in candidates.sortedByDescending { it.score }.take(4)) {
                for (host in hosts.take(3)) {
                    val streamUrl = "$host/v1/tracks/${cand.id}/stream"
                    if (verifyDirectStreamReachable(streamUrl)) {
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
        }
        return null
    }

    private suspend fun getAudiusDiscoveryHosts(): List<String> = audiusMutex.withLock {
        val now = System.currentTimeMillis()
        if (cachedAudiusHosts.isNotEmpty() && (now - cachedAudiusAtMs) < AUDIUS_TTL_MS) {
            return@withLock cachedAudiusHosts
        }
        val fetched = runCatching {
            val json = executeGet("https://api.audius.co") ?: return@runCatching emptyList()
            val arr = JSONObject(json).optJSONArray("data") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val h = arr.optString(i, "").trim().trimEnd('/')
                    if (h.startsWith("https://")) add(h)
                }
            }
        }.getOrDefault(emptyList())

        val combined = (fetched + listOf("https://api.audius.co", "https://discoveryprovider.audius.co")).distinct()
        cachedAudiusHosts = combined
        cachedAudiusAtMs = now
        combined
    }

    private suspend fun getSoundCloudClientId(forceRefresh: Boolean): String? = clientIdMutex.withLock {
        val now = System.currentTimeMillis()
        val current = cachedSoundCloudClientId
        if (!forceRefresh && !current.isNullOrBlank() && (now - cachedClientIdAtMs) < CLIENT_ID_TTL_MS) {
            return@withLock current
        }

        val fetched = runCatching {
            val pages = listOf("https://soundcloud.com/", "https://m.soundcloud.com/")
            for (pageUrl in pages) {
                val homeHtml = executeHtmlGet(pageUrl) ?: continue
                val inlineMatch = Regex("""["']client_id["']\s*:\s*["']([a-zA-Z0-9]{24,40})["']""").find(homeHtml)
                if (inlineMatch != null) {
                    return@runCatching inlineMatch.groupValues[1]
                }
                val scriptUrls = Regex("""https://[^"'\s]*sndcdn\.com/assets/[^"'\s]+\.js""")
                    .findAll(homeHtml)
                    .map { it.value }
                    .toList()
                    .distinct()
                for (scriptUrl in scriptUrls.takeLast(20).asReversed()) {
                    val js = executeGet(scriptUrl) ?: continue
                    val match = Regex("""client_id\s*[:=]\s*["']([a-zA-Z0-9]{24,40})["']""").find(js)
                    if (match != null) {
                        return@runCatching match.groupValues[1]
                    }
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

    /**
     * Strict yet handle-aware candidate verification:
     * - Supports concatenated uploader handles (e.g. "badbunny", "karolg", "jbalvin").
     * - Blocks remixes, covers, slowed/sped-up, karaoke, beats unless requested.
     * - Prevents matching a completely different song with the same generic word.
     */
    private fun scoreCandidateStrict(
        candidateTitle: String,
        candidateArtist: String,
        candidateDurationSec: Long,
        targetTitle: String,
        targetArtists: List<String>,
        targetDurationSec: Long
    ): Int? {
        val normCandTitle = normalizeText(candidateTitle)
        val normCandArtist = normalizeText(candidateArtist)
        val normCandAll = "$normCandTitle $normCandArtist".trim()
        val normTargetTitle = normalizeText(targetTitle)
        val normTargetAll = "$normTargetTitle ${targetArtists.joinToString(" ") { normalizeText(it) }}".trim()

        // Reject covers, remixes, beats, snippets, karaoke, sped-up/slowed unless requested
        for (kw in REJECTED_VARIANT_KEYWORDS) {
            if (containsWholePhrase(normCandAll, kw) && !containsWholePhrase(normTargetAll, kw)) {
                return null
            }
        }

        val titleTokens = tokenize(targetTitle).ifEmpty {
            normTargetTitle.split(" ").filter { it.isNotBlank() }.distinct()
        }
        if (titleTokens.isEmpty()) return null

        val candTitleTokens = tokenize(candidateTitle).toSet()
        val candAllTokens = tokenize("$candidateTitle $candidateArtist").toSet()
        val candTitleCompact = normCandTitle.replace(" ", "")
        val candAllCompact = normCandAll.replace(" ", "")

        val matchedTitleTokens = titleTokens.count { tok ->
            tok in candTitleTokens || (tok.length >= 4 && candTitleCompact.contains(tok))
        }
        val minRequiredTitleTokens = when (titleTokens.size) {
            1 -> 1
            2 -> 2
            else -> ceil(titleTokens.size * 0.60).toInt().coerceAtLeast(2)
        }

        var bestArtistTokenMatches = 0
        var anyCompactArtistMatched = false
        for (artist in targetArtists) {
            val aTokens = tokenize(artist)
            val matches = aTokens.count { tok ->
                tok in candAllTokens || (tok.length >= 4 && candAllCompact.contains(tok))
            }
            if (matches > bestArtistTokenMatches) bestArtistTokenMatches = matches
            val compact = normalizeText(artist).replace(" ", "")
            if (compact.length >= 4 && candAllCompact.contains(compact)) {
                anyCompactArtistMatched = true
            }
        }
        val hasArtistMatch = targetArtists.isEmpty() || bestArtistTokenMatches > 0 || anyCompactArtistMatched

        // Allow 1/2 title tokens ONLY if artist matched cleanly AND the matched title token is distinctive (>= 4 chars)
        val titlePass = if (matchedTitleTokens >= minRequiredTitleTokens) {
            true
        } else {
            titleTokens.size == 2 &&
                matchedTitleTokens == 1 &&
                hasArtistMatch &&
                titleTokens.any { it.length >= 4 && (it in candTitleTokens || candTitleCompact.contains(it)) }
        }
        if (!titlePass) return null

        val durDiff = if (targetDurationSec > 0L && candidateDurationSec > 0L) {
            abs(candidateDurationSec - targetDurationSec)
        } else {
            0L
        }

        // Strict duration guard
        if (targetDurationSec > 0L && candidateDurationSec > 0L) {
            val maxAllowedDiff = if (hasArtistMatch && matchedTitleTokens == titleTokens.size) 60L else 30L
            if (durDiff > maxAllowedDiff) return null
        }

        if (!hasArtistMatch) {
            val strongExactTitleAndDuration =
                matchedTitleTokens == titleTokens.size &&
                    titleTokens.size >= 2 &&
                    targetDurationSec > 0L &&
                    candidateDurationSec > 0L &&
                    durDiff <= 12L
            if (!strongExactTitleAndDuration) return null
        }

        var score = matchedTitleTokens * 35 + bestArtistTokenMatches * 30 + (if (anyCompactArtistMatched) 25 else 0)
        if (matchedTitleTokens == titleTokens.size) score += 25
        if (normTargetTitle.isNotBlank() && normCandTitle.contains(normTargetTitle)) score += 20

        if (targetDurationSec > 0L && candidateDurationSec > 0L) {
            score += when {
                durDiff <= 6L -> 50
                durDiff <= 18L -> 35
                durDiff <= 35L -> 15
                else -> -15
            }
        }

        return if (score >= 55) score else null
    }

    private fun normalizeText(raw: String): String {
        val decomposed = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun containsWholePhrase(normalizedHaystack: String, phrase: String): Boolean {
        return Regex("""(?:^|\s)${Regex.escape(phrase)}(?:$|\s)""").containsMatchIn(normalizedHaystack)
    }

    private fun tokenize(text: String): List<String> {
        return normalizeText(text)
            .split(" ")
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
    }

    private fun cleanTrackText(raw: String): String {
        return raw
            .replace(
                Regex(
                    """\((?:official|oficial|video|videoclip|audio|lyric|lyrics|letra|visualizer|hd|4k|en vivo|en directo|explicit|album version|version acustica|versión acústica|acoustic|remaster(?:ed)?[^)]*)\)""",
                    RegexOption.IGNORE_CASE
                ),
                ""
            )
            .replace(
                Regex(
                    """\[(?:official|oficial|video|videoclip|audio|lyric|lyrics|letra|visualizer|hd|4k|en vivo|explicit)[^\]]*]""",
                    RegexOption.IGNORE_CASE
                ),
                ""
            )
            .replace(Regex("""\((?:official|oficial|video|audio|lyric|letra)\s+[^)]*\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\((?:from|de)\s+[^)]+\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\[(?:from|de)\s+[^\]]+]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\((?:feat\.|ft\.|con|with)\s+[^)]+\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun extractArtistVariants(rawTitle: String, rawArtist: String): List<String> {
        val list = mutableListOf<String>()
        val trimmedArtist = rawArtist.trim()
        if (trimmedArtist.isNotBlank() &&
            !trimmedArtist.equals("Artista", ignoreCase = true) &&
            !trimmedArtist.equals("Radio Sonora", ignoreCase = true)
        ) {
            val noTopic = trimmedArtist.replace(Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE), "").trim()
            if (noTopic.isNotBlank()) list.add(noTopic)
            noTopic.split(",", "•", "&", "feat.", "ft.", " x ", " y ")
                .map { it.trim() }
                .filter { it.length >= 2 }
                .forEach { list.add(it) }
        }
        val featMatch = Regex("""\((?:feat\.|ft\.|con|with)\s+([^)]+)\)""", RegexOption.IGNORE_CASE).find(rawTitle)
        featMatch?.groupValues?.getOrNull(1)
            ?.split(",", "&", " y ")
            ?.map { it.trim() }
            ?.filter { it.length >= 2 }
            ?.forEach { list.add(it) }
        return list.distinctBy { normalizeText(it) }.filter { normalizeText(it).isNotBlank() }
    }

    private fun buildQuery(artist: String, title: String): String {
        if (artist.isBlank()) return title
        if (title.isBlank()) return artist
        return if (normalizeText(title).contains(normalizeText(artist))) title else "$artist $title"
    }

    private fun executeHtmlGet(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
                .build()
            fastClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else {
                    Log.d(TAG, "HTML GET $url -> HTTP ${resp.code}")
                    null
                }
            }
        }.getOrNull()
    }

    private fun executeGet(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "application/json, text/plain, */*")
                .build()
            fastClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else {
                    Log.d(TAG, "GET $url -> HTTP ${resp.code}")
                    null
                }
            }
        }.getOrNull()
    }

    private fun verifyDirectStreamReachable(url: String): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Range", "bytes=0-16383")
                .build()
            fastClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@runCatching false
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.contains("text/html", ignoreCase = true) ||
                    contentType.contains("text/plain", ignoreCase = true)
                ) {
                    return@runCatching false
                }
                val stream = resp.body?.byteStream() ?: return@runCatching false
                val buf = ByteArray(256)
                var totalRead = 0
                while (totalRead < 64) {
                    val read = stream.read(buf, totalRead, buf.size - totalRead)
                    if (read <= 0) break
                    totalRead += read
                }
                if (totalRead < 64) return@runCatching false
                val head = String(buf, 0, minOf(totalRead, 32), Charsets.UTF_8).trimStart().lowercase()
                !head.startsWith("<!doc") && !head.startsWith("<html")
            }
        }.getOrDefault(false)
    }

    private fun verifyHlsStreamReachable(playlistUrl: String, depth: Int = 0): Boolean {
        val text = executeGet(playlistUrl) ?: return false
        if (!text.contains("#EXTM3U")) return false
        if (text.contains("#EXT-X-KEY") && !text.contains("METHOD=NONE", ignoreCase = true)) {
            return false
        }
        val base = playlistUrl.toHttpUrlOrNull() ?: return false
        val firstUri = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            ?.let { base.resolve(it)?.toString() }
            ?: return false
        if (text.contains("#EXT-X-STREAM-INF") && depth < 1) {
            return verifyHlsStreamReachable(firstUri, depth + 1)
        }
        return verifyDirectStreamReachable(firstUri)
    }

    companion object {
        private const val TAG = "FallbackAudioResolver"
        private const val CLIENT_ID_TTL_MS = 6 * 60 * 60 * 1000L
        private const val AUDIUS_TTL_MS = 30 * 60 * 1000L
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        private val STOP_WORDS = setOf(
            "the", "and", "of", "in", "on", "to", "la", "el", "de", "en", "con", "ft", "feat", "los", "las", "del", "una", "un"
        )
        private val REJECTED_VARIANT_KEYWORDS = listOf(
            "remix", "cover", "sped up", "speed up", "slowed", "reverb", "nightcore",
            "karaoke", "instrumental", "type beat", "8d", "mashup", "teaser",
            "snippet", "preview", "bootleg", "tributo", "tribute", "parodia",
            "parody", "acapella", "a capella", "bass boosted", "reaction", "reaccion"
        )
    }
}
