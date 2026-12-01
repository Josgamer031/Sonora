package com.example.data.remote

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.local.AudioQuality
import com.example.data.local.SettingsDataStore
import com.example.data.model.AudioStreamInfo
import com.example.data.model.ExploreSection
import com.example.data.model.LyricsResult
import com.example.data.model.MoodGenre
import com.example.data.model.StreamExtractionResult
import com.example.data.model.SyncedLyricLine
import com.example.data.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class YouTubeMusicExtractor(
    private val context: Context? = null,
    private val settingsDataStore: SettingsDataStore? = null,
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val proxyClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val streamHeadersMap = ConcurrentHashMap<String, Map<String, String>>()
    @Volatile
    private var latestStreamHeaders: Map<String, String> = mapOf("User-Agent" to DESKTOP_USER_AGENT)

    val streamHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .addInterceptor { chain ->
                val original = chain.request()
                val urlStr = original.url.toString()
                val matched = streamHeadersMap[urlStr]
                    ?: streamHeadersMap.entries.firstOrNull { (k, _) ->
                        val v = Uri.parse(k).getQueryParameter("id")
                        v != null && urlStr.contains(v)
                    }?.value
                    ?: latestStreamHeaders
                val builder = original.newBuilder()
                matched.forEach { (k, v) ->
                    if (v.isNotBlank()) builder.header(k, v)
                }
                chain.proceed(builder.build())
            }
            .build()
    }

    private val metadataFetcher by lazy { YouTubeMetadataFetcher(httpClient) }
    private val poTokenManager by lazy {
        context?.let { YouTubePoTokenManager(it.applicationContext, httpClient) }
    }
    private val cipherDeobfuscator by lazy {
        context?.let { YouTubeCipherDeobfuscator(it.applicationContext, httpClient) }
    }
    private val fallbackResolver by lazy { FallbackAudioResolver(httpClient) }

    private val pipedInstances = listOf(
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://api.piped.private.coffee"
    )

    private val invidiousInstances = listOf(
        "https://yewtu.be",
        "https://inv.nadeko.net"
    )

    val moodGenres: List<MoodGenre> = listOf(
        MoodGenre("trending", "Tendencias", "top hits music 2025 2026 official audio", 0xFF1ED760),
        MoodGenre("latin", "Latino & Urbano", "reggaeton pop latino hits audio", 0xFFFF4D6A),
        MoodGenre("electronic", "Electrónica", "electronic dance synthwave mix audio", 0xFF00E5FF),
        MoodGenre("lofi", "Lo-Fi & Focus", "lofi chill beats study music", 0xFF7C4DFF),
        MoodGenre("rock", "Rock & Indie", "rock alternativo indie hits audio", 0xFFFF9100),
        MoodGenre("workout", "Entreno", "workout gym phonk energy music", 0xFF00E676),
        MoodGenre("acoustic", "Acústico", "acoustic sessions chill guitar", 0xFFFFB74D),
        MoodGenre("hiphop", "Hip-Hop & Rap", "hip hop rap hits official audio", 0xFFEC407A)
    )

    suspend fun searchSongs(query: String): List<Track> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext emptyList()

        val ytMusicSongs = searchInnerTubeYtm(trimmed, songsOnly = true)
        if (ytMusicSongs.isNotEmpty()) return@withContext ytMusicSongs

        val ytMusicGeneral = searchInnerTubeYtm(trimmed, songsOnly = false)
        if (ytMusicGeneral.isNotEmpty()) return@withContext ytMusicGeneral

        for (base in pipedInstances) {
            val piped = searchPiped(base, trimmed)
            if (piped.isNotEmpty()) return@withContext piped
        }

        for (base in invidiousInstances) {
            val inv = searchInvidious(base, trimmed)
            if (inv.isNotEmpty()) return@withContext inv
        }

        emptyList()
    }

    suspend fun fetchHomeSections(): List<ExploreSection> = withContext(Dispatchers.IO) {
        coroutineScope {
            val trendingDeferred = async { fetchTrendingFromPipedOrSearch() }
            val latinDeferred = async { searchSongs("latin pop reggaeton hits official audio").take(10) }
            val electronicDeferred = async { searchSongs("electronic house synthwave hits").take(10) }
            val chillDeferred = async { searchSongs("lofi chill beats relaxing music").take(10) }

            buildList {
                val trending = trendingDeferred.await()
                if (trending.isNotEmpty()) {
                    add(
                        ExploreSection(
                            id = "trending",
                            title = "Tendencias Sin Anuncios",
                            subtitle = "Lo más escuchado ahora en YouTube Music",
                            tracks = trending
                        )
                    )
                }
                val latin = latinDeferred.await()
                if (latin.isNotEmpty()) {
                    add(
                        ExploreSection(
                            id = "latin",
                            title = "Éxitos Latinos y Urbanos",
                            subtitle = "Pop, reggaetón y ritmos del momento",
                            tracks = latin
                        )
                    )
                }
                val electronic = electronicDeferred.await()
                if (electronic.isNotEmpty()) {
                    add(
                        ExploreSection(
                            id = "electronic",
                            title = "Electrónica & Synth",
                            subtitle = "Sonidos inmersivos ideales para el ecualizador",
                            tracks = electronic
                        )
                    )
                }
                val chill = chillDeferred.await()
                if (chill.isNotEmpty()) {
                    add(
                        ExploreSection(
                            id = "chill",
                            title = "Lo-Fi & Concentración",
                            subtitle = "Sesiones continuas sin interrupciones",
                            tracks = chill
                        )
                    )
                }
            }
        }
    }

    suspend fun fetchRelatedTracks(videoId: String, artistHint: String, titleHint: String): List<Track> =
        withContext(Dispatchers.IO) {
            val ytmNext = fetchInnerTubeNext(videoId)
            if (ytmNext.isNotEmpty()) return@withContext ytmNext

            for (base in pipedInstances) {
                val related = fetchPipedRelated(base, videoId)
                if (related.isNotEmpty()) return@withContext related
            }

            val query = artistHint.ifBlank { titleHint }
            if (query.isNotBlank()) {
                return@withContext searchSongs(query).filter { it.videoId != videoId }.take(12)
            }
            emptyList()
        }

    suspend fun extractAudioStream(
        videoId: String,
        quality: AudioQuality = AudioQuality.HIGH,
        trackTitle: String = "",
        trackArtist: String = "",
        trackDurationSeconds: Long = 0L
    ): AudioStreamInfo? {
        return (extractAudioStreamDetailed(
            videoId = videoId,
            quality = quality,
            trackTitle = trackTitle,
            trackArtist = trackArtist,
            trackDurationSeconds = trackDurationSeconds
        ) as? StreamExtractionResult.Success)?.stream
    }

    suspend fun extractAudioStreamDetailed(
        videoId: String,
        quality: AudioQuality = AudioQuality.HIGH,
        trackTitle: String = "",
        trackArtist: String = "",
        trackDurationSeconds: Long = 0L
    ): StreamExtractionResult = withContext(Dispatchers.IO) {
        val meta = metadataFetcher.getMetadata("")

        var sawBotCheck = false
        var lastReason = ""

        fun recordFailure(attempt: PlayerAttemptResult.Failure) {
            if (attempt.isBotCheck) sawBotCheck = true
            if (attempt.reason.isNotBlank()) lastReason = attempt.reason
        }

        // Tier 1: Direct cipher-free YouTube clients (no login required)
        val directClients = listOf(
            InnerTubeProfile(
                endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "ANDROID_VR",
                clientVersion = "1.65.10",
                clientId = "28",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                extraFields = mapOf(
                    "androidSdkVersion" to 32,
                    "osName" to "Android",
                    "osVersion" to "12L",
                    "deviceMake" to "Oculus",
                    "deviceModel" to "Quest 3"
                )
            ),
            InnerTubeProfile(
                endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "VISIONOS",
                clientVersion = "1.02",
                clientId = "101",
                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
                extraFields = mapOf(
                    "osName" to "visionOS",
                    "osVersion" to "26.5.23O471",
                    "deviceMake" to "Apple",
                    "deviceModel" to "RealityDevice17,1"
                )
            ),
            InnerTubeProfile(
                endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "IOS",
                clientVersion = "20.11.6",
                clientId = "5",
                userAgent = "com.google.ios.youtube/20.11.6 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                extraFields = mapOf(
                    "deviceMake" to "Apple",
                    "deviceModel" to "iPhone16,2",
                    "osName" to "iPhone",
                    "osVersion" to "18.3.2.22D82"
                )
            )
        )

        for (profile in directClients) {
            val res = tryInnerTubePlayer(
                videoId = videoId,
                quality = quality,
                endpoint = profile.endpoint,
                clientName = profile.clientName,
                clientVersion = profile.clientVersion,
                clientId = profile.clientId,
                userAgent = profile.userAgent,
                visitorData = meta.visitorData,
                sts = null,
                jsUrl = null,
                poTokens = null,
                cookieHeader = "",
                origin = "https://www.youtube.com",
                extraClientFields = profile.extraFields,
                needsCipher = false
            )
            when (res) {
                is PlayerAttemptResult.Success -> return@withContext registerAndReturn(res.stream)
                is PlayerAttemptResult.Failure -> {
                    recordFailure(res)
                    // If IP is flagged as bot by YouTube, break early to resolve via Web/Fallback fast
                    if (res.isBotCheck && profile.clientName == "VISIONOS") break
                }
            }
        }

        // Tier 2: Unauthenticated Web/TV clients with PoToken + JS Cipher deobfuscation
        val poTokens = poTokenManager?.getPoTokens(videoId, meta.visitorData)
        if (poTokens != null || !sawBotCheck) {
            val webProfile = InnerTubeProfile(
                endpoint = "https://music.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "WEB_REMIX",
                clientVersion = meta.clientVersion,
                clientId = "67",
                userAgent = YouTubeMetadataFetcher.WEB_UA
            )
            val webRes = tryInnerTubePlayer(
                videoId = videoId,
                quality = quality,
                endpoint = webProfile.endpoint,
                clientName = webProfile.clientName,
                clientVersion = webProfile.clientVersion,
                clientId = webProfile.clientId,
                userAgent = webProfile.userAgent,
                visitorData = meta.visitorData,
                sts = meta.sts,
                jsUrl = meta.jsUrl,
                poTokens = poTokens,
                cookieHeader = "",
                origin = "https://music.youtube.com",
                needsCipher = true
            )
            when (webRes) {
                is PlayerAttemptResult.Success -> return@withContext registerAndReturn(webRes.stream)
                is PlayerAttemptResult.Failure -> recordFailure(webRes)
            }
        }

        // Tier 3: Zero-login Audio Fallback Resolver (SoundCloud unencrypted full tracks + Audius MP3)
        val fallbackStream = fallbackResolver.resolveAudio(
            videoId = videoId,
            rawTitle = trackTitle,
            rawArtist = trackArtist,
            durationSeconds = trackDurationSeconds,
            quality = quality
        )
        if (fallbackStream != null) {
            return@withContext registerAndReturn(fallbackStream)
        }

        // Tier 4: Public Piped / Invidious relays as last resort
        for (base in pipedInstances) {
            extractFromPiped(base, videoId, quality)?.let { return@withContext registerAndReturn(it) }
        }
        for (base in invidiousInstances) {
            extractFromInvidious(base, videoId, quality)?.let { return@withContext registerAndReturn(it) }
        }

        if (lastReason.isNotBlank() && !sawBotCheck) {
            StreamExtractionResult.Unavailable(lastReason)
        } else {
            StreamExtractionResult.NetworkError("No se encontró un flujo de audio disponible para esta canción ahora.")
        }
    }

    private fun registerAndReturn(stream: AudioStreamInfo): StreamExtractionResult.Success {
        streamHeadersMap[stream.url] = stream.headers
        latestStreamHeaders = stream.headers
        return StreamExtractionResult.Success(stream)
    }

    suspend fun fetchLyrics(title: String, artist: String, durationSeconds: Long): LyricsResult? =
        withContext(Dispatchers.IO) {
            try {
                val cleanTitle = title.replace(Regex("\\(.*?\\)|\\[.*?\\]"), "").trim()
                val cleanArtist = artist.split(",", "•", "&", "feat.", "ft.").firstOrNull()?.trim().orEmpty()
                val encodedTrack = URLEncoder.encode(cleanTitle, "UTF-8")
                val encodedArtist = URLEncoder.encode(cleanArtist, "UTF-8")
                val durationParam = if (durationSeconds > 0) "&duration=$durationSeconds" else ""
                val url = "https://lrclib.net/api/get?artist_name=$encodedArtist&track_name=$encodedTrack$durationParam"

                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "SonoraAudioApp/1.0")
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        if (body.isNotBlank()) {
                            return@withContext parseLrclibJson(JSONObject(body))
                        }
                    }
                }

                val searchQuery = URLEncoder.encode("$cleanArtist $cleanTitle", "UTF-8")
                val searchReq = Request.Builder()
                    .url("https://lrclib.net/api/search?q=$searchQuery")
                    .header("User-Agent", "SonoraAudioApp/1.0")
                    .build()

                httpClient.newCall(searchReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string() ?: "[]")
                        if (arr.length() > 0) {
                            return@withContext parseLrclibJson(arr.getJSONObject(0))
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Lyrics lookup failed: ${e.message}")
            }
            null
        }

    private fun parseLrclibJson(json: JSONObject): LyricsResult? {
        val syncedRaw = json.optString("syncedLyrics", "").takeIf { it != "null" && it.isNotBlank() }
        val plainRaw = json.optString("plainLyrics", "").takeIf { it != "null" && it.isNotBlank() }
        if (syncedRaw == null && plainRaw == null) return null

        val syncedLines = if (syncedRaw != null) parseLrcLines(syncedRaw) else emptyList()
        return LyricsResult(plainLyrics = plainRaw, syncedLines = syncedLines)
    }

    private fun parseLrcLines(lrc: String): List<SyncedLyricLine> {
        val regex = Regex("""\[(\d{2}):(\d{2})\.(\d{2,3})](.*)""")
        return lrc.lines().mapNotNull { line ->
            val match = regex.matchEntire(line.trim()) ?: return@mapNotNull null
            val mins = match.groupValues[1].toLongOrNull() ?: 0L
            val secs = match.groupValues[2].toLongOrNull() ?: 0L
            val fracStr = match.groupValues[3]
            val millis = if (fracStr.length == 2) (fracStr.toLongOrNull() ?: 0L) * 10 else (fracStr.toLongOrNull() ?: 0L)
            val text = match.groupValues[4].trim()
            if (text.isBlank()) null else SyncedLyricLine((mins * 60 + secs) * 1000 + millis, text)
        }
    }

    private fun searchInnerTubeYtm(query: String, songsOnly: Boolean): List<Track> {
        return try {
            val clientObj = JSONObject().apply {
                put("clientName", "WEB_REMIX")
                put("clientVersion", "1.20241120.01.00")
                put("hl", "es")
                put("gl", "ES")
            }
            val payload = JSONObject().apply {
                put("context", JSONObject().put("client", clientObj))
                put("query", query)
                if (songsOnly) {
                    put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV")
                }
            }

            val req = Request.Builder()
                .url("https://music.youtube.com/youtubei/v1/search?prettyPrint=false")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Origin", "https://music.youtube.com")
                .header("Referer", "https://music.youtube.com/")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val root = JSONObject(resp.body?.string() ?: return emptyList())
                parseYtmSearchResults(root)
            }
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube search failed: ${e.message}")
            emptyList()
        }
    }

    private fun parseYtmSearchResults(root: JSONObject): List<Track> {
        val tracks = mutableListOf<Track>()
        val tabs = root.optJSONObject("contents")
            ?.optJSONObject("tabbedSearchResultsRenderer")
            ?.optJSONArray("tabs") ?: return emptyList()

        for (t in 0 until tabs.length()) {
            val sections = tabs.optJSONObject(t)
                ?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: continue

            for (s in 0 until sections.length()) {
                val shelf = sections.optJSONObject(s)?.optJSONObject("musicShelfRenderer") ?: continue
                val items = shelf.optJSONArray("contents") ?: continue
                for (i in 0 until items.length()) {
                    val renderer = items.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                    parseMusicResponsiveListItem(renderer)?.let { tracks.add(it) }
                }
            }
        }
        return tracks.distinctBy { it.videoId }
    }

    private fun parseMusicResponsiveListItem(renderer: JSONObject): Track? {
        val videoId = renderer.optJSONObject("playlistItemData")?.optString("videoId").orEmpty()
            .ifBlank {
                renderer.optJSONObject("overlay")
                    ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("musicPlayButtonRenderer")
                    ?.optJSONObject("playNavigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId").orEmpty()
            }
        if (videoId.isBlank()) return null

        val flexColumns = renderer.optJSONArray("flexColumns") ?: return null
        val title = flexColumns.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")
            ?.optJSONObject(0)
            ?.optString("text")
            .orEmpty()
        if (title.isBlank()) return null

        val subtitleRuns = flexColumns.optJSONObject(1)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")

        var durationSec = 0L
        val artistParts = mutableListOf<String>()
        if (subtitleRuns != null) {
            for (r in 0 until subtitleRuns.length()) {
                val text = subtitleRuns.optJSONObject(r)?.optString("text")?.trim().orEmpty()
                if (text.isBlank() || text == "•" || text == "·") continue
                val parsedDur = parseDurationString(text)
                if (parsedDur != null) {
                    durationSec = parsedDur
                } else if (!text.equals("Canción", ignoreCase = true) &&
                    !text.equals("Song", ignoreCase = true) &&
                    !text.equals("Video", ignoreCase = true) &&
                    !text.contains("reproducciones", ignoreCase = true) &&
                    !text.contains("views", ignoreCase = true)
                ) {
                    artistParts.add(text)
                }
            }
        }

        val thumbs = renderer.optJSONObject("thumbnail")
            ?.optJSONObject("musicThumbnailRenderer")
            ?.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
        val thumbUrl = if (thumbs != null && thumbs.length() > 0) {
            thumbs.optJSONObject(thumbs.length() - 1)?.optString("url").orEmpty()
        } else {
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        }

        return Track(
            videoId = videoId,
            title = title,
            artist = artistParts.firstOrNull() ?: "Artista en YouTube",
            thumbnailUrl = upgradeThumbResolution(thumbUrl, videoId),
            durationSeconds = durationSec,
            sourceLabel = "YouTube Music · Sin anuncios"
        )
    }

    private fun fetchInnerTubeNext(videoId: String): List<Track> {
        return try {
            val clientObj = JSONObject().apply {
                put("clientName", "WEB_REMIX")
                put("clientVersion", "1.20241120.01.00")
                put("hl", "es")
                put("gl", "ES")
            }
            val payload = JSONObject().apply {
                put("context", JSONObject().put("client", clientObj))
                put("videoId", videoId)
                put("playlistId", "RDAMVM$videoId")
                put("isAudioOnly", true)
            }
            val req = Request.Builder()
                .url("https://music.youtube.com/youtubei/v1/next?prettyPrint=false")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Origin", "https://music.youtube.com")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val root = JSONObject(resp.body?.string() ?: return emptyList())
                val contents = root.optJSONObject("contents")
                    ?.optJSONObject("singleColumnMusicWatchNextResultsRenderer")
                    ?.optJSONObject("tabbedRenderer")
                    ?.optJSONObject("watchNextTabbedResultsRenderer")
                    ?.optJSONArray("tabs")
                    ?.optJSONObject(0)
                    ?.optJSONObject("tabRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("musicQueueRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("playlistPanelRenderer")
                    ?.optJSONArray("contents") ?: return emptyList()

                val list = mutableListOf<Track>()
                for (i in 0 until contents.length()) {
                    val item = contents.optJSONObject(i)?.optJSONObject("playlistPanelVideoRenderer") ?: continue
                    val id = item.optString("videoId", "")
                    if (id.isBlank() || id == videoId) continue
                    val title = item.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty()
                    val artist = item.optJSONObject("longBylineText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty()
                    val lengthText = item.optJSONObject("lengthText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty()
                    val thumbs = item.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                    val thumb = if (thumbs != null && thumbs.length() > 0) thumbs.optJSONObject(thumbs.length() - 1)?.optString("url").orEmpty() else ""
                    if (title.isNotBlank()) {
                        list.add(
                            Track(
                                videoId = id,
                                title = title,
                                artist = artist.ifBlank { "Radio Sonora" },
                                thumbnailUrl = upgradeThumbResolution(thumb, id),
                                durationSeconds = parseDurationString(lengthText) ?: 0L,
                                sourceLabel = "Radio YouTube Music"
                            )
                        )
                    }
                }
                list
            }
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube next failed: ${e.message}")
            emptyList()
        }
    }

    private suspend fun tryInnerTubePlayer(
        videoId: String,
        quality: AudioQuality,
        endpoint: String,
        clientName: String,
        clientVersion: String,
        clientId: String,
        userAgent: String,
        visitorData: String,
        sts: Int?,
        jsUrl: String?,
        poTokens: PoTokenPair?,
        cookieHeader: String,
        origin: String,
        extraClientFields: Map<String, Any> = emptyMap(),
        needsCipher: Boolean
    ): PlayerAttemptResult {
        return try {
            val clientObj = JSONObject().apply {
                put("clientName", clientName)
                put("clientVersion", clientVersion)
                put("hl", "es")
                put("gl", "ES")
                if (visitorData.isNotBlank()) put("visitorData", visitorData)
                extraClientFields.forEach { (k, v) -> put(k, v) }
            }
            val payload = JSONObject().apply {
                put("context", JSONObject().put("client", clientObj))
                put("videoId", videoId)
                put("cpn", generateCpn())
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                if (sts != null && sts > 0) {
                    put(
                        "playbackContext",
                        JSONObject().put(
                            "contentPlaybackContext",
                            JSONObject().put("signatureTimestamp", sts)
                        )
                    )
                }
                if (poTokens != null && poTokens.playerRequestPoToken.isNotBlank()) {
                    put(
                        "serviceIntegrityDimensions",
                        JSONObject().put("poToken", poTokens.playerRequestPoToken)
                    )
                }
            }

            val reqBuilder = Request.Builder()
                .url(endpoint)
                .header("User-Agent", userAgent)
                .header("Content-Type", "application/json")
                .header("X-YouTube-Client-Name", clientId)
                .header("X-YouTube-Client-Version", clientVersion)
                .header("X-Goog-Api-Format-Version", "1")
                .header("Origin", origin)
                .header("X-Origin", origin)
                .header("Referer", "$origin/")
            if (visitorData.isNotBlank()) {
                reqBuilder.header("X-Goog-Visitor-Id", visitorData)
            }
            if (cookieHeader.isNotBlank()) {
                reqBuilder.header("Cookie", cookieHeader)
                reqBuilder.header("X-Goog-AuthUser", "0")
                YouTubeSessionHelper.buildSapisidHashAuth(cookieHeader, origin)?.let { auth ->
                    reqBuilder.header("Authorization", auth)
                }
            }

            val root = httpClient.newCall(reqBuilder.post(payload.toString().toRequestBody(jsonMediaType)).build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return PlayerAttemptResult.Failure(isBotCheck = false, reason = "HTTP ${resp.code}")
                }
                JSONObject(resp.body?.string() ?: return PlayerAttemptResult.Failure(false, ""))
            }

            val playability = root.optJSONObject("playabilityStatus")
            val status = playability?.optString("status").orEmpty()
            val reason = playability?.optString("reason").orEmpty()
            if (status != "OK") {
                Log.d(TAG, "InnerTube $clientName status=$status reason=$reason")
                val isBot = status == "LOGIN_REQUIRED" ||
                    reason.contains("bot", ignoreCase = true) ||
                    reason.contains("inicia sesión", ignoreCase = true) ||
                    reason.contains("sign in", ignoreCase = true)
                return PlayerAttemptResult.Failure(isBotCheck = isBot, reason = reason)
            }

            val streamingData = root.optJSONObject("streamingData")
                ?: return PlayerAttemptResult.Failure(false, "Sin flujo de audio")
            val adaptive = streamingData.optJSONArray("adaptiveFormats")

            val rawCandidates = mutableListOf<RawFormatCandidate>()
            if (adaptive != null) {
                for (i in 0 until adaptive.length()) {
                    val fmt = adaptive.optJSONObject(i) ?: continue
                    val mime = fmt.optString("mimeType", "")
                    if (!mime.startsWith("audio/")) continue
                    val directUrl = fmt.optString("url", "")
                    val sigCipher = fmt.optString("signatureCipher", "").ifBlank { fmt.optString("cipher", "") }
                    if (directUrl.isBlank() && sigCipher.isBlank()) continue
                    rawCandidates.add(
                        RawFormatCandidate(
                            rawUrl = directUrl.ifBlank { null },
                            signatureCipher = sigCipher.ifBlank { null },
                            mimeType = mime.substringBefore(";"),
                            bitrateBps = fmt.optInt("bitrate", 128000)
                        )
                    )
                }
            }

            val streamHeaders = buildMap {
                put("User-Agent", userAgent)
                if (needsCipher) {
                    put("Origin", origin)
                    put("Referer", "$origin/")
                }
            }

            if (rawCandidates.isNotEmpty()) {
                val chosen = selectBestCandidate(rawCandidates, quality)
                var resolvedUrl = if (needsCipher) {
                    cipherDeobfuscator?.resolveStreamUrl(chosen.rawUrl, chosen.signatureCipher, jsUrl)
                } else {
                    chosen.rawUrl
                }
                if (!resolvedUrl.isNullOrBlank()) {
                    if (needsCipher && poTokens != null && poTokens.streamingDataPoToken.isNotBlank() && !resolvedUrl.contains("pot=")) {
                        val sep = if ('?' in resolvedUrl) "&" else "?"
                        resolvedUrl = "$resolvedUrl${sep}pot=${URLEncoder.encode(poTokens.streamingDataPoToken, "UTF-8")}"
                    }
                    if (verifyStreamPlayable(resolvedUrl, streamHeaders)) {
                        return PlayerAttemptResult.Success(
                            AudioStreamInfo(
                                url = resolvedUrl,
                                mimeType = chosen.mimeType,
                                bitrateBps = chosen.bitrateBps,
                                isHls = false,
                                userAgent = userAgent,
                                headers = streamHeaders
                            )
                        )
                    }
                }
            }

            val hlsUrl = streamingData.optString("hlsManifestUrl", "")
            if (hlsUrl.isNotBlank()) {
                return PlayerAttemptResult.Success(
                    AudioStreamInfo(
                        url = hlsUrl,
                        mimeType = "application/x-mpegURL",
                        bitrateBps = 128000,
                        isHls = true,
                        userAgent = userAgent,
                        headers = streamHeaders
                    )
                )
            }

            PlayerAttemptResult.Failure(false, "Sin formatos de audio compatibles")
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube player ($clientName) failed: ${e.message}")
            PlayerAttemptResult.Failure(false, "")
        }
    }

    private fun verifyStreamPlayable(url: String, headers: Map<String, String>): Boolean {
        return runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-1")
            headers.forEach { (k, v) -> builder.header(k, v) }
            httpClient.newCall(builder.build()).execute().use { resp ->
                resp.isSuccessful || resp.code == 206
            }
        }.getOrDefault(false)
    }

    private fun fetchTrendingFromPipedOrSearch(): List<Track> {
        for (base in pipedInstances) {
            try {
                val req = Request.Builder()
                    .url("$base/trending?region=ES")
                    .header("User-Agent", DESKTOP_USER_AGENT)
                    .build()
                proxyClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string() ?: "[]")
                        val tracks = parsePipedStreamArray(arr).take(12)
                        if (tracks.isNotEmpty()) return tracks
                    }
                }
            } catch (_: Exception) {
            }
        }
        return searchInnerTubeYtm("top hits music 2025 official audio", songsOnly = true).take(12)
    }

    private fun searchPiped(baseUrl: String, query: String): List<Track> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val req = Request.Builder()
                .url("$baseUrl/search?q=$encoded&filter=music_songs")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val root = JSONObject(resp.body?.string() ?: return emptyList())
                val items = root.optJSONArray("items") ?: return emptyList()
                parsePipedStreamArray(items)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchPipedRelated(baseUrl: String, videoId: String): List<Track> {
        return try {
            val req = Request.Builder()
                .url("$baseUrl/streams/$videoId")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val root = JSONObject(resp.body?.string() ?: return emptyList())
                val related = root.optJSONArray("relatedStreams") ?: return emptyList()
                parsePipedStreamArray(related).take(12)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractFromPiped(baseUrl: String, videoId: String, quality: AudioQuality): AudioStreamInfo? {
        return try {
            val req = Request.Builder()
                .url("$baseUrl/streams/$videoId")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JSONObject(resp.body?.string() ?: return null)
                val audioStreams = root.optJSONArray("audioStreams")
                val candidates = mutableListOf<AudioStreamInfo>()
                if (audioStreams != null) {
                    for (i in 0 until audioStreams.length()) {
                        val s = audioStreams.optJSONObject(i) ?: continue
                        val url = s.optString("url", "")
                        val mime = s.optString("mimeType", "audio/mp4")
                        val bitrate = s.optInt("bitrate", 128000)
                        if (url.isNotBlank()) {
                            candidates.add(AudioStreamInfo(url, mime.substringBefore(";"), bitrate))
                        }
                    }
                }
                if (candidates.isNotEmpty()) return selectBestStream(candidates, quality)
                val hls = root.optString("hls", "")
                if (hls.isNotBlank()) return AudioStreamInfo(hls, "application/x-mpegURL", 128000, isHls = true)
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun searchInvidious(baseUrl: String, query: String): List<Track> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val req = Request.Builder()
                .url("$baseUrl/api/v1/search?q=$encoded&type=video")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONArray(resp.body?.string() ?: "[]")
                val list = mutableListOf<Track>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val videoId = obj.optString("videoId", "")
                    val title = obj.optString("title", "")
                    if (videoId.isBlank() || title.isBlank()) continue
                    val artist = obj.optString("author", "YouTube Audio")
                    val duration = obj.optLong("lengthSeconds", 0L)
                    list.add(
                        Track(
                            videoId = videoId,
                            title = title,
                            artist = artist,
                            thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                            durationSeconds = duration,
                            sourceLabel = "YouTube Audio · Sin anuncios"
                        )
                    )
                }
                list
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractFromInvidious(baseUrl: String, videoId: String, quality: AudioQuality): AudioStreamInfo? {
        return try {
            val req = Request.Builder()
                .url("$baseUrl/api/v1/videos/$videoId?local=true")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JSONObject(resp.body?.string() ?: return null)
                val adaptive = root.optJSONArray("adaptiveFormats") ?: return null
                val candidates = mutableListOf<AudioStreamInfo>()
                for (i in 0 until adaptive.length()) {
                    val obj = adaptive.optJSONObject(i) ?: continue
                    val type = obj.optString("type", "")
                    val rawUrl = obj.optString("url", "")
                    if (type.startsWith("audio/") && rawUrl.isNotBlank()) {
                        val fullUrl = if (rawUrl.startsWith("/")) "$baseUrl$rawUrl" else rawUrl
                        val bitrate = obj.optString("bitrate", "128000").toIntOrNull() ?: 128000
                        candidates.add(AudioStreamInfo(fullUrl, type.substringBefore(";"), bitrate))
                    }
                }
                if (candidates.isNotEmpty()) selectBestStream(candidates, quality) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parsePipedStreamArray(arr: JSONArray): List<Track> {
        val tracks = mutableListOf<Track>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val rawUrl = item.optString("url", "")
            val videoId = rawUrl.substringAfter("v=", "").substringBefore("&").ifBlank {
                rawUrl.substringAfterLast("/").substringBefore("?")
            }
            val title = item.optString("title", "")
            if (videoId.isBlank() || title.isBlank()) continue
            val uploader = item.optString("uploaderName", "YouTube Music")
            val duration = item.optLong("duration", 0L)
            val thumb = item.optString("thumbnail", "")
            tracks.add(
                Track(
                    videoId = videoId,
                    title = title,
                    artist = uploader,
                    thumbnailUrl = upgradeThumbResolution(thumb, videoId),
                    durationSeconds = duration,
                    sourceLabel = "YouTube Audio · Sin anuncios"
                )
            )
        }
        return tracks.distinctBy { it.videoId }
    }

    private fun selectBestCandidate(candidates: List<RawFormatCandidate>, quality: AudioQuality): RawFormatCandidate {
        val targetMaxBps = quality.maxBitrateKbps * 1000
        return candidates.sortedWith(
            compareByDescending<RawFormatCandidate> { it.bitrateBps <= targetMaxBps }
                .thenByDescending { it.mimeType.contains("mp4") }
                .thenByDescending { if (it.bitrateBps <= targetMaxBps) it.bitrateBps else -it.bitrateBps }
        ).first()
    }

    private fun selectBestStream(candidates: List<AudioStreamInfo>, quality: AudioQuality): AudioStreamInfo {
        val targetMaxBps = quality.maxBitrateKbps * 1000
        return candidates.sortedWith(
            compareByDescending<AudioStreamInfo> { it.bitrateBps <= targetMaxBps }
                .thenByDescending { it.mimeType.contains("mp4") }
                .thenByDescending { if (it.bitrateBps <= targetMaxBps) it.bitrateBps else -it.bitrateBps }
        ).first()
    }

    private fun parseDurationString(raw: String): Long? {
        val match = Regex("^(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$").matchEntire(raw.trim()) ?: return null
        val p1 = match.groupValues[1].toLongOrNull() ?: return null
        val p2 = match.groupValues[2].toLongOrNull() ?: return null
        val p3 = match.groupValues[3].toLongOrNull()
        return if (p3 != null) (p1 * 3600 + p2 * 60 + p3) else (p1 * 60 + p2)
    }

    private fun upgradeThumbResolution(url: String, videoId: String): String {
        if (url.isBlank()) return "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return url
            .replace("w60-h60", "w544-h544")
            .replace("w120-h120", "w544-h544")
            .replace("w226-h226", "w544-h544")
    }

    private fun generateCpn(): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
        return buildString(16) {
            repeat(16) { append(chars[Random.nextInt(chars.length)]) }
        }
    }

    private data class InnerTubeProfile(
        val endpoint: String,
        val clientName: String,
        val clientVersion: String,
        val clientId: String,
        val userAgent: String,
        val extraFields: Map<String, Any> = emptyMap()
    )

    private data class RawFormatCandidate(
        val rawUrl: String?,
        val signatureCipher: String?,
        val mimeType: String,
        val bitrateBps: Int
    )

    private sealed interface PlayerAttemptResult {
        data class Success(val stream: AudioStreamInfo) : PlayerAttemptResult
        data class Failure(val isBotCheck: Boolean, val reason: String) : PlayerAttemptResult
    }

    companion object {
        private const val TAG = "YouTubeExtractor"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    }
}
