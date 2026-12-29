package com.neuroverse.app.data.remote

import com.neuroverse.app.data.remote.model.AnimeDetailsDto
import com.neuroverse.app.data.remote.model.AnimeDto
import com.neuroverse.app.data.remote.model.CastDto
import com.neuroverse.app.data.remote.model.ContentRatingsDto
import com.neuroverse.app.data.remote.model.ContentRatingDto
import com.neuroverse.app.data.remote.model.CountryReleaseDates
import com.neuroverse.app.data.remote.model.CreditsDto
import com.neuroverse.app.data.remote.model.CrewDto
import com.neuroverse.app.data.remote.model.ExternalIdsDto
import com.neuroverse.app.data.remote.model.GenreDto
import com.neuroverse.app.data.remote.model.ImageDto
import com.neuroverse.app.data.remote.model.KeywordDto
import com.neuroverse.app.data.remote.model.PersonCreditsDto
import com.neuroverse.app.data.remote.model.PersonDto
import com.neuroverse.app.data.remote.model.ReleaseDateDto
import com.neuroverse.app.data.remote.model.ReleaseDatesDto
import com.neuroverse.app.data.remote.model.SeasonDetailsDto
import com.neuroverse.app.data.remote.model.SeasonDto
import com.neuroverse.app.data.remote.model.TitleImagesDto
import com.neuroverse.app.data.remote.model.TmdbResponse
import com.neuroverse.app.data.remote.model.VideoDto
import com.neuroverse.app.data.remote.model.VideoResponseDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query

/** Raw Trakt endpoints; every response is mapped into the existing TMDB-shaped DTOs. */
interface TraktApi {
    @GET("movies/trending")
    suspend fun trendingMovies(
        @Query("extended") extended: String = "full,images",
        @Query("period") period: String? = null,
        @Query("page") page: Int = 1
    ): JsonElement

    @GET("shows/trending")
    suspend fun trendingShows(
        @Query("extended") extended: String = "full,images",
        @Query("period") period: String? = null,
        @Query("page") page: Int = 1
    ): JsonElement

    @GET("movies/popular")
    suspend fun popularMovies(
        @Query("extended") extended: String = "full,images",
        @Query("page") page: Int = 1
    ): JsonElement

    @GET("shows/popular")
    suspend fun popularShows(
        @Query("extended") extended: String = "full,images",
        @Query("page") page: Int = 1
    ): JsonElement

    /** Unified search: type is movie/show/people/keyword, optional query and genres. */
    @GET("search")
    suspend fun search(
        @Query("type") type: String,
        @Query("query") query: String? = null,
        @Query("genres") genres: String? = null,
        @Query("extended") extended: String = "full,images",
        @Query("page") page: Int = 1
    ): JsonElement

    @GET("movies/{id}")
    suspend fun getMovie(
        @Path("id") id: String,
        @Query("extended") extended: String = "full,images",
        @Query("id_type") idType: String = "tmdb"
    ): JsonElement

    @GET("shows/{id}")
    suspend fun getShow(
        @Path("id") id: String,
        @Query("extended") extended: String = "full,images",
        @Query("id_type") idType: String = "tmdb"
    ): JsonElement

    @GET("shows/{id}/seasons/{season}")
    suspend fun getSeason(
        @Path("id") id: String,
        @Path("season") season: Int,
        @Query("extended") extended: String = "full,images",
        @Query("id_type") idType: String = "tmdb"
    ): JsonElement

    @GET("people/{id}")
    suspend fun getPerson(
        @Path("id") id: String,
        @Query("extended") extended: String = "full",
        @Query("id_type") idType: String = "tmdb"
    ): JsonElement
}

// --- lenient JSON helpers ---------------------------------------------------

