package com.spotywoop.kt.data

import android.content.Context
import android.content.SharedPreferences
import com.spotywoop.kt.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class UserAccount(
    val id: String,
    val username: String,
    val displayName: String,
)

data class AccountState(
    val token: String? = null,
    val user: UserAccount? = null,
    val lastSyncAt: Long = 0L,
    val busy: Boolean = false,
)

/**
 * Gestionnaire de compte Spotywoop (inscription, connexion JWT, synchronisation cloud
 * de la bibliothèque entre Android et le site web spotiwoop.molo.dpdns.org).
 */
object AccountManager {
    private const val PREFS = "spotiwoop_auth"
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .addInterceptor(AppLog.Http)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private var prefs: SharedPreferences? = null
    private val _state = MutableStateFlow(AccountState())
    val state: StateFlow<AccountState> = _state.asStateFlow()

    private val baseUrl: String
        get() = BuildConfig.SPOTIWOOP_BASE_URL.trimEnd('/')

    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = sp
        val token = sp.getString("token", null)
        val id = sp.getString("user_id", null)
        val username = sp.getString("username", null)
        val displayName = sp.getString("display_name", null)
        val lastSync = sp.getLong("last_sync", 0L)
        if (!token.isNullOrBlank() && !id.isNullOrBlank() && !username.isNullOrBlank()) {
            _state.value = AccountState(
                token = token,
                user = UserAccount(id, username, displayName ?: username),
                lastSyncAt = lastSync,
            )
        }
    }

    suspend fun register(username: String, password: String, displayName: String): Result<UserAccount> =
        authenticate("/api/auth/register", JSONObject().apply {
            put("username", username.trim())
            put("password", password)
            if (displayName.isNotBlank()) put("displayName", displayName.trim())
        })

    suspend fun login(username: String, password: String): Result<UserAccount> =
        authenticate("/api/auth/login", JSONObject().apply {
            put("username", username.trim())
            put("password", password)
        })

    private suspend fun authenticate(path: String, body: JSONObject): Result<UserAccount> = withContext(Dispatchers.IO) {
        _state.value = _state.value.copy(busy = true)
        try {
            val req = Request.Builder()
                .url("$baseUrl$path")
                .post(body.toString().toRequestBody(JSON_TYPE))
                .build()
            val (code, raw) = http.newCall(req).execute().use { it.code to it.body?.string().orEmpty() }
            val json = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (code !in 200..299) {
                throw IOException(json.optString("error").ifBlank { "Erreur serveur (HTTP $code)" })
            }
            val token = json.getString("token")
            val u = json.getJSONObject("user")
            val user = UserAccount(
                id = u.getString("id"),
                username = u.getString("username"),
                displayName = u.optString("displayName").ifBlank { u.getString("username") },
            )
            saveSession(token, user, _state.value.lastSyncAt)
            _state.value = AccountState(token = token, user = user, lastSyncAt = _state.value.lastSyncAt, busy = false)
            Result.success(user)
        } catch (e: Exception) {
            _state.value = _state.value.copy(busy = false)
            Result.failure(e)
        }
    }

    fun logout() {
        prefs?.edit()?.clear()?.apply()
        _state.value = AccountState()
    }

    /** Envoie la bibliothèque locale vers le serveur. */
    suspend fun syncPush(): Result<Unit> = withContext(Dispatchers.IO) {
        val token = _state.value.token ?: return@withContext Result.failure(IOException("Non connecté"))
        _state.value = _state.value.copy(busy = true)
        try {
            val payload = JSONObject().apply {
                put("liked", JSONArray().apply {
                    LocalLibraryStore.likedTracks.value.forEach { put(toWebTrack(it)) }
                })
                put("recent", JSONArray().apply {
                    LocalLibraryStore.recentlyPlayed.value.forEach { put(toWebTrack(it)) }
                })
                put("playlists", JSONArray().apply {
                    LocalLibraryStore.playlists.value.forEach { p ->
                        put(JSONObject().apply {
                            put("id", p.id)
                            put("name", p.name)
                            put("tracks", JSONArray().apply { p.tracks.forEach { put(toWebTrack(it)) } })
                        })
                    }
                })
            }
            val req = Request.Builder()
                .url("$baseUrl/api/sync")
                .header("Authorization", "Bearer $token")
                .put(payload.toString().toRequestBody(JSON_TYPE))
                .build()
            val (code, raw) = http.newCall(req).execute().use { it.code to it.body?.string().orEmpty() }
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(raw).optString("error") }.getOrNull().orEmpty()
                throw IOException(msg.ifBlank { "Échec synchro (HTTP $code)" })
            }
            val now = System.currentTimeMillis()
            saveSession(token, _state.value.user!!, now)
            _state.value = _state.value.copy(lastSyncAt = now, busy = false)
            Result.success(Unit)
        } catch (e: Exception) {
            _state.value = _state.value.copy(busy = false)
            Result.failure(e)
        }
    }

    /** Récupère la bibliothèque cloud et la fusionne dans LocalLibraryStore. */
    suspend fun syncPull(): Result<Unit> = withContext(Dispatchers.IO) {
        val token = _state.value.token ?: return@withContext Result.failure(IOException("Non connecté"))
        _state.value = _state.value.copy(busy = true)
        try {
            val req = Request.Builder()
                .url("$baseUrl/api/sync")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            val (code, raw) = http.newCall(req).execute().use { it.code to it.body?.string().orEmpty() }
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(raw).optString("error") }.getOrNull().orEmpty()
                throw IOException(msg.ifBlank { "Échec récupération (HTTP $code)" })
            }
            val root = JSONObject(raw)
            val liked = parseTrackArray(root.optJSONArray("liked"))
            val recent = parseTrackArray(root.optJSONArray("recent"))
            val playlists = mutableListOf<UserPlaylist>()
            val plArr = root.optJSONArray("playlists")
            if (plArr != null) {
                for (i in 0 until plArr.length()) {
                    val o = plArr.optJSONObject(i) ?: continue
                    val tracks = parseTrackArray(o.optJSONArray("tracks"))
                    playlists.add(
                        UserPlaylist(
                            id = o.optString("id"),
                            name = o.optString("name", "Playlist"),
                            cover = tracks.firstOrNull()?.cover,
                            createdAt = System.currentTimeMillis(),
                            tracks = tracks,
                        )
                    )
                }
            }
            LocalLibraryStore.mergeFromCloud(liked, playlists, recent)
            val now = System.currentTimeMillis()
            saveSession(token, _state.value.user!!, now)
            _state.value = _state.value.copy(lastSyncAt = now, busy = false)
            Result.success(Unit)
        } catch (e: Exception) {
            _state.value = _state.value.copy(busy = false)
            Result.failure(e)
        }
    }

    private fun toWebTrack(t: TrackResult): JSONObject = JSONObject().apply {
        put("id", LocalLibraryStore.normalizeTrackId(t.id))
        put("title", t.name)
        put("artist", t.artists)
        put("album", t.album)
        put("duration", (t.durationMs / 1000L).toInt())
        put("image", t.cover ?: "")
        put("explicit", t.isExplicit)
    }

    private fun parseTrackArray(arr: JSONArray?): List<TrackResult> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { LocalLibraryStore.jsonToTrack(it) }
        }
    }

    private fun saveSession(token: String, user: UserAccount, lastSync: Long) {
        prefs?.edit()
            ?.putString("token", token)
            ?.putString("user_id", user.id)
            ?.putString("username", user.username)
            ?.putString("display_name", user.displayName)
            ?.putLong("last_sync", lastSync)
            ?.apply()
    }
}
