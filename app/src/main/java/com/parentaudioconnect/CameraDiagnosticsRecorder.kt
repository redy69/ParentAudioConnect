package com.santethp

import org.json.JSONArray
import org.json.JSONObject
import livekit.org.webrtc.RTCStatsReport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Camera-only WebRTC diagnostics stored in memory for user export. */
class CameraDiagnosticsRecorder {
    private val samples = JSONArray()
    private var previousAtMs: Long? = null
    private var previousBytes: Double? = null
    private var previousFrames: Double? = null
    private var previousLost: Double? = null
    private var previousReceived: Double? = null

    @Synchronized
    fun record(report: RTCStatsReport?, connectionState: String, subscribed: Boolean) {
        val now = System.currentTimeMillis()
        val stats = report?.statsMap?.values?.toList().orEmpty()
        val inbound = stats.firstOrNull {
            it.type == "inbound-rtp" &&
                (it.members["kind"]?.toString() == "video" ||
                 it.members["mediaType"]?.toString() == "video")
        }
        val members = inbound?.members.orEmpty()
        val bytes = members.number("bytesReceived")
        val frames = members.number("framesReceived") ?: members.number("framesDecoded")
        val lost = members.number("packetsLost")
        val received = members.number("packetsReceived")
        val elapsed = previousAtMs?.let { (now - it).coerceAtLeast(1L) / 1000.0 }
        val bitrate = if (elapsed != null && bytes != null && previousBytes != null) {
            (bytes - previousBytes!!).coerceAtLeast(0.0) * 8.0 / elapsed / 1000.0
        } else null
        val fps = if (elapsed != null && frames != null && previousFrames != null) {
            (frames - previousFrames!!).coerceAtLeast(0.0) / elapsed
        } else null
        val lostDelta = if (lost != null && previousLost != null) (lost - previousLost!!).coerceAtLeast(0.0) else null
        val receivedDelta = if (received != null && previousReceived != null) (received - previousReceived!!).coerceAtLeast(0.0) else null
        val lossPct = if (lostDelta != null && receivedDelta != null && lostDelta + receivedDelta > 0.0) {
            lostDelta * 100.0 / (lostDelta + receivedDelta)
        } else null

        val transport = stats.firstOrNull { it.type == "transport" }
        val pairId = transport?.members?.get("selectedCandidatePairId")?.toString()
        val pair = stats.firstOrNull { it.id == pairId } ?: stats.firstOrNull {
            it.type == "candidate-pair" && it.members["selected"] == true && it.members["state"]?.toString() == "succeeded"
        }
        val localId = pair?.members?.get("localCandidateId")?.toString()
        val remoteId = pair?.members?.get("remoteCandidateId")?.toString()
        val local = stats.firstOrNull { it.id == localId }
        val remote = stats.firstOrNull { it.id == remoteId }
        val localType = local?.members?.get("candidateType")?.toString()
        val remoteType = remote?.members?.get("candidateType")?.toString()
        val rttSeconds = pair?.members?.number("currentRoundTripTime")
            ?: stats.firstOrNull { it.type == "remote-inbound-rtp" }?.members?.number("roundTripTime")

        val connected = connectionState.equals("CONNECTED", true)
        val sample = JSONObject()
            .put("time", iso(now))
            .put("connection_state", connectionState)
            .put("connection_connected", connected)
            .put("video_track_subscribed", subscribed)
            .put("video_frame_stalled", connected && subscribed && fps != null && fps < 0.5)
            .put("ice", JSONObject()
                .put("candidate_pair_state", pair?.members?.get("state") ?: JSONObject.NULL)
                .put("local_candidate_type", localType ?: JSONObject.NULL)
                .put("remote_candidate_type", remoteType ?: JSONObject.NULL)
                .put("route", routeName(localType, remoteType))
                .put("protocol", pair?.members?.get("protocol") ?: JSONObject.NULL)
                .put("relay_protocol", local?.members?.get("relayProtocol") ?: JSONObject.NULL))
            .put("rtt_ms", rttSeconds?.let { it * 1000.0 } ?: JSONObject.NULL)
            .put("packet_loss_interval_percent", lossPct ?: JSONObject.NULL)
            .put("video_bitrate_kbps_received", bitrate ?: JSONObject.NULL)
            .put("video_fps_received", fps ?: JSONObject.NULL)
            .put("frames_received_total", frames ?: JSONObject.NULL)
            .put("bytes_received_total", bytes ?: JSONObject.NULL)
            .put("packets_lost_total", lost ?: JSONObject.NULL)
            .put("packets_received_total", received ?: JSONObject.NULL)
            .put("jitter_ms", members.number("jitter")?.let { it * 1000.0 } ?: JSONObject.NULL)
            .put("frame_width", members.number("frameWidth") ?: JSONObject.NULL)
            .put("frame_height", members.number("frameHeight") ?: JSONObject.NULL)

        val raw = JSONArray()
        stats.forEach { stat ->
            val safeMembers = JSONObject()
            stat.members.forEach { (key, value) ->
                if (key.lowercase(Locale.US) !in SENSITIVE_STAT_KEYS) {
                    safeMembers.put(key, JSONObject.wrap(value) ?: JSONObject.NULL)
                }
            }
            raw.put(JSONObject()
                .put("type", stat.type)
                .put("id", stat.id)
                .put("timestamp_us", stat.timestampUs)
                .put("members", safeMembers))
        }
        sample.put("webrtc_stats", raw)
        samples.put(sample)

        previousAtMs = now
        previousBytes = bytes
        previousFrames = frames
        previousLost = lost
        previousReceived = received
    }

    @Synchronized
    fun toJson(serverId: String, sessionId: String): String =
        JSONObject()
            .put("format", "SantetHP Camera Live Diagnostics")
            .put("format_version", 1)
            .put("created_at", iso(System.currentTimeMillis()))
            .put("server_id", serverId)
            .put("session_id", sessionId)
            .put("sample_interval_seconds", 2)
            .put("notes", "RTT is milliseconds. Bitrate is received video kbps. FPS uses inbound framesReceived delta. Candidate types show host/srflx/relay. Local IP addresses and ports are omitted.")
            .put("samples", samples)
            .toString(2)

    private fun routeName(local: String?, remote: String?): String = when {
        local == "relay" || remote == "relay" -> "TURN relay"
        local == null && remote == null -> "unknown"
        else -> "direct candidate (host/srflx)"
    }

    private fun Map<String, Any>.number(key: String): Double? =
        (this[key] as? Number)?.toDouble() ?: this[key]?.toString()?.toDoubleOrNull()

    private fun iso(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(time))

    companion object {
        private val SENSITIVE_STAT_KEYS = setOf(
            "address", "ip", "ipaddress", "port", "relatedaddress",
            "relatedport", "usernamefragment", "password", "url",
            "certificate", "fingerprint"
        )
    }
}
