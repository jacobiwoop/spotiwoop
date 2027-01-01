package com.spotywoop.kt.data

import com.spotywoop.kt.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

data class JamMember(val id: String, val name: String, val isHost: Boolean)

data class JamReaction(val emoji: String, val from: String, val atMs: Long = System.currentTimeMillis())

data class JamUiState(
    val code: String? = null,
    val connected: Boolean = false,
    val clientId: String = "",
    val hostId: String = "",
    val hostOnly: Boolean = false,
    val members: List<JamMember> = emptyList(),
    val track: TrackResult? = null,
    val isPlaying: Boolean = false,
    val positionSec: Double = 0.0,
    val queue: List<TrackResult> = emptyList(),
    val lastReaction: JamReaction? = null,
    val error: String? = null,
) {
    val isHost: Boolean get() = clientId.isNotEmpty() && clientId == hostId
}

/**
 * Client WebSocket temps réel pour les sessions Jam Spotywoop par code à 6 chiffres.
 * Synchronise la lecture, la file collaborative et les réactions entre Android et Web.
 */
object JamManager {
    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _state = MutableStateFlow(JamUiState())
    val state: StateFlow<JamUiState> = _state.asStateFlow()

    private var ws: WebSocket? = null
    private var localClientId: String = "and_${UUID.randomUUID().toString().replace("-", "").take(10)}"

    /** Appelé quand le serveur diffuse un changement de morceau / lecture / pause. */
    var onRemoteSync: ((track: TrackResult?, isPlaying: Boolean, positionSec: Double) -> Unit)? = null

    private val baseUrl: String
        get() = BuildConfig.SPOTIWOOP_BASE_URL.trimEnd('/')

    private val wsBaseUrl: String
        get() = baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")

    suspend fun createRoom(hostName: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val cleanName = hostName.trim().ifBlank { "Hôte" }
            val body = JSONObject().put("hostName", cleanName).toString()
            val req = Request.Builder()
                .url("$baseUrl/api/jam/create")
                .post(body.toRequestBody(JSON_TYPE))
                .build()
            val (code, raw) = http.newCall(req).execute().use { it.code to it.body?.string().orEmpty() }
            val json = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
            if (code !in 200..299) {
                throw IOException(json.optString("error").ifBlank { "Impossible de créer le Jam (HTTP $code)" })
            }
            val roomCode = json.getString("code")
            val hostId = json.optString("hostId").ifBlank { localClientId }
            localClientId = hostId
            connect(roomCode, cleanName, hostId)
            Result.success(roomCode)
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message) }
            Result.failure(e)
        }
    }

    fun joinRoom(rawCode: String, displayName: String) {
        val clean = rawCode.filter { it.isDigit() }
        if (clean.length != 6) {
            _state.update { it.copy(error = "Le code Jam doit contenir 6 chiffres.") }
            return
        }
        val name = displayName.trim().ifBlank { "Invité" }
        connect(clean, name, localClientId)
    }

    private fun connect(code: String, name: String, clientId: String) {
        leaveRoom()
        val encName = URLEncoder.encode(name, "UTF-8")
        val url = "$wsBaseUrl/api/jam/ws?code=$code&name=$encName&clientId=$clientId"
        _state.value = JamUiState(code = code, clientId = clientId, connected = false, error = null)
        val req = Request.Builder().url(url).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _state.update { it.copy(connected = true, error = null) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _state.update { it.copy(connected = false, error = t.message ?: "Connexion Jam perdue") }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _state.update { it.copy(connected = false) }
            }
        })
    }

    fun leaveRoom() {
        ws?.close(1000, "leave")
        ws = null
        _state.value = JamUiState()
    }

    fun setTrack(track: TrackResult) = send(JSONObject().apply {
        put("type", "set_track")
        put("track", toJamTrack(track))
    })

    fun play(positionSec: Double = _state.value.positionSec) = send(JSONObject().apply {
        put("type", "play")
        put("positionSec", positionSec)
    })

    fun pause(positionSec: Double = _state.value.positionSec) = send(JSONObject().apply {
        put("type", "pause")
        put("positionSec", positionSec)
    })

    fun seek(positionSec: Double) = send(JSONObject().apply {
        put("type", "seek")
        put("positionSec", positionSec)
    })

    fun queueAdd(track: TrackResult) = send(JSONObject().apply {
        put("type", "queue_add")
        put("track", toJamTrack(track))
    })

    fun queueRemove(index: Int) = send(JSONObject().apply {
        put("type", "queue_remove")
        put("index", index)
    })

    fun nextTrack() = send(JSONObject().put("type", "next"))

    fun toggleHostOnly() = send(JSONObject().put("type", "toggle_host_only"))

    fun sendReaction(emoji: String) = send(JSONObject().apply {
        put("type", "reaction")
        put("emoji", emoji)
    })

    private fun send(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    private fun handleMessage(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (msg.optString("type")) {
            "state" -> {
                val prevTrackId = _state.value.track?.id
                val prevPlaying = _state.value.isPlaying
                val membersArr = msg.optJSONArray("members")
                val members = buildList {
                    if (membersArr != null) {
                        for (i in 0 until membersArr.length()) {
                            val m = membersArr.optJSONObject(i) ?: continue
                            add(JamMember(m.optString("id"), m.optString("name"), m.optBoolean("isHost")))
                        }
                    }
                }
                val trackObj = msg.optJSONObject("track")
                val track = trackObj?.let { fromJamTrack(it) }
                val queueArr = msg.optJSONArray("queue")
                val queue = buildList {
                    if (queueArr != null) {
                        for (i in 0 until queueArr.length()) {
                            queueArr.optJSONObject(i)?.let { add(fromJamTrack(it)) }
                        }
                    }
                }
                val isPlaying = msg.optBoolean("isPlaying")
                val posSec = msg.optDouble("positionSec", 0.0)
                _state.update {
                    it.copy(
                        code = msg.optString("code").ifBlank { it.code },
                        hostId = msg.optString("hostId"),
                        hostOnly = msg.optBoolean("hostOnly"),
                        members = members,
                        track = track,
                        isPlaying = isPlaying,
                        positionSec = posSec,
                        queue = queue,
                        connected = true,
                        error = null,
                    )
                }
                if (track != null && (track.id != prevTrackId || isPlaying != prevPlaying)) {
                    onRemoteSync?.invoke(track, isPlaying, posSec)
                }
            }
            "reaction" -> {
                val emoji = msg.optString("emoji")
                val from = msg.optString("from")
                if (emoji.isNotEmpty()) {
                    _state.update { it.copy(lastReaction = JamReaction(emoji, from)) }
                }
            }
            "error" -> {
                _state.update { it.copy(error = msg.optString("message", "Erreur Jam")) }
            }
        }
    }

    private fun toJamTrack(t: TrackResult): JSONObject = JSONObject().apply {
        put("id", LocalLibraryStore.normalizeTrackId(t.id))
        put("title", t.name)
        put("artist", t.artists)
        put("album", t.album)
        put("duration", (t.durationMs / 1000L).toInt())
        put("image", t.cover ?: "")
    }

    private fun fromJamTrack(o: JSONObject): TrackResult = TrackResult(
        id = LocalLibraryStore.normalizeTrackId(o.optString("id")),
        name = o.optString("title", o.optString("name", "")),
        artists = o.optString("artist", o.optString("artists", "")),
        album = o.optString("album", ""),
        durationMs = o.optLong("duration", 0L) * 1000L,
        cover = o.optString("image").takeIf { it.isNotBlank() },
        isExplicit = o.optBoolean("explicit", false),
    )
}
