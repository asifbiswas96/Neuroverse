package com.neuroverse.app.data.streaming.vega

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

data class VegaExecutionResult(
    val value: Any?,
    val state: Map<String, Any?>
)

/**
 * Runs vega provider modules (`getPosts`, `getMeta`, `getEpisodes`, `getStream`, ...) in an
 * isolated WebView worker, bridged over JSON messages.
 *
 * The sandbox page has no network access of its own: every fetch, cookie read, crypto call
 * and key-value access comes back here through [handleRpc].
 */
@Singleton
class VegaRuntime @Inject constructor(
    @ApplicationContext private val appContext: Context
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startLock = Mutex()
    private val challengeLock = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<VegaExecutionResult>>()
    private val owners = ConcurrentHashMap<String, String>()
    private val requestCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val keyValueLock = Any()

    @Volatile
    private var ready = CompletableDeferred<Unit>()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var urlsCache: JSONObject? = null
    private var legacyUrlsCache: JSONObject? = null

    suspend fun invoke(
        moduleCode: String,
        providerValue: String,
        exportName: String? = null,
        args: Map<String, Any?> = emptyMap(),
        state: Map<String, Any?> = emptyMap(),
        sessionKey: String = providerValue,
        timeoutMs: Long = 60_000L
    ): VegaExecutionResult {
        ensureStarted()
        require(moduleCode.length <= 2_000_000) { "Provider module exceeds 2 MB." }
        val token = UUID.randomUUID().toString()
        owners[token] = sessionKey
        requestCounts[token] = AtomicInteger()
        val result = CompletableDeferred<VegaExecutionResult>()
        pending[token] = result

        val frame = JSONObject()
            .put("type", "invoke")
            .put("token", token)
            .put("moduleCode", moduleCode)
            .put("exportName", exportName ?: JSONObject.NULL)
            .put("args", toJsonObject(args))
            .put("state", toJsonObject(state))
            .put("timeoutMs", timeoutMs)
        return try {
            send(frame)
            withTimeoutOrNull(timeoutMs + 5_000) { result.await() }
                ?: error("Provider response timed out.")
        } catch (cancelled: CancellationException) {
            error("Provider cancelled.")
        } finally {
            if (!result.isCompleted) {
                send(JSONObject().put("type", "cancel").put("token", token))
            }
            pending.remove(token)
            owners.remove(token)
            requestCounts.remove(token)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureStarted() {
        if (webView != null && ready.isCompleted) return
        startLock.withLock {
            if (webView == null) {
                ready = CompletableDeferred()
                withContext(Dispatchers.Main.immediate) {
                    webView = createWebView()
                    webView?.loadUrl(SANDBOX + "provider-sandbox.html")
                }
            }
        }
        withTimeoutOrNull(15_000) { ready.await() } ?: error("Provider engine did not become ready.")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(appContext).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = false
        settings.allowFileAccess = false
        settings.blockNetworkLoads = true
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        addJavascriptInterface(this@VegaRuntime, "Vega")
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val asset = when (request.url.toString()) {
                    SANDBOX + "provider-sandbox.html" -> "text/html" to "vega/provider-sandbox.html"
                    SANDBOX + "provider-runtime.js" -> "application/javascript" to "vega/provider-runtime.js"
                    else -> return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), null)
                }
                val policy = "default-src 'none'; script-src 'self' 'unsafe-inline' 'unsafe-eval' blob:; worker-src blob:; connect-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'"
                return WebResourceResponse(asset.first, "utf-8", 200, "OK", mapOf("Content-Security-Policy" to policy), appContext.assets.open(asset.second))
            }
        }
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
    }

    @JavascriptInterface
    fun postMessage(raw: String) {
        if (raw.length > 8 * 1024 * 1024) return
        scope.launch {
            val frame = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return@launch
            }
            when (frame.optString("type")) {
                "ready" -> ready.complete(Unit)
                "result" -> handleResult(frame)
                "rpc" -> handleRpc(frame)
            }
        }
    }

    private fun handleResult(frame: JSONObject) {
        val token = frame.optString("token")
        val deferred = pending[token] ?: return
        val error = frame.optString("error")
        if (error.isNotBlank() && error != "null") {
            deferred.completeExceptionally(IllegalStateException(error))
            return
        }
        val saved = frame.optJSONObject("state")
        if (saved != null && saved.toString().toByteArray().size > 256_000) {
            deferred.completeExceptionally(IllegalStateException("Provider state exceeds 256 KB."))
            return
        }
        deferred.complete(VegaExecutionResult(jsonValue(frame.opt("result")), saved?.let(::toMap).orEmpty()))
    }

    private suspend fun handleRpc(frame: JSONObject) {
        val token = frame.optString("token")
        val owner = owners[token] ?: return
        val requests = requestCounts[token] ?: return
        val id = frame.optInt("id")
        val operation = frame.optString("operation")
        val args = frame.optJSONObject("args") ?: JSONObject()
        try {
            require(requests.incrementAndGet() <= 256) { "Provider request limit reached." }
            val result = when (operation) {
                "fetch" -> VegaHttp.fetch(args, owner)
                "getBaseUrl" -> getBaseUrl(args.optString("providerValue"))
                "crypto" -> crypto(args)
                "openWebView" -> openWebView(args, owner)
                "getCookies" -> VegaHttp.cookieMap(owner, args.getString("url"))
                "kvStore" -> providerKeyValueStore(owner, args)
                else -> error("Unsupported provider operation: $operation")
            }
            send(JSONObject().put("type", "rpc-result").put("token", token).put("id", id).put("result", wrapJson(result)))
        } catch (failure: Exception) {
            send(
                JSONObject().put("type", "rpc-result").put("token", token).put("id", id)
                    .put("error", failure.localizedMessage ?: "Provider request failed")
            )
        }
    }

    private fun providerKeyValueStore(owner: String, args: JSONObject): Any? = synchronized(keyValueLock) {
        val storeName = "vega-provider-kv-${sha256(owner).take(32)}"
        val preferences = appContext.getSharedPreferences(storeName, Context.MODE_PRIVATE)
        val action = args.optString("action")
        val key = args.optString("key")
        require(key.length in 1..512 && !key.startsWith("__")) { "Invalid provider key-value key." }
        val valueKey = "value:$key"
        when (action) {
            "get" -> preferences.getString(valueKey, null)?.let { encoded ->
                JSONObject(encoded).let { jsonValue(it.opt("value")) }
            }
            "set" -> {
                val encoded = JSONObject().put("value", args.opt("value")).toString()
                require(encoded.toByteArray(Charsets.UTF_8).size <= 256_000) { "Provider key-value item exceeds 256 KB." }
                require(preferences.all.keys.count { it.startsWith("value:") } < MAX_PROVIDER_KV_ITEMS || preferences.contains(valueKey)) {
                    "Provider key-value store is full."
                }
                check(preferences.edit().putString(valueKey, encoded).commit()) { "Could not save provider state." }
                true
            }
            "delete" -> preferences.edit().remove(valueKey).commit()
            "keys" -> preferences.all.keys.filter { it.startsWith("value:") }.map { it.removePrefix("value:") }
            "clear" -> {
                check(preferences.edit().clear().commit()) { "Could not clear provider state." }
                true
            }
            else -> error("Unsupported provider key-value operation.")
        }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private suspend fun getBaseUrl(providerValue: String): String {
        val urls = urlsCache ?: fetchJsonObject(URLS_ENDPOINT).also { urlsCache = it }
        val current = urls.keys().asSequence()
            .firstOrNull { it.equals(providerValue, ignoreCase = true) }
            ?.let { urls.optJSONObject(it)?.optString("url") }
            .orEmpty()
        if (current.isNotBlank()) return current
        val legacy = legacyUrlsCache ?: fetchJsonObject(LEGACY_URLS_ENDPOINT).also { legacyUrlsCache = it }
        return legacy.keys().asSequence()
            .firstOrNull { it.equals(providerValue, ignoreCase = true) }
            ?.let { legacy.optJSONObject(it)?.optString("url") }
            .orEmpty()
    }

    private suspend fun crypto(args: JSONObject): Any = withContext(Dispatchers.Default) {
        when (args.optString("method")) {
            "digestStringAsync" -> {
                val name = when (args.optString("algorithm", "SHA-256").uppercase()) {
                    "MD5" -> "MD5"
                    "SHA-1", "SHA1" -> "SHA-1"
                    "SHA-256", "SHA256" -> "SHA-256"
                    "SHA-384", "SHA384" -> "SHA-384"
                    "SHA-512", "SHA512" -> "SHA-512"
                    else -> error("Unsupported digest algorithm.")
                }
                val bytes = MessageDigest.getInstance(name).digest(args.optString("data").toByteArray(Charsets.UTF_8))
                if (args.optJSONObject("options")?.optString("encoding") == "base64") {
                    Base64.encodeToString(bytes, Base64.NO_WRAP)
                } else {
                    bytes.joinToString("") { byte -> "%02x".format(byte) }
                }
            }
            "getRandomBytesAsync" -> {
                val count = args.optInt("byteCount")
                require(count in 1..1024) { "byteCount must be between 1 and 1024." }
                val bytes = ByteArray(count)
                SecureRandom().nextBytes(bytes)
                Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
            else -> error("Unsupported provider crypto operation.")
        }
    }

    /**
     * Resolves a provider's Cloudflare/cookie wall in a hidden WebView. The page is loaded with
     * the provider's own cookie jar, and once the requested cookie (or the page) is done the
     * cookies are handed back to the provider script.
     */
    private suspend fun openWebView(args: JSONObject, owner: String): Map<String, Any?> = challengeLock.withLock {
        val url = VegaHttp.url(args.getString("url"))
        require(url.isHttps && VegaHttp.isPublicDestination(url.toString())) { "Provider challenge must use a public HTTPS URL." }
        val options = args.optJSONObject("options") ?: JSONObject()
        val waitForCookie = options.optString("waitForCookie").takeIf { it.isNotBlank() && it != "null" }
        require(waitForCookie == null || waitForCookie.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid verification cookie name." }
        val existingCookies = VegaHttp.cookieHeader(owner, url.toString())
        if (!options.optBoolean("force") && waitForCookie != null && existingCookies.split(';').any {
                it.substringBefore('=').trim() == waitForCookie && it.substringAfter('=', "").isNotBlank()
            }
        ) {
            return@withLock mapOf(
                "data" to "",
                "cookies" to existingCookies,
                "cookie" to existingCookies,
                "userAgent" to MOBILE_USER_AGENT,
                "url" to url.toString(),
            )
        }
        if (options.optBoolean("force") && waitForCookie != null) VegaHttp.removeCookie(owner, url.toString(), waitForCookie)
        val result = withTimeoutOrNull(45_000L) {
            loadChallenge(url.toString(), waitForCookie, options)
        } ?: error("Provider verification timed out.")
        val cookies = result.first
        val finalUrl = result.second
        if (cookies.isNotBlank()) runCatching { VegaHttp.importCookies(owner, finalUrl, cookies) }
        val combined = listOf(existingCookies, cookies).filter { it.isNotBlank() }.joinToString("; ")
        mapOf(
            "data" to "",
            "cookies" to combined,
            "cookie" to combined,
            "userAgent" to MOBILE_USER_AGENT,
            "url" to finalUrl,
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun loadChallenge(
        url: String,
        waitForCookie: String?,
        options: JSONObject
    ): Pair<String, String> {
        val done = CompletableDeferred<Pair<String, String>>()
        var view: WebView? = null
        var poll: Runnable? = null
        withContext(Dispatchers.Main.immediate) {
            val created = WebView(appContext)
            view = created
            val headerAgent = options.optJSONObject("headers")?.keys()?.asSequence()
                ?.firstOrNull { it.equals("user-agent", true) }
                ?.let { options.optJSONObject("headers")?.optString(it).orEmpty() }
                ?.takeIf { it.isNotBlank() } ?: MOBILE_USER_AGENT
            created.settings.javaScriptEnabled = true
            created.settings.domStorageEnabled = true
            created.settings.allowFileAccess = false
            created.settings.allowContentAccess = false
            created.settings.javaScriptCanOpenWindowsAutomatically = false
            created.settings.userAgentString = headerAgent
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(created, true)
            created.webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, finishedUrl: String) {
                    if (waitForCookie == null && !done.isCompleted) {
                        val cookies = CookieManager.getInstance().getCookie(finishedUrl).orEmpty()
                        done.complete(cookies to finishedUrl)
                    }
                }
            }
            created.loadUrl(url)
            val polling = object : Runnable {
                override fun run() {
                    if (done.isCompleted) return
                    val cookies = CookieManager.getInstance().getCookie(url).orEmpty()
                    if (waitForCookie != null && cookies.split(';').any {
                            it.substringBefore('=').trim() == waitForCookie && it.substringAfter('=', "").isNotBlank()
                        }
                    ) {
                        done.complete(cookies to url)
                    } else {
                        mainHandler.postDelayed(this, 700)
                    }
                }
            }
            poll = polling
            mainHandler.postDelayed(polling, 700)
        }
        return try {
            done.await()
        } finally {
            withContext(Dispatchers.Main.immediate) {
                poll?.let { mainHandler.removeCallbacks(it) }
                view?.stopLoading()
                view?.destroy()
            }
        }
    }

    private fun send(frame: JSONObject) {
        val encoded = Base64.encodeToString(frame.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val script = "window.__sandboxReceive('$encoded');true;"
        mainHandler.post { webView?.evaluateJavascript(script, null) }
    }

    fun destroy() {
        mainHandler.post {
            webView?.removeJavascriptInterface("Vega")
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
        pending.values.forEach { it.cancel() }
        pending.clear()
    }

    private suspend fun fetchJsonObject(address: String): JSONObject = withContext(Dispatchers.IO) {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            require(connection.responseCode in 200..299) { "Provider configuration request failed (HTTP ${connection.responseCode})." }
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun jsonValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> toMap(value)
        is JSONArray -> (0 until value.length()).map { jsonValue(value.opt(it)) }
        else -> value
    }

    private fun toMap(value: JSONObject): Map<String, Any?> = buildMap {
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            put(key, jsonValue(value.opt(key)))
        }
    }

    private fun toJsonObject(value: Map<String, Any?>): JSONObject = JSONObject().apply {
        value.forEach { (key, item) -> put(key, wrapJson(item)) }
    }

    private fun wrapJson(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is JSONObject, is JSONArray, is String, is Number, is Boolean -> value
        is Map<*, *> -> JSONObject().apply {
            value.forEach { (key, item) -> put(key.toString(), wrapJson(item)) }
        }
        is Iterable<*> -> JSONArray().apply { value.forEach { put(wrapJson(it)) } }
        is Array<*> -> JSONArray().apply { value.forEach { put(wrapJson(it)) } }
        else -> value.toString()
    }

    private companion object {
        const val SANDBOX = "https://provider-sandbox.invalid/"
        const val URLS_ENDPOINT = "https://raw.githubusercontent.com/Zenda-Cross/vega-providers/refs/heads/main/urls.json"
        const val LEGACY_URLS_ENDPOINT = "https://raw.githubusercontent.com/d0x-dev/airflix-providers/refs/heads/main/urls.json"
        const val MAX_PROVIDER_KV_ITEMS = 2048
        const val MOBILE_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
