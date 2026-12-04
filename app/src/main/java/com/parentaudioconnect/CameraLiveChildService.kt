package com.santethp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import io.livekit.android.AudioOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.track.VideoEncoding
import io.livekit.android.room.track.DataPublishReliability
import livekit.org.webrtc.RtpParameters
import kotlinx.coroutines.*
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Child-side Camera Live transport. Standby is explicit; LiveKit connects only on a validated parent request. */
class CameraLiveChildService : LifecycleService() {
    companion object {
        const val ACTION_ARM = "com.santethp.camera_live.ARM"
        const val ACTION_START = "com.santethp.camera_live.START"
        const val ACTION_STOP = "com.santethp.camera_live.STOP"
        const val ACTION_DISARM = "com.santethp.camera_live.DISARM"
        const val EXTRA_CODE = "camera_pairing_code"
        const val EXTRA_REQUEST_ID = "camera_request_id"
        const val EXTRA_SERVER_ID = "livekit_server_id"
        const val EXTRA_FACING = "camera_facing"
        const val EXTRA_RESOLUTION = "camera_resolution"
        private const val WORKER = "https://parent-audio-token.yudhis-r15.workers.dev"
        private const val CHANNEL = "camera_live_standby_v2"
        private const val NOTIFICATION_ID = 4311
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var room: Room? = null
    private var track: LocalVideoTrack? = null
    private var sessionJob: Job? = null
    private var expiryJob: Job? = null
    private var eventsJob: Job? = null
    private var leaseWatchdogJob: Job? = null
    // A stopped session releases its camera asynchronously. A new parent request
    // must wait for that release before opening the camera again.
    @Volatile private var cameraReleaseJob: Job? = null
    @Volatile private var lastParentHeartbeatAt = 0L
    @Volatile private var requestId: String? = null
    @Volatile private var serverId: String? = null
    @Volatile private var facing = "front"
    @Volatile private var resolution = "480"
    @Volatile private var captureFps = 20
    private var cameraController: CameraLiveCameraController? = null
    @Volatile private var connecting = false
    @Volatile private var publisherSessionId: String? = null
    @Volatile private var foregroundActive = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        runCatching {
            cameraController = CameraLiveCameraController(this).also { it.register() }
        }.onFailure { android.util.Log.w("SantetHP-Camera", "CameraX controls unavailable; using SDK camera fallback.", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent == null) {
            if (isArmed()) {
                // Android may recreate this sticky foreground service after the
                // app task/process was removed. Re-establish the camera FGS first,
                // then resume only a session that is still explicitly pending.
                // CAMERA_STOP clears the persisted pending marker, so an ended
                // session cannot be revived by this recovery path.
                arm()
                if (foregroundActive && isArmed()) restorePendingPublisher()
            }
            return if (isArmed()) START_STICKY else START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_ARM -> {
                arm()
                if (foregroundActive && isArmed()) restorePendingPublisher()
            }
            ACTION_START -> {
                // The standby service is already a camera foreground service while
                // armed. Do not call startForeground(camera) again for every FCM:
                // Android 14+ can reject that redundant background camera promotion
                // even though the existing foreground service is allowed to receive it.
                if (isArmed() && !foregroundActive) arm()
                // A cold FCM delivery may arrive after Android/OEM killed the standby
                // process. Do not open LiveKit unless the camera foreground service
                // was successfully re-established. Keep the persisted request pending;
                // the independent recovery alarm will retry ACTION_ARM and restore it.
                if (!foregroundActive) {
                    CameraLiveRecoveryReceiver.schedule(this, 2_000L)
                    android.util.Log.w("SantetHP-Camera", "Camera START deferred: camera foreground standby is not active.")
                    return START_STICKY
                }
                val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
                val savedCode = prefs.getString("pair_code", null)
                if (prefs.getString("pair_role", null) == "child" &&
                    prefs.getBoolean("remote_camera_armed", false) &&
                    !savedCode.isNullOrBlank() && savedCode == intent.getStringExtra(EXTRA_CODE)
                ) {
                    requestId = intent.getStringExtra(EXTRA_REQUEST_ID)
                    serverId = intent.getStringExtra(EXTRA_SERVER_ID)?.takeIf { it.isNotBlank() }
                    facing = if (intent.getStringExtra(EXTRA_FACING) == "back") "back" else "front"
                    resolution = intent.getStringExtra(EXTRA_RESOLUTION)
                        ?.takeIf { it in setOf("240","360","480","540","720") } ?: "480"
                    captureFps = 20
                    startPublisher(savedCode)
                } else update("Permintaan kamera ditolak • siaga atau pairing tidak cocok")
            }
            ACTION_STOP -> {
                if (isArmed()) arm()
                val stopSession = intent.getStringExtra(EXTRA_REQUEST_ID)
                val activeSession = requestId
                val stopOrder = stopSession?.substringBefore('_')?.toLongOrNull(36) ?: 0L
                val activeOrder = activeSession?.substringBefore('_')?.toLongOrNull(36) ?: 0L
                if (!stopSession.isNullOrBlank() && activeSession != null &&
                    (stopSession == activeSession || (stopOrder > 0L && stopOrder > activeOrder))
                ) {
                    // A stop for a newer request also cancels any older publisher
                    // that was still active while the new request was being delivered.
                    stopPublisher()
                } else {
                    update("Perintah berhenti kamera lama diabaikan")
                }
            }
            ACTION_DISARM -> disarm()
        }
        return if (isArmed()) START_STICKY else START_NOT_STICKY
    }

    private fun arm() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ||
            prefs.getString("pair_role", null) != "child" ||
            prefs.getString("pair_code", null).isNullOrBlank()
        ) { update("Izin kamera atau pairing belum siap"); stopSelf(); return }
        try {
            val note = notification("Siaga kamera aktif • menunggu permintaan orang tua")
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            else startForeground(NOTIFICATION_ID, note)
            foregroundActive = true
            prefs.edit().putBoolean("remote_camera_armed", true).apply()
            update("Siaga kamera aktif • menunggu permintaan orang tua")
        } catch (error: Exception) {
            foregroundActive = false
            // A temporary background-FGS restriction must not erase the user's
            // explicit standby consent. The watchdog can retry after Android allows
            // the camera foreground service to be restored.
            CameraLiveRecoveryReceiver.schedule(this, 2_000L)
            android.util.Log.e("SantetHP-Camera", "Could not restore camera foreground standby; keeping standby armed for retry.", error)
            stopSelf()
        }
    }

    private fun restorePendingPublisher() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (!isArmed() || prefs.getBoolean("camera_pending_start", false).not()) return
        val code = prefs.getString("camera_pending_code", null) ?: return
        if (prefs.getString("pair_role", null) != "child" || prefs.getString("pair_code", null) != code) {
            clearPendingPublisher()
            return
        }
        requestId = prefs.getString("camera_pending_session", null)
        serverId = prefs.getString("camera_pending_server", null)
        facing = if (prefs.getString("camera_pending_facing", "front") == "back") "back" else "front"
        resolution = prefs.getString("camera_pending_resolution", "480")
            ?.takeIf { it in setOf("240", "360", "480", "540", "720") } ?: "480"
        startPublisher(code)
    }

    private fun clearPendingPublisher() {
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .remove("camera_pending_start")
            .remove("camera_pending_code")
            .remove("camera_pending_session")
            .remove("camera_pending_server")
            .remove("camera_pending_facing")
            .remove("camera_pending_resolution")
            // Persist the ended state before onTaskRemoved returns; Android may
            // terminate the process immediately after the task is swiped away.
            .commit()
    }

    private fun startPublisher(code: String) {
        val newSession = requestId ?: run {
            update("Permintaan kamera tidak memiliki ID sesi")
            return
        }
        val sessionPrefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val latestSessionCode = sessionPrefs.getString("camera_latest_session_code", null)
        val latestAcceptedSession = sessionPrefs.getString("camera_latest_session", null)
        val pendingSession = sessionPrefs.getString("camera_pending_session", null)
        if (latestSessionCode != code ||
            latestAcceptedSession != newSession ||
            pendingSession != newSession ||
            !sessionPrefs.getBoolean("camera_pending_start", false)
        ) {
            update("Permintaan kamera lama atau sudah dihentikan • menunggu sesi baru dari orang tua")
            return
        }
        if (publisherSessionId == newSession && (connecting || track != null)) return

        // A fresh parent request always replaces any previous camera room.
        sessionJob?.cancel()
        leaseWatchdogJob?.cancel()
        expiryJob?.cancel()
        publisherSessionId = newSession
        connecting = true
        sessionJob = scope.launch {
            try {
                // onTaskRemoved()/stopPublisher() detaches the old room immediately,
                // but CameraX/Camera2 may still be releasing its device on IO.
                // Wait for that cleanup to finish before creating a new video track.
                cameraReleaseJob?.join()
                if (requestId != newSession) return@launch
                releaseRoom()
                if (requestId != newSession) return@launch
                update("Permintaan diterima • menghubungkan kamera…")
                val auth = FirebaseAuth.getInstance()
                val user = auth.currentUser ?: auth.signInAnonymously().await().user ?: error("Sesi anggota tidak tersedia")
                val idToken = user.getIdToken(false).await().token ?: error("Token akun kosong")
                val response = postJson("$WORKER/camera-token", JSONObject()
                    .put("idToken", idToken).put("code", code)
                    .put("preferredServerId", serverId ?: "main")
                    .put("sessionId", requestId ?: error("ID sesi kamera tidak tersedia")))
                check(response.optString("role") == "child") { "Server tidak mengenali perangkat sebagai anggota" }
                val connection = LiveKitFailover.connectWithServer(response, {
                    LiveKit.create(
                        appContext = applicationContext,
                        options = RoomOptions(dynacast = false),
                        overrides = LiveKitOverrides(audioOptions = AudioOptions(audioHandler = NoAudioHandler()))
                    )
                })
                val activeRoom = connection.room
                if (requestId != newSession) {
                    try { activeRoom.disconnect() } catch (_: Exception) {}
                    try { activeRoom.release() } catch (_: Exception) {}
                    return@launch
                }
                room = activeRoom
                val participant = activeRoom.localParticipant
                val profile = cameraProfile(resolution, captureFps)
                val capture = participant.videoTrackCaptureDefaults.copy(
                    position = if (facing == "front") CameraPosition.FRONT else CameraPosition.BACK,
                    captureParams = VideoCaptureParameter(profile.width, profile.height, profile.fps)
                )
                participant.videoTrackCaptureDefaults = capture
                participant.videoTrackPublishDefaults = participant.videoTrackPublishDefaults.copy(
                    videoEncoding = VideoEncoding(profile.bitrate, profile.fps),
                    simulcast = false,
                    degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                )
                val cameraTrack = participant.createVideoTrack(options = capture)
                track = cameraTrack
                cameraTrack.startCapture()
                runCatching { cameraController?.apply(cameraTrack, "autofocus", 1.0, null, null) }
                runCatching { cameraController?.apply(cameraTrack, "ae_lock", 0.0, null, null) }
                check(participant.publishVideoTrack(cameraTrack)) { "LiveKit gagal menerbitkan video" }
                lastParentHeartbeatAt = SystemClock.elapsedRealtime()
                leaseWatchdogJob?.cancel()
                val leaseSession = requestId
                leaseWatchdogJob = scope.launch {
                    while (leaseSession != null && requestId == leaseSession) {
                        delay(1000L)
                        if (SystemClock.elapsedRealtime() - lastParentHeartbeatAt >= 25_000L) {
                            stopPublisher()
                            break
                        }
                    }
                }
                eventsJob?.cancel()
                eventsJob = scope.launch {
                    activeRoom.events.collect { event ->
                        when (event) {
                            is RoomEvent.DataReceived -> {
                                if (event.participant != null && event.topic == CameraLiveLeaseProtocol.TOPIC) {
                                    val lease = CameraLiveLeaseProtocol.decode(event.data)
                                    if (lease != null && lease.sessionId == requestId) {
                                        when (lease.type) {
                                            "start", "heartbeat" -> lastParentHeartbeatAt = SystemClock.elapsedRealtime()
                                            "switch" -> {
                                                lastParentHeartbeatAt = SystemClock.elapsedRealtime()
                                                val targetFacing = lease.facing
                                                val activeTrack = track
                                                if (targetFacing != null && activeTrack != null &&
                                                    requestId == lease.sessionId && room === activeRoom
                                                ) {
                                                    activeTrack.switchCamera(
                                                        position = if (targetFacing == "front") CameraPosition.FRONT else CameraPosition.BACK
                                                    )
                                                    facing = targetFacing
                                                    update(
                                                        if (targetFacing == "front") "Kamera depan aktif • siaran berjalan"
                                                        else "Kamera belakang aktif • siaran berjalan"
                                                    )
                                                }
                                            }
                                            "control" -> applyRemoteControl(lease)
                                            "end" -> stopPublisher()
                                        }
                                    }
                                }
                            }
                            is RoomEvent.Disconnected -> {
                                // An old room may finish disconnecting after a new
                                // request has already replaced its session ID.
                                if (room === activeRoom && requestId == newSession &&
                                    publisherSessionId == newSession
                                ) stopPublisher()
                            }
                            else -> Unit
                        }
                    }
                }
                // Publishing a track is not proof that the receiver has rendered frames.
                // Keep the notification honest until the parent viewer confirms video.
                update("Kamera dimulai • menunggu video tampil di HP orang tua")
                expiryJob?.cancel()
                expiryJob = scope.launch {
                    delay(30 * 60 * 1000L)
                    if (requestId == newSession && publisherSessionId == newSession) {
                        stopPublisher()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (requestId == newSession) {
                    update("Kamera gagal aktif • " + (e.localizedMessage ?: "koneksi gagal"))
                    requestId = null
                    publisherSessionId = null
                    clearPendingPublisher()
                    releaseRoom()
                }
            } finally {
                if (publisherSessionId == newSession) connecting = false
            }
        }
    }

    private data class CameraProfile(val width: Int, val height: Int, val bitrate: Int, val fps: Int)

    private fun cameraProfile(resolution: String, requestedFps: Int): CameraProfile {
        val fps = requestedFps.coerceIn(15, 30)
        val dimensionsAndBitrate = when (resolution) {
            "240" -> intArrayOf(320, 240, 280_000)
            "480" -> intArrayOf(640, 480, 1_000_000)
            "540" -> intArrayOf(720, 540, 1_050_000)
            "720" -> intArrayOf(960, 720, 1_500_000)
            else -> intArrayOf(480, 360, 600_000)
        }
        return CameraProfile(dimensionsAndBitrate[0], dimensionsAndBitrate[1], dimensionsAndBitrate[2], fps)
    }

    private suspend fun applyRemoteControl(message: CameraLiveLeaseMessage) {
        if (message.sessionId != requestId || room == null) return
        val control = message.control ?: return
        if (control == "exposure_range") {
            val range = runCatching { cameraController?.exposureRange(track) }.getOrNull()
            if (range == null) {
                update("Rentang exposure perangkat tidak dapat dibaca")
            } else {
                val activeRoom = room ?: return
                runCatching {
                    activeRoom.localParticipant.publishData(
                        CameraLiveLeaseProtocol.encodeCapability(
                            message.sessionId, "exposure_range",
                            range.first.toDouble(), range.second.toDouble()
                        ),
                        DataPublishReliability.RELIABLE,
                        CameraLiveLeaseProtocol.TOPIC
                    ).getOrThrow()
                }.onFailure { update("Rentang exposure gagal dikirim ke orang tua") }
            }
            return
        }
        if (control == "profile") {
            val nextResolution = (message.value ?: resolution.toDouble()).toInt().toString()
                .takeIf { it in setOf("240", "360", "480", "540", "720") } ?: resolution
            val nextFps = (message.value2 ?: captureFps.toDouble()).toInt().coerceIn(15, 30)
            reconfigurePublisher(nextResolution, nextFps)
            return
        }
        val result = runCatching {
            cameraController?.apply(track, control, message.value, message.x, message.y)
                ?: "Kontrol kamera lanjutan tidak tersedia; streaming dasar tetap berjalan"
        }.getOrElse { "Kontrol kamera gagal: " + (it.localizedMessage ?: "perangkat menolak pengaturan") }
        update("Kamera aktif • $result")
    }

    private suspend fun reconfigurePublisher(nextResolution: String, nextFps: Int) {
        val activeRoom = room ?: return
        val activeSession = requestId ?: return
        val participant = activeRoom.localParticipant
        val oldTrack = track ?: return
        val profile = cameraProfile(nextResolution, nextFps)
        val capture = participant.videoTrackCaptureDefaults.copy(
            position = if (facing == "front") CameraPosition.FRONT else CameraPosition.BACK,
            captureParams = VideoCaptureParameter(profile.width, profile.height, profile.fps)
        )
        val publishDefaults = participant.videoTrackPublishDefaults.copy(
            videoEncoding = VideoEncoding(profile.bitrate, profile.fps),
            simulcast = false,
            degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        )
        try {
            participant.unpublishTrack(oldTrack)
            try { oldTrack.dispose() } catch (_: Exception) {}
            if (requestId != activeSession || room !== activeRoom) return
            participant.videoTrackCaptureDefaults = capture
            participant.videoTrackPublishDefaults = publishDefaults
            val replacement = participant.createVideoTrack(options = capture)
            track = replacement
            replacement.startCapture()
            check(participant.publishVideoTrack(replacement)) { "LiveKit gagal menerbitkan ulang video" }
            resolution = nextResolution
            captureFps = nextFps
            update("Kamera aktif • ${nextResolution}p / ${nextFps} FPS")
        } catch (error: Exception) {
            android.util.Log.e("SantetHP-Camera", "Could not reconfigure camera profile", error)
            update("Pengaturan kualitas gagal • streaming akan dipulihkan")
            if (requestId == activeSession && room === activeRoom && track == null) {
                runCatching {
                    val fallback = cameraProfile("480", 20)
                    val fallbackCapture = participant.videoTrackCaptureDefaults.copy(
                        position = if (facing == "front") CameraPosition.FRONT else CameraPosition.BACK,
                        captureParams = VideoCaptureParameter(fallback.width, fallback.height, fallback.fps)
                    )
                    participant.videoTrackCaptureDefaults = fallbackCapture
                    participant.videoTrackPublishDefaults = participant.videoTrackPublishDefaults.copy(
                        videoEncoding = VideoEncoding(fallback.bitrate, fallback.fps),
                        simulcast = false,
                        degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                    )
                    val fallbackTrack = participant.createVideoTrack(options = fallbackCapture)
                    track = fallbackTrack
                    fallbackTrack.startCapture()
                    check(participant.publishVideoTrack(fallbackTrack))
                    resolution = "480"
                    captureFps = 20
                }.onFailure { update("Kamera gagal dipulihkan • ${it.localizedMessage ?: "periksa perangkat"}") }
            }
        }
    }

    private fun stopPublisher() {
        sessionJob?.cancel(); sessionJob = null
        expiryJob?.cancel(); expiryJob = null
        leaseWatchdogJob?.cancel(); leaseWatchdogJob = null
        lastParentHeartbeatAt = 0L
        requestId = null
        publisherSessionId = null
        connecting = false
        clearPendingPublisher()

        // Detach the ended session synchronously. A delayed cleanup must never
        // release a room that belongs to a newer parent request.
        eventsJob?.cancel(); eventsJob = null
        val endedRoom = room
        val endedTrack = track
        room = null
        track = null
        cameraReleaseJob = scope.launch {
            releaseRoom(endedRoom, endedTrack)
            if (isArmed() && requestId == null) {
                update("Siaga kamera aktif • menunggu permintaan orang tua")
            }
        }
    }

    private suspend fun releaseRoom() {
        eventsJob?.cancel(); eventsJob = null
        val oldRoom = room
        val oldTrack = track
        room = null
        track = null
        releaseRoom(oldRoom, oldTrack)
    }

    private suspend fun releaseRoom(oldRoom: Room?, oldTrack: LocalVideoTrack?) {
        if (oldRoom != null) {
            if (oldTrack != null) {
                try { oldRoom.localParticipant.unpublishTrack(oldTrack) } catch (_: Exception) {}
                try { oldTrack.dispose() } catch (_: Exception) {}
            }
            try { oldRoom.disconnect() } catch (_: Exception) {}
            try { oldRoom.release() } catch (_: Exception) {}
        }
    }

    private fun disarm() {
        CameraLiveRecoveryReceiver.cancel(this)
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit().putBoolean("remote_camera_armed", false).apply()
        foregroundActive = false
        requestId = null
        clearPendingPublisher()
        sessionJob?.cancel(); expiryJob?.cancel(); leaseWatchdogJob?.cancel()
        scope.launch { releaseRoom(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }

    private fun isArmed() = getSharedPreferences("parent_audio", MODE_PRIVATE)
        .getBoolean("remote_camera_armed", false)

    private fun postJson(endpoint: String, body: JSONObject): JSONObject {
        val c = URL(endpoint).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 12000; c.readTimeout = 12000
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = c.responseCode
            val stream = if (status in 200..299) c.inputStream else c.errorStream
            val json = JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
            if (status !in 200..299) error(json.optString("error", "Server menolak permintaan kamera"))
            return json
        } finally { c.disconnect() }
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 4311, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 4312,
            Intent(this, CameraLiveChildService::class.java).setAction(ACTION_DISARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("SantetHP • Siaga Kamera")
            .setContentText(message).setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan siaga", stop)
            .setCategory(NotificationCompat.CATEGORY_SERVICE).setOngoing(true).setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW).build()
    }

    private fun update(message: String) =
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(message))

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Siaga kamera SantetHP", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app task from Recents is NOT a camera-stop command.
        // Keep the current LiveKit room and camera track attached to the
        // foreground service. The session is ended only by the parent's
        // explicit ACTION_STOP / lease end / normal expiry.
        if (isArmed() && foregroundActive) {
            val cameraSessionActive =
                !requestId.isNullOrBlank() && (connecting || track != null || room != null)
            update(
                if (cameraSessionActive) {
                    "Kamera tetap berjalan • aplikasi anak ditutup dari layar terbaru"
                } else {
                    "Siaga kamera aktif • menunggu permintaan orang tua"
                }
            )
        }
        if (isArmed()) CameraLiveRecoveryReceiver.schedule(this, 2_000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        sessionJob?.cancel(); expiryJob?.cancel(); eventsJob?.cancel(); leaseWatchdogJob?.cancel()
        val old = room; room = null; track = null
        if (old != null) CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { old.localParticipant.setCameraEnabled(false) } catch (_: Exception) {}
            try { old.disconnect() } catch (_: Exception) {}
            try { old.release() } catch (_: Exception) {}
        }
        cameraController?.let { runCatching { it.unregister() } }
        cameraController = null
        scope.cancel(); super.onDestroy()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnCompleteListener { task ->
        if (!c.isActive) return@addOnCompleteListener
        if (task.isSuccessful) c.resume(task.result)
        else c.resumeWithException(task.exception ?: IllegalStateException("Operasi Firebase gagal"))
    }
}
