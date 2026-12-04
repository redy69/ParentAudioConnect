package com.santethp

import org.json.JSONObject

internal data class CameraLiveLeaseMessage(
    val type: String,
    val sessionId: String,
    val facing: String? = null,
    val control: String? = null,
    val value: Double? = null,
    val value2: Double? = null,
    val x: Double? = null,
    val y: Double? = null,
)

internal object CameraLiveLeaseProtocol {
    const val TOPIC = "santethp.camera-lease.v1"
    private val supportedControls = setOf("zoom", "exposure", "autofocus", "focus_lock", "ae_lock", "white_balance", "profile", "object_tracking", "adaptive_exposure", "exposure_range")

    fun encode(type: String, sessionId: String, facing: String? = null): ByteArray {
        val json = JSONObject().put("type", type).put("sessionId", sessionId)
        if (type == "switch" && (facing == "front" || facing == "back")) json.put("facing", facing)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun encodeControl(sessionId: String, control: String, value: Double? = null, value2: Double? = null, x: Double? = null, y: Double? = null): ByteArray {
        require(control in supportedControls) { "Unsupported camera control" }
        val json = JSONObject().put("type", "control").put("sessionId", sessionId).put("control", control)
        value?.let { json.put("value", it) }
        value2?.let { json.put("value2", it) }
        x?.let { json.put("x", it) }
        y?.let { json.put("y", it) }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun encodeCapability(sessionId: String, control: String, value: Double, value2: Double): ByteArray {
        require(control == "exposure_range")
        return JSONObject().put("type", "capability").put("sessionId", sessionId)
            .put("control", control).put("value", value).put("value2", value2)
            .toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(data: ByteArray): CameraLiveLeaseMessage? = try {
        val json = JSONObject(String(data, Charsets.UTF_8))
        val type = json.optString("type")
        val sessionId = json.optString("sessionId")
        val facing = json.optString("facing").takeIf { it in setOf("front", "back") }
        val control = json.optString("control").takeIf { it in supportedControls }
        if (type !in setOf("start", "heartbeat", "end", "switch", "control", "capability") || sessionId.isBlank()) null
        else if (type == "switch" && facing == null) null
        else if (type in setOf("control", "capability") && control == null) null
        else CameraLiveLeaseMessage(
            type, sessionId, facing, control,
            if (json.has("value")) json.optDouble("value") else null,
            if (json.has("value2")) json.optDouble("value2") else null,
            if (json.has("x")) json.optDouble("x") else null,
            if (json.has("y")) json.optDouble("y") else null,
        )
    } catch (_: Exception) { null }
}
