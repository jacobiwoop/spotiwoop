package com.spotywoop.kt.data

import com.spotywoop.kt.playback.AudiomackSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Titre renvoyé par le catalogue (Audiomack ou Spotify), avec ses infos de classement. */
data class ApiTrack(
    val track: TrackResult,
    val rank: Int = 0,
    val change: String = "",
    val plays: Long = 0,
)

/** Vignette d'album ou de playlist. */
data class ApiCard(
    val kind: String,
    val ref: String,
    val title: String,
    val subtitle: String?,
    val image: String?,
    val explicit: Boolean,
    val plays: Long,
)

/** Fiche artiste : Spotify (statistiques, top titres, discographie, artistes similaires). */
data class ArtistPage(
    val ref: String,
    val name: String,
    val image: String?,
    val banner: String?,
    val followers: Long,
    val monthlyListeners: Long,
    val bio: String?,
    val topCities: List<TopCity>,
    val topTracks: List<TrackResult>,
    val albums: List<ApiCard>,
    val singles: List<ApiCard>,
    val related: List<ApiCard>,
    val links: List<Pair<String, String>>,
)

data class TopCity(val city: String, val country: String, val listeners: Long)

/** Album ou playlist complet, avec ses informations de sortie. */
data class CollectionPage(
    val kind: String,
    val ref: String,
    val title: String,
    val subtitle: String?,
    val subtitleRef: String?,
    val image: String?,
    val description: String?,
    val date: String?,
    val label: String?,
    val copyright: String?,
    val plays: Long,
    val followers: Long,
    val totalTracks: Int,
    val tracks: List<TrackResult>,
)

data class DiscoverData(
    val trendingSongs: List<ApiTrack>,
    val top: List<ApiTrack>,
    val trendingAlbums: List<ApiCard>,
    val recent: List<ApiTrack>,
)

/**
 * Catalogue 100 % autonome exécuté directement sur le téléphone (Audiomack + Spotify GraphQL),
 * sans aucun appel à un serveur Vercel externe.
 */
