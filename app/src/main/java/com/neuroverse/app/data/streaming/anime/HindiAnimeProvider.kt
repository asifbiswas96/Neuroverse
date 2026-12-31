package com.neuroverse.app.data.streaming.anime

import com.neuroverse.app.data.streaming.hosters.HosterExtractors
import com.neuroverse.app.data.streaming.providers.WebEmbedResolver
import com.neuroverse.app.domain.model.HLS_MIME_TYPE
import com.neuroverse.app.domain.model.MediaIdentity
import com.neuroverse.app.domain.model.StreamAudio
import com.neuroverse.app.domain.model.StreamQuality
import com.neuroverse.app.domain.model.VideoServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * HindiAnime (hindianime.site): a Hindi-dubbed anime catalog keyed by TMDB-derived slugs.
 *
 * The site's `/api/catalog` lists every title it carries and each title's `/extracted/<slug>.json`
 * gives its episodes and the servers the site plays them from. Every server is a Hindi-dubbed
 * route: the primary is the site's own zero-ad player (`/api/clean-abyss?v=...`, answered with
 * `{success, streamUrl, type}`), with StreamTape or an embed page as backups.
 *
 * Titles are matched to TMDB by normalized name, since the catalog carries no TMDB or AniList id;
 * the year breaks a tie when several titles share a name.
 *
 * Undocumented behaviour relied on: the catalog and details APIs answer unauthenticated JSON;
 * clean-abyss answers `{success, streamUrl, type}` where `type` is `direct`, `hls` or an iframe
 * URL to sniff; `resolve-stream` turns a StreamTape page URL into a `get_video` link.
 */
class HindiAnimeProvider(
    spec: AnimeSiteSpec,
    private val client: OkHttpClient,
    private val json: Json,
    private val hosters: HosterExtractors,
    private val webEmbed: WebEmbedResolver
) : com.neuroverse.app.data.streaming.StreamProvider {
    override val id: String = "anime-${spec.id}"
    override val displayName: String = spec.name
    override val priority: Int = spec.priority
    override val isEnabled: Boolean = true

    private val siteName: String = spec.name
    private val base: String = spec.baseUrl.trimEnd('/')
    private val detailCache = ConcurrentHashMap<String, TitleDetails>()

    @Volatile
    private var catalogTitles: List<CatalogTitle>? = null
    @Volatile
    private var catalogFetchedAt = 0L

    override suspend fun resolve(identity: MediaIdentity): Result<List<VideoServer>> = runCatching {
        if (identity.tmdbType !in setOf("movie", "tv")) return@runCatching emptyList()
        val title = catalogTitle(identity) ?: return@runCatching emptyList()
        withContext(Dispatchers.IO) { streamsFor(title, identity) }
    }

    private suspend fun streamsFor(title: CatalogTitle, identity: MediaIdentity): List<VideoServer> {
        val details = details(title) ?: return emptyList()
        val episode = details.episodes.firstOrNull { it.episode == identity.episode && it.season == identity.season }
            ?: details.episodes.firstOrNull { it.episode == identity.episode }
            ?: return emptyList()
        if (episode.servers.isEmpty()) return emptyList()
        return coroutineScope {
            episode.servers.map { candidate ->
                async { runCatching { resolveCandidate(candidate, identity) }.getOrNull().orEmpty() }
            }.awaitAll().flatten()
        }
    }

    private suspend fun resolveCandidate(candidate: ServerCandidate, identity: MediaIdentity): List<VideoServer> {
        val url = candidate.url
        return when {
            url.startsWith("/api/clean-abyss") -> {
                cleanAbyss(url)?.let { resolved -> listOf(server(resolved, candidate, identity)) }.orEmpty()
            }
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
            quality = if (isHls) StreamQuality.UNKNOWN else StreamQuality.UNKNOWN,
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
            referer = "$base/"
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

    // region Catalog

    private suspend fun catalogTitle(identity: MediaIdentity): CatalogTitle? {
        return matchCatalog(identity.title, identity.year)
            ?: identity.originalTitle?.let { matchCatalog(it, identity.year) }
    }

    private suspend fun matchCatalog(query: String, year: Int?): CatalogTitle? {
        val normalized = normalize(query)
        if (normalized.isBlank()) return null
        val entries = catalogTitles()
        val exact = entries.filter { normalize(it.title) == normalized }
        val pool = exact.ifEmpty {
            entries.filter {
                val n = normalize(it.title)
                n.contains(normalized) || normalized.contains(n)
            }
        }
        if (pool.isEmpty()) return null
        return if (year != null) {
            pool.minByOrNull { it.year?.let { y -> kotlin.math.abs(y - year) } ?: Int.MAX_VALUE }
        } else {
            pool.first()
        }
    }

    private suspend fun catalogTitles(): List<CatalogTitle> {
        val now = System.currentTimeMillis()
        catalogTitles?.takeIf { now - catalogFetchedAt < CATALOG_TTL_MS }?.let { return it }
        val fresh = runCatching {
            val body = client.fetch("$base/api/catalog", mapOf("Accept" to "application/json"))
            val root = json.parseToJsonElement(body).jsonObject
            val titles = mutableListOf<CatalogTitle>()
            (root["series"] as? JsonArray)?.forEach { element ->
                element.jsonObject.toCatalogTitle()?.let { titles += it }
            }
            (root["movies"] as? JsonArray)?.forEach { element ->
                element.jsonObject.toCatalogTitle()?.let { titles += it }
            }
            titles
        }.getOrDefault(emptyList())
        if (fresh.isNotEmpty()) {
            catalogTitles = fresh
            catalogFetchedAt = now
        }
        return catalogTitles ?: fresh
    }

    private fun JsonObject.toCatalogTitle(): CatalogTitle? {
        val title = this["title"]?.jsonPrimitive?.contentOrNull ?: return null
        val slug = this["id"]?.jsonPrimitive?.contentOrNull
            ?: this["link"]?.jsonPrimitive?.contentOrNull?.substringAfterLast('/')?.trim('/')
            ?: return null
        return CatalogTitle(
            slug = slug,
            title = title,
            year = this["year"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        )
    }

    // endregion

    // region Details

    private suspend fun details(title: CatalogTitle): TitleDetails? {
        detailCache[title.slug]?.let { return it }
        return runCatching {
            val body = client.fetch(
                "$base/extracted/${title.slug.urlEncoded()}.json",
                mapOf("Accept" to "application/json", "Referer" to "$base/")
            )
            val root = json.parseToJsonElement(body).jsonObject
            val episodes = (root["episodes"] as? JsonArray).orEmpty().mapNotNull { it.jsonObject.toEpisode() }
            if (episodes.isEmpty()) return null
            TitleDetails(episodes).also { detailCache[title.slug] = it }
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

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKD)
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private data class CatalogTitle(val slug: String, val title: String, val year: Int?)

    private data class TitleDetails(val episodes: List<Episode>)

    private data class Episode(val season: Int, val episode: Int, val servers: List<ServerCandidate>)

    private data class ServerCandidate(val name: String, val url: String, val audioLabel: String?)

    private data class ResolvedStream(val url: String, val type: String)

    private companion object {
        const val CATALOG_TTL_MS = 30 * 60 * 1000L
    }
}
