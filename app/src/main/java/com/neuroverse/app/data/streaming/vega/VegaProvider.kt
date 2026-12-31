package com.neuroverse.app.data.streaming.vega

import com.neuroverse.app.data.streaming.StreamProvider
import com.neuroverse.app.domain.model.MediaIdentity
import com.neuroverse.app.domain.model.StreamAudio
import com.neuroverse.app.domain.model.StreamQuality
import com.neuroverse.app.domain.model.StreamSubtitle
import com.neuroverse.app.domain.model.VideoServer
import java.net.URI

data class VegaSpec(
    val id: String,
    val name: String,
    /** Provider repository base; modules live at `<endpoint>/dist/<providerValue>/<module>.js`. */
    val endpoint: String,
    /** The vega provider value, e.g. `drive` for MoviesDrive. */
    val providerValue: String,
    val versionCode: Int,
    val priority: Int
)

/**
 * Runs one vega JavaScript provider under NeuroVerse's own UI.
 *
 * The provider modules are searched by title, then walked in order: search posts
 * -> metadata (`linkList`) -> episodes (for series) -> `getStream`. Every result becomes a
 * [VideoServer], so the existing NeuroVerse ranker, player and downloads work unchanged.
 */
class VegaProvider(
    private val runtime: VegaRuntime,
    private val modules: VegaModules,
    private val spec: VegaSpec
) : StreamProvider {
    override val id: String = spec.id
    override val displayName: String = spec.name
    override val priority: Int = spec.priority
    override val isEnabled: Boolean = true

    /** Search + metadata + episodes + stream each hit the provider's site. */
    override val timeoutMs: Long = 55_000L

    override suspend fun resolve(identity: MediaIdentity): Result<List<VideoServer>> = runCatching {
        val queries = listOfNotNull(identity.title, identity.originalTitle)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val posts = mutableListOf<Map<String, Any?>>()
        for (query in queries) {
            posts += search(query)
            if (posts.isNotEmpty()) break
        }
        if (posts.isEmpty()) return@runCatching emptyList()

        val wantedSeries = identity.tmdbType == "tv"
        val candidates = posts
            .filter { post -> post.text("link").isNotBlank() || post.text("url").isNotBlank() }
            .sortedByDescending { post ->
                scoreTitle(post.text("title"), identity.title, identity.originalTitle, identity.year, wantedSeries)
            }
            .take(MAX_CANDIDATES)
            .filter { post ->
                scoreTitle(post.text("title"), identity.title, identity.originalTitle, identity.year, wantedSeries) >= MIN_SCORE
            }
        for (post in candidates) {
            val servers = runCatching { resolvePost(post, identity) }.getOrNull().orEmpty()
            if (servers.isNotEmpty()) return@runCatching servers
        }
        emptyList()
    }

    private suspend fun search(query: String): List<Map<String, Any?>> {
        val code = module("posts") ?: error("${spec.name} has no search module.")
        val result = runtime.invoke(
            moduleCode = code,
            providerValue = spec.providerValue,
            exportName = "getSearchPosts",
            args = mapOf(
                "searchQuery" to query,
                "page" to 1,
                "providerValue" to spec.providerValue
            ),
            sessionKey = sessionKey(),
            timeoutMs = SEARCH_TIMEOUT_MS
        ).value
        return rows(result)
    }

    private suspend fun resolvePost(post: Map<String, Any?>, identity: MediaIdentity): List<VideoServer> {
        val postLink = post.text("link").ifBlank { post.text("url") }
        if (postLink.isBlank()) return emptyList()
        val meta = meta(postLink) ?: return emptyList()
        val metaType = meta.text("type").lowercase()
        val groups = meta.rows("linkList").ifEmpty { meta.rows("links") }
        val baseUrl = meta.text("webUrl").ifBlank { postLink }
        val titleHints = listOf(post.text("title"), meta.text("title"), postLink).joinToString(" ")
        val wantsSeries = identity.tmdbType == "tv" || metaType == "series"

        if (wantsSeries) {
            // Season archive links first (best season match); site-root links are menu stubs, not
            // an episode list, and would otherwise waste the whole lookup.
            val seasonGroups = groups
                .filter { it.seasonLink().isNotBlank() && !isRootUrl(it.seasonLink()) }
                .sortedByDescending { seasonScore(it, identity.season) }
            for (group in seasonGroups) {
                val rows = episodes(group.seasonLink())
                val episode = pickEpisode(rows, identity.episode) ?: continue
                val link = episode.text("link").ifBlank { episode.text("url") }
                if (link.isBlank()) continue
                val servers = buildServers(streams(link, "series"), baseUrl, titleHints)
                if (servers.isNotEmpty()) return servers
            }
            // Some providers put episodes straight in directLinks.
            for (group in groups) {
                val direct = group.rows("directLinks").ifEmpty { group.rows("sources") }
                for (item in direct) {
                    val link = item.text("link")
                    if (link.isBlank() || isRootUrl(link)) continue
                    val title = item.text("title")
                    if (episodeNumber(title) != null && episodeNumber(title) != identity.episode) continue
                    val servers = buildServers(streams(link, "series"), baseUrl, titleHints)
                    if (servers.isNotEmpty()) return servers
                }
            }
            return emptyList()
        }

        // Movies: try every real direct link (skipping site roots) until one returns streams.
        val directLinks = groups
            .flatMap { it.rows("directLinks").ifEmpty { it.rows("sources") } }
            .map { it.text("link") }
            .filter { it.isNotBlank() && !isRootUrl(it) }
            .distinct()
        for (link in directLinks) {
            val servers = buildServers(streams(link, "movie"), baseUrl, titleHints)
            if (servers.isNotEmpty()) return servers
        }
        return emptyList()
    }

    private fun buildServers(
        rawStreams: List<Map<String, Any?>>,
        baseUrl: String,
        titleHints: String
    ): List<VideoServer> = rawStreams.mapIndexedNotNull { index, row ->
        val raw = row.text("link").ifBlank { row.text("url") }.ifBlank { row.text("uri") }
            .ifBlank { row.text("streamUrl") }.ifBlank { row.text("sourceLink") }
        val url = absoluteUrl(raw, baseUrl)
        if (!url.startsWith("https://") && !url.startsWith("http://")) return@mapIndexedNotNull null
        val headers = (row["headers"] as? Map<*, *>)?.entries
            ?.associate { it.key.toString() to it.value.toString() }
            ?.filterKeys { it.isNotBlank() }
            .orEmpty()
        val subtitles = rows(row["subtitles"]).mapNotNull { sub ->
            val subUrl = absoluteUrl(
                sub.text("uri").ifBlank { sub.text("url") }.ifBlank { sub.text("link") },
                baseUrl
            )
            if (subUrl.isBlank()) null else StreamSubtitle(
                url = subUrl,
                label = sub.text("title").ifBlank { sub.text("label") }.ifBlank { "Subtitle" },
                language = sub.text("language").ifBlank { sub.text("lang") }.takeIf { it.isNotBlank() }
            )
        }
        val quality = row.text("quality").ifBlank { row.text("resolution") }
        val labelBits = listOf(
            row.text("server").ifBlank { row.text("provider") }.ifBlank { row.text("source") },
            quality.takeIf { it.isNotBlank() }?.let { if (it.endsWith("p", true)) it else "${it}p" } ?: "",
            row.text("tag")
        ).filter { it.isNotBlank() }
        val streamText = (labelBits + titleHints + row.text("audio")).joinToString(" ")
        val audio = inferAudio(streamText)
        val qualityEnum = runCatching { StreamQuality.parse(quality.ifBlank { row.text("tag") }) }
            .getOrDefault(StreamQuality.UNKNOWN)
        VideoServer(
            id = "${spec.id}-${index}-${url.hashCode()}",
            providerId = spec.id,
            providerName = spec.name,
            name = labelBits.joinToString(" · ").ifBlank { spec.name },
            url = url,
            quality = qualityEnum,
            audio = audio.first,
            headers = headers,
            subtitles = subtitles,
            audioLanguage = audio.second
        )
    }.distinctBy { it.url to it.headers }

    /** True for a site's home link (with or without a fragment): not playable content. */
    private fun isRootUrl(value: String): Boolean = runCatching {
        val uri = URI(value.trim())
        val path = uri.path.orEmpty().trim('/')
        path.isEmpty() && uri.query.isNullOrEmpty()
    }.getOrDefault(false)

    private suspend fun meta(link: String): Map<String, Any?>? {
        val code = module("meta") ?: error("${spec.name} has no metadata module.")
        val result = runtime.invoke(
            moduleCode = code,
            providerValue = spec.providerValue,
            exportName = "getMeta",
            args = mapOf("link" to link, "provider" to spec.providerValue),
            sessionKey = sessionKey(),
            timeoutMs = META_TIMEOUT_MS
        ).value
        return result.asMap()
    }

    private suspend fun episodes(url: String): List<Map<String, Any?>> {
        val code = module("episodes") ?: return emptyList()
        val result = runtime.invoke(
            moduleCode = code,
            providerValue = spec.providerValue,
            exportName = "getEpisodes",
            args = mapOf("url" to url),
            sessionKey = sessionKey(),
            timeoutMs = META_TIMEOUT_MS
        ).value
        return rows(result)
    }

    private suspend fun streams(link: String, type: String): List<Map<String, Any?>> {
        val code = module("stream") ?: error("${spec.name} has no stream module.")
        val result = runtime.invoke(
            moduleCode = code,
            providerValue = spec.providerValue,
            exportName = "getStream",
            args = mapOf("link" to link, "type" to type),
            sessionKey = sessionKey(),
            timeoutMs = STREAM_TIMEOUT_MS
        ).value
        return rows(result)
    }

    private suspend fun module(name: String): String? =
        modules.module(spec.endpoint, spec.providerValue, spec.versionCode, name)

    private fun sessionKey(): String = "vega:${spec.endpoint}:${spec.providerValue}"

    private fun pickEpisode(episodes: List<Map<String, Any?>>, episode: Int): Map<String, Any?>? {
        if (episodes.isEmpty()) return null
        val explicit = episodes.filter { episodeNumber(it.text("title").ifBlank { it.text("name") }) != null }
        explicit.firstOrNull { episodeNumber(it.text("title").ifBlank { it.text("name") }) == episode }?.let { return it }
        if (explicit.isEmpty()) return episodes.getOrNull(episode - 1)
        return null
    }

    private fun seasonScore(group: Map<String, Any?>, season: Int): Int {
        val title = group.text("title").lowercase()
        if (seasonNumber(title) == season) return 3
        if (Regex("""\b(?:complete|all\s+seasons|s\d+\s*-\s*s?\d+)\b""").containsMatchIn(title)) return 2
        return 0
    }

    /** Higher is better; 0 means the title is clearly something else. */
    private fun scoreTitle(
        rawTitle: String,
        wanted: String,
        original: String?,
        year: Int?,
        wantedSeries: Boolean
    ): Double {
        if (rawTitle.isBlank()) return 0.0
        val candidate = rawTitle.lowercase()
        val candidateTokens = titleTokens(rawTitle)
        if (candidateTokens.isEmpty()) return 0.0
        val wantedTokens = titleTokens(wanted).ifEmpty { titleTokens(original.orEmpty()) }
        if (wantedTokens.isEmpty()) return 0.0
        val overlap = candidateTokens.intersect(wantedTokens).size.toDouble()
        val jaccard = overlap / candidateTokens.union(wantedTokens).size
        val coverage = overlap / wantedTokens.size
        var score = maxOf(jaccard, coverage * 0.85)
        if (coverage >= 1.0) score += 0.15
        if (year != null) {
            Regex("""\b(19|20)\d{2}\b""").find(candidate)?.groupValues?.get(0)?.toIntOrNull()?.let { foundYear ->
                score += if (foundYear == year) 0.1 else -0.25
            }
        }
        if (wantedSeries) {
            val seasonCount = Regex("""\b(?:s\d{1,2}\s*-\s*s?\d{1,2}|s\d{1,2}|season\s*\d+|complete)\b""").containsMatchIn(candidate)
            if (seasonCount) score += 0.05
        }
        return score.coerceIn(0.0, 1.5)
    }

    private fun titleTokens(value: String): Set<String> = value.lowercase()
        .replace(Regex("""\b(19|20)\d{2}\b"""), " ")
        .replace(NOISE_WORDS, " ")
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length > 1 && it !in STOP_WORDS }
        .toSet()

    private fun inferAudio(text: String): Pair<StreamAudio, String?> {
        val lower = text.lowercase()
        val language = when {
            "hindi" in lower -> "Hindi"
            "tamil" in lower -> "Tamil"
            "telugu" in lower -> "Telugu"
            "english" in lower -> "English"
            "kannada" in lower -> "Kannada"
            "malayalam" in lower -> "Malayalam"
            "bengali" in lower -> "Bengali"
            else -> null
        }
        val audio = when {
            "dual audio" in lower || "multi audio" in lower || "multi-audio" in lower -> StreamAudio.MULTI
            "hindi" in lower || "dubbed" in lower || "dub" in lower -> StreamAudio.DUB
            "esub" in lower || "subbed" in lower || "sub" in lower -> StreamAudio.SUB
            else -> StreamAudio.parse(text)
        }
        return audio to language
    }

    private fun absoluteUrl(raw: String, base: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return ""
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) return value
        if (value.startsWith("//")) return "https:$value"
        return runCatching { URI(base).resolve(value).toString() }
            .getOrNull()
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: value
    }

    private fun rows(value: Any?): List<Map<String, Any?>> =
        (value as? List<*>)?.mapNotNull { it.asMap() }.orEmpty()

    private fun Any?.asMap(): Map<String, Any?>? =
        (this as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }

    private fun Map<String, Any?>.text(key: String): String =
        this[key]?.toString()?.takeUnless { it == "null" }?.trim().orEmpty()

    private fun Map<String, Any?>.rows(key: String): List<Map<String, Any?>> =
        (this[key] as? List<*>)?.mapNotNull { it.asMap() }.orEmpty()

    private fun Map<String, Any?>.seasonLink(): String =
        text("episodesLink").ifBlank { text("episodeLink") }

    private fun seasonNumber(title: String): Int? =
        Regex("""(?:season|s)\s*0*(\d{1,2})\b""").find(title)?.groupValues?.get(1)?.toIntOrNull()

    private fun episodeNumber(title: String): Int? {
        val lower = title.lowercase()
        Regex("""s\d{1,2}\s*[ ._-]?\s*e0*(\d{1,3})\b""").find(lower)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""\b(?:episode|ep)\s*[._-]?\s*0*(\d{1,3})\b""").find(lower)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return null
    }

    private companion object {
        const val MAX_CANDIDATES = 3
        const val MIN_SCORE = 0.45
        const val SEARCH_TIMEOUT_MS = 15_000L
        const val META_TIMEOUT_MS = 15_000L
        const val STREAM_TIMEOUT_MS = 30_000L
        val NOISE_WORDS = Regex(
            """\b(?:hindi|english|tamil|telugu|malayalam|kannada|bengali|punjabi|dubbed|dub|dual|audio|multi|480p|720p|1080p|2160p|4k|hd|hq|web[- ]?dl|webrip|bluray|brrip|hdrip|dvdrip|hdtv|hevc|x264|x265|aac|esub|sub|subs|complete|all|seasons?|series|movie|movies|download|free)\b"""
        )
        val STOP_WORDS = setOf("the", "a", "an", "of", "and", "in", "to", "for", "on", "with", "at", "by", "from", "part")
    }
}
