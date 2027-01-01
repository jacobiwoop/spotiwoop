package com.spotywoop.kt.playback

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class CachedTrackIds(
    val youtubeId: String? = null,
    val tubidyWatchId: String? = null,
    val savedAt: Long = System.currentTimeMillis(),
)

/**
 * Cache persistant (JSON local) associant un spotifyTrackId à ses identifiants uniques
 * YouTube (videoId) et Tubidy (watchId), avec TTL de 7 jours pour éviter de figer un mauvais ID.
 */
object TrackIdCache {
    private const val TAG = "TrackIdCache"
    private const val TTL_MS = 7L * 24 * 3600 * 1000
    private val scope = CoroutineScope(Dispatchers.IO)
    private var cacheFile: File? = null
    private val memoryMap = ConcurrentHashMap<String, CachedTrackIds>()

    fun init(context: Context) {
        if (cacheFile != null) return
        // v2 : l'ancien fichier contenait des vidéos choisies par le matcheur d'avant le 10/10/2026, qui
        // pouvait retenir une autre chanson (« La solassitude » pour « Alors on danse ») : on repart de zéro.
        File(context.filesDir, "track_id_cache.json").delete()
        cacheFile = File(context.filesDir, "track_id_cache_v2.json")
        load()
    }

    fun get(spotifyTrackId: String): CachedTrackIds? {
        if (spotifyTrackId.isBlank()) return null
        val entry = memoryMap[spotifyTrackId] ?: return null
        if (System.currentTimeMillis() - entry.savedAt > TTL_MS) {
            memoryMap.remove(spotifyTrackId)
            return null
        }
        return entry
    }

    fun put(
        spotifyTrackId: String,
        youtubeId: String? = null,
        tubidyWatchId: String? = null,
    ) {
        if (spotifyTrackId.isBlank() || (youtubeId == null && tubidyWatchId == null)) return

        val existing = memoryMap[spotifyTrackId]
        val updated = CachedTrackIds(
            youtubeId = youtubeId ?: existing?.youtubeId,
            tubidyWatchId = tubidyWatchId ?: existing?.tubidyWatchId,
            savedAt = System.currentTimeMillis(),
        )

        if (existing?.youtubeId != updated.youtubeId || existing?.tubidyWatchId != updated.tubidyWatchId) {
            memoryMap[spotifyTrackId] = updated
            save()
        }
    }

    private fun load() {
        val file = cacheFile ?: return
        if (!file.exists()) return

        scope.launch {
            try {
                val jsonStr = file.readText()
                val root = JSONObject(jsonStr)
                val now = System.currentTimeMillis()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val obj = root.optJSONObject(key)
                    if (obj != null) {
                        val savedAt = obj.optLong("at", now)
                        if (now - savedAt <= TTL_MS) {
                            memoryMap[key] = CachedTrackIds(
                                youtubeId = obj.optString("yt").takeIf { it.isNotBlank() },
                                tubidyWatchId = obj.optString("tubidy").takeIf { it.isNotBlank() },
                                savedAt = savedAt,
                            )
                        }
                    }
                }
                Log.d(TAG, "Chargé ${memoryMap.size} entrées d'IDs en cache")
            } catch (e: Exception) {
                Log.w(TAG, "Erreur lecture cache IDs: ${e.message}")
            }
        }
    }

    private fun save() {
        val file = cacheFile ?: return
        scope.launch {
            try {
                val root = JSONObject()
                for ((k, v) in memoryMap) {
                    val obj = JSONObject()
                    v.youtubeId?.let { obj.put("yt", it) }
                    v.tubidyWatchId?.let { obj.put("tubidy", it) }
                    obj.put("at", v.savedAt)
                    root.put(k, obj)
                }
                file.writeText(root.toString())
            } catch (e: Exception) {
                Log.w(TAG, "Erreur sauvegarde cache IDs: ${e.message}")
            }
        }
    }
}