private fun JsonObject.s(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.i(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull
private fun JsonObject.d(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull
private fun JsonObject.o(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.a(key: String): JsonArray? = this[key] as? JsonArray

private fun JsonObject.url(vararg path: String): String? {
    var current: JsonElement = this
    for ((index, key) in path.withIndex()) {
        val next = (current as? JsonObject)?.get(key) ?: return null
        current = next
        if (index == path.size - 1) {
            return if (current is JsonArray) {
                current.firstOrNull()?.jsonPrimitive?.contentOrNull
            } else {
                current.jsonPrimitive.contentOrNull
            }
        }
    }
    return null
}

/** Trakt image URLs come without a scheme; add https:// when missing. */
private fun fixUrl(u: String?): String? =
    u?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("http")) it else "https://$it" }

private fun JsonObject.firstUrl(candidates: List<List<String>>): String? {
    for (c in candidates) {
        val v = url(*c.toTypedArray())
        if (!v.isNullOrBlank()) return v
    }
    return null
}

/** TMDB genre id -> Trakt genre name (Trakt genres are names, not ids). */
private val TmdbGenreNames = mapOf(
    28 to "action", 12 to "adventure", 16 to "animation", 35 to "comedy", 18 to "drama",
    10751 to "family", 14 to "fantasy", 27 to "horror", 10749 to "romance", 878 to "science-fiction",
    10770 to "tv-movie", 53 to "thriller", 10402 to "music", 36 to "history", 10752 to "war",
    37 to "western", 99 to "talk", 10763 to "news", 10764 to "reality", 10767 to "documentary",
    10768 to "soap"
)

private fun genreName(ids: String?): String? {
    val first = ids?.split(',', '|')?.firstOrNull()?.trim()?.toIntOrNull() ?: return null
    return TmdbGenreNames[first]
}

// --- mappers: Trakt JSON -> existing DTOs ------------------------------------

object TraktMappers {

    private fun posterOf(o: JsonObject): String? = fixUrl(o.firstUrl(
        listOf(listOf("images", "poster"), listOf("images", "posters", "full"),
            listOf("images", "posters"), listOf("images", "poster", "full"))
    ))

    private fun backdropOf(o: JsonObject): String? = fixUrl(o.firstUrl(
        listOf(listOf("images", "fanart"), listOf("images", "background"),
            listOf("images", "backdrops", "full"), listOf("images", "backdrop", "full"),
            listOf("images", "backgrounds", "full"), listOf("images", "background"),
            listOf("images", "backdrops"), listOf("images", "background"))
    ))

    fun toAnimeDto(o: JsonObject, mediaType: String): AnimeDto {
        val ids = o.o("ids")
        return AnimeDto(
            id = ids?.i("tmdb") ?: ids?.i("trakt") ?: o.i("id") ?: 0,
            tvName = o.s("name") ?: o.s("title"),
            movieTitle = o.s("title") ?: o.s("name"),
            overview = o.s("overview") ?: o.s("description"),
            posterPath = posterOf(o),
            backdropPath = backdropOf(o),
            firstAirDate = o.s("first_aired") ?: o.s("aired"),
            releaseDate = o.s("released") ?: o.i("year")?.let { "$it-01-01" },
            voteAverage = o.d("rating"),
            mediaType = mediaType
        )
    }

    fun toAnimeDtoList(elements: JsonElement?, mediaType: String): List<AnimeDto> {
        val arr = elements as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            // trending/popular/search wrap each title: {"watchers": n, "movie": {...}}
            val inner = obj["movie"] as? JsonObject
                ?: obj["show"] as? JsonObject
                ?: obj
            toAnimeDto(inner, mediaType)
        }
    }

    fun toTitleImages(o: JsonObject): TitleImagesDto {
        val logo = o.firstUrl(
            listOf(listOf("images", "logos", "full"), listOf("images", "logo", "full"),
                listOf("images", "logos"), listOf("images", "logo"))
        )
        return TitleImagesDto(
            logos = fixUrl(logo)?.let { listOf(ImageDto(filePath = it)) } ?: emptyList(),
            posters = posterOf(o)?.let { listOf(ImageDto(filePath = it)) } ?: emptyList()
        )
    }

    fun toExternalIds(o: JsonObject): ExternalIdsDto {
        val ids = o.o("ids")
        return ExternalIdsDto(imdbId = ids?.s("imdb"), tvdbId = ids?.i("tvdb"))
    }

    fun toDetails(o: JsonObject, mediaType: String): AnimeDetailsDto {
        val base = toAnimeDto(o, mediaType)
        val seasons = o.a("seasons")?.mapNotNull { el ->
            val so = el as? JsonObject ?: return@mapNotNull null
            SeasonDto(
                id = so.i("id") ?: so.i("number") ?: 0,
                name = so.s("name") ?: so.s("title") ?: "",
                overview = so.s("overview") ?: "",
                posterPath = so.s("image") ?: so.s("poster"),
                seasonNumber = so.i("number") ?: so.i("season_number") ?: 0,
                episodeCount = so.i("episodes") ?: so.i("episode_count") ?: 0,
                airDate = so.s("first_aired") ?: so.s("air_date")
            )
        }
        val genres = o.a("genres")?.mapNotNull { el ->
            val g = (el as? JsonObject)?.s("name") ?: (el as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull
            g?.let { GenreDto(id = it.hashCode(), name = it) }
        }
        val cast = o.a("cast")?.mapNotNull { el ->
            val c = el as? JsonObject ?: return@mapNotNull null
            CastDto(
                id = c.o("person")?.i("tmdb") ?: c.o("person")?.i("id") ?: c.i("id") ?: 0,
                name = c.s("name") ?: c.o("person")?.s("name") ?: "",
                character = c.s("character") ?: c.s("roles")?.let { null },
                profilePath = c.firstUrl(listOf(listOf("images", "headshots", "full")))
            )
        }
        val crew = o.a("crew")?.mapNotNull { el ->
            val c = el as? JsonObject ?: return@mapNotNull null
            CrewDto(
                id = c.o("person")?.i("tmdb") ?: c.i("id") ?: 0,
                name = c.s("name") ?: "",
                job = c.s("job") ?: c.s("role")
            )
        }
        val credits = (cast != null || crew != null)?.let { CreditsDto(cast = cast ?: emptyList(), crew = crew ?: emptyList()) }
        val trailer = o.s("trailer")
        return AnimeDetailsDto(
            id = base.id,
            tvName = base.tvName,
            movieTitle = base.movieTitle,
            overview = o.s("overview") ?: o.s("description") ?: "",
            posterPath = base.posterPath,
            backdropPath = base.backdropPath,
            firstAirDate = base.firstAirDate,
            releaseDate = base.releaseDate,
            voteAverage = base.voteAverage ?: 0.0,
            numberOfSeasons = seasons?.size,
            seasons = seasons,
            runtime = o.i("runtime"),
            status = o.s("status"),
            tagline = o.s("tagline"),
            genres = genres,
            videos = trailer?.let {
                VideoResponseDto(
                    results = listOf(
                        VideoDto(id = it, key = it, name = "Trailer", site = "YouTube", type = "Trailer")
                    )
                )
            },
            credits = if (mediaType == "movie") credits else null,
            aggregateCredits = if (mediaType != "movie") credits else null
        )
    }

    fun toSeason(o: JsonElement, seasonNumber: Int): SeasonDetailsDto {
        val seasonObj = (o as? JsonObject) ?: JsonObject(emptyMap())
        // /shows/{id}/seasons/{n} returns the episodes array directly.
        val episodesEl = if (o is JsonArray) o else seasonObj.a("episodes")
        val episodes = episodesEl?.mapNotNull { el ->
            val e = el as? JsonObject ?: return@mapNotNull null
            com.neuroverse.app.data.remote.model.EpisodeDto(
                airDate = e.s("first_aired") ?: e.s("air_date"),
                episodeNumber = e.i("number") ?: e.i("episode_number") ?: 0,
                seasonNumber = e.i("season") ?: seasonNumber,
                id = e.o("ids")?.i("tmdb") ?: e.i("tmdb") ?: e.i("id") ?: 0,
                name = e.s("title") ?: e.s("name") ?: "",
                overview = e.s("overview") ?: e.s("description") ?: ""
            )
        }
        return SeasonDetailsDto(
            id = seasonObj.i("id") ?: seasonNumber,
            seasonNumber = seasonNumber,
            name = seasonObj.s("name") ?: seasonObj.s("title") ?: "",
            overview = seasonObj.s("overview") ?: seasonObj.s("description") ?: "",
            posterPath = fixUrl(seasonObj.s("image")),
            episodes = episodes ?: emptyList()
        )
    }

    fun toPerson(o: JsonObject): PersonDto {
        val credits = o.a("movies")?.let { arr ->
            PersonCreditsDto(cast = arr.mapNotNull { el -> (el as? JsonObject)?.let { toAnimeDto(it, "movie") } }, crew = emptyList())
        }
        return PersonDto(
            id = o.o("ids")?.i("tmdb") ?: o.i("id") ?: 0,
            name = o.s("name") ?: "",
            biography = o.s("bio"),
            birthday = o.s("birthday"),
            deathday = o.s("deathday"),
            placeOfBirth = o.s("birth_location") ?: o.s("place_of_birth"),
            profilePath = fixUrl(o.firstUrl(listOf(listOf("images", "headshot"), listOf("images", "headshots", "full"), listOf("images", "headshot", "full"))))
        ).let { p ->
            // keep the mapped credits attached
            credits?.let { PersonDto(id = p.id, name = p.name, biography = p.biography, birthday = p.birthday,
                deathday = p.deathday, placeOfBirth = p.placeOfBirth, profilePath = p.profilePath,
                knownForDepartment = null, combinedCredits = it) } ?: p
        }
    }

    fun releaseDates(o: JsonObject): ReleaseDatesDto {
        val rated = o.s("rated") ?: "NR"
        return ReleaseDatesDto(results = listOf(CountryReleaseDates(country = "US", releaseDates = listOf(ReleaseDateDto(certification = rated)))))
    }

    fun contentRatings(o: JsonObject): ContentRatingsDto {
        val rated = o.s("rated") ?: "NR"
        return ContentRatingsDto(results = listOf(ContentRatingDto(country = "US", rating = rated)))
    }

    fun keywordDto(o: JsonObject): KeywordDto {
        val ids = o.o("ids")
        return KeywordDto(id = ids?.i("trakt") ?: o.i("id") ?: 0, name = o.s("name") ?: "")
    }
}

// --- adapter: same contract as TmdbApi, Trakt underneath ----------------------

class TraktTmdbApi(private val trakt: TraktApi) : TmdbApi {

    private fun page(list: List<AnimeDto>) = TmdbResponse(page = 1, results = list, totalPages = 1, totalResults = list.size)

    override suspend fun getMovieReleaseDates(id: Int): ReleaseDatesDto =
        TraktMappers.releaseDates(trakt.getMovie(id.toString()) as JsonObject)

    override suspend fun getTvContentRatings(id: Int): ContentRatingsDto =
        TraktMappers.contentRatings(trakt.getShow(id.toString()) as JsonObject)

    override suspend fun getImages(mediaType: String, id: Int, languages: String): TitleImagesDto {
        val el = if (mediaType == "movie") trakt.getMovie(id.toString()) else trakt.getShow(id.toString())
        return TraktMappers.toTitleImages((el as JsonObject))
    }

    override suspend fun getExternalIds(mediaType: String, id: Int): ExternalIdsDto {
        val el = if (mediaType == "movie") trakt.getMovie(id.toString()) else trakt.getShow(id.toString())
        return TraktMappers.toExternalIds(el as JsonObject)
    }

    override suspend fun discoverMovie(page: Int, sortBy: String?, withGenres: String?, withKeywords: String?): TmdbResponse<AnimeDto> {
        val genre = genreName(withGenres)
        val el = if (genre != null) trakt.search(type = "movie", genres = genre, page = page) else trakt.popularMovies(page = page)
        return page(TraktMappers.toAnimeDtoList(el, "movie"))
    }

    override suspend fun discoverTv(page: Int, sortBy: String?, withGenres: String?, withKeywords: String?): TmdbResponse<AnimeDto> {
        val genre = genreName(withGenres)
        val el = if (genre != null) trakt.search(type = "show", genres = genre, page = page) else trakt.popularShows(page = page)
        return page(TraktMappers.toAnimeDtoList(el, "tv"))
    }

    override suspend fun getTrendingAll(timeWindow: String, page: Int): TmdbResponse<AnimeDto> {
        val m = TraktMappers.toAnimeDtoList(trakt.trendingMovies(period = timeWindow, page = page), "movie")
        val t = TraktMappers.toAnimeDtoList(trakt.trendingShows(period = timeWindow, page = page), "tv")
        return page(m + t)
    }

    override suspend fun getOnTheAir(page: Int): TmdbResponse<AnimeDto> =
        page(TraktMappers.toAnimeDtoList(trakt.trendingShows(page = page), "tv"))

    override suspend fun discoverTvWith(filters: Map<String, String>): TmdbResponse<AnimeDto> {
        val genre = genreName(filters["with_genres"])
        val el = if (genre != null) trakt.search(type = "show", genres = genre) else trakt.popularShows()
        return page(TraktMappers.toAnimeDtoList(el, "tv"))
    }

    override suspend fun discoverMovieWith(filters: Map<String, String>): TmdbResponse<AnimeDto> {
        val genre = genreName(filters["with_genres"])
        val el = if (genre != null) trakt.search(type = "movie", genres = genre) else trakt.popularMovies()
        return page(TraktMappers.toAnimeDtoList(el, "movie"))
    }

    override suspend fun searchKeyword(query: String, page: Int): TmdbResponse<KeywordDto> {
        val el = runCatching { trakt.search(type = "keyword", query = query) }.getOrNull()
        val arr = el as? JsonArray ?: return TmdbResponse(1, emptyList(), 1, 0)
        val list = arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val inner = obj["keyword"] as? JsonObject ?: obj
            TraktMappers.keywordDto(inner)
        }
        return TmdbResponse(1, list, 1, list.size)
    }

    override suspend fun getPopularAnime(page: Int, sortBy: String, genres: String, language: String, keywords: String): TmdbResponse<AnimeDto> {
        val m = TraktMappers.toAnimeDtoList(trakt.search(type = "movie", genres = "animation", page = page), "movie")
        val t = TraktMappers.toAnimeDtoList(trakt.search(type = "show", genres = "animation", page = page), "tv")
        return page(m + t)
    }

    override suspend fun getTrendingAnime(timeWindow: String, page: Int): TmdbResponse<AnimeDto> =
        page(TraktMappers.toAnimeDtoList(trakt.trendingShows(period = timeWindow, page = page), "tv"))

    override suspend fun getTopRatedAnime(page: Int, language: String): TmdbResponse<AnimeDto> =
        page(TraktMappers.toAnimeDtoList(trakt.popularShows(page = page), "tv"))

    override suspend fun getAiringTodayAnime(page: Int, language: String, timezone: String): TmdbResponse<AnimeDto> =
        page(TraktMappers.toAnimeDtoList(trakt.trendingShows(page = page), "tv"))

    override suspend fun searchMulti(query: String, page: Int): TmdbResponse<AnimeDto> {
        val m = TraktMappers.toAnimeDtoList(trakt.search(type = "movie", query = query, page = page), "movie")
        val t = TraktMappers.toAnimeDtoList(trakt.search(type = "show", query = query, page = page), "tv")
        return page(m + t)
    }

    override suspend fun searchMovie(query: String, page: Int): TmdbResponse<AnimeDto> =
        page(TraktMappers.toAnimeDtoList(trakt.search(type = "movie", query = query, page = page), "movie"))

    override suspend fun searchTv(query: String, page: Int): TmdbResponse<AnimeDto> =
        page(TraktMappers.toAnimeDtoList(trakt.search(type = "show", query = query, page = page), "tv"))

    override suspend fun getAnimeDetails(id: Int, appendToResponse: String?): AnimeDetailsDto =
        TraktMappers.toDetails(trakt.getShow(id.toString()) as JsonObject, "tv")

    override suspend fun getMovieDetails(id: Int, appendToResponse: String?): AnimeDetailsDto =
        TraktMappers.toDetails(trakt.getMovie(id.toString()) as JsonObject, "movie")

    override suspend fun getSeasonDetails(id: Int, seasonNumber: Int): SeasonDetailsDto =
        TraktMappers.toSeason(trakt.getSeason(id.toString(), seasonNumber), seasonNumber)

    override suspend fun getPerson(id: Int, appendToResponse: String): PersonDto =
        TraktMappers.toPerson(trakt.getPerson(id.toString()) as JsonObject)
}