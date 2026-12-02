package com.example.data.remote

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class YouTubeWebMetadata(
    val clientVersion: String,
    val visitorData: String,
    val apiKey: String,
    val jsUrl: String?,
    val sts: Int
)

data class PoTokenPair(
    val playerRequestPoToken: String,
    val streamingDataPoToken: String
)

object YouTubeSessionHelper {
    private val SAPISID_NAMES = listOf("SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID")

    fun parseCookies(cookieHeader: String): Map<String, String> {
        if (cookieHeader.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        cookieHeader.split(";").forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) {
                val key = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (key.isNotEmpty()) map[key] = value
            }
        }
        return map
    }

    fun hasAuthenticatedCookies(cookieHeader: String): Boolean {
        val map = parseCookies(cookieHeader)
        return SAPISID_NAMES.any { !map[it].isNullOrBlank() }
    }

    fun buildSapisidHashAuth(
        cookieHeader: String,
        origin: String = "https://music.youtube.com"
    ): String? {
        val map = parseCookies(cookieHeader)
        val ts = System.currentTimeMillis() / 1000L
        val parts = mutableListOf<String>()
        map["SAPISID"]?.takeIf { it.isNotBlank() }?.let {
            parts.add("SAPISIDHASH ${ts}_${sha1Hex("$ts $it $origin")}")
        }
        map["__Secure-3PAPISID"]?.takeIf { it.isNotBlank() }?.let {
            if (parts.isEmpty()) {
                parts.add("SAPISIDHASH ${ts}_${sha1Hex("$ts $it $origin")}")
            }
        }
        map["__Secure-1PAPISID"]?.takeIf { it.isNotBlank() }?.let {
            parts.add("SAPISID1PHASH ${ts}_${sha1Hex("$ts $it $origin")}")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun sha1Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

object YouTubeCookieBridge {
    private const val TAG = "YTCookieBridge"

    fun collectYouTubeCookies(): String {
        return runCatching {
            val cm = CookieManager.getInstance()
            cm.flush()
            val ytCookies = cm.getCookie("https://www.youtube.com").orEmpty()
            val musicCookies = cm.getCookie("https://music.youtube.com").orEmpty()
            val merged = LinkedHashMap<String, String>()
            YouTubeSessionHelper.parseCookies(ytCookies).forEach { (k, v) -> merged[k] = v }
            YouTubeSessionHelper.parseCookies(musicCookies).forEach { (k, v) -> merged[k] = v }
            merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }.getOrDefault("")
    }

    fun buildInteractiveLoginUrl(userEmail: String?): String {
        val cleanEmail = userEmail?.trim().orEmpty()
        val emailParam = if (cleanEmail.isNotBlank()) {
            "&Email=${URLEncoder.encode(cleanEmail, "UTF-8")}"
        } else {
            ""
        }
        return "https://accounts.google.com/ServiceLogin?service=youtube&passive=false$emailParam&continue=https%3A%2F%2Fmusic.youtube.com%2F&hl=es"
    }

    private fun buildPassiveSyncUrl(userEmail: String?): String {
        val cleanEmail = userEmail?.trim().orEmpty()
        val emailParam = if (cleanEmail.isNotBlank()) {
            "&Email=${URLEncoder.encode(cleanEmail, "UTF-8")}"
        } else {
            ""
        }
        return "https://accounts.google.com/ServiceLogin?service=youtube&passive=true$emailParam&continue=https%3A%2F%2Fmusic.youtube.com%2F"
    }

    suspend fun trySilentCookieSync(context: Context, userEmail: String?): String? {
        val existing = collectYouTubeCookies()
        if (YouTubeSessionHelper.hasAuthenticatedCookies(existing)) {
            return existing
        }

        val appContext = context.applicationContext
        var hiddenWebView: WebView? = null
        return try {
            withTimeout(4_500L) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<String?> { cont ->
                        val settled = AtomicBoolean(false)
                        fun finish(result: String?) {
                            if (settled.compareAndSet(false, true)) {
                                runCatching { cont.resume(result) }
                            }
                        }

                        val wv = WebView(appContext)
                        hiddenWebView = wv
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(wv, true)

                        wv.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            userAgentString = userAgentString
                                .replace("; wv)", ")")
                                .replace("Version/4.0 ", "")
                        }

                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean = false

                            override fun onPageFinished(view: WebView?, url: String?) {
                                val currentUrl = url.orEmpty()
                                val cookies = collectYouTubeCookies()
                                if (YouTubeSessionHelper.hasAuthenticatedCookies(cookies)) {
                                    finish(cookies)
                                } else if (currentUrl.contains("accounts.google.com") &&
                                    !currentUrl.contains("CheckCookie") &&
                                    !currentUrl.contains("ServiceLogin")
                                ) {
                                    finish(null)
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?
                            ): Boolean {
                                finish(null)
                                return true
                            }
                        }

                        cont.invokeOnCancellation {
                            Handler(Looper.getMainLooper()).post {
                                runCatching {
                                    wv.stopLoading()
                                    wv.loadUrl("about:blank")
                                    wv.destroy()
                                }
                            }
                        }

                        wv.loadUrl(buildPassiveSyncUrl(userEmail))
                    }
                }
            }
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) {
                Log.d(TAG, "Silent YouTube cookie sync timed out")
                null
            } else {
                throw e
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Silent YouTube cookie sync skipped: ${e.message}")
            null
        } finally {
            val wv = hiddenWebView
            if (wv != null) {
                withContext(NonCancellable + Dispatchers.Main) {
                    runCatching {
                        wv.stopLoading()
                        wv.loadUrl("about:blank")
                        wv.removeAllViews()
                        wv.destroy()
                    }
                }
            }
        }
    }
}

