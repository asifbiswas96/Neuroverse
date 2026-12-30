package com.neuroverse.app.data.streaming.providers

import com.neuroverse.app.data.streaming.BROWSER_USER_AGENT
import com.neuroverse.app.data.streaming.StreamProvider
import com.neuroverse.app.domain.model.MediaIdentity
import com.neuroverse.app.domain.model.VideoServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/** Describes a site to search by title instead of a fixed id template. */
data class SiteSearchSpec(
    val id: String,
    val name: String,
    /** Search URL template; `{query}` is replaced with the URL-encoded title. */
    val searchUrl: String,
    val priority: Int,
    val isFallback: Boolean
) {
    fun searchUrlFor(identity: MediaIdentity): String? {
        if (!searchUrl.startsWith("https://") || "{query}" !in searchUrl) return null
        val query = identity.title.trim()
        if (query.isEmpty()) return null
        return searchUrl.replace("{query}", URLEncoder.encode(query, "UTF-8"))
    }
}

/**
 * Resolves a source by searching its site for the title, then sniffing the chosen page's player
 * with [WebEmbedResolver]. Fits sites whose pages are addressed by slug or search rather than a
 * fixed id template. Like the other web engines it relies on undocumented third-party page
 * structure: hosts change markup and search parameters without notice.
 */
class SiteSearchProvider(
    private val resolver: WebEmbedResolver,
    private val client: OkHttpClient,
    private val spec: SiteSearchSpec
) : StreamProvider {
    override val id: String = spec.id
    override val displayName: String = spec.name
    override val priority: Int = spec.priority
    override val isEnabled: Boolean = true
    override val isFallback: Boolean = spec.isFallback

    override suspend fun resolve(identity: MediaIdentity): Result<List<VideoServer>> = runCatching {
        val searchUrl = spec.searchUrlFor(identity) ?: return@runCatching emptyList()
        val html = fetch(searchUrl) ?: return@runCatching emptyList()
        val page = pickResultLink(html, searchUrl, identity.title) ?: return@runCatching emptyList()
        resolver.sniffDirect(spec.id, spec.name, spec.name, page)
    }

    private fun fetch(url: String): String? = runCatching {
        client.newCall(
            Request.Builder().url(url)
                .header("User-Agent", BROWSER_USER_AGENT)
                .build()
        ).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    }.getOrNull()

    /**
     * Picks the most title-like content link on the search page: a same-origin link that is not
     * navigation or a static asset, scored by how many title words its path holds.
     */
    private fun pickResultLink(html: String, searchUrl: String, title: String): String? {
        val origin = originOf(searchUrl) ?: return null
        val titleWords = title.lowercase().split(NON_ALNUM).filter { it.length > 2 }.toSet()
        return LINK.findAll(html)
            .map { resolveHref(it.groupValues[1].trim(), origin) }
            .filter { it.startsWith("https://") && originOf(it) == origin }
            .filter { href -> NAVIGATION.none { it in href.lowercase() } }
            .filter { href -> !STATIC_EXT.matches(href.substringAfterLast('.', "")) }
            .distinct()
            .maxByOrNull { href -> score(href, titleWords) }
    }

    private fun score(href: String, titleWords: Set<String>): Int {
        val slug = href.lowercase()
            .substringAfter("://")
            .substringAfter('/', "")
            .substringBefore('?')
            .split(NON_ALNUM)
            .toSet()
        return titleWords.count { it in slug }
    }

    private fun resolveHref(href: String, origin: String): String = when {
        href.startsWith("http", ignoreCase = true) -> href
        href.startsWith("/") -> origin + href
        else -> origin + "/" + href
    }

    private fun originOf(url: String): String? {
        val scheme = url.substringBefore("://", "")
        val host = url.substringAfter("://", "").substringBefore('/').trim('/')
        return if (scheme.isEmpty() || host.isEmpty()) null else "$scheme://$host"
    }

    private companion object {
        val LINK = Regex("""href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val NON_ALNUM = Regex("[^a-z0-9]+")
        val NAVIGATION = listOf(
            "/category/", "/categories/", "/search", "/feed", "/page/", "/about", "/contact",
            "/privacy", "/terms", "/tag/", "/tags/", "/genre/", "/login", "/register", "/wp-"
        )
        val STATIC_EXT = Regex("css|js|png|jpe?g|webp|svg|gif|ico|woff2?|ttf|eot", RegexOption.IGNORE_CASE)
    }
}