object SpotiwoopApi {
    private val spotify = SpotifyClient()
    private val isoDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)

    suspend fun discover(genre: String, country: String = "BJ"): DiscoverData = withContext(Dispatchers.IO) {
        val cacheKey = "discover?genre=$genre&country=$country"
        try {
            val data = fetchDiscoverDirect(genre, country)
            OfflineCache.write(cacheKey, encodeDiscover(data).toString())
            data
        } catch (e: IOException) {
            OfflineCache.read(cacheKey)?.let { runCatching { decodeDiscover(JSONObject(it)) }.getOrNull() } ?: throw e
        }
    }

    private suspend fun fetchDiscoverDirect(genre: String, country: String): DiscoverData = coroutineScope {
        val songsJob = async(Dispatchers.IO) { runCatching { AudiomackSource.trending(genre, albums = false, limit = 12) } }
        val albumsJob = async(Dispatchers.IO) { runCatching { AudiomackSource.trending(genre, albums = true, limit = 12) } }
        val recentJob = async(Dispatchers.IO) { runCatching { AudiomackSource.recent(genre, limit = 12) } }
        val topJob = async(Dispatchers.IO) { runCatching { AudiomackSource.chart("songs", country, genre, limit = 10) } }

        val songs = songsJob.await().getOrNull()?.let(::parseAmTracks).orEmpty()
        val albums = albumsJob.await().getOrNull()?.let { parseAmCards(it, "album") }.orEmpty()
        val recent = recentJob.await().getOrNull()?.let(::parseAmTracks).orEmpty()
        val top = topJob.await().getOrNull()?.let(::parseAmTracks).orEmpty()

        if (songs.isNotEmpty() || albums.isNotEmpty() || recent.isNotEmpty() || top.isNotEmpty()) {
            return@coroutineScope DiscoverData(
                trendingSongs = songs,
                top = top,
                trendingAlbums = albums,
                recent = recent,
            )
        }

        // Repli direct sur Spotify si Audiomack ne répond pas
        val spQuery = if (genre.isBlank()) "Top Hits" else genre
        val spRes = spotify.search(spQuery, limit = 12, offset = 0)
        if (spRes.tracks.isEmpty() && spRes.albums.isEmpty()) {
            throw IOException("Catalogue indisponible")
        }
        DiscoverData(
            trendingSongs = spRes.tracks.map { t ->
                ApiTrack(track = t.copy(id = if (t.id.startsWith("sp:")) t.id else "sp:${t.id}"))
            },
            top = emptyList(),
            trendingAlbums = spRes.albums.map { a ->
                ApiCard(
                    kind = "album",
                    ref = "sp:${a.id}",
                    title = a.name,
                    subtitle = a.artists,
                    image = a.cover,
                    explicit = false,
                    plays = 0L,
                )
            },
            recent = emptyList(),
        )
    }

    /** Titres d'un album ou d'une playlist ; [ref] vaut "sp:<id>" ou "am:<…>". */
    suspend fun collectionTracks(kind: String, ref: String): List<TrackResult> =
        collection(kind, ref).tracks

    /** Fiche artiste ; [ref] vaut "sp:<id>" ou "name:<nom>". */
    suspend fun artist(ref: String): ArtistPage = withContext(Dispatchers.IO) {
        val cacheKey = "artist?ref=$ref"
        try {
            val page = fetchArtistDirect(ref)
            OfflineCache.write(cacheKey, encodeArtist(page).toString())
            page
        } catch (e: NotFound) {
            throw e
        } catch (e: IOException) {
            OfflineCache.read(cacheKey)?.let { runCatching { decodeArtist(JSONObject(it)) }.getOrNull() } ?: throw e
        }
    }

    private suspend fun fetchArtistDirect(ref: String): ArtistPage {
        val id = when {
            ref.startsWith("sp:") -> ref.removePrefix("sp:").trim()
            ref.startsWith("name:") -> {
                val name = ref.removePrefix("name:").trim()
                if (name.isEmpty()) throw NotFound()
                val want = com.spotywoop.kt.playback.SongMatch.normalize(name)
                val res = spotify.search(name, limit = 8, offset = 0)
                val exact = res.artists.firstOrNull { com.spotywoop.kt.playback.SongMatch.normalize(it.name) == want }
                exact?.id ?: throw NotFound()
            }
            else -> throw NotFound()
        }
        if (id.isEmpty()) throw NotFound()
        return spotify.artist(id)
    }

    /** Album ou playlist complet ; [ref] vaut "sp:<id>" ou "am:<…>". */
    suspend fun collection(kind: String, ref: String): CollectionPage = withContext(Dispatchers.IO) {
        val route = if (kind == "album") "album" else "playlist"
        val cacheKey = "$route?ref=$ref"
        try {
            val page = fetchCollectionDirect(kind, ref)
            OfflineCache.write(cacheKey, encodeCollection(page).toString())
            page
        } catch (e: NotFound) {
            throw e
        } catch (e: IOException) {
            OfflineCache.read(cacheKey)?.let { runCatching { decodeCollection(kind, ref, JSONObject(it)) }.getOrNull() } ?: throw e
        }
    }

    private suspend fun fetchCollectionDirect(kind: String, ref: String): CollectionPage {
        return when {
            ref.startsWith("sp:") -> {
                val id = ref.removePrefix("sp:").trim()
                if (id.isEmpty()) throw NotFound()
                if (kind == "album") spotify.album(id) else spotify.playlist(id)
            }
            ref.startsWith("am:") -> {
                val raw = ref.removePrefix("am:").trim()
                if (kind == "album") {
                    val slash = raw.indexOf('/')
                    if (slash <= 0 || slash >= raw.lastIndex) throw NotFound()
                    val artistSlug = raw.substring(0, slash)
                    val albumSlug = raw.substring(slash + 1)
                    parseAmAlbum(ref, AudiomackSource.album(artistSlug, albumSlug))
                } else {
                    val id = raw.toLongOrNull() ?: throw NotFound()
                    parseAmPlaylist(ref, AudiomackSource.playlist(id))
                }
            }
            else -> throw NotFound()
        }
    }

    /** Référence d'un album connu seulement par son nom (menu ⋮ d'un titre) : premier album du même artiste. */
    suspend fun findAlbumRef(album: String, artist: String): String? = withContext(Dispatchers.IO) {
        val q = "$album $artist".trim()
        if (q.isEmpty()) return@withContext null
        val albums = runCatching { spotify.search(q, limit = 10, offset = 0).albums }.getOrDefault(emptyList())
        val main = artist.substringBefore(",").trim()
        val match = albums.firstOrNull { it.name.equals(album, true) && it.artists.contains(main, true) }
            ?: albums.firstOrNull { it.name.equals(album, true) }
            ?: albums.firstOrNull { it.artists.contains(main, true) }
        match?.id?.takeIf { it.isNotBlank() }?.let { "sp:$it" }
    }

    /** Radio Spotify d'un artiste (bouton « Radio de l'artiste »). */
    suspend fun artistRadio(name: String): List<TrackResult> = withContext(Dispatchers.IO) {
        if (name.isBlank()) return@withContext emptyList()
        spotify.artistRadio(name)
    }

    /** Suggestions locales sans serveur externe (YouTube et radio Spotify sont déjà appelés en amont). */
    @Suppress("UNUSED_PARAMETER")
    suspend fun radio(seedId: String, artists: String, title: String, durationMs: Long): List<TrackResult> =
        emptyList()

    /** Plus d'appel serveur pour les paroles : LyricsClient interroge directement LRCLIB / KPoe / SpicyLyrics. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun lyrics(artist: String, title: String, album: String?, durationSec: Long): LyricsResult? =
        null

    private class NotFound : IOException("introuvable")

    // ---------- Parsing Audiomack direct ----------

    private fun amImage(u: String?, width: Int): String? {
        if (u.isNullOrBlank()) return null
        if (!u.contains("i.audiomack.com") || u.contains("?")) return u
        return "$u?width=$width"
    }

    private fun flexString(o: JSONObject, key: String): String {
        val v = o.opt(key) ?: return ""
        return when (v) {
            is JSONObject -> v.optString("name", "")
            is Boolean -> ""
            JSONObject.NULL -> ""
            else -> v.toString().let { if (it == "null" || it == "false" || it == "true") "" else it }
        }
    }

    private fun flexLong(o: JSONObject, key: String): Long {
        val v = o.opt(key) ?: return 0L
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: v.toDoubleOrNull()?.toLong() ?: 0L
            else -> 0L
        }
    }

    private fun parseAmTrack(it: JSONObject): ApiTrack? {
        val id = flexLong(it, "id").takeIf { it > 0 } ?: flexLong(it, "song_id")
        val title = flexString(it, "title")
        if (id <= 0 || title.isBlank()) return null
        var artist = flexString(it, "artist")
        val feat = flexString(it, "featuring")
        if (feat.isNotBlank() && !artist.contains(feat, ignoreCase = true)) {
            artist = if (artist.isBlank()) feat else "$artist feat. $feat"
        }
        val rankData = it.optJSONObject("rank_data")
        val stats = it.optJSONObject("stats")
        return ApiTrack(
            track = TrackResult(
                id = "am:$id",
                name = title,
                artists = artist,
                album = flexString(it, "album"),
                durationMs = flexLong(it, "duration") * 1000L,
                cover = amImage(flexString(it, "image"), 300),
                isExplicit = flexString(it, "explicit") == "yes",
            ),
            rank = rankData?.optInt("rank", 0) ?: 0,
            change = rankData?.optString("dailyChange", "") ?: "",
            plays = stats?.let { s -> flexLong(s, "plays-raw") } ?: 0L,
        )
    }

    private fun parseAmTracks(arr: JSONArray): List<ApiTrack> =
        (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::parseAmTrack) }

    private fun parseAmCards(arr: JSONArray, kind: String): List<ApiCard> =
        (0 until arr.length()).mapNotNull { i ->
            val it = arr.optJSONObject(i) ?: return@mapNotNull null
            val uploader = it.optJSONObject("uploader")
            val ref = when (kind) {
                "album" -> {
                    val uSlug = uploader?.optString("url_slug", "").orEmpty()
                    val slug = flexString(it, "url_slug")
                    if (uSlug.isNotBlank() && slug.isNotBlank()) "am:$uSlug/$slug" else ""
                }
                "playlist" -> flexLong(it, "id").takeIf { id -> id > 0 }?.let { id -> "am:$id" }.orEmpty()
                else -> ""
            }
            val title = flexString(it, "title")
            if (ref.isBlank() || title.isBlank()) return@mapNotNull null
            val sub = flexString(it, "artist").ifBlank { uploader?.optString("name", "").orEmpty() }.ifBlank { null }
            val stats = it.optJSONObject("stats")
            ApiCard(
                kind = kind,
                ref = ref,
                title = title,
                subtitle = sub,
                image = amImage(flexString(it, "image"), 400),
                explicit = flexString(it, "explicit") == "yes",
                plays = stats?.let { s -> flexLong(s, "plays-raw") } ?: 0L,
            )
        }

    private fun parseAmAlbum(ref: String, a: JSONObject): CollectionPage {
        val cover = amImage(flexString(a, "image"), 640)
        val artist = flexString(a, "artist")
        val released = flexLong(a, "released")
        val date = if (released > 0) isoDateFormatter.format(Instant.ofEpochSecond(released)) else null
        val rawTracks = a.optJSONArray("tracks") ?: JSONArray()
        val trackList = parseAmTracks(rawTracks).map {
            if (it.track.cover.isNullOrBlank()) it.track.copy(cover = cover) else it.track
        }
        return CollectionPage(
            kind = "album",
            ref = ref,
            title = flexString(a, "title"),
            subtitle = artist.ifBlank { null },
            subtitleRef = artist.takeIf { it.isNotBlank() }?.let { "name:$it" },
            image = cover,
            description = flexString(a, "description").ifBlank { null },
            date = date,
            label = null,
            copyright = null,
            plays = a.optJSONObject("stats")?.let { flexLong(it, "plays-raw") } ?: 0L,
            followers = 0L,
            totalTracks = trackList.size,
            tracks = trackList,
        )
    }

    private fun parseAmPlaylist(ref: String, p: JSONObject): CollectionPage {
        val rawTracks = p.optJSONArray("tracks") ?: JSONArray()
        val trackList = parseAmTracks(rawTracks).map { it.track }
        return CollectionPage(
            kind = "playlist",
            ref = ref,
            title = flexString(p, "title"),
            subtitle = flexString(p, "artist").ifBlank { null },
            subtitleRef = null,
            image = amImage(flexString(p, "image"), 640),
            description = flexString(p, "description").ifBlank { null },
            date = null,
            label = null,
            copyright = null,
            plays = p.optJSONObject("stats")?.let { flexLong(it, "plays-raw") } ?: 0L,
            followers = 0L,
            totalTracks = trackList.size,
            tracks = trackList,
        )
    }

    // ---------- Sérialisation OfflineCache ----------

    private fun encodeDiscover(d: DiscoverData): JSONObject = JSONObject().apply {
        put("trendingSongs", encodeTracks(d.trendingSongs))
        put("top", encodeTracks(d.top))
        put("trendingAlbums", encodeCards(d.trendingAlbums))
        put("recent", encodeTracks(d.recent))
    }

    private fun decodeDiscover(o: JSONObject): DiscoverData = DiscoverData(
        trendingSongs = decodeTracks(o.optJSONArray("trendingSongs")),
        top = decodeTracks(o.optJSONArray("top")),
        trendingAlbums = decodeCards(o.optJSONArray("trendingAlbums")),
        recent = decodeTracks(o.optJSONArray("recent")),
    )

    private fun encodeArtist(p: ArtistPage): JSONObject = JSONObject().apply {
        put("ref", p.ref)
        put("name", p.name)
        put("image", p.image.orEmpty())
        put("banner", p.banner.orEmpty())
        put("followers", p.followers)
        put("monthlyListeners", p.monthlyListeners)
        put("bio", p.bio.orEmpty())
        put("topCities", JSONArray().apply {
            p.topCities.forEach { c ->
                put(JSONObject().put("city", c.city).put("country", c.country).put("listeners", c.listeners))
            }
        })
        put("topTracks", encodeTracks(p.topTracks.map { ApiTrack(it) }))
        put("albums", encodeCards(p.albums))
        put("singles", encodeCards(p.singles))
        put("related", encodeCards(p.related))
        put("links", JSONArray().apply {
            p.links.forEach { (n, u) -> put(JSONObject().put("name", n).put("url", u)) }
        })
    }

    private fun decodeArtist(o: JSONObject): ArtistPage {
        val cities = o.optJSONArray("topCities")
        val links = o.optJSONArray("links")
        return ArtistPage(
            ref = o.optString("ref"),
            name = o.optString("name"),
            image = o.optString("image").ifBlank { null },
            banner = o.optString("banner").ifBlank { null },
            followers = o.optLong("followers"),
            monthlyListeners = o.optLong("monthlyListeners"),
            bio = o.optString("bio").ifBlank { null },
            topCities = (0 until (cities?.length() ?: 0)).map { i ->
                cities!!.getJSONObject(i).let { TopCity(it.optString("city"), it.optString("country"), it.optLong("listeners")) }
            },
            topTracks = decodeTracks(o.optJSONArray("topTracks")).map { it.track },
            albums = decodeCards(o.optJSONArray("albums")),
            singles = decodeCards(o.optJSONArray("singles")),
            related = decodeCards(o.optJSONArray("related")),
            links = (0 until (links?.length() ?: 0)).map { i ->
                links!!.getJSONObject(i).let { it.optString("name") to it.optString("url") }
            },
        )
    }

    private fun encodeCollection(c: CollectionPage): JSONObject = JSONObject().apply {
        put("ref", c.ref)
        put("title", c.title)
        put("subtitle", c.subtitle.orEmpty())
        put("subtitleRef", c.subtitleRef.orEmpty())
        put("image", c.image.orEmpty())
        put("description", c.description.orEmpty())
        put("date", c.date.orEmpty())
        put("label", c.label.orEmpty())
        put("copyright", c.copyright.orEmpty())
        put("plays", c.plays)
        put("followers", c.followers)
        put("totalTracks", c.totalTracks)
        put("tracks", encodeTracks(c.tracks.map { ApiTrack(it) }))
    }

    private fun decodeCollection(kind: String, ref: String, o: JSONObject): CollectionPage = CollectionPage(
        kind = kind,
        ref = o.optString("ref").ifBlank { ref },
        title = o.optString("title"),
        subtitle = o.optString("subtitle").ifBlank { null },
        subtitleRef = o.optString("subtitleRef").ifBlank { null },
        image = o.optString("image").ifBlank { null },
        description = o.optString("description").ifBlank { null },
        date = o.optString("date").ifBlank { null },
        label = o.optString("label").ifBlank { null },
        copyright = o.optString("copyright").ifBlank { null },
        plays = o.optLong("plays"),
        followers = o.optLong("followers"),
        totalTracks = o.optInt("totalTracks"),
        tracks = decodeTracks(o.optJSONArray("tracks")).map { it.track },
    )

    private fun encodeTracks(list: List<ApiTrack>): JSONArray = JSONArray().apply {
        list.forEach { it ->
            put(JSONObject().apply {
                put("id", it.track.id)
                put("title", it.track.name)
                put("artist", it.track.artists)
                put("album", it.track.album)
                put("duration", (it.track.durationMs + 500) / 1000)
                put("image", it.track.cover.orEmpty())
                put("explicit", it.track.isExplicit)
                put("rank", it.rank)
                put("change", it.change)
                put("plays", it.plays)
            })
        }
    }

    private fun decodeTracks(a: JSONArray?): List<ApiTrack> = (0 until (a?.length() ?: 0)).map { i ->
        val t = a!!.getJSONObject(i)
        ApiTrack(
            track = TrackResult(
                id = t.optString("id"),
                name = t.optString("title"),
                artists = t.optString("artist"),
                album = t.optString("album"),
                durationMs = t.optLong("duration") * 1000,
                cover = t.optString("image").ifBlank { null },
                isExplicit = t.optBoolean("explicit"),
            ),
            rank = t.optInt("rank"),
            change = t.optString("change"),
            plays = t.optLong("plays"),
        )
    }

    private fun encodeCards(list: List<ApiCard>): JSONArray = JSONArray().apply {
        list.forEach { c ->
            put(JSONObject().apply {
                put("kind", c.kind)
                put("ref", c.ref)
                put("title", c.title)
                put("subtitle", c.subtitle.orEmpty())
                put("image", c.image.orEmpty())
                put("explicit", c.explicit)
                put("plays", c.plays)
            })
        }
    }

    private fun decodeCards(a: JSONArray?): List<ApiCard> = (0 until (a?.length() ?: 0)).map { i ->
        val c = a!!.getJSONObject(i)
        ApiCard(
            kind = c.optString("kind"),
            ref = c.optString("ref"),
            title = c.optString("title"),
            subtitle = c.optString("subtitle").ifBlank { null },
            image = c.optString("image").ifBlank { null },
            explicit = c.optBoolean("explicit"),
            plays = c.optLong("plays"),
        )
    }
}