class YouTubeMetadataFetcher(private val httpClient: OkHttpClient) {
    private val mutex = Mutex()
    private var cachedMetadata: YouTubeWebMetadata? = null
    private var cachedAtMs: Long = 0L

    suspend fun getMetadata(
        cookieHeader: String = "",
        forceRefresh: Boolean = false
    ): YouTubeWebMetadata = mutex.withLock {
        val now = System.currentTimeMillis()
        val existing = cachedMetadata
        if (!forceRefresh && existing != null && (now - cachedAtMs) < CACHE_TTL_MS) {
            return@withLock existing
        }

        val fetched = withContext(Dispatchers.IO) {
            runCatching {
                val reqBuilder = Request.Builder()
                    .url("https://music.youtube.com/")
                    .header("User-Agent", WEB_UA)
                    .header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
                if (cookieHeader.isNotBlank()) {
                    reqBuilder.header("Cookie", cookieHeader)
                }
                val html = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
                val cfgMatch = Regex("""ytcfg\.set\((\{.+?\})\);""").find(html)
                val cfg = cfgMatch?.groupValues?.getOrNull(1)?.let { runCatching { JSONObject(it) }.getOrNull() }
                val clientObj = cfg?.optJSONObject("INNERTUBE_CONTEXT")?.optJSONObject("client")
                val version = clientObj?.optString("clientVersion").orEmpty()
                    .ifBlank { cfg?.optString("INNERTUBE_CONTEXT_CLIENT_VERSION").orEmpty() }
                    .ifBlank {
                        Regex(""""INNERTUBE_CONTEXT_CLIENT_VERSION"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1).orEmpty()
                    }
                    .ifBlank { DEFAULT_WEB_REMIX_VERSION }
                val visitorData = cfg?.optString("VISITOR_DATA").orEmpty()
                    .ifBlank { clientObj?.optString("visitorData").orEmpty() }
                    .ifBlank {
                        Regex(""""VISITOR_DATA"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1).orEmpty()
                    }
                    .ifBlank { fetchVisitorDataFromApi() }
                val apiKey = cfg?.optString("INNERTUBE_API_KEY").orEmpty()
                val jsUrl = Regex(""""jsUrl"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                    ?: Regex(""""PLAYER_JS_URL"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                val sts = if (!jsUrl.isNullOrBlank()) {
                    fetchStsFromPlayerJs("https://music.youtube.com$jsUrl") ?: DEFAULT_STS
                } else {
                    DEFAULT_STS
                }
                YouTubeWebMetadata(
                    clientVersion = version,
                    visitorData = visitorData,
                    apiKey = apiKey,
                    jsUrl = jsUrl,
                    sts = sts
                )
            }.getOrElse {
                YouTubeWebMetadata(
                    clientVersion = DEFAULT_WEB_REMIX_VERSION,
                    visitorData = fetchVisitorDataFromApi(),
                    apiKey = "",
                    jsUrl = null,
                    sts = DEFAULT_STS
                )
            }
        }
        cachedMetadata = fetched
        cachedAtMs = now
        fetched
    }

    fun fetchVisitorDataForClient(clientName: String, clientVersion: String): String {
        return runCatching {
            val payload = JSONObject().put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", clientName)
                        .put("clientVersion", clientVersion)
                )
            )
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                val root = JSONObject(resp.body?.string().orEmpty())
                root.optJSONObject("responseContext")?.optString("visitorData").orEmpty()
            }
        }.getOrDefault("")
    }

    private fun fetchVisitorDataFromApi(): String {
        return runCatching {
            val payload = JSONObject().put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "WEB_REMIX")
                        .put("clientVersion", DEFAULT_WEB_REMIX_VERSION)
                )
            )
            val req = Request.Builder()
                .url("https://music.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
                .header("User-Agent", WEB_UA)
                .header("Origin", "https://music.youtube.com")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                val root = JSONObject(resp.body?.string().orEmpty())
                root.optJSONObject("responseContext")?.optString("visitorData").orEmpty()
            }
        }.getOrDefault("")
    }

    private fun fetchStsFromPlayerJs(fullUrl: String): Int? {
        return runCatching {
            val req = Request.Builder().url(fullUrl).header("User-Agent", WEB_UA).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string().orEmpty()
                Regex("""signatureTimestamp\s*[:=]\s*(\d+)""").find(body)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
        }.getOrNull()
    }

    companion object {
        const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        private const val DEFAULT_WEB_REMIX_VERSION = "1.20261128.03.00"
        private const val DEFAULT_STS = 20786
        private const val CACHE_TTL_MS = 2 * 60 * 60 * 1000L
    }
}

