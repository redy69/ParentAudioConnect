package com.santethp

import org.json.JSONObject

internal data class CameraLiveLeaseMessage(
    val type: String,
    val sessionId: String,
    val facing: String? = null
)

internal object CameraLiveLeaseProtocol {
    const val TOPIC = "santethp.camera-lease.v1"

    fun encode(type: String, sessionId: String, facing: String? = null): ByteArray {
        val json = JSONObject().put("type", type).put("sessionId", sessionId)
        if (type == "switch" && (facing == "front" || facing == "back")) json.put("facing", facing)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(data: ByteArray): CameraLiveLeaseMessage? = try {
        val json = JSONObject(String(data, Charsets.UTF_8))
        val type = json.optString("type")
        val sessionId = json.optString("sessionId")
        val facing = json.optString("facing").takeIf { it in setOf("front", "back") }
        if (type !in setOf("start", "heartbeat", "end", "switch") || sessionId.isBlank()) null
        else if (type == "switch" && facing == null) null
        else CameraLiveLeaseMessage(type, sessionId, facing)
    } catch (_: Exception) {
        null
    }
}
