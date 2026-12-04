package com.santethp

import org.json.JSONObject

internal data class CameraLiveLeaseMessage(
    val type: String,
    val sessionId: String
)

internal object CameraLiveLeaseProtocol {
    const val TOPIC = "santethp.camera-lease.v1"

    fun encode(type: String, sessionId: String): ByteArray =
        JSONObject().put("type", type).put("sessionId", sessionId)
            .toString().toByteArray(Charsets.UTF_8)

    fun decode(data: ByteArray): CameraLiveLeaseMessage? = try {
        val json = JSONObject(String(data, Charsets.UTF_8))
        val type = json.optString("type")
        val sessionId = json.optString("sessionId")
        if (type !in setOf("start", "heartbeat", "end") || sessionId.isBlank()) null
        else CameraLiveLeaseMessage(type, sessionId)
    } catch (_: Exception) {
        null
    }
}
