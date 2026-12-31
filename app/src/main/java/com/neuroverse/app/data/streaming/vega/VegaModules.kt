package com.neuroverse.app.data.streaming.vega

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloads and caches one vega provider's JavaScript modules (`posts`, `meta`, `episodes`,
 * `stream`) from its repository, e.g.
 * `https://raw.githubusercontent.com/Zenda-Cross/vega-providers/refs/heads/main/dist/drive/posts.js`.
 *
 * Files live under files/vega-modules/<endpoint>/<provider>/<versionCode>/; bumping the
 * extension's versionCode in the catalog makes the next resolve download fresh modules.
 */
@Singleton
class VegaModules @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun module(endpoint: String, providerValue: String, versionCode: Int, name: String): String? =
        withContext(Dispatchers.IO) {
            val base = endpoint.trimEnd('/')
            if (!base.startsWith("https://") || providerValue.isBlank()) return@withContext null
            val dir = File(File(File(cacheRoot(), endpointKey(base)), safe(providerValue)), versionCode.toString())
            val file = File(dir, "$name.js")
            if (file.isFile && file.length() > 0) return@withContext runCatching { file.readText() }.getOrNull()
            val lock = locks.getOrPut("$base|$providerValue|$versionCode|$name") { Mutex() }
            lock.withLock {
                if (file.isFile && file.length() > 0) return@withLock runCatching { file.readText() }.getOrNull()
                val url = "$base/dist/${encodeSegment(providerValue)}/$name.js"
                val body = fetch(url) ?: return@withLock null
                if (body.isBlank()) return@withLock null
                runCatching {
                    dir.mkdirs()
                    val tmp = File(dir, "$name.js.tmp")
                    tmp.writeText(body)
                    if (!tmp.renameTo(file)) {
                        file.writeText(body)
                        tmp.delete()
                    }
                }.getOrNull()
                body
            }
        }

    /** Fetches a provider module's version header comment, if present. */
    private fun fetch(url: String): String? = runCatching {
        val request = Request.Builder().url(url).header("User-Agent", "NeuroVerse").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body?.string()
        }
    }.getOrNull()

    private fun cacheRoot(): File = File(context.filesDir, "vega-modules").apply { mkdirs() }

    private fun endpointKey(endpoint: String): String =
        MessageDigest.getInstance("SHA-256").digest(endpoint.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    private fun safe(value: String): String = value.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun encodeSegment(value: String): String = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
