package com.santethp

import org.json.JSONObject

/**
 * Small control channel used only by Camera Live. It does not carry audio or video.
 */
internal object CameraLiveSessionProtocol {
    const val TOPIC = "santethp.camera-session.v1"
    const val HEARTBEAT_INTERVAL_MS = 5_000L
    const val TIMEOUT_MS = 25_000L

    fun encode(type: String, sessionId: String): ByteArray =
        JSONObject()
            .put("type", type)
            .put("sessionId", sessionId)
            .toString()
            .toByteArray(Charsets.UTF_8)

    fun decode(data: ByteArray): Pair<String, String>? = try {
        val message = JSONObject(data.toString(Charsets.UTF_8))
        val type = message.optString("type")
        val sessionId = message.optString("sessionId")
        if (type in setOf("start", "heartbeat", "end", "ended") &&
            sessionId.isNotBlank() && sessionId.length <= 80
        ) type to sessionId else null
    } catch (_: Exception) {
        null
    }
}
