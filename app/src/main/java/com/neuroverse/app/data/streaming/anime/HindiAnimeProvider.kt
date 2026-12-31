package com.neuroverse.app.data.streaming.anime

import com.neuroverse.app.data.streaming.hosters.HosterExtractors
import com.neuroverse.app.data.streaming.providers.WebEmbedResolver
import com.neuroverse.app.domain.model.HLS_MIME_TYPE
import com.neuroverse.app.domain.model.MediaIdentity
import com.neuroverse.app.domain.model.StreamAudio
import com.neuroverse.app.domain.model.StreamQuality
import com.neuroverse.app.domain.model.VideoServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/**
 * HindiAnime (hindianime.site): a Hindi-dubbed anime catalog keyed by TMDB-derived slugs.
 *
 * The title and its slug come from [HindiAnimeCatalog], which also decides which anime titles
 * Home and search show. Each title's `/extracted/<slug>.json` gives its episodes and the servers
 * the site plays them from. Every server is a Hindi-dubbed route: the primary is the site's own
 * zero-ad player (`/api/clean-abyss?v=...`, answered with `{success, streamUrl, type}`), with
 * StreamTape or an embed page as backups.
 *
 * Undocumented behaviour relied on: the catalog and details APIs answer unauthenticated JSON;
 * clean-abyss answers `{success, streamUrl, type}` where `type` is `direct`, `hls` or an iframe
 * URL to sniff; `resolve-stream` turns a StreamTape page URL into a `get_video` link.
 */