class YouTubePoTokenManager(
    private val context: Context,
    private val httpClient: OkHttpClient
) {
    private val mutex = Mutex()
    private var webViewBridge: PoTokenWebViewBridge? = null
    private var sessionVisitorData: String? = null
    private var sessionPoToken: String? = null
    private var webViewUnsupported = false

    suspend fun getPoTokens(videoId: String, visitorData: String): PoTokenPair? {
        if (visitorData.isBlank() || webViewUnsupported) return null
        return mutex.withLock {
            try {
                withTimeout(8_500L) {
                    val activeBridge = webViewBridge?.takeUnless { it.isDead || it.isExpired }
                        ?: run {
                            webViewBridge?.close()
                            webViewBridge = null
                            sessionPoToken = null
                            sessionVisitorData = null
                            PoTokenWebViewBridge.create(context.applicationContext, httpClient).also {
                                webViewBridge = it
                            }
                        }

                    val sessPot = if (sessionVisitorData == visitorData && !sessionPoToken.isNullOrBlank()) {
                        sessionPoToken!!
                    } else {
                        activeBridge.mintToken(visitorData).also {
                            sessionVisitorData = visitorData
                            sessionPoToken = it
                        }
                    }

                    val streamPot = activeBridge.mintToken(videoId)
                    PoTokenPair(playerRequestPoToken = sessPot, streamingDataPoToken = streamPot)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TimeoutCancellationException) {
                Log.w(TAG, "PoToken generation timed out; proceeding without poToken")
                cleanupBridge()
                null
            } catch (e: Throwable) {
                Log.w(TAG, "PoToken generation failed: ${e.message}")
                if (e.message?.contains("WebView", ignoreCase = true) == true &&
                    e.message?.contains("Missing", ignoreCase = true) == true
                ) {
                    webViewUnsupported = true
                }
                cleanupBridge()
                null
            }
        }
    }

    private suspend fun cleanupBridge() {
        val current = webViewBridge
        webViewBridge = null
        sessionPoToken = null
        sessionVisitorData = null
        if (current != null) {
            withContext(NonCancellable + Dispatchers.Main) {
                current.close()
            }
        }
    }

    companion object {
        private const val TAG = "YTPoTokenMgr"
    }
}

@SuppressLint("SetJavaScriptEnabled")
private class PoTokenWebViewBridge private constructor(
    context: Context,
    private val httpClient: OkHttpClient,
    private val initContinuation: Continuation<PoTokenWebViewBridge>
) {
    private val webView = WebView(context)
    private val scope = MainScope()
    private val initResumed = AtomicBoolean(false)
    private val requestCounter = AtomicLong(0L)
    private val tokenContinuations = Collections.synchronizedMap(HashMap<String, Continuation<String>>())
    @Volatile var isDead: Boolean = false
    @Volatile private var closed = false
    private var expiresAtMs: Long = System.currentTimeMillis() + 30 * 60 * 1000L

    val isExpired: Boolean
        get() = System.currentTimeMillis() > expiresAtMs

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        failInit(throwable)
    }

    init {
        webView.settings.apply {
            javaScriptEnabled = true
            userAgentString = YouTubeMetadataFetcher.WEB_UA
        }
        webView.addJavascriptInterface(this, JS_INTERFACE)
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (!initResumed.get() && m.message().contains("Uncaught")) {
                    failInit(IllegalStateException("BotGuard JS error: ${m.message()}"))
                }
                return super.onConsoleMessage(m)
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse {
                return WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    ByteArrayInputStream(ByteArray(0))
                )
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                isDead = true
                val err = IllegalStateException("PoToken WebView renderer gone")
                failInit(err)
                popAll().forEach { runCatching { it.resumeWithException(err) } }
                return true
            }
        }
    }

    private fun start() {
        scope.launch(exceptionHandler) {
            val html = withContext(Dispatchers.IO) {
                webView.context.assets.open("po_token.html").bufferedReader().use { it.readText() }
            }
            val boot = html.replace("</script>", "\n$JS_INTERFACE.downloadAndRunBotguard();\n</script>")
            webView.loadDataWithBaseURL("https://www.youtube.com", boot, "text/html", "utf-8", null)
        }
    }

    @JavascriptInterface
    fun downloadAndRunBotguard() {
        postBotguard("https://www.youtube.com/api/jnn/v1/Create", "[\"$REQUEST_KEY\"]") { body ->
            val challengeJson = parseChallengeData(body)
            webView.evaluateJavascript(
                """(function() {
                    try {
                        var data = $challengeJson;
                        runBotGuard(data).then(function(result) {
                            $JS_INTERFACE.onRunBotguardResult(result.botguardResponse);
                        }, function(err) {
                            $JS_INTERFACE.onInitError(String(err));
                        });
                    } catch (e) {
                        $JS_INTERFACE.onInitError(String(e));
                    }
                })();""",
                null
            )
        }
    }

    @JavascriptInterface
    fun onRunBotguardResult(botguardResponse: String) {
        val payload = JSONArray().put(REQUEST_KEY).put(botguardResponse).toString()
        postBotguard("https://www.youtube.com/api/jnn/v1/GenerateIT", payload) { body ->
            val arr = JSONArray(body)
            val integrityB64 = arr.getString(0)
            val ttlSecs = arr.optLong(1, 3600L).coerceAtLeast(300L)
            expiresAtMs = System.currentTimeMillis() + (ttlSecs - 120L) * 1000L
            val uint8Expr = bytesToUint8Expr(decodeBase64Url(integrityB64))
            webView.evaluateJavascript(
                """(function() {
                    try {
                        createPoTokenMinter(webPoSignalOutput, $uint8Expr).then(function() {
                            $JS_INTERFACE.onMinterCreated();
                        }, function(err) {
                            $JS_INTERFACE.onInitError(String(err));
                        });
                    } catch (e) {
                        $JS_INTERFACE.onInitError(String(e));
                    }
                })();""",
                null
            )
        }
    }

    @JavascriptInterface
    fun onMinterCreated() {
        if (initResumed.compareAndSet(false, true)) {
            runCatching { initContinuation.resume(this) }
        }
    }

    @JavascriptInterface
    fun onInitError(error: String) {
        failInit(IllegalStateException(error))
    }

    suspend fun mintToken(identifier: String): String {
        if (isDead || closed) throw IllegalStateException("PoToken WebView unavailable")
        val key = requestCounter.incrementAndGet().toString()
        val u8Expr = bytesToUint8Expr(identifier.toByteArray(Charsets.UTF_8))
        return withTimeout(4_000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    tokenContinuations[key] = cont
                    cont.invokeOnCancellation {
                        tokenContinuations.remove(key)
                    }
                    webView.evaluateJavascript(
                        """(function() {
                            try {
                                obtainPoToken($u8Expr).then(function(u8) {
                                    $JS_INTERFACE.onTokenResult("$key", u8.join(","));
                                }, function(err) {
                                    $JS_INTERFACE.onTokenError("$key", String(err));
                                });
                            } catch (e) {
                                $JS_INTERFACE.onTokenError("$key", String(e));
                            }
                        })();""",
                        null
                    )
                }
            }
        }
    }

    @JavascriptInterface
    fun onTokenResult(key: String, csvBytes: String) {
        val cont = tokenContinuations.remove(key) ?: return
        runCatching {
            val bytes = csvBytes.split(",").map { it.trim().toInt().toByte() }.toByteArray()
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
        }.onSuccess { token ->
            runCatching { cont.resume(token) }
        }.onFailure { err ->
            runCatching { cont.resumeWithException(err) }
        }
    }

    @JavascriptInterface
    fun onTokenError(key: String, error: String) {
        tokenContinuations.remove(key)?.let { cont ->
            runCatching { cont.resumeWithException(IllegalStateException(error)) }
        }
    }

    private fun postBotguard(url: String, jsonBody: String, onSuccess: (String) -> Unit) {
        scope.launch(exceptionHandler) {
            val body = withContext(Dispatchers.IO) {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", YouTubeMetadataFetcher.WEB_UA)
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json+protobuf")
                    .header("x-goog-api-key", GOOGLE_API_KEY)
                    .header("x-user-agent", "grpc-web-javascript/0.1")
                    .post(jsonBody.toRequestBody("application/json+protobuf".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }
            if (body.isBlank()) {
                failInit(IllegalStateException("Empty BotGuard response from $url"))
            } else {
                onSuccess(body)
            }
        }
    }

    private fun parseChallengeData(raw: String): String {
        val scrambled = JSONArray(raw)
        val challenge = if (scrambled.length() > 1 && scrambled.opt(1) is String) {
            val rawBytes = decodeBase64Url(scrambled.getString(1))
            val descrambled = ByteArray(rawBytes.size) { i -> (rawBytes[i] + 97).toByte() }.toString(Charsets.UTF_8)
            JSONArray(descrambled)
        } else {
            scrambled.getJSONArray(0)
        }

        val interpJsArr = challenge.optJSONArray(1)
        var wrappedJs: String? = null
        if (interpJsArr != null) {
            for (i in 0 until interpJsArr.length()) {
                val s = interpJsArr.opt(i) as? String
                if (!s.isNullOrBlank()) {
                    wrappedJs = s
                    break
                }
            }
        }

        return JSONObject().apply {
            put("messageId", challenge.optString(0))
            put(
                "interpreterJavascript",
                JSONObject().put("privateDoNotAccessOrElseSafeScriptWrappedValue", wrappedJs ?: JSONObject.NULL)
            )
            put("interpreterHash", challenge.optString(3))
            put("program", challenge.optString(4))
            put("globalName", challenge.optString(5))
            put("clientExperimentsStateBlob", challenge.optString(7))
        }.toString()
    }

    private fun decodeBase64Url(raw: String): ByteArray {
        val normalized = raw.replace('-', '+').replace('_', '/').replace('.', '=')
        return Base64.decode(normalized, Base64.DEFAULT)
    }

    private fun bytesToUint8Expr(bytes: ByteArray): String {
        return "new Uint8Array([" + bytes.joinToString(",") { (it.toInt() and 0xFF).toString() } + "])"
    }

    private fun popAll(): List<Continuation<String>> {
        synchronized(tokenContinuations) {
            val copy = tokenContinuations.values.toList()
            tokenContinuations.clear()
            return copy
        }
    }

    private fun failInit(err: Throwable) {
        isDead = true
        popAll().forEach { runCatching { it.resumeWithException(err) } }
        close()
        if (initResumed.compareAndSet(false, true)) {
            runCatching { initContinuation.resumeWithException(err) }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        val err = IllegalStateException("PoToken WebView closed")
        popAll().forEach { runCatching { it.resumeWithException(err) } }
        scope.cancel()
        val destroy = {
            runCatching {
                webView.clearHistory()
                webView.loadUrl("about:blank")
                webView.removeAllViews()
                webView.destroy()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) destroy()
        else Handler(Looper.getMainLooper()).post { destroy() }
    }

    companion object {
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        private const val JS_INTERFACE = "PoTokenBridge"

        suspend fun create(context: Context, httpClient: OkHttpClient): PoTokenWebViewBridge {
            var created: PoTokenWebViewBridge? = null
            return try {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { cont ->
                        val bridge = PoTokenWebViewBridge(context, httpClient, cont)
                        created = bridge
                        cont.invokeOnCancellation {
                            Handler(Looper.getMainLooper()).post { bridge.close() }
                        }
                        bridge.start()
                    }
                }
            } catch (e: Exception) {
                withContext(NonCancellable + Dispatchers.Main) {
                    created?.close()
                }
                throw e
            }
        }
    }
}

class YouTubeCipherDeobfuscator(
    private val context: Context,
    private val httpClient: OkHttpClient
) {
    private val mutex = Mutex()
    private val nCache = ConcurrentHashMap<String, String>()
    private var loadedJsUrl: String? = null
    private var cipherWebView: CipherWebViewBridge? = null
    private var playerConfigs: Map<String, PlayerConfigEntry> = emptyMap()
    private var configsLoadedAtMs: Long = 0L

    data class PlayerConfigEntry(
        val sigExpr: String,
        val nClass: String
    )

    suspend fun resolveStreamUrl(
        rawUrl: String?,
        signatureCipher: String?,
        jsUrl: String?
    ): String? {
        if (!rawUrl.isNullOrBlank()) {
            return transformNParamIfNeeded(rawUrl, jsUrl)
        }
        if (signatureCipher.isNullOrBlank() || jsUrl.isNullOrBlank()) return null

        val params = parseQueryParams(signatureCipher)
        val encryptedSig = params["s"] ?: return null
        val sp = params["sp"] ?: "signature"
        val baseUrl = params["url"] ?: return null

        val decipheredSig = decipherSignature(encryptedSig, jsUrl) ?: return null
        val separator = if ('?' in baseUrl) "&" else "?"
        val signedUrl = "$baseUrl$separator${URLEncoder.encode(sp, "UTF-8")}=${URLEncoder.encode(decipheredSig, "UTF-8")}"
        return transformNParamIfNeeded(signedUrl, jsUrl)
    }

    private suspend fun transformNParamIfNeeded(url: String, jsUrl: String?): String {
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        val nValue = parsed.getQueryParameter("n")
        if (nValue.isNullOrBlank()) return url

        nCache[nValue]?.let { cached ->
            return replaceQueryParam(url, "n", cached)
        }
        if (jsUrl.isNullOrBlank()) return url

        val transformed = runCatching { transformN(nValue, jsUrl) }.getOrNull()
        if (!transformed.isNullOrBlank() && transformed != nValue) {
            nCache[nValue] = transformed
            return replaceQueryParam(url, "n", transformed)
        }
        return url
    }

    private suspend fun decipherSignature(encryptedSig: String, jsUrl: String): String? {
        return mutex.withLock {
            runCatching {
                withTimeout(10_000L) {
                    val bridge = ensureWebView(jsUrl) ?: return@withTimeout null
                    bridge.deobfuscateSig(encryptedSig)
                }
            }.getOrNull()
        }
    }

    private suspend fun transformN(nValue: String, jsUrl: String): String? {
        return mutex.withLock {
            runCatching {
                withTimeout(8_000L) {
                    val bridge = ensureWebView(jsUrl) ?: return@withTimeout null
                    bridge.transformN(nValue)
                }
            }.getOrNull()
        }
    }

    private suspend fun ensureWebView(jsUrl: String): CipherWebViewBridge? {
        val current = cipherWebView
        if (current != null && !current.isDead && loadedJsUrl == jsUrl) {
            return current
        }
        current?.close()
        cipherWebView = null
        loadedJsUrl = null

        val fullUrl = if (jsUrl.startsWith("http")) jsUrl else "https://music.youtube.com$jsUrl"
        val (playerJs, configs) = coroutineScope {
            val jsDeferred = async(Dispatchers.IO) {
                val req = Request.Builder().url(fullUrl).header("User-Agent", YouTubeMetadataFetcher.WEB_UA).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }
            val cfgDeferred = async(Dispatchers.IO) {
                withTimeoutOrNull(3_000L) { loadRemotePlayerConfigs() }.orEmpty()
            }
            jsDeferred.await() to cfgDeferred.await()
        }
        if (playerJs.isBlank()) return null

        val hash = Regex("""/player/([a-f0-9]{8})/""").find(fullUrl)?.groupValues?.getOrNull(1)
        val entry = hash?.let { configs[it] }
        val exports = buildExportStatements(playerJs, entry)
        if (exports.isEmpty()) return null

        val modifiedJs = injectExports(playerJs, exports)
        return CipherWebViewBridge.create(context.applicationContext, modifiedJs).also {
            cipherWebView = it
            loadedJsUrl = jsUrl
        }
    }

    private suspend fun loadRemotePlayerConfigs(): Map<String, PlayerConfigEntry> {
        val now = System.currentTimeMillis()
        if (playerConfigs.isNotEmpty() && (now - configsLoadedAtMs) < 6 * 3600 * 1000L) {
            return playerConfigs
        }
        val fetched = withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("https://raw.githubusercontent.com/ZemerTeam/zemer-cipher/master/library/src/main/assets/player_configs.json")
                    .header("User-Agent", "SonoraApp/1.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching emptyMap()
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val players = root.optJSONObject("players") ?: return@runCatching emptyMap()
                    val sigRe = Regex("""^[A-Za-z0-9_${'$'}]{1,8}\(\d+,\d+,INPUT\)$""")
                    val nClassRe = Regex("""^[A-Za-z0-9_${'$'}]{1,8}$""")
                    buildMap {
                        val keys = players.keys()
                        while (keys.hasNext()) {
                            val hash = keys.next()
                            val obj = players.optJSONObject(hash) ?: continue
                            val sig = obj.optString("sig", "")
                            val nClass = obj.optString("nClass", "")
                            if (sigRe.matches(sig) && nClassRe.matches(nClass)) {
                                val entry = PlayerConfigEntry(sigExpr = sig, nClass = nClass)
                                put(hash, entry)
                                val aliases = obj.optJSONArray("aliases")
                                if (aliases != null) {
                                    for (i in 0 until aliases.length()) {
                                        val alias = aliases.optString(i, "")
                                        if (alias.isNotBlank()) put(alias, entry)
                                    }
                                }
                            }
                        }
                    }
                }
            }.getOrDefault(emptyMap())
        }
        if (fetched.isNotEmpty()) {
            playerConfigs = fetched
            configsLoadedAtMs = now
        }
        return playerConfigs
    }

    private fun buildExportStatements(playerJs: String, entry: PlayerConfigEntry?): List<String> {
        val stmts = mutableListOf<String>()
        if (entry != null) {
            val sigBody = entry.sigExpr.replace("INPUT", "sig")
            stmts.add("window._cipherSigFunc = function(sig) { try { return $sigBody; } catch(e) { return null; } };")
            val nExpr = "(function(n){try{var u=new g.${entry.nClass}('https://x.googlevideo.com/videoplayback?n='+n,true);var t=u.get('n');return(t&&t!==n)?t:n;}catch(e){return n;}})(n)"
            stmts.add("window._nTransformFunc = function(n) { return $nExpr; };")
            return stmts
        }

        // Regex fallback for non-VM players
        val sigMatch = Regex("""&&\s*\(\s*[a-zA-Z0-9$]+\s*=\s*([a-zA-Z0-9$]+)\s*\(\s*(\d+)\s*,\s*decodeURIComponent""").find(playerJs)
        if (sigMatch != null) {
            val fn = sigMatch.groupValues[1]
            val arg = sigMatch.groupValues[2]
            stmts.add("window._cipherSigFunc = function(sig) { return $fn($arg, sig); };")
        } else {
            val legacySig = Regex("""\b[cs]\s*&&\s*[adf]\.set\([^,]+\s*,\s*encodeURIComponent\(([a-zA-Z0-9$]+)\(""").find(playerJs)
            if (legacySig != null) {
                val fn = legacySig.groupValues[1]
                stmts.add("window._cipherSigFunc = typeof $fn !== 'undefined' ? $fn : null;")
            }
        }

        val nMatch = Regex("""\.get\("n"\)\)&&\(b=([a-zA-Z0-9$]+)(?:\[(\d+)])?\(([a-zA-Z0-9])\)""").find(playerJs)
        if (nMatch != null) {
            val fn = nMatch.groupValues[1]
            val idx = nMatch.groupValues[2]
            val expr = if (idx.isNotBlank()) "$fn[$idx]" else fn
            stmts.add("window._nTransformFunc = typeof $fn !== 'undefined' ? $expr : null;")
        }
        return stmts
    }

    private fun injectExports(playerJs: String, exports: List<String>): String {
        val code = "; " + exports.joinToString(" ")
        val replaced = playerJs.replace("})(_yt_player);", "$code })(_yt_player);")
        return if (replaced != playerJs) replaced else "$playerJs\n$code"
    }

    private fun parseQueryParams(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        raw.split("&").forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(part.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                result[k] = v
            }
        }
        return result
    }

    private fun replaceQueryParam(url: String, key: String, newValue: String): String {
        val regex = Regex("""([?&])$key=[^&]*""")
        return if (regex.containsMatchIn(url)) {
            url.replaceFirst(regex, "$1$key=${URLEncoder.encode(newValue, "UTF-8")}")
        } else {
            val sep = if ('?' in url) "&" else "?"
            "$url$sep$key=${URLEncoder.encode(newValue, "UTF-8")}"
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private class CipherWebViewBridge private constructor(
    context: Context,
    private val initContinuation: Continuation<CipherWebViewBridge>
) {
    private val webView = WebView(context)
    private val initResumed = AtomicBoolean(false)
    private val reqIdGen = AtomicLong(0L)
    private val sigContinuations = Collections.synchronizedMap(HashMap<String, Continuation<String>>())
    private val nContinuations = Collections.synchronizedMap(HashMap<String, Continuation<String>>())
    @Volatile var isDead: Boolean = false
    @Volatile private var closed = false

    private var injectedJsBytes: ByteArray = ByteArray(0)

    init {
        webView.settings.apply {
            javaScriptEnabled = true
            userAgentString = YouTubeMetadataFetcher.WEB_UA
        }
        webView.addJavascriptInterface(this, "CipherBridge")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                return super.onConsoleMessage(m)
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse {
                val url = request?.url?.toString().orEmpty()
                if (url.endsWith("/sonora_player.js")) {
                    return WebResourceResponse(
                        "application/javascript",
                        "utf-8",
                        200,
                        "OK",
                        mapOf("Access-Control-Allow-Origin" to "*"),
                        ByteArrayInputStream(injectedJsBytes)
                    )
                }
                return WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    ByteArrayInputStream(ByteArray(0))
                )
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                isDead = true
                val err = IllegalStateException("Cipher WebView crashed")
                if (initResumed.compareAndSet(false, true)) {
                    runCatching { initContinuation.resumeWithException(err) }
                }
                synchronized(sigContinuations) {
                    sigContinuations.values.forEach { runCatching { it.resumeWithException(err) } }
                    sigContinuations.clear()
                }
                synchronized(nContinuations) {
                    nContinuations.values.forEach { runCatching { it.resumeWithException(err) } }
                    nContinuations.clear()
                }
                close()
                return true
            }
        }
    }

    private fun loadPlayerJs(modifiedJs: String) {
        injectedJsBytes = modifiedJs.toByteArray(Charsets.UTF_8)
        val html = """
            <!DOCTYPE html><html><head>
            <script>
            function runSig(sig, reqId) {
                try {
                    if (typeof window._cipherSigFunc !== 'function') {
                        CipherBridge.onSigErr(reqId, 'no_sig_fn');
                        return;
                    }
                    var out = window._cipherSigFunc(sig);
                    CipherBridge.onSigOk(reqId, String(out || ''));
                } catch (e) {
                    CipherBridge.onSigErr(reqId, String(e));
                }
            }
            function runN(nVal, reqId) {
                try {
                    if (typeof window._nTransformFunc !== 'function') {
                        CipherBridge.onNErr(reqId, 'no_n_fn');
                        return;
                    }
                    var out = window._nTransformFunc(nVal);
                    CipherBridge.onNOk(reqId, String(out || nVal));
                } catch (e) {
                    CipherBridge.onNErr(reqId, String(e));
                }
            }
            </script>
            <script src="https://music.youtube.com/sonora_player.js" onload="CipherBridge.onLoaded()" onerror="CipherBridge.onLoadErr('load_failed')"></script>
            </head><body></body></html>
        """.trimIndent()
        webView.loadDataWithBaseURL("https://music.youtube.com/", html, "text/html", "utf-8", null)
    }

    @JavascriptInterface
    fun onLoaded() {
        if (initResumed.compareAndSet(false, true)) {
            runCatching { initContinuation.resume(this) }
        }
    }

    @JavascriptInterface
    fun onLoadErr(msg: String) {
        if (initResumed.compareAndSet(false, true)) {
            runCatching { initContinuation.resumeWithException(IllegalStateException(msg)) }
        }
    }

    suspend fun deobfuscateSig(sig: String): String {
        val id = reqIdGen.incrementAndGet().toString()
        val escaped = JSONObject.quote(sig)
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                sigContinuations[id] = cont
                cont.invokeOnCancellation { sigContinuations.remove(id) }
                webView.evaluateJavascript("runSig($escaped, \"$id\");", null)
            }
        }
    }

    suspend fun transformN(nVal: String): String {
        val id = reqIdGen.incrementAndGet().toString()
        val escaped = JSONObject.quote(nVal)
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                nContinuations[id] = cont
                cont.invokeOnCancellation { nContinuations.remove(id) }
                webView.evaluateJavascript("runN($escaped, \"$id\");", null)
            }
        }
    }

    @JavascriptInterface
    fun onSigOk(id: String, value: String) {
        sigContinuations.remove(id)?.let { cont ->
            if (value.isNotBlank()) runCatching { cont.resume(value) }
            else runCatching { cont.resumeWithException(IllegalStateException("empty_sig")) }
        }
    }

    @JavascriptInterface
    fun onSigErr(id: String, err: String) {
        sigContinuations.remove(id)?.let { runCatching { it.resumeWithException(IllegalStateException(err)) } }
    }

    @JavascriptInterface
    fun onNOk(id: String, value: String) {
        nContinuations.remove(id)?.let { runCatching { it.resume(value) } }
    }

    @JavascriptInterface
    fun onNErr(id: String, err: String) {
        nContinuations.remove(id)?.let { runCatching { it.resumeWithException(IllegalStateException(err)) } }
    }

    fun close() {
        if (closed) return
        closed = true
        val err = IllegalStateException("Cipher WebView closed")
        synchronized(sigContinuations) {
            sigContinuations.values.forEach { runCatching { it.resumeWithException(err) } }
            sigContinuations.clear()
        }
        synchronized(nContinuations) {
            nContinuations.values.forEach { runCatching { it.resumeWithException(err) } }
            nContinuations.clear()
        }
        val destroy = {
            runCatching {
                webView.clearHistory()
                webView.loadUrl("about:blank")
                webView.removeAllViews()
                webView.destroy()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) destroy()
        else Handler(Looper.getMainLooper()).post { destroy() }
    }

    companion object {
        suspend fun create(context: Context, modifiedJs: String): CipherWebViewBridge {
            var created: CipherWebViewBridge? = null
            return try {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { cont ->
                        val wv = CipherWebViewBridge(context, cont)
                        created = wv
                        cont.invokeOnCancellation {
                            Handler(Looper.getMainLooper()).post { wv.close() }
                        }
                        wv.loadPlayerJs(modifiedJs)
                    }
                }
            } catch (e: Exception) {
                withContext(NonCancellable + Dispatchers.Main) {
                    created?.close()
                }
                throw e
            }
        }
    }
}
