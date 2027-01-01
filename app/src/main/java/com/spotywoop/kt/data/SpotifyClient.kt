package com.spotywoop.kt.data

import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

class SpotifyException(message: String) : IOException(message)

/**
 * Client anonyme du web player Spotify, porté de SpotiFLAC (spotfetch.go) :
 * page d'accueil (clientVersion + cookie sp_t) → token TOTP → client token → GraphQL pathfinder.
 */
class SpotifyClient(
    private val http: OkHttpClient = OkHttpClient.Builder().addInterceptor(com.spotywoop.kt.data.AppLog.Http)
        .callTimeout(30, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    private var accessToken = ""
    private var accessTokenExpiresAt = 0L
    private var clientToken = ""
    private var clientId = ""
    private var deviceId = ""
    private var clientVersion = ""
    private val cookies = mutableMapOf<String, String>()

    private val hashes = java.util.concurrent.ConcurrentHashMap<String, String>(
        mapOf(
            "searchDesktop" to SEARCH_DESKTOP_HASH,
            "queryArtistOverview" to HASH_ARTIST_OVERVIEW,
            "getAlbum" to HASH_ALBUM,
            "fetchPlaylist" to HASH_PLAYLIST,
        )
    )

    private fun hashFor(op: String): String = hashes[op] ?: ""

    private fun persistedQuery(op: String, variables: JsonObject): JsonObject = buildJsonObject {
        put("operationName", op)
        put("variables", variables)
        putJsonObject("extensions") {
            putJsonObject("persistedQuery") {
                put("version", 1)
                put("sha256Hash", hashFor(op))
            }
        }
    }

    private suspend fun queryWithRepair(op: String, variables: JsonObject): JsonObject {
        val res = query(persistedQuery(op, variables))
        val errs = res.arr("errors").filterIsInstance<JsonObject>()
        val hashBroken = errs.any {
            val msg = it.str("message")
            msg.contains("PersistedQueryNotFound", ignoreCase = true) || msg.contains("PersistedQueryNotSupported", ignoreCase = true)
        }
        if (hashBroken && repairHash(op)) {
            return query(persistedQuery(op, variables))
        }
        return res
    }

    private suspend fun repairHash(op: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = http.newCall(Request.Builder().url("https://open.spotify.com").header("User-Agent", USER_AGENT).build())
                .execute().use { if (it.code == 200) it.body?.string().orEmpty() else "" }
            val reScript = Regex("""https://open\.spotifycdn\.com/cdn/build/web-player/[^"']+\.js""")
            val reHash = Regex("""["']${Regex.escape(op)}["'][^a-f0-9]{1,80}([a-f0-9]{64})""")
            val scripts = reScript.findAll(html).map { it.value }.distinct().take(6).toList()
            for (url in scripts) {
                val js = runCatching {
                    http.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build())
                        .execute().use { if (it.code == 200) it.body?.string().orEmpty() else "" }
                }.getOrDefault("")
                val found = reHash.find(js)?.groupValues?.getOrNull(1)
                if (!found.isNullOrEmpty()) {
                    hashes[op] = found
                    android.util.Log.i("SpotifyClient", "Hash auto-réparé pour $op : $found")
                    return@withContext true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    suspend fun search(query: String, limit: Int = 50, offset: Int = 0): SearchResults {
        require(query.isNotBlank()) { "La recherche ne peut pas être vide" }
        val vars = buildJsonObject {
            put("searchTerm", query)
            put("offset", offset)
            put("limit", limit.coerceIn(1, 50))
            put("numberOfTopResults", 5)
            put("includeAudiobooks", true)
            put("includeArtistHasConcertsField", false)
            put("includePreReleases", true)
            put("includeAuthors", false)
        }
        return SearchParser.parse(queryWithRepair("searchDesktop", vars))
    }

    /** Fiche artiste Spotify complète (statistiques, top titres, discographie, artistes similaires). */
    suspend fun artist(id: String): ArtistPage {
        require(id.isNotBlank()) { "Identifiant d'artiste vide" }
        val vars = buildJsonObject {
            put("uri", "spotify:artist:$id")
            put("locale", "")
            put("includePrerelease", true)
        }
        val a = queryWithRepair("queryArtistOverview", vars).obj("data").obj("artistUnion")
        val profile = a.obj("profile")
        val name = profile.str("name")
        if (name.isEmpty()) throw SpotifyException("Artiste $id introuvable")
        val stats = a.obj("stats")
        val visuals = a.obj("visuals")
        val disco = a.obj("discography")
        val artistId = a.str("id").ifEmpty { id }
        val header = largestImage(a.obj("headerImage").obj("data"))
            ?: largestImage(visuals.obj("headerImage"))

        return ArtistPage(
            ref = "sp:$artistId",
            name = name,
            image = largestImage(visuals.obj("avatarImage")),
            banner = header,
            followers = stats.num("followers").toLong(),
            monthlyListeners = stats.num("monthlyListeners").toLong(),
            bio = stripHtml(profile.obj("biography").str("text")).ifBlank { null },
            topCities = stats.obj("topCities").arr("items").filterIsInstance<JsonObject>().map { c ->
                TopCity(c.str("city"), c.str("country"), c.num("numberOfListeners").toLong())
            },
            topTracks = disco.obj("topTracks").arr("items").filterIsInstance<JsonObject>().mapNotNull { item ->
                parseCatalogTrack(item.obj("track"))
            },
            albums = parseReleases(disco.obj("albums")),
            singles = parseReleases(disco.obj("singles")),
            related = a.obj("relatedContent").obj("relatedArtists").arr("items").filterIsInstance<JsonObject>().mapNotNull { m ->
                val rName = m.obj("profile").str("name")
                if (rName.isEmpty()) return@mapNotNull null
                ApiCard(
                    kind = "artist",
                    ref = "sp:${idOf(m)}",
                    title = rName,
                    subtitle = null,
                    image = largestImage(m.obj("visuals").obj("avatarImage")),
                    explicit = false,
                    plays = 0L,
                )
            },
            links = profile.obj("externalLinks").arr("items").filterIsInstance<JsonObject>().map { l ->
                l.str("name") to l.str("url")
            },
        )
    }

    /** Album Spotify complet et ses titres (paginé au-delà de 50). */
    suspend fun album(id: String): CollectionPage {
        require(id.isNotBlank()) { "Identifiant d'album vide" }
        val vars = buildJsonObject {
            put("uri", "spotify:album:$id")
            put("locale", "")
            put("offset", 0)
            put("limit", 50)
        }
        val al = queryWithRepair("getAlbum", vars).obj("data").obj("albumUnion")
        val title = al.str("name")
        if (title.isEmpty()) throw SpotifyException("Album $id introuvable")
        val albumId = idOf(al).ifEmpty { id }
        val cover = largestImage(al.obj("coverArt"))
        val artistsObj = al.obj("artists")
        val artistsStr = artistNames(artistsObj)
        val firstArtistId = artistsObj.arr("items").filterIsInstance<JsonObject>().firstOrNull()?.let(::idOf).orEmpty()
        val copyright = al.obj("copyright").arr("items").filterIsInstance<JsonObject>().firstOrNull()?.str("text")?.ifBlank { null }
        val tracksObj = al.obj("tracksV2").ifEmpty { al.obj("tracks") }
        val trackList = tracksObj.arr("items").filterIsInstance<JsonObject>().mapNotNull { item ->
            parseCatalogTrack(item.obj("track"))?.copy(album = title, cover = cover)
        }.toMutableList()
        val total = tracksObj.num("totalCount").toInt().takeIf { it > 0 } ?: trackList.size
        var offset = trackList.size
        while (offset < total && offset < 500) {
            val pageVars = buildJsonObject {
                put("uri", "spotify:album:$id")
                put("locale", "")
                put("offset", offset)
                put("limit", 50)
            }
            val nextAl = runCatching { queryWithRepair("getAlbum", pageVars).obj("data").obj("albumUnion") }.getOrNull() ?: break
            val nextItems = nextAl.obj("tracksV2").ifEmpty { nextAl.obj("tracks") }.arr("items").filterIsInstance<JsonObject>()
            if (nextItems.isEmpty()) break
            for (item in nextItems) {
                parseCatalogTrack(item.obj("track"))?.copy(album = title, cover = cover)?.let { trackList.add(it) }
            }
            offset += nextItems.size
        }

        return CollectionPage(
            kind = "album",
            ref = "sp:$albumId",
            title = title,
            subtitle = artistsStr.ifBlank { null },
            subtitleRef = firstArtistId.takeIf { it.isNotEmpty() }?.let { "sp:$it" },
            image = cover,
            description = null,
            date = al.obj("date").str("isoString").substringBefore("T").ifBlank { null },
            label = al.str("label").ifBlank { null },
            copyright = copyright,
            plays = 0L,
            followers = 0L,
            totalTracks = total.coerceAtLeast(trackList.size),
            tracks = trackList,
        )
    }

    /** Playlist Spotify complète et ses titres (paginée au-delà de 100 jusqu'à 1000). */
    suspend fun playlist(id: String): CollectionPage {
        require(id.isNotBlank()) { "Identifiant de playlist vide" }
        val vars = buildJsonObject {
            put("uri", "spotify:playlist:$id")
            put("offset", 0)
            put("limit", 100)
            put("enableWatchFeedEntrypoint", false)
        }
        val pl = queryWithRepair("fetchPlaylist", vars).obj("data").obj("playlistV2")
        val title = pl.str("name")
        if (title.isEmpty()) throw SpotifyException("Playlist $id introuvable")
        val playlistId = idOf(pl).ifEmpty { id }
        val cover = pl.obj("images").arr("items").filterIsInstance<JsonObject>().firstOrNull()?.let(::largestImage)
        val owner = pl.obj("members").arr("items").filterIsInstance<JsonObject>().firstOrNull()
            ?.obj("user")?.obj("data")?.str("name")?.ifBlank { null }
        val content = pl.obj("content")
        val trackList = content.arr("items").filterIsInstance<JsonObject>().mapNotNull { item ->
            parseCatalogTrack(item.obj("itemV2").obj("data"))
        }.toMutableList()
        val total = content.num("totalCount").toInt().takeIf { it > 0 } ?: trackList.size
        var offset = trackList.size
        while (offset < total && offset < 1000) {
            val pageVars = buildJsonObject {
                put("uri", "spotify:playlist:$id")
                put("offset", offset)
                put("limit", 100)
                put("enableWatchFeedEntrypoint", false)
            }
            val nextPl = runCatching { queryWithRepair("fetchPlaylist", pageVars).obj("data").obj("playlistV2") }.getOrNull() ?: break
            val nextItems = nextPl.obj("content").arr("items").filterIsInstance<JsonObject>()
            if (nextItems.isEmpty()) break
            for (item in nextItems) {
                parseCatalogTrack(item.obj("itemV2").obj("data"))?.let { trackList.add(it) }
            }
            offset += nextItems.size
        }

        return CollectionPage(
            kind = "playlist",
            ref = "sp:$playlistId",
            title = title,
            subtitle = owner,
            subtitleRef = null,
            image = cover,
            description = stripHtml(pl.str("description")).ifBlank { null },
            date = null,
            label = null,
            copyright = null,
            plays = 0L,
            followers = pl.num("followers").toLong(),
            totalTracks = total.coerceAtLeast(trackList.size),
            tracks = trackList,
        )
    }

    /** Titre Spotify résolu via la page embed (__NEXT_DATA__). */
    suspend fun track(id: String): TrackResult = withContext(Dispatchers.IO) {
        val rawId = id.removePrefix("sp:").trim()
        val req = Request.Builder()
            .url("https://open.spotify.com/embed/track/$rawId")
            .header("User-Agent", USER_AGENT)
            .build()
        val html = http.newCall(req).execute().use { resp ->
            if (resp.code != 200) throw SpotifyException("Titre $rawId introuvable (HTTP ${resp.code})")
            resp.body?.string().orEmpty()
        }
        val m = NEXT_DATA_RE.find(html) ?: throw SpotifyException("Métadonnées du titre $rawId indisponibles")
        val root = json.parseToJsonElement(m.groupValues[1]) as JsonObject
        val entity = root.obj("props").obj("pageProps").obj("state").obj("data").obj("entity")
        val name = entity.str("name").ifEmpty { entity.str("title") }
        if (name.isEmpty()) throw SpotifyException("Titre $rawId introuvable")
        val artists = entity.arr("artists").filterIsInstance<JsonObject>().map { it.str("name") }.filter { it.isNotEmpty() }.joinToString(", ")
        val cover = entity.obj("visualIdentity").arr("image").filterIsInstance<JsonObject>().maxByOrNull { it.num("maxWidth") }?.str("url")
        TrackResult(
            id = "sp:$rawId",
            name = name,
            artists = artists,
            album = "",
            durationMs = entity.num("duration").toLong(),
            cover = cover,
            isExplicit = entity.bool("isExplicit"),
        )
    }

    data class SpotifyLink(val kind: String, val id: String)

    /** Parse ou suit un lien court spotify.link / spoti.fi / open.spotify.com / spotify:... */
    suspend fun resolveLink(raw: String): SpotifyLink? = withContext(Dispatchers.IO) {
        parseLink(raw)?.let { return@withContext it }
        val trimmed = raw.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return@withContext null
        val noRedirectClient = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
        var current = trimmed
        repeat(5) {
            val req = Request.Builder().url(current).header("User-Agent", USER_AGENT).build()
            noRedirectClient.newCall(req).execute().use { resp ->
                if (resp.code !in 300..399) return@withContext parseLink(current)
                val loc = resp.header("Location") ?: return@withContext null
                current = resp.request.url.resolve(loc)?.toString() ?: loc
                parseLink(current)?.let { return@withContext it }
            }
        }
        parseLink(current)
    }

    /** Radio générée par Spotify pour un artiste (« <Artiste> Radio »). */
    suspend fun artistRadio(artistName: String): List<TrackResult> {
        val res = search("$artistName Radio", limit = 10, offset = 0)
        val want = "${artistName.trim().lowercase()} radio"
        val exact = res.playlists.firstOrNull { it.id.startsWith(RADIO_PREFIX) && it.name.lowercase() == want }
        val fallback = res.playlists.firstOrNull { it.id.startsWith(RADIO_PREFIX) && it.name.lowercase().contains("radio") }
        val targetId = (exact ?: fallback)?.id ?: return emptyList()
        return playlist(targetId).tracks
    }

    private fun parseCatalogTrack(t: JsonObject): TrackResult? {
        val name = t.str("name")
        if (t.isEmpty() || name.isEmpty()) return null
        val dur = t.obj("duration").num("totalMilliseconds").takeIf { it > 0 }
            ?: t.obj("trackDuration").num("totalMilliseconds")
        val album = t.obj("albumOfTrack")
        val id = idOf(t)
        return TrackResult(
            id = if (id.isNotEmpty()) "sp:$id" else "",
            name = name,
            artists = artistNames(t.obj("artists")),
            album = album.str("name"),
            durationMs = dur.toLong(),
            cover = SearchParser.extractCover(album.obj("coverArt")),
            isExplicit = t.obj("contentRating").str("label") == "EXPLICIT",
        )
    }

    private fun parseReleases(section: JsonObject): List<ApiCard> =
        section.arr("items").filterIsInstance<JsonObject>().mapNotNull { item ->
            val r = item.obj("releases").arr("items").filterIsInstance<JsonObject>().firstOrNull() ?: return@mapNotNull null
            val name = r.str("name")
            if (name.isEmpty()) return@mapNotNull null
            val year = r.obj("date").num("year").toInt()
            ApiCard(
                kind = "album",
                ref = "sp:${idOf(r)}",
                title = name,
                subtitle = if (year > 0) year.toString() else null,
                image = SearchParser.extractCover(r.obj("coverArt")),
                explicit = false,
                plays = 0L,
            )
        }

    private fun idOf(obj: JsonObject): String =
        obj.str("id").trim().ifEmpty { obj.str("uri").substringAfterLast(':', "").trim() }

    private fun artistNames(artists: JsonObject): String =
        artists.arr("items").filterIsInstance<JsonObject>()
            .map { it.obj("profile").str("name") }
            .filter { it.isNotEmpty() }
            .joinToString(", ")

    private fun largestImage(img: JsonObject): String? {
        var best: String? = null
        var bestW = -1.0
        for (s in img.arr("sources").filterIsInstance<JsonObject>()) {
            val w = s.num("width").takeIf { it > 0 } ?: s.num("maxWidth")
            val u = s.str("url")
            if (u.isNotEmpty() && w > bestW) {
                best = u
                bestW = w
            }
        }
        return best
    }

    private fun stripHtml(s: String): String =
        s.replace(Regex("<[^>]*>"), "")
            .replace("&amp;", "&")
            .replace("&#x27;", "'")
            .replace("&#39;", "'")
            .replace("&quot;", "\"")
            .trim()

    suspend fun query(payload: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val (token, client, version) = mutex.withLock {
            if (!tokensValid()) initialize()
            Triple(accessToken, clientToken, clientVersion)
        }

        var response = postQuery(payload, token, client, version)
        if (response.first == 401 || response.first == 403) {
            val retry = mutex.withLock {
                if (accessToken == token) {
                    accessToken = ""
                    clientToken = ""
                    initialize()
                }
                Triple(accessToken, clientToken, clientVersion)
            }
            response = postQuery(payload, retry.first, retry.second, retry.third)
        }

        val (code, body) = response
        if (code != 200) throw SpotifyException("Requête API échouée : HTTP $code | ${body.take(200)}")
        json.parseToJsonElement(body) as JsonObject
    }

    private fun tokensValid() = accessToken.isNotEmpty() && clientToken.isNotEmpty() &&
        System.currentTimeMillis() < accessTokenExpiresAt - 30_000

    /** Récupère un token d'accès valide avec ses cookies de session (sp_t). */
    suspend fun getValidAccessToken(): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!tokensValid()) initialize()
            accessToken
        }
    }

    private fun postQuery(payload: JsonObject, token: String, client: String, version: String): Pair<Int, String> {
        val request = Request.Builder()
            .url("https://api-partner.spotify.com/pathfinder/v2/query")
            .header("Authorization", "Bearer $token")
            .header("Client-Token", client)
            .header("Spotify-App-Version", version)
            .header("User-Agent", USER_AGENT)
            .post(payload.toString().toByteArray().toRequestBody(JSON_TYPE))
            .build()
        return http.newCall(request).execute().use { it.code to it.body!!.string() }
    }

    private fun initialize() {
        fetchSessionInfo()
        fetchAccessToken()
        fetchClientToken()
    }

    private fun fetchSessionInfo() {
        val request = Request.Builder()
            .url("https://open.spotify.com")
            .header("User-Agent", USER_AGENT)
            .apply { if (cookies.isNotEmpty()) header("Cookie", cookieHeader()) }
            .build()
        http.newCall(request).execute().use { resp ->
            if (resp.code != 200) throw SpotifyException("Initialisation de session échouée : HTTP ${resp.code}")
            val body = resp.body!!.string()
            APP_SERVER_CONFIG.find(body)?.groupValues?.get(1)?.let { encoded ->
                runCatching {
                    val decoded = String(Base64.getDecoder().decode(encoded.trim()))
                    clientVersion = (json.parseToJsonElement(decoded) as JsonObject).str("clientVersion")
                }
            }
            storeCookies(resp)
        }
    }

    private fun fetchAccessToken() {
        var lastError: Exception? = null
        // Même tolérance que SpotiFLAC : fenêtre courante, puis ±30 s en cas de dérive d'horloge.
        for ((attempt, offset) in listOf(0L, -30_000L, 30_000L).withIndex()) {
            try {
                val totp = SpotifyTotp.generate(System.currentTimeMillis() + offset)
                val url = "https://open.spotify.com/api/token".toHttpUrl().newBuilder()
                    .addQueryParameter("reason", "init")
                    .addQueryParameter("productType", "web-player")
                    .addQueryParameter("totp", totp)
                    .addQueryParameter("totpVer", SpotifyTotp.VERSION.toString())
                    .addQueryParameter("totpServer", totp)
                    .build()
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Content-Type", "application/json;charset=UTF-8")
                    .build()
                http.newCall(request).execute().use { resp ->
                    val body = resp.body!!.string()
                    if (resp.code != 200) {
                        throw SpotifyException("Token refusé : HTTP ${resp.code} | ${body.trim().take(200)}")
                    }
                    val data = json.parseToJsonElement(body) as JsonObject
                    val token = data.str("accessToken")
                    val id = data.str("clientId")
                    if (token.isEmpty() || id.isEmpty()) throw SpotifyException("Réponse de token incomplète")
                    accessToken = token
                    clientId = id
                    val expiresMs = data.num("accessTokenExpirationTimestampMs").toLong()
                    accessTokenExpiresAt = if (expiresMs > 0) expiresMs else System.currentTimeMillis() + 55 * 60_000
                    storeCookies(resp)
                }
                return
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) Thread.sleep(400)
            }
        }
        throw lastError ?: SpotifyException("Récupération du token échouée")
    }

    private fun fetchClientToken() {
        val payload = buildJsonObject {
            putJsonObject("client_data") {
                put("client_version", clientVersion)
                put("client_id", clientId)
                putJsonObject("js_sdk_data") {
                    put("device_brand", "unknown")
                    put("device_model", "unknown")
                    put("os", "windows")
                    put("os_version", "NT 10.0")
                    put("device_id", deviceId)
                    put("device_type", "computer")
                }
            }
        }
        val request = Request.Builder()
            .url("https://clienttoken.spotify.com/v1/clienttoken")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(payload.toString().toByteArray().toRequestBody(JSON_TYPE))
            .build()
        http.newCall(request).execute().use { resp ->
            if (resp.code != 200) throw SpotifyException("Client token refusé : HTTP ${resp.code}")
            val data = json.parseToJsonElement(resp.body!!.string()) as JsonObject
            if (data.str("response_type") != "RESPONSE_GRANTED_TOKEN_RESPONSE") {
                throw SpotifyException("Type de réponse client token invalide")
            }
            clientToken = data.obj("granted_token").str("token")
        }
    }

    private fun storeCookies(resp: Response) {
        for (header in resp.headers("Set-Cookie")) {
            val pair = header.substringBefore(';')
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=', "").trim()
            if (name.isEmpty()) continue
            cookies[name] = value
            if (name == "sp_t") deviceId = value
        }
    }

    private fun cookieHeader() = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36"
        const val SEARCH_DESKTOP_HASH = "fcad5a3e0d5af727fb76966f06971c19cfa2275e6ff7671196753e008611873c"
        const val HASH_ARTIST_OVERVIEW = "9f8134ef565e78621f1e1793555bd6633c5ac144ae0f89604ed3ae3f80b3c8e6"
        const val HASH_ALBUM = "11c9cad9cb24c4f9e25ef9456f68621cfd6006a90f679e729c1d2f2fd70dfe16"
        const val HASH_PLAYLIST = "8964e8eafb21aa992a7d951d256d83285c04be2105d209262901de70cb97584a"
        const val RADIO_PREFIX = "37i9dQZF1E"
        // Sans « ; charset=utf-8 » : clienttoken.spotify.com répond 400 si le charset est présent.
        val JSON_TYPE = "application/json".toMediaType()
        val APP_SERVER_CONFIG = Regex("""<script id="appServerConfig" type="text/plain">([^<]+)</script>""")
        val NEXT_DATA_RE = Regex("""<script id="__NEXT_DATA__" type="application/json">([^<]+)</script>""")
        private val LINK_URI_RE = Regex("""^spotify:(track|album|playlist|artist):([A-Za-z0-9]{10,})$""")
        private val LINK_URL_RE = Regex("""https?://open\.spotify\.com/(?:intl-[a-z]{2}/)?(track|album|playlist|artist)/([A-Za-z0-9]{10,})""")
        private val SHORT_LINK_RE = Regex("""^https?://(spotify\.link|spoti\.fi)/\S+$""", RegexOption.IGNORE_CASE)

        fun isSpotifyLink(raw: String): Boolean {
            val s = raw.trim()
            return parseLink(s) != null || SHORT_LINK_RE.matches(s)
        }

        fun parseLink(raw: String): SpotifyLink? {
            val s = raw.trim()
            LINK_URI_RE.find(s)?.let { return SpotifyLink(it.groupValues[1], it.groupValues[2]) }
            LINK_URL_RE.find(s)?.let { return SpotifyLink(it.groupValues[1], it.groupValues[2]) }
            return null
        }
    }
}

