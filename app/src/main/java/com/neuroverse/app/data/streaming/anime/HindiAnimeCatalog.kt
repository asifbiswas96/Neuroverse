package com.neuroverse.app.data.streaming.anime

import com.neuroverse.app.data.remote.model.AnimeDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.text.Normalizer
import java.util.Locale
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** One title the HindiAnime source carries. */
data class HindiAnimeTitle(val slug: String, val title: String, val isMovie: Boolean)

/**
 * HindiAnime's catalog (`https://www.hindianime.site/api/catalog`) as the app's anime availability
 * index: which anime titles the HindiAnime source can serve.
 *
 * Home rows, search, genre shelves and recommendations show an anime title only when [matcher]
 * finds its name here (and skip the filter entirely when the catalog cannot be loaded, so a
 * network failure never empties the lists). The provider uses the same matcher to find the
 * title's slug and fetch its episodes.
 *
 * Titles are compared as normalized words: an exact title wins, then equal words, then one word
 * set inside the other as long as the shorter has at least two words ("Demon Slayer" matches
 * "Demon Slayer: Kimetsu no Yaiba", but not every title that merely starts with "Naruto"). The
 * catalog separates movies (`type: movie`) from series (`type: series`), which keeps a series
 * entry from matching a film of the same name.
 */
@Singleton
class HindiAnimeCatalog @Inject constructor(
    @Named("StreamingClient") private val client: OkHttpClient,
    private val json: Json
) {
    private data class Snapshot(val fetchedAt: Long, val titles: List<HindiAnimeTitle>)

    @Volatile
    private var snapshot: Snapshot? = null

    /** Titles in the catalog, refreshed at most every [TTL_MS]; null when it can't be fetched. */
    suspend fun titles(): List<HindiAnimeTitle>? {
        val now = System.currentTimeMillis()
        snapshot?.takeIf { now - it.fetchedAt < TTL_MS }?.let { return it.titles }
        return withContext(Dispatchers.IO) {
            val fresh = runCatching { fetch() }.getOrNull()
            if (!fresh.isNullOrEmpty()) {
                snapshot = Snapshot(now, fresh)
                fresh
            } else {
                snapshot?.titles
            }
        }
    }

    /** A matcher over the catalog, or null when the catalog is not available. */
    suspend fun matcher(): HindiAnimeMatcher? {
        val titles = titles() ?: return null
        return HindiAnimeMatcher(titles.map { titleTokens(it.title) to it })
    }

    private fun fetch(): List<HindiAnimeTitle> {
        val body = client.fetch("$BASE/api/catalog", mapOf("Accept" to "application/json"))
        val root = json.parseToJsonElement(body).jsonObject
        val titles = mutableListOf<HindiAnimeTitle>()
        fun add(array: JsonArray?, isMovie: Boolean) {
            array?.forEach { element ->
                val obj = element.jsonObject
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
                val slug = obj["id"]?.jsonPrimitive?.contentOrNull
                    ?: obj["link"]?.jsonPrimitive?.contentOrNull?.substringAfterLast('/')?.trim('/')
                    ?: return@forEach
                titles += HindiAnimeTitle(slug, title, isMovie)
            }
        }
        add(root["series"] as? JsonArray, isMovie = false)
        add(root["movies"] as? JsonArray, isMovie = true)
        return titles
    }

    private companion object {
        const val BASE = "https://www.hindianime.site"
        const val TTL_MS = 30 * 60 * 1000L
    }
}

/** Matches a title against the HindiAnime catalog's titles. */
class HindiAnimeMatcher internal constructor(
    private val entries: List<Pair<Set<String>, HindiAnimeTitle>>
) {
    fun match(query: String, isMovie: Boolean): HindiAnimeTitle? {
        val normalized = normalizeTitle(query)
        if (normalized.isEmpty()) return null
        val pool = entries.filter { it.second.isMovie == isMovie }
        pool.firstOrNull { normalizeTitle(it.second.title) == normalized }?.let { return it.second }
        val wanted = titleTokens(query)
        if (wanted.isEmpty()) return null
        pool.firstOrNull { it.first == wanted }?.let { return it.second }
        return pool.map { (words, title) ->
            val union = words.union(wanted).size
            val jaccard = if (union == 0) 0.0 else words.intersect(wanted).size.toDouble() / union
            Triple(title, jaccard, kotlin.math.abs(words.size - wanted.size))
        }.filter { it.second >= MIN_JACCARD }
            .maxWithOrNull(compareBy<Triple<HindiAnimeTitle, Double, Int>> { it.second }.thenByDescending { it.third })
            ?.first
    }

    private companion object {
        /** Two word sets this alike name the same title: "Naruto the Movie..." still matches a shorter catalog title, "Naruto: The Lost Story" does not. */
        const val MIN_JACCARD = 0.6
    }
}

/** Lower case, accents stripped, punctuation turned into spaces. */
internal fun normalizeTitle(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

private val TITLE_STOPWORDS = setOf("the", "a", "an", "of", "and", "to", "in", "on", "no", "part")

internal fun titleTokens(value: String): Set<String> =
    normalizeTitle(value).split(' ').filter { it.isNotEmpty() && it !in TITLE_STOPWORDS }.toSet()

/** True for Japanese animation: the app's anime test (same as [com.neuroverse.app.data.remote.model.isAnimeTitle]). */
fun AnimeDto.isAnimeItem(): Boolean =
    16 in genreIds.orEmpty() && originalLanguage.equals("ja", ignoreCase = true)
