package com.neuroverse.app.data.remote

import com.neuroverse.app.data.settings.AppDns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The latest GitHub release, asked from the API first and from github.com itself when the API
 * cannot answer.
 *
 * The unauthenticated GitHub API allows 60 requests an hour per IP address, and on mobile
 * carriers many phones share one, so the API often answers 403 even on a working connection.
 * The release Atom feed and the `releases/latest` redirect are served by github.com and have no
 * such limit; the feed carries the tag, title and notes, and the APK's URL follows from the tag
 * because every release uploads the same asset name.
 */
@Singleton
class GithubReleases @Inject constructor(
    private val api: GithubApi,
    dns: AppDns
) {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(dns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun latest(): GithubReleaseDto = withContext(Dispatchers.IO) {
        runCatching { api.getLatestRelease() }.getOrNull()
            ?: atom()
            ?: latestRedirect()
            ?: throw IOException("Could not read the latest release")
    }

    /** The first entry of `github.com/<owner>/<repo>/releases.atom`. */
    private fun atom(): GithubReleaseDto? = runCatching {
        val body = get("$SITE/releases.atom")
        val entry = Regex("<entry>(.*?)</entry>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)
            ?: return null
        val link = Regex("<link[^>]*href=\"([^\"]+)\"").find(entry)?.groupValues?.get(1) ?: return null
        val tag = link.substringAfterLast("/releases/tag/", "").takeIf { it.isNotBlank() } ?: return null
        val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(entry)?.groupValues?.get(1)
            ?.let(::unescape)
        val updated = Regex("<updated>([^<]+)</updated>").find(entry)?.groupValues?.get(1).orEmpty()
        val content = Regex("<content[^>]*>(.*?)</content>", RegexOption.DOT_MATCHES_ALL).find(entry)?.groupValues?.get(1)
            .orEmpty()
        release(tag, title, htmlToText(content), link, updated)
    }.getOrNull()

    /** Follows `github.com/<owner>/<repo>/releases/latest` to the tag it redirects to. */
    private fun latestRedirect(): GithubReleaseDto? = runCatching {
        val request = Request.Builder().url("$SITE/releases/latest").header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            val url = response.request.url.toString()
            val tag = url.substringAfterLast("/releases/tag/", "").takeIf { it.isNotBlank() } ?: return null
            release(tag, null, null, url, "")
        }
    }.getOrNull()

    private fun release(
        tag: String,
        name: String?,
        body: String?,
        htmlUrl: String,
        publishedAt: String
    ): GithubReleaseDto = GithubReleaseDto(
        tagName = tag,
        name = name,
        body = body,
        htmlUrl = htmlUrl,
        publishedAt = publishedAt,
        assets = listOf(
            GithubAssetDto(
                name = ASSET_NAME,
                downloadUrl = "$SITE/releases/download/$tag/$ASSET_NAME",
                size = 0L
            )
        )
    )

    private fun get(url: String): String {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("github.com returned HTTP ${response.code}")
            return response.body?.string().orEmpty()
        }
    }

    private fun unescape(value: String): String = value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
        .replace(Regex("&#(\\d+);")) { match -> match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value }

    /** Release notes arrive as escaped HTML in the feed; the app only shows their text. */
    private fun htmlToText(html: String): String = unescape(html)
        .replace(Regex("(?i)<li>"), "- ")
        .replace(Regex("(?i)</(p|div|li|ul|ol|h[1-6])>"), "\n")
        .replace(Regex("<[^>]+>"), "")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    private companion object {
        const val SITE = "https://github.com/asifbiswas96/Neuroverse"
        const val ASSET_NAME = "NeuroVerse-universal.apk"
        const val USER_AGENT = "NeuroVerse"
    }
}