class HindiAnimeProvider(
    spec: AnimeSiteSpec,
    private val catalog: HindiAnimeCatalog,
    private val client: OkHttpClient,
    private val json: Json,
    private val hosters: HosterExtractors,
    private val webEmbed: WebEmbedResolver
) : com.neuroverse.app.data.streaming.StreamProvider {
    override val id: String = "anime-${spec.id}"
    override val displayName: String = spec.name
    override val priority: Int = spec.priority
    override val isEnabled: Boolean = true

    /** Catalog and details are quick, but embed pages load many scripts before the video appears. */
    override val timeoutMs: Long = 45_000L

    private val siteName: String = spec.name
    private val base: String = spec.baseUrl.trimEnd('/')
    private val detailCache = ConcurrentHashMap<String, TitleDetails>()

    override suspend fun resolve(identity: MediaIdentity): Result<List<VideoServer>> = runCatching {
        if (identity.tmdbType !in setOf("movie", "tv")) return@runCatching emptyList()
        val title = catalogTitle(identity) ?: return@runCatching emptyList()
        withContext(Dispatchers.IO) { streamsFor(title, identity) }
    }

    private suspend fun catalogTitle(identity: MediaIdentity): HindiAnimeTitle? {
        val matcher = catalog.matcher() ?: return null
        val isMovie = identity.tmdbType == "movie"
        return matcher.match(identity.title, isMovie)
            ?: identity.originalTitle?.let { matcher.match(it, isMovie) }
    }

    private suspend fun streamsFor(title: HindiAnimeTitle, identity: MediaIdentity): List<VideoServer> {
        val details = details(title.slug) ?: return emptyList()
        val episode = details.episodes.firstOrNull { it.episode == identity.episode && it.season == identity.season }
            ?: details.episodes.firstOrNull { it.episode == identity.episode }
            ?: return emptyList()
        if (episode.servers.isEmpty()) return emptyList()
        return coroutineScope {
            // Every server is tried at once. Once one has produced a stream, wait only a short
            // grace for the rest (the source list can show more), then stop the slow sniffs: a
            // working stream now beats a complete list later.
            val results = Channel<List<VideoServer>>(Channel.UNLIMITED)
            val jobs = episode.servers.map { candidate ->
                launch {
                    results.trySend(runCatching { resolveCandidate(candidate, identity) }.getOrNull().orEmpty())
                }
            }
            val found = mutableListOf<VideoServer>()
            var firstFoundAt = 0L
            var completed = 0
            while (completed < episode.servers.size) {
                val wait = if (firstFoundAt == 0L) {
                    Long.MAX_VALUE
                } else {
                    (GRACE_AFTER_FIRST_MS - (System.currentTimeMillis() - firstFoundAt)).coerceAtLeast(0L)
                }
                val batch = if (firstFoundAt == 0L) results.receive() else withTimeoutOrNull(wait) { results.receive() }
                if (batch == null) break
                completed++
                if (batch.isNotEmpty()) {
                    found += batch
                    if (firstFoundAt == 0L) firstFoundAt = System.currentTimeMillis()
                }
            }
            jobs.forEach { it.cancel() }
            found
        }
    }

    private suspend fun resolveCandidate(candidate: ServerCandidate, identity: MediaIdentity): List<VideoServer> {
        val url = candidate.url
        return when {
            url.startsWith("/api/clean-abyss") -> {
                cleanAbyss(url)?.let { resolved -> listOf(server(resolved, candidate, identity)) }
                    ?: abyssSniff(url, candidate, identity)
            }
            url.contains("abyssplayer.com/") -> abyssSniff(url, candidate, identity)
            "streamtape.com/" in url -> {
                resolveStream(url)?.let { resolved -> listOf(server(resolved, candidate, identity)) }.orEmpty()
            }
            hosters.supports(url) -> {
                hosters.extract(url, "$base/").map { stream ->
                    VideoServer(
                        id = "$id-${identity.cacheKey}-${stream.url.hashCode()}",
                        providerId = id,
                        providerName = siteName,
                        name = "${candidate.name.ifBlank { stream.host }} · Hindi",
                        url = stream.url,
                        quality = stream.quality,
                        audio = StreamAudio.DUB,
                        headers = stream.headers,
                        audioLanguage = "Hindi"
                    )
                }
            }
            url.startsWith("http") -> sniffServer(url, candidate, identity)
            else -> emptyList()
        }
    }

    private fun server(resolved: ResolvedStream, candidate: ServerCandidate, identity: MediaIdentity): VideoServer {
        val isHls = resolved.type == "hls" || resolved.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        return VideoServer(
            id = "$id-${identity.cacheKey}-${resolved.url.hashCode()}",
            providerId = id,
            providerName = siteName,
            name = "${candidate.name.ifBlank { "Hindi" }} · ${candidate.audioLabel ?: "Hindi"}",
            url = resolved.url,
            quality = StreamQuality.UNKNOWN,
            audio = StreamAudio.DUB,
            mimeType = if (isHls) HLS_MIME_TYPE else null,
            audioLanguage = "Hindi",
            headers = mapOf("Referer" to "$base/", "Origin" to base)
        )
    }

    private suspend fun sniffServer(url: String, candidate: ServerCandidate, identity: MediaIdentity): List<VideoServer> {
        return webEmbed.sniffDirect(
            id = "$id-${url.hashCode()}",
            name = candidate.name,
            providerName = siteName,
            embedUrl = url,
            referer = "$base/",
            timeoutMs = EMBED_TIMEOUT_MS
        ).map { it.copy(audio = StreamAudio.DUB, audioLanguage = "Hindi") }
    }

    /**
     * The site's own clean player (`/api/clean-abyss?v=...`) is a thin wrapper around Abyss.to's
     * player at `play.abyssplayer.com/<id>`. When the wrapper is down (or slow) the player still
     * works when framed: it only redirects away when opened as the top-level page, so it is
     * sniffed through a wrapper page on the embed origin it expects.
     */
    private suspend fun abyssSniff(path: String, candidate: ServerCandidate, identity: MediaIdentity): List<VideoServer> {
        val abyssId = Regex("""[?&]v=([A-Za-z0-9_-]+)""").find(path)?.groupValues?.get(1)
            ?: path.substringAfterLast("abyssplayer.com/").substringBefore('?').substringBefore('/')
                .takeIf { it.isNotBlank() }
            ?: return emptyList()
        return webEmbed.sniffIframe(
            id = "$id-${identity.cacheKey}-abyss-$abyssId",
            name = candidate.name.ifBlank { "Hindi" },
            providerName = siteName,
            embedUrl = "https://play.abyssplayer.com/$abyssId",
            pageUrl = ABYSS_FRAME_ORIGIN,
            timeoutMs = EMBED_TIMEOUT_MS
        ).map { it.copy(audio = StreamAudio.DUB, audioLanguage = "Hindi") }
    }

    private suspend fun cleanAbyss(path: String): ResolvedStream? {
        val absolute = if (path.startsWith("http")) path else "$base$path"
        return runCatching {
            val body = client.fetch(absolute, mapOf("Referer" to "$base/", "Accept" to "application/json"))
            val root = json.parseToJsonElement(body).jsonObject
            val ok = root["success"]?.jsonPrimitive?.booleanOrNull
                ?: (root["success"]?.jsonPrimitive?.contentOrNull == "true")
            if (!ok) return null
            val streamUrl = root["streamUrl"]?.jsonPrimitive?.contentOrNull ?: return null
            val type = root["type"]?.jsonPrimitive?.contentOrNull ?: "direct"
            when {
                type == "hls" || streamUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ->
                    ResolvedStream(streamUrl, "hls")
                type == "direct" || streamUrl.substringBefore('?').endsWith(".mp4", ignoreCase = true) ->
                    ResolvedStream(streamUrl, "direct")
                else -> ResolvedStream(streamUrl, type)
            }
        }.getOrNull()
    }

    private suspend fun resolveStream(url: String): ResolvedStream? {
        val absolute = "$base/api/resolve-stream?url=${url.urlEncoded()}"
        return runCatching {
            val body = client.fetch(absolute, mapOf("Referer" to "$base/", "Accept" to "application/json"))
            val root = json.parseToJsonElement(body).jsonObject
            val streamUrl = root["streamUrl"]?.jsonPrimitive?.contentOrNull ?: return null
            ResolvedStream(streamUrl, if (streamUrl.contains(".m3u8")) "hls" else "direct")
        }.getOrNull()
    }

    // region Details

    private suspend fun details(slug: String): TitleDetails? {
        detailCache[slug]?.let { return it }
        return runCatching {
            val body = client.fetch(
                "$base/extracted/${slug.urlEncoded()}.json",
                mapOf("Accept" to "application/json", "Referer" to "$base/")
            )
            val root = json.parseToJsonElement(body).jsonObject
            val episodes = (root["episodes"] as? JsonArray).orEmpty().mapNotNull { it.jsonObject.toEpisode() }
            if (episodes.isEmpty()) return null
            TitleDetails(episodes).also { detailCache[slug] = it }
        }.getOrNull()
    }

    private fun JsonObject.toEpisode(): Episode? {
        val number = this["episode"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return null
        val season = this["season"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1
        val servers = (this["servers"] as? JsonArray).orEmpty().mapNotNull { element ->
            val server = element.jsonObject
            val url = server["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            ServerCandidate(
                name = server["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                url = url,
                audioLabel = server["langLabel"]?.jsonPrimitive?.contentOrNull
            )
        }
        return Episode(season, number, servers)
    }

    // endregion

    private data class TitleDetails(val episodes: List<Episode>)

    private data class Episode(val season: Int, val episode: Int, val servers: List<ServerCandidate>)

    private data class ServerCandidate(val name: String, val url: String, val audioLabel: String?)

    private data class ResolvedStream(val url: String, val type: String)

    private companion object {
        /** Embed pages load several third-party scripts before the media request appears. */
        const val EMBED_TIMEOUT_MS = 30_000L
        /** How long to keep waiting for the other servers after the first stream arrived. */
        const val GRACE_AFTER_FIRST_MS = 2_000L
        const val ABYSS_FRAME_ORIGIN = "https://filesforever.link/"
    }
}
