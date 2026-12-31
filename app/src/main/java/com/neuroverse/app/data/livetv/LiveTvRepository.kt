package com.neuroverse.app.data.livetv

import android.util.Base64
import com.neuroverse.app.data.streaming.vega.VegaModules
import com.neuroverse.app.data.streaming.vega.VegaRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class LiveCategory(val title: String, val filter: String)

data class LiveChannel(
    val title: String,
    val image: String,
    val link: String,
    val tag: String
)

data class LiveTvStream(
    val url: String,
    val type: String,
    val headers: Map<String, String>,
    val clearKeys: Map<String, String>,
    val server: String
)

/**
 * Live TV channels and streams from the vega `liveTv` provider (IPTV-Org, TVGarden, Clown
 * IPTV, PlayBox, Sun NXT, ...), run through the same sandboxed JavaScript runtime the movie
 * providers use.
 */
@Singleton
class LiveTvRepository @Inject constructor(
    private val runtime: VegaRuntime,
    private val modules: VegaModules
) {
    private var cachedCategories: List<LiveCategory>? = null
    private val channelCache = ConcurrentHashMap<String, List<LiveChannel>>()

    suspend fun categories(): List<LiveCategory> = withContext(Dispatchers.IO) {
        cachedCategories?.let { return@withContext it }
        val code = module("catalog") ?: error("Live TV catalog is not available.")
        val result = runtime.invoke(
            moduleCode = code,
            providerValue = PROVIDER_VALUE,
            exportName = null,
            args = emptyMap(),
            sessionKey = SESSION_KEY,
            timeoutMs = 20_000L
        ).value.asMap()
        val list = (result?.rows("catalog").orEmpty() + result?.rows("genres").orEmpty())
            .mapNotNull { row ->
                val title = row.text("title")
                val filter = row.text("filter")
                if (title.isBlank() || filter.isBlank()) null else LiveCategory(title, filter)
            }
            .distinctBy { it.filter }
        if (list.isNotEmpty()) cachedCategories = list
        list
    }

    suspend fun channels(filter: String, page: Int): List<LiveChannel> = withContext(Dispatchers.IO) {
        val key = "$filter|$page"
        channelCache[key]?.let { return@withContext it }
        val code = module("posts") ?: error("Live TV channels are not available.")
        val rows = runtime.invoke(
            moduleCode = code,
            providerValue = PROVIDER_VALUE,
            exportName = "getPosts",
            args = mapOf("filter" to filter, "page" to page, "providerValue" to PROVIDER_VALUE),
            sessionKey = SESSION_KEY,
            timeoutMs = 30_000L
        ).value
        parseChannels(rows).also { if (it.isNotEmpty()) channelCache[key] = it }
    }

    suspend fun search(query: String, page: Int): List<LiveChannel> = withContext(Dispatchers.IO) {
        val code = module("posts") ?: error("Live TV channels are not available.")
        val rows = runtime.invoke(
            moduleCode = code,
            providerValue = PROVIDER_VALUE,
            exportName = "getSearchPosts",
            args = mapOf("searchQuery" to query, "page" to page, "providerValue" to PROVIDER_VALUE),
            sessionKey = SESSION_KEY,
            timeoutMs = 30_000L
        ).value
        parseChannels(rows)
    }

    suspend fun streams(link: String): List<LiveTvStream> = withContext(Dispatchers.IO) {
        val code = module("stream") ?: error("Live TV stream resolver is not available.")
        val rows = runtime.invoke(
            moduleCode = code,
            providerValue = PROVIDER_VALUE,
            exportName = "getStream",
            args = mapOf("link" to link, "type" to "movie"),
            sessionKey = SESSION_KEY,
            timeoutMs = 45_000L
        ).value
        rows(rows)
            .mapIndexedNotNull { index, row ->
                val url = row.text("link").ifBlank { row.text("url") }
                if (!url.startsWith("https://") && !url.startsWith("http://")) return@mapIndexedNotNull null
                val headers = (row["headers"] as? Map<*, *>)?.entries
                    ?.associate { it.key.toString() to it.value.toString() }
                    ?.filterKeys { it.isNotBlank() }
                    .orEmpty()
                val drm = row["drm"].asMap()
                val clearKeys = (drm?.get("clearKeys") as? Map<*, *>)?.entries
                    ?.associate { it.key.toString().trim() to it.value.toString().trim() }
                    ?.filterKeys { it.isNotBlank() }
                    ?.filterValues { it.isNotBlank() }
                    .orEmpty()
                LiveTvStream(
                    url = url,
                    type = row.text("type").ifBlank { if (url.contains(".mpd", true)) "mpd" else "m3u8" },
                    headers = headers,
                    clearKeys = clearKeys,
                    server = row.text("server").ifBlank { "Live TV" }
                )
            }
            .distinctBy { it.url }
    }

    private fun parseChannels(value: Any?): List<LiveChannel> = rows(value).mapNotNull { row ->
        val link = row.text("link")
        if (link.isBlank()) return@mapNotNull null
        val title = row.text("title").ifBlank { "Channel" }
        val image = row.text("image").ifBlank { row.text("logo") }
        LiveChannel(title = title, image = image, link = link, tag = row.text("tag"))
    }

    private suspend fun module(name: String): String? =
        modules.module(ENDPOINT, PROVIDER_VALUE, VERSION_CODE, name)

    private fun rows(value: Any?): List<Map<String, Any?>> =
        (value as? List<*>)?.mapNotNull { it.asMap() }.orEmpty()

    private fun Any?.asMap(): Map<String, Any?>? =
        (this as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }

    private fun Map<String, Any?>.text(key: String): String =
        this[key]?.toString()?.takeUnless { it == "null" }?.trim().orEmpty()

    private fun Map<String, Any?>.rows(key: String): List<Map<String, Any?>> =
        (this[key] as? List<*>)?.mapNotNull { it.asMap() }.orEmpty()

    companion object {
        const val ENDPOINT = "https://raw.githubusercontent.com/Zenda-Cross/vega-providers/refs/heads/main"
        const val PROVIDER_VALUE = "liveTv"
        const val VERSION_CODE = 1
        const val SESSION_KEY = "vega:$ENDPOINT:$PROVIDER_VALUE"
        const val DEFAULT_FILTER = "iptvorg:country:in"

        /** Shares the channel as route arguments: title, link and logo, base64url encoded. */
        fun encodeChannel(channel: LiveChannel): String {
            val payload = listOf(channel.title, channel.link, channel.image).joinToString("\n")
            return Base64.encodeToString(payload.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }

        /** Decodes [encodeChannel]; tolerant of a payload that lost its padding in navigation. */
        fun decodeChannel(payload: String): LiveChannel? = runCatching {
            val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
            val parts = String(Base64.decode(padded, Base64.URL_SAFE), Charsets.UTF_8).split("\n")
            if (parts.size < 2 || parts[1].isBlank()) return null
            LiveChannel(
                title = parts[0].ifBlank { "Live TV" },
                link = parts[1],
                image = parts.getOrNull(2).orEmpty(),
                tag = "LIVE"
            )
        }.getOrNull()
    }
}
