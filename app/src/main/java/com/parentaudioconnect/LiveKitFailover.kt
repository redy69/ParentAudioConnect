package com.santethp

import io.livekit.android.room.Room
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class LiveKitConnection(
    val room: Room,
    val serverId: String
)

/**
 * Connects using the server order returned by the Worker. Child devices remain
 * pinned to the Owner's selected server. The Owner's camera viewer may try the
 * remaining candidates because it persists the successful choice before notifying
 * the child, keeping both devices on the same LiveKit project.
 */
object LiveKitFailover {
    suspend fun connect(
        response: JSONObject,
        createRoom: () -> Room,
        prepareRoom: (Room) -> Unit = {}
    ): Room = connectWithServer(response, createRoom, prepareRoom).room

    suspend fun connectWithServer(
        response: JSONObject,
        createRoom: () -> Room,
        prepareRoom: (Room) -> Unit = {},
        allowFallbackWhenPreferred: Boolean = false
    ): LiveKitConnection {
        val candidates = response.optJSONArray("servers") ?: JSONArray().apply {
            put(JSONObject()
                .put("token", response.optString("token"))
                .put("serverUrl", response.optString("serverUrl"))
                .put("id", response.optString("serverId", "main")))
        }
        val preferred = response.optString("preferredServerId")
        var lastError: Exception? = null
        val attempted = mutableListOf<String>()
        val skipped = mutableListOf<String>()

        for (index in 0 until candidates.length()) {
            val candidate = candidates.optJSONObject(index) ?: continue
            val id = candidate.optString("id")
            if (preferred.isNotBlank() && !allowFallbackWhenPreferred && id != preferred) continue
            val token = candidate.optString("token")
            val serverUrl = candidate.optString("serverUrl")
            if (token.isBlank() || serverUrl.isBlank()) {
                skipped += "$id (token/url kosong)"
                continue
            }

            attempted += id
            val candidateRoom = createRoom()
            try {
                prepareRoom(candidateRoom)
                // Bound each server attempt independently so a dead primary cannot
                // consume the entire viewer connection window and prevent failover.
                withTimeout(8_000L) {
                    candidateRoom.connect(url = serverUrl, token = token)
                }
                return LiveKitConnection(candidateRoom, id)
            } catch (error: TimeoutCancellationException) {
                // Always release the failed candidate, even when the outer connection
                // attempt was cancelled while this per-server timeout was firing.
                withContext(NonCancellable) {
                    try { candidateRoom.disconnect() } catch (_: Exception) { }
                    try { candidateRoom.release() } catch (_: Exception) { }
                }
                // If the parent operation itself was cancelled, preserve that cancellation.
                currentCoroutineContext().ensureActive()
                if (preferred.isNotBlank() && !allowFallbackWhenPreferred) {
                    throw IllegalStateException(
                        "Server pasangan $preferred tidak merespons dalam 8 detik.",
                        error
                    )
                }
                lastError = error
            } catch (error: Exception) {
                if (error is CancellationException) {
                    withContext(NonCancellable) {
                        try { candidateRoom.disconnect() } catch (_: Exception) { }
                        try { candidateRoom.release() } catch (_: Exception) { }
                    }
                    throw error
                }
                withContext(NonCancellable) {
                    try { candidateRoom.disconnect() } catch (_: Exception) { }
                    try { candidateRoom.release() } catch (_: Exception) { }
                }
                if (preferred.isNotBlank() && !allowFallbackWhenPreferred) {
                    throw IllegalStateException(
                        "Server pasangan $preferred gagal dihubungi; menunggu pilihan server baru.",
                        error
                    )
                }
                lastError = error
            }
        }

        throw IllegalStateException(
            if (preferred.isNotBlank() && !allowFallbackWhenPreferred) "Server pasangan $preferred tidak tersedia. Detail: ${lastError?.javaClass?.simpleName}: ${lastError?.localizedMessage ?: "tidak ada respons"}"
            else "Semua server LiveKit gagal dihubungi. Pilihan awal: ${preferred.ifBlank { "-" }}. Dicoba: ${attempted.joinToString()}. Dilewati: ${skipped.joinToString().ifBlank { "-" }}. Penyebab terakhir: ${lastError?.javaClass?.simpleName}: ${lastError?.localizedMessage ?: "tidak ada respons"}",
            if (preferred.isNotBlank() && !allowFallbackWhenPreferred) null else lastError
        )
    }
}
