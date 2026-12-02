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
import com.example.data.model.SearchPageResult
import com.example.data.model.StreamExtractionResult
import com.example.data.model.SyncedLyricLine
import com.example.data.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

class YouTubeMusicExtractor(
    private val context: Context? = null,
    private val settingsDataStore: SettingsDataStore? = null,
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(IPV4_FIRST_DNS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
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
    private var latestYouTubeHeaders: Map<String, String> = mapOf("User-Agent" to DESKTOP_USER_AGENT)

    val streamHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .addInterceptor { chain ->
                val original = chain.request()
                val urlStr = original.url.toString()
                val host = original.url.host.lowercase()
                val isYouTubeHost = host.contains("googlevideo.com") || host.contains("youtube.com")

                val matched = streamHeadersMap[urlStr]
                    ?: if (isYouTubeHost) {
                        streamHeadersMap.entries.firstOrNull { (k, _) ->
                            val kHost = runCatching { Uri.parse(k).host?.lowercase().orEmpty() }.getOrDefault("")
                            val v = runCatching { Uri.parse(k).getQueryParameter("id") }.getOrNull()
                            (kHost.contains("googlevideo.com") || kHost.contains("youtube.com")) &&
                                v != null && urlStr.contains(v)
                        }?.value ?: latestYouTubeHeaders
                    } else {
                        mapOf("User-Agent" to DESKTOP_USER_AGENT)
                    }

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
        "https://api.piped.private.coffee",
        "https://pipedapi.ducks.party",
        "https://piped-api.privacy.com.de"
    )

    private val invidiousInstances = listOf(
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
        "https://yewtu.be",
        "https://invidious.privacyredirect.com"
    )

    val moodGenres: List<MoodGenre> = listOf(
        MoodGenre("trending", "Tendencias", "top hits music 2025 2026", 0xFF1ED760),
        MoodGenre("latin", "Latino & Urbano", "reggaeton pop latino exitos", 0xFFFF4D6A),
        MoodGenre("electronic", "Electrónica", "electronic dance synthwave hits", 0xFF00E5FF),
        MoodGenre("lofi", "Lo-Fi & Focus", "lofi chill beats study", 0xFF7C4DFF),
        MoodGenre("rock", "Rock & Indie", "rock alternativo indie", 0xFFFF9100),
        MoodGenre("workout", "Entreno", "workout gym phonk energy", 0xFF00E676),
        MoodGenre("acoustic", "Acústico", "acoustic chill guitar", 0xFFFFB74D),
        MoodGenre("hiphop", "Hip-Hop & Rap", "hip hop rap hits", 0xFFEC407A)
    )

    suspend fun searchSongs(query: String): List<Track> =
        searchSongsPage(query = query, continuationToken = null, targetPages = 3).tracks

    suspend fun searchSongsPage(
        query: String,
        continuationToken: String? = null,
        targetPages: Int = 3
    ): SearchPageResult = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext SearchPageResult(emptyList(), null)

        if (!continuationToken.isNullOrBlank()) {
            val nextPage = searchInnerTubeYtmPage(
                query = trimmed,
                continuation = continuationToken
            )
            return@withContext SearchPageResult(
                tracks = nextPage.tracks.distinctBy { it.videoId },
                continuationToken = nextPage.continuationToken
            )
        }

        val collected = LinkedHashMap<String, Track>()
        var nextCont: String? = null
        var pagesFetched = 0

        while (pagesFetched < targetPages && collected.size < 55) {
            val page = searchInnerTubeYtmPage(
                query = trimmed,
                continuation = nextCont
            )
            pagesFetched++
            page.tracks.forEach { t -> collected.putIfAbsent(t.videoId, t) }
            nextCont = page.continuationToken
            if (nextCont.isNullOrBlank() || page.tracks.isEmpty()) break
        }

        if (collected.isNotEmpty()) {
            return@withContext SearchPageResult(
                tracks = collected.values.toList(),
                continuationToken = nextCont
            )
        }

        // Strict music_songs fallback only if YTM failed
        for (base in pipedInstances) {
            val piped = searchPipedSongsOnly(base, trimmed)
            if (piped.isNotEmpty()) {
                return@withContext SearchPageResult(tracks = piped, continuationToken = null)
            }
        }

        SearchPageResult(emptyList(), null)
    }

    @Volatile
    private var dynamicInvidiousHosts: List<String> = emptyList()
    @Volatile
    private var dynamicInvidiousFetchedAtMs: Long = 0L
    @Volatile
    private var cachedVrVisitorData: String = ""

    suspend fun fetchHomeSections(): List<ExploreSection> = withContext(Dispatchers.IO) {
        coroutineScope {
            val trendingDeferred = async {
                val explore = fetchYtmExploreTrendingSongs()
                if (explore.size >= 10) {
                    explore
                } else {
                    val extra = searchSongsPage("Bad Bunny Karol G Feid Rauw Alejandro Quevedo", targetPages = 1).tracks
                    (explore + extra).distinctBy { it.videoId }.take(15)
                }
            }
            val latinDeferred = async {
                searchSongsPage("Bad Bunny Feid Karol G Rauw Alejandro Quevedo", targetPages = 1).tracks.take(15)
            }
            val popDeferred = async {
                searchSongsPage("Coldplay The Weeknd Dua Lipa Lady Gaga Bruno Mars", targetPages = 1).tracks.take(15)
            }
            val electronicDeferred = async {
                searchSongsPage("Galantis Calvin Harris Fred Again Disclosure", targetPages = 1).tracks.take(15)
            }
            val chillDeferred = async {
                searchSongsPage("lofi chill beats study relaxing", targetPages = 1).tracks.take(15)
            }

            buildList {
                val trending = trendingDeferred.await()
                if (trending.isNotEmpty()) {
                    add(
                        ExploreSection(
                            id = "trending",
                            title = "Tendencias Musicales",
                            subtitle = "Canciones más escuchadas ahora sin anuncios",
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
                val pop = popDeferred.await()
                if (pop.isNotEmpty()) {
                    add(
                        ExploreSection(
                            id = "pop",
                            title = "Pop Internacional",
                            subtitle = "Selección directa de canciones populares",
                            tracks = pop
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
                            subtitle = "Sesiones musicales continuas",
                            tracks = chill
                        )
                    )
                }
            }
        }
    }

    suspend fun fetchRelatedTracks(videoId: String, artistHint: String, titleHint: String): List<Track> =
        withContext(Dispatchers.IO) {
            val ytmNext = fetchInnerTubeNextSongsOnly(videoId)
            if (ytmNext.isNotEmpty()) return@withContext ytmNext

            val query = artistHint.ifBlank { titleHint }
            if (query.isNotBlank()) {
                return@withContext searchSongsPage(query, targetPages = 1).tracks
                    .filter { it.videoId != videoId }
                    .take(15)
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

    suspend fun extractAudioStreamFallbackOnly(
        videoId: String,
        quality: AudioQuality = AudioQuality.HIGH,
        trackTitle: String = "",
        trackArtist: String = "",
        trackDurationSeconds: Long = 0L
    ): StreamExtractionResult = withContext(Dispatchers.IO) {
        val winner = coroutineScope {
            val channel = Channel<StreamExtractionResult.Success>(Channel.UNLIMITED)
            val remaining = AtomicInteger(2)
            val jobs = listOf(
                launch {
                    try {
                        extractFromExactRelays(videoId, quality)?.let {
                            channel.trySend(registerAndReturn(it))
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) channel.close()
                    }
                },
                launch {
                    try {
                        fallbackResolver.resolveAudio(
                            videoId = videoId,
                            rawTitle = trackTitle,
                            rawArtist = trackArtist,
                            durationSeconds = trackDurationSeconds,
                            quality = quality
                        )?.let {
                            channel.trySend(registerAndReturn(it))
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) channel.close()
                    }
                }
            )
            var resolved: StreamExtractionResult.Success? = null
            for (item in channel) {
                resolved = item
                break
            }
            jobs.forEach { it.cancel() }
            resolved
        }
        winner ?: StreamExtractionResult.NetworkError("No se encontró una fuente disponible para esta canción en tu red.")
    }

    suspend fun extractAudioStreamDetailed(
        videoId: String,
        quality: AudioQuality = AudioQuality.HIGH,
        trackTitle: String = "",
        trackArtist: String = "",
        trackDurationSeconds: Long = 0L
    ): StreamExtractionResult = withContext(Dispatchers.IO) {
        val (meta, vrVisitor) = coroutineScope {
            val metaDef = async { metadataFetcher.getMetadata("") }
            val vrDef = async {
                cachedVrVisitorData.ifBlank {
                    metadataFetcher.fetchVisitorDataForClient("ANDROID_VR", "1.65.10").also {
                        if (it.isNotBlank()) cachedVrVisitorData = it
                    }
                }
            }
            metaDef.await() to vrDef.await()
        }

        var sawBotCheck = false
        var lastReason = ""

        fun recordFailure(attempt: PlayerAttemptResult.Failure) {
            if (attempt.isBotCheck) sawBotCheck = true
            if (attempt.reason.isNotBlank()) lastReason = attempt.reason
        }

        // Tier 1: Direct cipher-free native YouTube clients raced concurrently
        val directClients = listOf(
            InnerTubeProfile(
                endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "ANDROID_VR",
                clientVersion = "1.65.10",
                clientId = "28",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                visitorDataOverride = vrVisitor,
                isBrowserClient = false,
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
                visitorDataOverride = "",
                isBrowserClient = false,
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
                visitorDataOverride = "",
                isBrowserClient = false,
                extraFields = mapOf(
                    "deviceMake" to "Apple",
                    "deviceModel" to "iPhone16,2",
                    "osName" to "iPhone",
                    "osVersion" to "18.3.2.22D82"
                )
            )
        )

        val tier1Winner = coroutineScope {
            val channel = Channel<StreamExtractionResult.Success>(Channel.UNLIMITED)
            val remaining = AtomicInteger(directClients.size)
            val jobs = directClients.map { profile ->
                launch {
                    try {
                        val res = tryInnerTubePlayer(
                            videoId = videoId,
                            quality = quality,
                            endpoint = profile.endpoint,
                            clientName = profile.clientName,
                            clientVersion = profile.clientVersion,
                            clientId = profile.clientId,
                            userAgent = profile.userAgent,
                            visitorData = profile.visitorDataOverride ?: meta.visitorData,
                            sts = null,
                            jsUrl = null,
                            poTokens = null,
                            origin = "https://www.youtube.com",
                            isBrowserClient = profile.isBrowserClient,
                            extraClientFields = profile.extraFields,
                            needsCipher = false
                        )
                        when (res) {
                            is PlayerAttemptResult.Success -> channel.trySend(registerAndReturn(res.stream))
                            is PlayerAttemptResult.Failure -> recordFailure(res)
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) channel.close()
                    }
                }
            }
            var resolved: StreamExtractionResult.Success? = null
            for (item in channel) {
                resolved = item
                break
            }
            jobs.forEach { it.cancel() }
            resolved
        }
        if (tier1Winner != null) return@withContext tier1Winner

        val cipheredClients = listOf(
            InnerTubeProfile(
                endpoint = "https://music.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "WEB_REMIX",
                clientVersion = meta.clientVersion,
                clientId = "67",
                userAgent = YouTubeMetadataFetcher.WEB_UA,
                origin = "https://music.youtube.com"
            ),
            InnerTubeProfile(
                endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "TVHTML5",
                clientVersion = "7.20250923.13.00",
                clientId = "7",
                userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
                origin = "https://www.youtube.com"
            ),
            InnerTubeProfile(
                endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "MWEB",
                clientVersion = "2.20250923.01.00",
                clientId = "2",
                userAgent = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36",
                origin = "https://m.youtube.com"
            ),
            InnerTubeProfile(
                endpoint = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                clientName = "WEB",
                clientVersion = "2.20250923.01.00",
                clientId = "1",
                userAgent = DESKTOP_USER_AGENT,
                origin = "https://www.youtube.com"
            )
        )

        // Race Tier 2 (PoToken + Cipher WebView), Tier 3 (Piped/Invidious Relays), and Tier 5 (Fallback)
        // concurrently so playback begins as soon as ANY verified source resolves instead of stalling 20s+.
        val parallelWinner = coroutineScope {
            val channel = Channel<StreamExtractionResult.Success>(Channel.UNLIMITED)
            val remaining = AtomicInteger(3)
            val jobs = listOf(
                launch {
                    try {
                        val poTokens = poTokenManager?.getPoTokens(videoId, meta.visitorData)
                        if (poTokens != null || !sawBotCheck) {
                            for (profile in cipheredClients) {
                                val webRes = tryInnerTubePlayer(
                                    videoId = videoId,
                                    quality = quality,
                                    endpoint = profile.endpoint,
                                    clientName = profile.clientName,
                                    clientVersion = profile.clientVersion,
                                    clientId = profile.clientId,
                                    userAgent = profile.userAgent,
                                    visitorData = meta.visitorData,
                                    sts = meta.sts,
                                    jsUrl = meta.jsUrl,
                                    poTokens = poTokens,
                                    origin = profile.origin,
                                    isBrowserClient = profile.isBrowserClient,
                                    extraClientFields = profile.extraFields,
                                    embedUrl = profile.embedUrl,
                                    needsCipher = true
                                )
                                when (webRes) {
                                    is PlayerAttemptResult.Success -> {
                                        channel.trySend(registerAndReturn(webRes.stream))
                                        return@launch
                                    }
                                    is PlayerAttemptResult.Failure -> recordFailure(webRes)
                                }
                            }
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) channel.close()
                    }
                },
                launch {
                    try {
                        extractFromExactRelays(videoId, quality)?.let {
                            channel.trySend(registerAndReturn(it))
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) channel.close()
                    }
                },
                launch {
                    try {
                        fallbackResolver.resolveAudio(
                            videoId = videoId,
                            rawTitle = trackTitle,
                            rawArtist = trackArtist,
                            durationSeconds = trackDurationSeconds,
                            quality = quality
                        )?.let {
                            channel.trySend(registerAndReturn(it))
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) channel.close()
                    }
                }
            )
            var resolved: StreamExtractionResult.Success? = null
            for (item in channel) {
                resolved = item
                break
            }
            jobs.forEach { it.cancel() }
            resolved
        }
        if (parallelWinner != null) return@withContext parallelWinner

        if (lastReason.isNotBlank() && !sawBotCheck) {
            StreamExtractionResult.Unavailable(lastReason)
        } else {
            StreamExtractionResult.NetworkError("No se encontró un flujo de audio reproducible desde tu red.")
        }
    }

    private fun registerAndReturn(stream: AudioStreamInfo): StreamExtractionResult.Success {
        if (streamHeadersMap.size > 40) {
            streamHeadersMap.clear()
        }
        streamHeadersMap[stream.url] = stream.headers
        if (stream.url.contains("googlevideo.com") || stream.url.contains("youtube.com")) {
            latestYouTubeHeaders = stream.headers
        }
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

    private fun searchInnerTubeYtmPage(
        query: String,
        continuation: String? = null
    ): SearchPageResult {
        return try {
            val clientObj = JSONObject().apply {
                put("clientName", "WEB_REMIX")
                put("clientVersion", "1.20241120.01.00")
                put("hl", "es")
                put("gl", "ES")
            }
            val payload = JSONObject().apply {
                put("context", JSONObject().put("client", clientObj))
                if (continuation.isNullOrBlank()) {
                    put("query", query)
                    // Strict Songs filter (MUSIC_VIDEO_TYPE_ATV)
                    put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV")
                } else {
                    put("continuation", continuation)
                }
            }
            val endpoint = if (continuation.isNullOrBlank()) {
                "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
            } else {
                "https://music.youtube.com/youtubei/v1/search?prettyPrint=false&continuation=${URLEncoder.encode(continuation, "UTF-8")}"
            }

            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Origin", "https://music.youtube.com")
                .header("Referer", "https://music.youtube.com/")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return SearchPageResult(emptyList(), null)
                val root = JSONObject(resp.body?.string() ?: return SearchPageResult(emptyList(), null))
                if (continuation.isNullOrBlank()) {
                    parseYtmSearchResults(root)
                } else {
                    parseYtmContinuationResults(root)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube search failed: ${e.message}")
            SearchPageResult(emptyList(), null)
        }
    }

    private fun parseYtmSearchResults(root: JSONObject): SearchPageResult {
        val tracks = mutableListOf<Track>()
        var nextContinuation: String? = null
        val tabs = root.optJSONObject("contents")
            ?.optJSONObject("tabbedSearchResultsRenderer")
            ?.optJSONArray("tabs") ?: return SearchPageResult(emptyList(), null)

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
                if (nextContinuation == null) {
                    nextContinuation = shelf.optJSONArray("continuations")
                        ?.optJSONObject(0)
                        ?.optJSONObject("nextContinuationData")
                        ?.optString("continuation")
                        ?.takeIf { it.isNotBlank() }
                }
            }
        }
        return SearchPageResult(tracks.distinctBy { it.videoId }, nextContinuation)
    }

    private fun parseYtmContinuationResults(root: JSONObject): SearchPageResult {
        val shelfCont = root.optJSONObject("continuationContents")
            ?.optJSONObject("musicShelfContinuation")
            ?: return SearchPageResult(emptyList(), null)
        val items = shelfCont.optJSONArray("contents") ?: return SearchPageResult(emptyList(), null)
        val tracks = mutableListOf<Track>()
        for (i in 0 until items.length()) {
            val renderer = items.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
            parseMusicResponsiveListItem(renderer)?.let { tracks.add(it) }
        }
        val nextCont = shelfCont.optJSONArray("continuations")
            ?.optJSONObject(0)
            ?.optJSONObject("nextContinuationData")
            ?.optString("continuation")
            ?.takeIf { it.isNotBlank() }
        return SearchPageResult(tracks.distinctBy { it.videoId }, nextCont)
    }

    private fun parseMusicResponsiveListItem(renderer: JSONObject): Track? {
        val watchEndpoint = renderer.optJSONObject("overlay")
            ?.optJSONObject("musicItemThumbnailOverlayRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("musicPlayButtonRenderer")
            ?.optJSONObject("playNavigationEndpoint")
            ?.optJSONObject("watchEndpoint")

        val videoId = renderer.optJSONObject("playlistItemData")?.optString("videoId").orEmpty()
            .ifBlank { watchEndpoint?.optString("videoId").orEmpty() }
        if (videoId.isBlank()) return null

        val musicVideoType = watchEndpoint
            ?.optJSONObject("watchEndpointMusicSupportedConfigs")
            ?.optJSONObject("watchEndpointMusicConfig")
            ?.optString("musicVideoType")
            .orEmpty()

        // Strictly reject podcasts, user-generated videos, and music videos; allow ATV (Audio Track / Song)
        if (musicVideoType.isNotBlank() && musicVideoType != "MUSIC_VIDEO_TYPE_ATV") {
            return null
        }

        val flexColumns = renderer.optJSONArray("flexColumns") ?: return null
        val title = flexColumns.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")
            ?.optJSONArray("runs")
            ?.optJSONObject(0)
            ?.optString("text")
            .orEmpty()
            .trim()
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
                if (text.equals("Video", ignoreCase = true) ||
                    text.equals("Pódcast", ignoreCase = true) ||
                    text.equals("Podcast", ignoreCase = true) ||
                    text.equals("Episodio", ignoreCase = true) ||
                    text.equals("Episode", ignoreCase = true)
                ) {
                    return null
                }
                val parsedDur = parseDurationString(text)
                if (parsedDur != null) {
                    durationSec = parsedDur
                } else if (!text.equals("Canción", ignoreCase = true) &&
                    !text.equals("Song", ignoreCase = true) &&
                    !text.contains("reproducciones", ignoreCase = true) &&
                    !text.contains("views", ignoreCase = true)
                ) {
                    artistParts.add(text)
                }
            }
        }

        val artist = artistParts.firstOrNull() ?: "Artista"
        if (!isLikelySong(title, artist, durationSec)) return null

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
            artist = artist,
            thumbnailUrl = upgradeThumbResolution(thumbUrl, videoId),
            durationSeconds = durationSec,
            sourceLabel = "Música · Sin anuncios"
        )
    }

    private fun fetchInnerTubeNextSongsOnly(videoId: String): List<Track> {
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

                    val musicVideoType = item.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optJSONObject("watchEndpointMusicSupportedConfigs")
                        ?.optJSONObject("watchEndpointMusicConfig")
                        ?.optString("musicVideoType")
                        .orEmpty()
                    if (musicVideoType.isNotBlank() && musicVideoType != "MUSIC_VIDEO_TYPE_ATV") continue

                    val title = item.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty().trim()
                    val artist = item.optJSONObject("longBylineText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty().trim()
                    val lengthText = item.optJSONObject("lengthText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty()
                    val durationSec = parseDurationString(lengthText) ?: 0L
                    if (title.isBlank() || !isLikelySong(title, artist, durationSec)) continue

                    val thumbs = item.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                    val thumb = if (thumbs != null && thumbs.length() > 0) thumbs.optJSONObject(thumbs.length() - 1)?.optString("url").orEmpty() else ""
                    list.add(
                        Track(
                            videoId = id,
                            title = title,
                            artist = artist.ifBlank { "Radio Sonora" },
                            thumbnailUrl = upgradeThumbResolution(thumb, id),
                            durationSeconds = durationSec,
                            sourceLabel = "Radio Sonora"
                        )
                    )
                }
                list.distinctBy { it.videoId }
            }
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube next failed: ${e.message}")
            emptyList()
        }
    }

    private fun fetchYtmExploreTrendingSongs(): List<Track> {
        return try {
            val payload = JSONObject().apply {
                put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject()
                            .put("clientName", "WEB_REMIX")
                            .put("clientVersion", "1.20241120.01.00")
                            .put("hl", "es")
                            .put("gl", "ES")
                    )
                )
                put("browseId", "FEmusic_explore")
            }
            val req = Request.Builder()
                .url("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Origin", "https://music.youtube.com")
                .header("Referer", "https://music.youtube.com/")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val root = JSONObject(resp.body?.string() ?: return emptyList())
                val sections = root.optJSONObject("contents")
                    ?.optJSONObject("singleColumnBrowseResultsRenderer")
                    ?.optJSONArray("tabs")
                    ?.optJSONObject(0)
                    ?.optJSONObject("tabRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("sectionListRenderer")
                    ?.optJSONArray("contents") ?: return emptyList()

                val tracks = mutableListOf<Track>()
                for (s in 0 until sections.length()) {
                    val carousel = sections.optJSONObject(s)?.optJSONObject("musicCarouselShelfRenderer") ?: continue
                    val items = carousel.optJSONArray("contents") ?: continue
                    for (i in 0 until items.length()) {
                        val renderer = items.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                        parseMusicResponsiveListItem(renderer)?.let { tracks.add(it) }
                    }
                }
                tracks.distinctBy { it.videoId }.take(15)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Explore trending fetch failed: ${e.message}")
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
        origin: String,
        isBrowserClient: Boolean = true,
        extraClientFields: Map<String, Any> = emptyMap(),
        embedUrl: String? = null,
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
            val contextObj = JSONObject().apply {
                put("client", clientObj)
                if (!embedUrl.isNullOrBlank()) {
                    put("thirdParty", JSONObject().put("embedUrl", embedUrl))
                }
            }
            val payload = JSONObject().apply {
                put("context", contextObj)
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
            if (isBrowserClient) {
                reqBuilder
                    .header("X-Goog-Api-Format-Version", "1")
                    .header("Origin", origin)
                    .header("X-Origin", origin)
                    .header("Referer", "$origin/")
            }
            if (visitorData.isNotBlank()) {
                reqBuilder.header("X-Goog-Visitor-Id", visitorData)
            }

            val root = httpClient.newCall(reqBuilder.post(payload.toString().toRequestBody(jsonMediaType)).build()).awaitResponse().use { resp ->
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

            val returnedVideoId = root.optJSONObject("videoDetails")?.optString("videoId").orEmpty()
            if (returnedVideoId.isNotBlank() && returnedVideoId != videoId) {
                Log.w(TAG, "InnerTube returned mismatched videoId=$returnedVideoId for requested=$videoId")
                return PlayerAttemptResult.Failure(isBotCheck = false, reason = "")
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
                val ordered = sortCandidates(rawCandidates, quality)
                for (chosen in ordered.take(2)) {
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
            }

            val hlsUrl = streamingData.optString("hlsManifestUrl", "")
            if (hlsUrl.isNotBlank() && verifyHlsManifestPlayable(hlsUrl, streamHeaders)) {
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

            PlayerAttemptResult.Failure(false, "Flujo de audio rechazado por la red")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube player ($clientName) failed: ${e.message}")
            PlayerAttemptResult.Failure(false, "")
        }
    }

    private fun verifyStreamPlayable(url: String, headers: Map<String, String>): Boolean {
        return runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-16383")
            headers.forEach { (k, v) -> if (v.isNotBlank()) builder.header(k, v) }
            httpClient.newCall(builder.build()).execute().use { resp ->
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

    private fun verifyHlsManifestPlayable(manifestUrl: String, headers: Map<String, String>): Boolean {
        return runCatching {
            val builder = Request.Builder().url(manifestUrl)
            headers.forEach { (k, v) -> if (v.isNotBlank()) builder.header(k, v) }
            val text = httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching false
                resp.body?.string().orEmpty()
            }
            if (!text.contains("#EXTM3U")) return@runCatching false
            val base = manifestUrl.toHttpUrlOrNull() ?: return@runCatching false
            val firstUri = text.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?.let { base.resolve(it)?.toString() }
                ?: return@runCatching false

            if (text.contains("#EXT-X-STREAM-INF")) {
                return@runCatching verifyHlsManifestPlayable(firstUri, headers)
            }
            verifyStreamPlayable(firstUri, headers)
        }.getOrDefault(false)
    }

    private fun getActiveInvidiousInstances(): List<String> {
        val now = System.currentTimeMillis()
        val cached = dynamicInvidiousHosts
        if (cached.isNotEmpty() && (now - dynamicInvidiousFetchedAtMs) < 30 * 60 * 1000L) {
            return cached
        }
        val discovered = runCatching {
            val req = Request.Builder()
                .url("https://api.invidious.io/instances.json?sort_by=health")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                val arr = JSONArray(resp.body?.string() ?: return@runCatching emptyList())
                buildList {
                    for (i in 0 until arr.length()) {
                        val pair = arr.optJSONArray(i) ?: continue
                        val host = pair.optString(0, "").trim()
                        val meta = pair.optJSONObject(1) ?: continue
                        if (meta.optString("type") == "https" && meta.optBoolean("api", false) && host.isNotBlank()) {
                            add("https://$host")
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())

        val merged = (discovered + invidiousInstances).distinct().take(6)
        dynamicInvidiousHosts = merged
        dynamicInvidiousFetchedAtMs = now
        return merged
    }

    private suspend fun extractFromExactRelays(videoId: String, quality: AudioQuality): AudioStreamInfo? {
        return withTimeoutOrNull(2_500L) {
            coroutineScope {
                val invHosts = getActiveInvidiousInstances()
                val tasks = buildList<suspend () -> AudioStreamInfo?> {
                    pipedInstances.forEach { base -> add { extractFromPiped(base, videoId, quality) } }
                    invHosts.forEach { base -> add { extractFromInvidious(base, videoId, quality) } }
                }
                val channel = Channel<AudioStreamInfo>(Channel.UNLIMITED)
                val remaining = AtomicInteger(tasks.size.coerceAtLeast(1))
                val jobs = tasks.map { task ->
                    launch {
                        try {
                            task()?.let { channel.trySend(it) }
                        } finally {
                            if (remaining.decrementAndGet() == 0) channel.close()
                        }
                    }
                }
                if (tasks.isEmpty()) channel.close()
                var found: AudioStreamInfo? = null
                for (candidate in channel) {
                    found = candidate
                    break
                }
                jobs.forEach { it.cancel() }
                found
            }
        }
    }

    private suspend fun extractFromInvidious(baseUrl: String, videoId: String, quality: AudioQuality): AudioStreamInfo? {
        return try {
            val req = Request.Builder()
                .url("$baseUrl/api/v1/videos/$videoId?fields=videoId,title,adaptiveFormats")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).awaitResponse().use { resp ->
                if (!resp.isSuccessful) return null
                val root = JSONObject(resp.body?.string() ?: return null)
                val returnedId = root.optString("videoId", "")
                if (returnedId.isNotBlank() && returnedId != videoId) return null

                val adaptive = root.optJSONArray("adaptiveFormats")
                val candidates = mutableListOf<AudioStreamInfo>()
                if (adaptive != null) {
                    for (i in 0 until adaptive.length()) {
                        val s = adaptive.optJSONObject(i) ?: continue
                        val type = s.optString("type", "")
                        if (!type.startsWith("audio/")) continue
                        val url = s.optString("url", "")
                        val bitrate = s.optString("bitrate", "128000").toIntOrNull() ?: 128000
                        if (url.isNotBlank()) {
                            candidates.add(AudioStreamInfo(url, type.substringBefore(";"), bitrate))
                        }
                    }
                }
                if (candidates.isNotEmpty()) {
                    for (cand in sortStreams(candidates, quality).take(2)) {
                        if (verifyStreamPlayable(cand.url, cand.headers)) return cand
                    }
                }

                for (itag in listOf(140, 251)) {
                    val proxied = "$baseUrl/latest_version?id=$videoId&itag=$itag&local=true"
                    val mime = if (itag == 140) "audio/mp4" else "audio/webm"
                    val headers = mapOf("User-Agent" to DESKTOP_USER_AGENT)
                    if (verifyStreamPlayable(proxied, headers)) {
                        return AudioStreamInfo(proxied, mime, 128000, headers = headers)
                    }
                }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun searchPipedSongsOnly(baseUrl: String, query: String): List<Track> {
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
                parsePipedStreamArraySongsOnly(items)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun extractFromPiped(baseUrl: String, videoId: String, quality: AudioQuality): AudioStreamInfo? {
        return try {
            val req = Request.Builder()
                .url("$baseUrl/streams/$videoId")
                .header("User-Agent", DESKTOP_USER_AGENT)
                .build()
            proxyClient.newCall(req).awaitResponse().use { resp ->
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
                if (candidates.isNotEmpty()) {
                    for (cand in sortStreams(candidates, quality).take(2)) {
                        if (verifyStreamPlayable(cand.url, cand.headers)) return cand
                    }
                }
                val hls = root.optString("hls", "")
                if (hls.isNotBlank() && verifyHlsManifestPlayable(hls, mapOf("User-Agent" to DESKTOP_USER_AGENT))) {
                    return AudioStreamInfo(hls, "application/x-mpegURL", 128000, isHls = true)
                }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun Call.awaitResponse(): Response {
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isCancelled) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isCancelled) {
                        response.close()
                    } else {
                        cont.resume(response)
                    }
                }
            })
        }
    }

    private fun parsePipedStreamArraySongsOnly(arr: JSONArray): List<Track> {
        val tracks = mutableListOf<Track>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val rawUrl = item.optString("url", "")
            val videoId = rawUrl.substringAfter("v=", "").substringBefore("&").ifBlank {
                rawUrl.substringAfterLast("/").substringBefore("?")
            }
            val title = item.optString("title", "").trim()
            if (videoId.isBlank() || title.isBlank()) continue
            val uploader = item.optString("uploaderName", "Artista").trim()
            val duration = item.optLong("duration", 0L)
            if (!isLikelySong(title, uploader, duration)) continue
            val thumb = item.optString("thumbnail", "")
            tracks.add(
                Track(
                    videoId = videoId,
                    title = title,
                    artist = uploader,
                    thumbnailUrl = upgradeThumbResolution(thumb, videoId),
                    durationSeconds = duration,
                    sourceLabel = "Música · Sin anuncios"
                )
            )
        }
        return tracks.distinctBy { it.videoId }
    }

    private fun isLikelySong(title: String, artist: String, durationSeconds: Long): Boolean {
        if (durationSeconds in 1L..29L || durationSeconds > 900L) return false
        val combined = "$title $artist".lowercase()
        return NON_SONG_KEYWORDS.none { kw -> combined.contains(kw) }
    }

    private fun sortCandidates(candidates: List<RawFormatCandidate>, quality: AudioQuality): List<RawFormatCandidate> {
        val targetMaxBps = quality.maxBitrateKbps * 1000
        return candidates.sortedWith(
            compareByDescending<RawFormatCandidate> { it.bitrateBps <= targetMaxBps }
                .thenByDescending { it.mimeType.contains("mp4") }
                .thenByDescending { if (it.bitrateBps <= targetMaxBps) it.bitrateBps else -it.bitrateBps }
        )
    }

    private fun sortStreams(candidates: List<AudioStreamInfo>, quality: AudioQuality): List<AudioStreamInfo> {
        val targetMaxBps = quality.maxBitrateKbps * 1000
        return candidates.sortedWith(
            compareByDescending<AudioStreamInfo> { it.bitrateBps <= targetMaxBps }
                .thenByDescending { it.mimeType.contains("mp4") }
                .thenByDescending { if (it.bitrateBps <= targetMaxBps) it.bitrateBps else -it.bitrateBps }
        )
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
        val origin: String = "https://www.youtube.com",
        val visitorDataOverride: String? = null,
        val isBrowserClient: Boolean = true,
        val extraFields: Map<String, Any> = emptyMap(),
        val embedUrl: String? = null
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

        private val IPV4_FIRST_DNS = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
            }
        }

        private val NON_SONG_KEYWORDS = listOf(
            "podcast", "episodio", "episode", "entrevista", "interview",
            "reacción", "reaction", "tutorial", "gameplay", "trailer",
            "unboxing", "audiolibro", "audiobook", "documental", "resumen",
            "#shorts", "livestream", "1 hour", "2 hour", "full album", "álbum completo"
        )
    }
}
