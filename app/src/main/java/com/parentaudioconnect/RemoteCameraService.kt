package com.santethp

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import androidx.lifecycle.LifecycleService
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import livekit.org.webrtc.CameraXHelper
import livekit.org.webrtc.CameraXProvider
import io.livekit.android.room.track.video.CameraCapturerUtils
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.MediaRecorder
import androidx.core.app.NotificationCompat
import com.google.android.gms.tasks.Task
import com.google.firebase.auth.FirebaseAuth
import io.livekit.android.AudioOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.audio.ScreenAudioCapturer
import io.livekit.android.audio.AudioBufferCallback
import livekit.org.webrtc.getCameraX
import java.nio.ByteBuffer
import io.livekit.android.room.Room
import io.livekit.android.events.collect
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.VideoPreset169
import io.livekit.android.room.track.VideoPreset43
import io.livekit.android.room.track.VideoEncoding
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.DataPublishReliability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Camera standby is explicitly enabled from the child's visible app.
 * FCM can activate the camera only while this already-running service is armed.
 * The camera automatically turns off after ten minutes.
 */
@OptIn(ExperimentalCamera2Interop::class)
class RemoteCameraService : LifecycleService() {

    companion object {
        const val ACTION_ARM = "com.santethp.camera.ARM"
        const val ACTION_START_CAMERA = "com.santethp.camera.START"
        const val ACTION_STOP_CAMERA = "com.santethp.camera.STOP"
        const val ACTION_SWITCH_CAMERA = "com.santethp.camera.SWITCH"
        const val ACTION_SET_RESOLUTION = "com.santethp.camera.RESOLUTION"
        const val ACTION_START_CAMERA_AUDIO = "com.santethp.camera.AUDIO_START"
        const val ACTION_STOP_CAMERA_AUDIO = "com.santethp.camera.AUDIO_STOP"
        const val ACTION_CAMERA_MIC_ON = "com.santethp.camera.MIC_ON"
        const val ACTION_CAMERA_MIC_OFF = "com.santethp.camera.MIC_OFF"
        const val ACTION_CAMERA_INTERNAL_ON = "com.santethp.camera.INTERNAL_ON"
        const val ACTION_CAMERA_INTERNAL_OFF = "com.santethp.camera.INTERNAL_OFF"
        const val ACTION_CAMERA_TORCH_ON = "com.santethp.camera.TORCH_ON"
        const val ACTION_CAMERA_TORCH_OFF = "com.santethp.camera.TORCH_OFF"
        const val ACTION_REVOKE_AUDIO = "com.santethp.camera.REVOKE_AUDIO"
        const val ACTION_DISARM = "com.santethp.camera.DISARM"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_SESSION_ID = "camera_session_id"
        const val EXTRA_SERVER_ID = "livekit_server_id"
        const val EXTRA_PROJECTION_RESULT_CODE = "projection_result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        private const val CHANNEL_ID = "remote_camera"
        private const val NOTIFICATION_ID = 4301
        private const val CAMERA_URL = "https://parent-audio-token.yudhis-r15.workers.dev/camera-token"
        private const val CAMERA_AUDIO_URL = "https://parent-audio-token.yudhis-r15.workers.dev/camera-audio-token"
        private const val MAX_CAMERA_SESSION_MS = 30 * 60 * 1000L
        private const val MAX_FLASH_SESSION_MS = 5 * 60 * 1000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var room: Room? = null
    private var cameraAudioRoom: Room? = null
    private var cameraAudioCapturer: ScreenAudioCapturer? = null
    private var cameraAudioBufferCallback: AudioBufferCallback? = null
    @Volatile private var cameraAudioMicEnabled = false
    @Volatile private var cameraAudioInternalEnabled = false
    private var cameraAudioStartJob: Job? = null
    @Volatile private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var cameraTrack: LocalVideoTrack? = null
    private var cameraXProvider: CameraXProvider? = null
    private var cameraStopJob: Job? = null
    private var flashStopJob: Job? = null
    private var exposureLockJob: Job? = null
    @Volatile private var flashEnabled = false
    private var roomEventsJob: Job? = null
    private var reconnectJob: Job? = null
    private var pendingCameraRequestId: String? = null
    private var pendingCameraFacing: String = "front"
    @Volatile private var activeCameraSessionId: String? = null
    @Volatile private var endedCameraSessionId: String? = null
    @Volatile private var lastParentHeartbeatAt: Long = 0L
    private var parentPresenceWatchdogJob: Job? = null
    private var childPresenceHeartbeatJob: Job? = null
    @Volatile private var switchingCameraSessionId: String? = null
    private var pendingSessionSwitchJob: Job? = null
    @Volatile private var cameraFacing: String = "front"
    @Volatile private var cameraResolution: String = "360"
    @Volatile private var connecting = false
    @Volatile private var preferredServerId: String? = null
    @Volatile private var activeServerId: String? = null

    @OptIn(ExperimentalCamera2Interop::class)
    override fun onCreate() {
        super.onCreate()
        val cameraPrefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val interruptedSession = cameraPrefs.getString("remote_camera_active_session", null)
            ?: cameraPrefs.getString("remote_camera_pending_session", null)
        if (!interruptedSession.isNullOrBlank()) {
            cameraPrefs.edit()
                .putString("remote_camera_last_ended_session", interruptedSession)
                .remove("remote_camera_active_session")
                .remove("remote_camera_pending_session")
                .apply()
        }
        endedCameraSessionId = cameraPrefs.getString("remote_camera_last_ended_session", null)
        createNotificationChannel()
        try {
            val provider = CameraXHelper.createCameraProvider(this)
            if (provider.isSupported(applicationContext)) {
                CameraCapturerUtils.registerCameraProvider(provider)
                cameraXProvider = provider
            }
        } catch (_: Exception) {
            // Keep LiveKit's built-in camera provider if CameraX is unavailable.
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_ARM -> armFromVisibleApp(intent)
            ACTION_START_CAMERA -> {
                preferredServerId = intent.getStringExtra(EXTRA_SERVER_ID)?.takeIf { it.isNotBlank() }
                if (isArmed()) {
                    val requestId = intent.getStringExtra(EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() } ?: intent.getStringExtra(EXTRA_REQUEST_ID)
                    val facing = intent.getStringExtra("facing") ?: "front"
                    if (room != null && preferredServerId != null && activeServerId != preferredServerId) {
                        setPendingCameraRequest(requestId)
                        pendingCameraFacing = facing
                        val oldRoom = room
                        room = null
                        cameraTrack = null

                        roomEventsJob?.cancel()
                        roomEventsJob = null
                        scope.launch {
                            try { oldRoom?.localParticipant?.setCameraEnabled(false) } catch (_: Exception) { }
                            try { oldRoom?.disconnect() } catch (_: Exception) { }
                            try { oldRoom?.release() } catch (_: Exception) { }
                            activeServerId = null
                            ensureCameraRoomConnected()
                        }
                    } else if (room != null) {
                        startCamera(requestId, facing)
                    } else {
                        setPendingCameraRequest(requestId)
                        pendingCameraFacing = facing
                        updateNotification("Koneksi kamera terputus • menyambungkan kembali…")
                        ensureCameraRoomConnected()
                    }
                } else {
                    updateNotification("Siaga kamera tidak aktif. Buka aplikasi anak dan aktifkan siaga kamera.")
                }
            }
            ACTION_STOP_CAMERA -> stopCamera("Kamera dihentikan", intent.getStringExtra(EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() })
            ACTION_START_CAMERA_AUDIO -> {
                cameraAudioMicEnabled = true
                cameraAudioInternalEnabled = false
                startCameraAudioOnDemand()
            }
            ACTION_STOP_CAMERA_AUDIO -> {
                cameraAudioMicEnabled = false
                cameraAudioInternalEnabled = false
                cameraAudioStartJob?.cancel()
                cameraAudioStartJob = null
                scope.launch { stopCameraAudio(); updateNotification("Kamera aktif • audio dimatikan oleh orang tua") }
            }
            ACTION_CAMERA_MIC_ON -> setCameraAudioSource(internal = false, enabled = true)
            ACTION_CAMERA_MIC_OFF -> setCameraAudioSource(internal = false, enabled = false)
            ACTION_CAMERA_INTERNAL_ON -> setCameraAudioSource(internal = true, enabled = true)
            ACTION_CAMERA_INTERNAL_OFF -> setCameraAudioSource(internal = true, enabled = false)
            ACTION_CAMERA_TORCH_ON -> setCameraTorch(true)
            ACTION_CAMERA_TORCH_OFF -> setCameraTorch(false)
            ACTION_SWITCH_CAMERA -> switchCamera(intent.getStringExtra("facing") ?: "back")
            ACTION_SET_RESOLUTION -> setCameraResolution(intent.getStringExtra("resolution") ?: "360")
            ACTION_REVOKE_AUDIO -> revokeCameraAudioConsent()
            ACTION_DISARM -> disarm()
            else -> {
                if (!isArmed()) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun armFromVisibleApp(intent: Intent?) {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            updateNotification("Izin kamera belum diberikan")
            stopSelf()
            return
        }
        try {
            val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            val resultCode = intent?.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
                ?: Activity.RESULT_CANCELED
            val projectionData = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
            }
            val wantsProjection = hasCameraAudioConsent() && resultCode == Activity.RESULT_OK &&
                projectionData != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            // Android 14+ requires the mediaProjection foreground-service type to be active
            // before the one-time consent token is exchanged for a MediaProjection instance.
            startCameraForeground(wantsProjection)
            if (wantsProjection) {
                val manager = getSystemService(MediaProjectionManager::class.java)
                    ?: throw IllegalStateException("MediaProjection Android tidak tersedia")
                mediaProjection = manager.getMediaProjection(resultCode, projectionData!!)
                    ?: throw IllegalStateException("Sesi audio internal Android tidak dapat dibuat")
                projectionCallback = object : MediaProjection.Callback() {
                    override fun onStop() {
                        mediaProjection = null
                        cameraAudioCapturer?.releaseAudioResources()
                        cameraAudioCapturer = null
                        prefs.edit().putBoolean("remote_camera_audio_consent", false).apply()
                        updateNotification("Izin audio internal berakhir • aktifkan ulang dari HP anak")
                    }
                }.also { mediaProjection?.registerCallback(it, android.os.Handler(mainLooper)) }
            }
            // Keep the child's microphone consent independent from MediaProjection.
            // A camera-only standby or a denied microphone permission must not block video.
            prefs.edit().putBoolean("remote_camera_armed", true).apply()
        } catch (error: Exception) {
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("remote_camera_armed", false).apply()
            stopSelf()
            return
        }
        // Standby must not open a LiveKit room or poll /camera-token.
        // The parent sends ACTION_START_CAMERA via FCM when a real session is requested.
        updateNotification("Siaga kamera aktif • menunggu permintaan orang tua")
    }

    private fun ensureCameraRoomConnected() {
        if (!isArmed() || room != null || connecting) return
        connecting = true
        scope.launch { connectCameraRoom() }
    }

    private fun scheduleCameraReconnect() {
        // A failed standby connection is not a reason to keep polling Firebase.
        // Retry only while a parent-requested camera session is pending or active.
        if (!isArmed() || (pendingCameraRequestId == null && activeCameraSessionId == null) ||
            reconnectJob?.isActive == true
        ) return
        reconnectJob = scope.launch {
            var attempt = 0
            var waitMs = 3_000L
            while (isArmed() && room == null &&
                (pendingCameraRequestId != null || activeCameraSessionId != null) &&
                attempt < 5
            ) {
                delay(waitMs)
                if (!isArmed() || room != null ||
                    (pendingCameraRequestId == null && activeCameraSessionId == null)
                ) break
                while (connecting && isActive) delay(500)
                if (!isActive || !isArmed() || room != null) break
                connecting = true
                connectCameraRoom()
                attempt++
                waitMs = (waitMs * 2).coerceAtMost(30_000L)
            }
            if (room == null && isArmed() &&
                (pendingCameraRequestId != null || activeCameraSessionId != null)
            ) {
                updateNotification("Koneksi kamera belum berhasil • menunggu permintaan ulang orang tua")
                if (activeCameraSessionId == null) setPendingCameraRequest(null)
            }
        }
    }

    private fun startCameraForeground(withProjection: Boolean = false) {
        val notification = notification("Siaga kamera aktif • kamera belum menyala")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cameraType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            val audioConsent = getSharedPreferences("parent_audio", MODE_PRIVATE)
                .getBoolean("remote_camera_audio_consent", false)
            val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            // Camera Live uses the child's microphone only. Never activate the
            // MediaProjection foreground-service type for this feature.
            val serviceTypes = if (audioConsent && micGranted) {
                cameraType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else cameraType
            startForeground(NOTIFICATION_ID, notification, serviceTypes)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun hasCameraAudioConsent(): Boolean =
        getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("remote_camera_audio_consent", false) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun revokeCameraAudioConsent() {
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putBoolean("remote_camera_audio_consent", false).apply()
        scope.launch {
            stopCameraAudio()
            val cameraActive = cameraTrack != null
            updateNotification(
                if (cameraActive) "KAMERA AKTIF • suara lingkungan dimatikan dari HP anak"
                else "Izin suara kamera dimatikan • kamera tetap siaga"
            )
        }
    }

    private suspend fun connectCameraRoom() {
        try {
            val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            val code = prefs.getString("pair_code", null)
                ?: throw IllegalStateException("Kode pasangan tidak ditemukan")
            if (prefs.getString("pair_role", null) != "child") {
                throw IllegalStateException("Layanan kamera hanya untuk HP anak")
            }
            val user = FirebaseAuth.getInstance().currentUser
                ?: FirebaseAuth.getInstance().signInAnonymously().await().user
                ?: throw IllegalStateException("Autentikasi Firebase gagal")
            val idToken = user.getIdToken(false).await().token
                ?: throw IllegalStateException("Token Firebase kosong")
            updateNotification("Menghubungkan ruang kamera aman…")
            val response = withContext(Dispatchers.IO) { requestCameraToken(idToken, code, preferredServerId) }
            if (response.optString("role") != "child") {
                throw IllegalStateException("Server tidak memberikan akses kamera anak")
            }
            val liveKitConnection = LiveKitFailover.connectWithServer(
                response = response,
                createRoom = {
                    LiveKit.create(
                        appContext = applicationContext,
                        overrides = LiveKitOverrides(
                            // This publisher-only room must not request audio focus:
                            // doing so can pause YouTube or other media on the child phone.
                            audioOptions = AudioOptions(audioHandler = NoAudioHandler())
                        )
                    )
                },
                prepareRoom = { candidateRoom ->
                    // Track the in-flight candidate so a handshake-time disconnect is visible.
                    room = candidateRoom
                    roomEventsJob?.cancel()
                    roomEventsJob = scope.launch {
                        candidateRoom.events.collect { event ->
                        when (event) {
                            is RoomEvent.DataReceived -> handleParentCameraPresence(event)
                            is RoomEvent.Disconnected -> if (isArmed() && room === candidateRoom) {
                                val lostTrack = cameraTrack
                                // Turn the torch off while the old track still exposes its camera control.
                                setCameraTorch(false)
                                room = null
                                cameraTrack = null
                                cameraStopJob?.cancel()
                                cameraStopJob = null
                                if (lostTrack != null) {
                                    scope.launch {
                                        try { candidateRoom.localParticipant.unpublishTrack(lostTrack) } catch (_: Exception) { }
                                        try { lostTrack.dispose() } catch (_: Exception) { }
                                    }
                                }
                                updateNotification("Koneksi kamera terputus • mencoba menyambungkan kembali…")
                                // Keep the session lease alive during the 25-second grace period.
                                // A successful reconnect republishes the active session's camera.
                                scheduleCameraReconnect()
                            }
                            else -> Unit
                        }
                    }
                    }
                }
            )
            val newRoom = liveKitConnection.room
            activeServerId = liveKitConnection.serverId
            if (room !== newRoom) {
                try { newRoom.disconnect() } catch (_: Exception) { }
                try { newRoom.release() } catch (_: Exception) { }
                throw IllegalStateException("Koneksi kamera terputus saat proses penyambungan")
            }

            // The parent may select a different LiveKit server while this initial
            // child connection is still handshaking. Never publish the camera into
            // the stale room: reconnect using the latest server ID first.
            val requiredServerId = preferredServerId
            if (requiredServerId != null && requiredServerId != activeServerId) {
                room = null
                cameraTrack = null
                try { newRoom.disconnect() } catch (_: Exception) { }
                try { newRoom.release() } catch (_: Exception) { }
                activeServerId = null
                updateNotification("Server kamera berubah • menyambungkan ke server pilihan orang tua…")
                scheduleCameraReconnect()
                return
            }

            newRoom.localParticipant.setMicrophoneEnabled(false)
            updateNotification("Siaga kamera aktif • menunggu permintaan orang tua")
            val queuedRequestId = pendingCameraRequestId ?: activeCameraSessionId
            if (queuedRequestId != null && queuedRequestId == activeCameraSessionId) {
                setPendingCameraRequest(null)
                startCamera(queuedRequestId, pendingCameraFacing)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            room = null
            activeServerId = null
            updateNotification("Kamera belum siap: ${error.localizedMessage ?: "koneksi gagal"}")
            scheduleCameraReconnect()
        } finally {
            connecting = false
        }
    }

    private fun startCamera(requestId: String?, facing: String) {
        val sessionId = activeCameraSessionId
        if (requestId != null && requestId == endedCameraSessionId) return
        if (sessionId == null || (requestId != null && requestId != sessionId)) {
            if (requestId != null) setPendingCameraRequest(requestId)
            updateNotification("Menunggu konfirmasi sesi Camera Live dari orang tua…")
            return
        }
        if (cameraStopJob?.isActive == true) return
        cameraStopJob = scope.launch {
            try {
                val activeRoom = room ?: throw IllegalStateException("Ruang kamera belum terhubung")
                updateNotification("Permintaan diterima • kamera sedang diaktifkan")
                // Use one LiveKit-owned camera session. The processor is attached
                // to this exact track; do not register a second CameraX session.
                val participant = activeRoom.localParticipant
                cameraFacing = facing
                val preset = cameraPreset(cameraResolution)
                val captureOptions = participant.videoTrackCaptureDefaults.copy(
                    position = if (facing == "front") CameraPosition.FRONT else CameraPosition.BACK,
                    captureParams = preset.capture
                )
                participant.videoTrackCaptureDefaults = captureOptions
                participant.videoTrackPublishDefaults =
                    participant.videoTrackPublishDefaults.copy(videoEncoding = preset.encoding)

                val track = participant.createVideoTrack(
                    options = captureOptions,
                )
                cameraTrack = track
                try {
                    track.startCapture()
                    // Observe LiveKit's existing CameraX session and reapply supported
                    // hardware processing/exposure after every camera switch.

                    val published = participant.publishVideoTrack(track)
                    if (!published) {
                        throw IllegalStateException("LiveKit gagal menerbitkan kamera")
                    }
                    scheduleCameraExposurePolicy(track, cameraResolution)
                } catch (error: Exception) {
                    cameraTrack = null

                    runCatching { participant.unpublishTrack(track) }
                    runCatching { track.dispose() }
                    throw error
                }
                // Camera Live is a one-way ambient-audio stream: echo cancellation is unnecessary
                // and can make nearby sound pump or become hollow. Keep noise suppression,
                // automatic level control and the high-pass filter enabled.
                activeRoom.audioTrackCaptureDefaults = LocalAudioTrackOptions(
                    noiseSuppression = true,
                    echoCancellation = false,
                    autoGainControl = true,
                    highPassFilter = true,
                    typingNoiseDetection = false
                )
                // Audio is strictly opt-in from the parent. Opening Camera Live
                // must never create an audio room or start playback capture.
                startChildPresenceHeartbeat(sessionId)
                updateNotification("KAMERA AKTIF • sesi terpantau dua arah")
                if (cameraAudioMicEnabled || cameraAudioInternalEnabled) startCameraAudioOnDemand()
                delay(MAX_CAMERA_SESSION_MS)
                stopCamera("Sesi kamera berakhir otomatis setelah 30 menit")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                updateNotification("Kamera gagal aktif: ${error.localizedMessage ?: "kesalahan"}")
            }
        }
    }

    private fun startCameraAudioOnDemand() {
        if (!cameraAudioMicEnabled && !cameraAudioInternalEnabled) {
            scope.launch { stopCameraAudio() }
            return
        }
        if (cameraTrack == null) {
            updateNotification("Kamera aktif • audio menunggu kamera siap")
            return
        }
        if (cameraAudioInternalEnabled && (!hasCameraAudioConsent() || mediaProjection == null)) {
            updateNotification("Suara internal belum aktif • izinkan audio internal dari HP anak")
            return
        }
        if (cameraAudioStartJob?.isActive == true) return
        cameraAudioStartJob = scope.launch {
            try {
                if (cameraAudioRoom != null) {
                    val activeTrack = cameraAudioRoom?.localParticipant
                        ?.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
                    if (activeTrack != null) applyCameraAudioSources(activeTrack)
                    return@launch
                }
                startCameraAudio()
                updateNotification("KAMERA AKTIF • audio sesuai pilihan orang tua")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                stopCameraAudio()
                updateNotification("Audio kamera gagal tersambung: ${error.localizedMessage ?: "coba lagi"}")
            } finally {
                cameraAudioStartJob = null
            }
        }
    }

    private suspend fun startCameraAudio() {
        val projection = mediaProjection
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val code = prefs.getString("pair_code", null)
            ?: throw IllegalStateException("Kode pasangan tidak ditemukan")
        val user = FirebaseAuth.getInstance().currentUser
            ?: throw IllegalStateException("Sesi Firebase anak tidak tersedia")
        val idToken = user.getIdToken(false).await().token
            ?: throw IllegalStateException("Token Firebase kosong")
        val response = withContext(Dispatchers.IO) {
            requestCameraAudioToken(idToken, code, activeServerId)
        }
        if (response.optString("role") != "child") {
            throw IllegalStateException("Server menolak jalur audio kamera")
        }
        val connection = LiveKitFailover.connectWithServer(
            response = response,
            createRoom = {
                // Match FamilyLink's screen-audio room: keep device routing available,
                // but never take audio focus away from YouTube or other media playback.
                val cameraAudioHandler = AudioSwitchHandler(applicationContext).apply {
                    manageAudioFocus = false
                }
                LiveKit.create(
                    appContext = applicationContext,
                    overrides = LiveKitOverrides(
                        audioOptions = AudioOptions(
                            audioHandler = cameraAudioHandler,
                            javaAudioDeviceModuleCustomizer = { builder ->
                                builder
                                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                                    .setUseHardwareAcousticEchoCanceler(false)
                                    .setUseHardwareNoiseSuppressor(false)
                            }
                        )
                    )
                )
            },
            prepareRoom = { candidateRoom -> cameraAudioRoom = candidateRoom }
        )
        val activeAudioRoom = connection.room
        cameraAudioRoom = activeAudioRoom
        activeAudioRoom.audioTrackCaptureDefaults = LocalAudioTrackOptions(
            noiseSuppression = false,
            echoCancellation = false,
            autoGainControl = false,
            highPassFilter = false,
            typingNoiseDetection = false
        )
        activeAudioRoom.localParticipant.setMicrophoneEnabled(true)
        val audioTrack = activeAudioRoom.localParticipant
            .getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
            ?: throw IllegalStateException("Track audio kamera tidak tersedia")
        applyCameraAudioSources(audioTrack)
    }

    private fun setCameraAudioSource(internal: Boolean, enabled: Boolean) {
        if (internal) cameraAudioInternalEnabled = enabled else cameraAudioMicEnabled = enabled
        if (internal && enabled && (!hasCameraAudioConsent() || mediaProjection == null)) {
            cameraAudioInternalEnabled = false
            updateNotification("Izin audio internal belum aktif di HP anak")
            if (cameraAudioMicEnabled && cameraAudioRoom != null) {
                scope.launch {
                    val track = cameraAudioRoom?.localParticipant
                        ?.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
                    if (track != null) applyCameraAudioSources(track)
                }
            }
            return
        }
        if (!cameraAudioMicEnabled && !cameraAudioInternalEnabled) {
            cameraAudioStartJob?.cancel()
            cameraAudioStartJob = null
            scope.launch { stopCameraAudio(); updateNotification("Kamera aktif • kedua sumber audio dimatikan") }
            return
        }
        if (cameraAudioInternalEnabled && (!hasCameraAudioConsent() || mediaProjection == null)) {
            updateNotification("Izin audio internal belum aktif di HP anak")
            return
        }
        if (cameraAudioRoom == null) {
            startCameraAudioOnDemand()
            return
        }
        scope.launch {
            try {
                val track = cameraAudioRoom?.localParticipant
                    ?.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
                    ?: throw IllegalStateException("Track audio kamera tidak tersedia")
                applyCameraAudioSources(track)
                updateNotification("KAMERA AKTIF • audio internal ${if (cameraAudioInternalEnabled) "ON" else "OFF"}, mikrofon ${if (cameraAudioMicEnabled) "ON" else "OFF"}")
            } catch (error: Exception) {
                updateNotification("Gagal mengubah sumber audio: ${error.localizedMessage ?: "coba lagi"}")
            }
        }
    }

    private fun applyCameraAudioSources(audioTrack: LocalAudioTrack) {
        if (cameraAudioInternalEnabled) {
            val projection = mediaProjection ?: throw IllegalStateException("Izin audio internal belum aktif")
            val capturer = cameraAudioCapturer ?: ScreenAudioCapturer(projection).also {
                it.gain = 0.2f
                cameraAudioCapturer = it
            }
            val callback = object : AudioBufferCallback {
                override fun onBuffer(buffer: ByteBuffer, audioFormat: Int, channelCount: Int, sampleRate: Int, bytesRead: Int, captureTimeNs: Long): Long {
                    if (!cameraAudioMicEnabled) {
                        val zeroed = buffer.duplicate()
                        zeroed.position(0)
                        val count = bytesRead.coerceIn(0, zeroed.capacity())
                        for (i in 0 until count) zeroed.put(i, 0)
                    }
                    return if (cameraAudioInternalEnabled) {
                        capturer.onBuffer(buffer, audioFormat, channelCount, sampleRate, bytesRead, captureTimeNs)
                    } else captureTimeNs
                }
            }
            cameraAudioBufferCallback = callback
            audioTrack.setAudioBufferCallback(callback)
        } else {
            audioTrack.setAudioBufferCallback(null)
            cameraAudioBufferCallback = null
            cameraAudioCapturer?.releaseAudioResources()
            cameraAudioCapturer = null
        }
    }

    /**
     * Apply a modest positive exposure compensation on every resolution and
     * camera, allow AE a short settling window, then lock the settled exposure
     * when the active camera advertises AE-lock support.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun scheduleCameraExposurePolicy(track: LocalVideoTrack, resolution: String) {
        exposureLockJob?.cancel()
        exposureLockJob = scope.launch {
            try {
                var camera = track.capturer.getCameraX()?.value
                var attempts = 0
                while (camera == null && attempts < 16) {
                    delay(200)
                    camera = track.capturer.getCameraX()?.value
                    attempts++
                }
                val activeCamera = camera ?: return@launch
                val camera2Control = Camera2CameraControl.from(activeCamera.cameraControl)

                // Start each session with continuous AE; this also releases a lock
                // left by a previous resolution or front/back camera session.
                camera2Control.setCaptureRequestOptions(
                    CaptureRequestOptions.Builder()
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, false)
                        .build()
                )

                // Lift the image slightly (normally one exposure-compensation step,
                // commonly around +1/3 EV). Respect each camera's supported range.
                val compensationRange = activeCamera.cameraInfo.exposureState.exposureCompensationRange
                val brightIndex = when {
                    compensationRange.contains(1) -> 1
                    compensationRange.upper > 0 -> compensationRange.upper
                    else -> 0
                }
                if (brightIndex > 0) {
                    try {
                        activeCamera.cameraControl
                            .setExposureCompensationIndex(brightIndex)
                            .get(2, java.util.concurrent.TimeUnit.SECONDS)
                    } catch (_: Exception) {
                        // Keep normal AE if exposure compensation is unsupported by this camera.
                    }
                }

                // Give AE a shorter but useful settling period before locking.
                delay(1200)
                if (cameraTrack !== track || cameraResolution != resolution) return@launch

                val aeLockAvailable = Camera2CameraInfo.from(activeCamera.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
                if (!aeLockAvailable) return@launch

                camera2Control.setCaptureRequestOptions(
                    CaptureRequestOptions.Builder()
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
                        .build()
                )
            } catch (_: Exception) {
                // Exposure controls are best-effort; never interrupt camera publishing.
            }
        }
    }

    private fun setCameraTorch(enabled: Boolean) {
        val track = cameraTrack
        if (!enabled) {
            flashStopJob?.cancel()
            flashStopJob = null
            flashEnabled = false
            try {
                track?.capturer?.getCameraX()?.value?.cameraControl?.enableTorch(false)
            } catch (_: Exception) { }
            return
        }
        if (track == null || cameraFacing != "back") {
            updateNotification("Flash hanya tersedia saat kamera belakang aktif")
            return
        }
        try {
            val camera = track.capturer.getCameraX()?.value
            if (camera == null || !camera.cameraInfo.hasFlashUnit()) {
                updateNotification("Perangkat ini tidak mendukung flash kamera")
                return
            }
            camera.cameraControl.enableTorch(true)
            flashEnabled = true
            flashStopJob?.cancel()
            flashStopJob = scope.launch {
                delay(MAX_FLASH_SESSION_MS)
                val activeTrack = cameraTrack
                try {
                    activeTrack?.capturer?.getCameraX()?.value?.cameraControl?.enableTorch(false)
                } catch (_: Exception) { }
                flashEnabled = false
                flashStopJob = null
                updateNotification("Flash dimatikan otomatis setelah 5 menit • kamera tetap aktif")
            }
        } catch (error: Exception) {
            flashEnabled = false
            updateNotification("Flash tidak dapat diubah: ${error.localizedMessage ?: "tidak didukung"}")
        }
    }

    private suspend fun stopCameraAudio() {
        cameraAudioMicEnabled = false
        cameraAudioInternalEnabled = false
        // Detach and release the playback capturer synchronously before disconnecting.
        // Previously the microphone disable/disconnect ran in a detached child coroutine,
        // which could be cancelled as the service was being destroyed.
        val oldRoom = cameraAudioRoom
        cameraAudioRoom = null
        val capturer = cameraAudioCapturer
        cameraAudioCapturer = null
        cameraAudioBufferCallback = null
        try {
            oldRoom?.localParticipant?.let { participant ->
                val track = participant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
                track?.setAudioBufferCallback(null)
            }
        } catch (_: Exception) { }
        try { capturer?.releaseAudioResources() } catch (_: Exception) { }
        if (oldRoom != null) {
            try { oldRoom.localParticipant.setMicrophoneEnabled(false) } catch (_: Exception) { }
            try { oldRoom.disconnect() } catch (_: Exception) { }
            try { oldRoom.release() } catch (_: Exception) { }
        }
    }

    private fun stopCameraAudioDuringDestroy() {
        cameraAudioMicEnabled = false
        cameraAudioInternalEnabled = false
        val oldRoom = cameraAudioRoom
        cameraAudioRoom = null
        val capturer = cameraAudioCapturer
        cameraAudioCapturer = null
        cameraAudioBufferCallback = null
        try {
            oldRoom?.localParticipant?.let { participant ->
                val track = participant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
                track?.setAudioBufferCallback(null)
            }
        } catch (_: Exception) { }
        try { capturer?.releaseAudioResources() } catch (_: Exception) { }
        if (oldRoom != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try { oldRoom.localParticipant.setMicrophoneEnabled(false) } catch (_: Exception) { }
                try { oldRoom.disconnect() } catch (_: Exception) { }
                try { oldRoom.release() } catch (_: Exception) { }
            }
        }
    }

    private fun requestCameraAudioToken(idToken: String, code: String, serverId: String?): JSONObject {
        val connection = URL(CAMERA_AUDIO_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use {
                it.write(JSONObject().put("idToken", idToken).put("code", code)
                    .put("preferredServerId", serverId ?: "")
                    .toString().toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
            if (status !in 200..299) throw IllegalStateException(response.optString("error", "Server menolak audio kamera"))
            return response
        } finally {
            connection.disconnect()
        }
    }

    private fun cameraPreset(resolution: String): VideoPreset43 = when (resolution) {
        "240" -> VideoPreset43.H240
        "360" -> VideoPreset43.H360
        "480" -> VideoPreset43.H480
        "540" -> VideoPreset43.H540
        else -> VideoPreset43.H720
    }

    private fun setCameraResolution(requested: String) {
        if (cameraFacing == "back") setCameraTorch(false)
        val resolution = requested.takeIf { it in setOf("240", "360", "480", "540", "720") } ?: "360"
        cameraResolution = resolution
        scope.launch {
            val activeRoom = room
            val oldTrack = cameraTrack
            if (activeRoom == null || oldTrack == null) {
                updateNotification("Resolusi " + resolution + "p disimpan untuk sesi kamera berikutnya")
                return@launch
            }
            val participant = activeRoom.localParticipant
            updateNotification("Mengubah kamera ke " + resolution + "p…")

            cameraTrack = null
            try { participant.unpublishTrack(oldTrack) } catch (_: Exception) { }
            try { oldTrack.dispose() } catch (_: Exception) { }
            try {
                val preset = cameraPreset(resolution)
                val captureOptions = participant.videoTrackCaptureDefaults.copy(
                    position = if (cameraFacing == "front") CameraPosition.FRONT else CameraPosition.BACK,
                    captureParams = preset.capture
                )
                participant.videoTrackCaptureDefaults = captureOptions
                participant.videoTrackPublishDefaults = participant.videoTrackPublishDefaults.copy(videoEncoding = preset.encoding)
                val newTrack = participant.createVideoTrack(options = captureOptions)
                try {
                    newTrack.startCapture()

                    if (!participant.publishVideoTrack(newTrack)) throw IllegalStateException("LiveKit gagal menerbitkan kamera pada resolusi baru")
                    cameraTrack = newTrack
                    scheduleCameraExposurePolicy(newTrack, resolution)
                    updateNotification("KAMERA AKTIF • resolusi " + resolution + "p")
                } catch (error: Exception) {

                    try { participant.unpublishTrack(newTrack) } catch (_: Exception) { }
                    try { newTrack.dispose() } catch (_: Exception) { }
                    throw error
                }
            } catch (error: Exception) {
                updateNotification("Gagal mengubah resolusi: " + (error.localizedMessage ?: "kamera tidak siap"))
            }
        }
    }

    private fun switchCamera(facing: String) {
        if (cameraFacing == "back") setCameraTorch(false)
        cameraFacing = if (facing == "front") "front" else "back"
        scope.launch {
            try {
                val track = cameraTrack
                if (track == null) {
                    startCamera(null, facing)
                } else {
                    track.switchCamera(position = if (facing == "front") CameraPosition.FRONT else CameraPosition.BACK)
                    scheduleCameraExposurePolicy(track, cameraResolution)
                    val side = if (facing == "front") "depan" else "belakang"
                    updateNotification("Kamera " + side + " aktif")
                }
            } catch (error: Exception) {
                updateNotification("Gagal mengganti kamera: " + (error.localizedMessage ?: "kesalahan"))
            }
        }
    }

    private fun stopCamera(message: String, requestedSessionId: String? = null) {
        if (requestedSessionId != null && activeCameraSessionId != null &&
            requestedSessionId != activeCameraSessionId
        ) return
        val endingSessionId = activeCameraSessionId ?: requestedSessionId
        if (endingSessionId != null) {
            endedCameraSessionId = endingSessionId
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putString("remote_camera_last_ended_session", endingSessionId)
                .remove("remote_camera_active_session")
                .apply()
        }
        activeCameraSessionId = null
        if (requestedSessionId == null || pendingCameraRequestId == endingSessionId) {
            setPendingCameraRequest(null)
        }
        if (requestedSessionId == null || requestedSessionId == switchingCameraSessionId) {
            pendingSessionSwitchJob?.cancel()
            pendingSessionSwitchJob = null
            switchingCameraSessionId = null
        }
        parentPresenceWatchdogJob?.cancel()
        parentPresenceWatchdogJob = null
        childPresenceHeartbeatJob?.cancel()
        childPresenceHeartbeatJob = null

        exposureLockJob?.cancel()
        exposureLockJob = null
        setCameraTorch(false)
        cameraStopJob?.cancel()
        cameraStopJob = null
        cameraAudioStartJob?.cancel()
        cameraAudioStartJob = null
        scope.launch {
            if (endingSessionId != null) {
                runCatching { publishCameraPresence("ended", endingSessionId) }
            }
            stopCameraAudio()
            val participant = room?.localParticipant
            try { participant?.setMicrophoneEnabled(false) } catch (_: Exception) { }
            val track = cameraTrack
            cameraTrack = null
            if (track != null) {
                try { participant?.unpublishTrack(track) } catch (_: Exception) { }
                try { track.dispose() } catch (_: Exception) { }
            } else {
                try { participant?.setCameraEnabled(false) } catch (_: Exception) { }
            }
            updateNotification(message + " • suara dan kamera berhenti, layanan tetap siaga")
        }
    }

    private fun disarm() {
        val endingSessionId = activeCameraSessionId ?: pendingCameraRequestId
        endingSessionId?.let { sessionId ->
            endedCameraSessionId = sessionId
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putString("remote_camera_last_ended_session", sessionId)
                .remove("remote_camera_active_session")
                .apply()
        }
        activeCameraSessionId = null
        lastParentHeartbeatAt = 0L
        parentPresenceWatchdogJob?.cancel()
        parentPresenceWatchdogJob = null
        childPresenceHeartbeatJob?.cancel()
        childPresenceHeartbeatJob = null
        pendingSessionSwitchJob?.cancel()
        pendingSessionSwitchJob = null
        switchingCameraSessionId = null
        setCameraTorch(false)
        flashStopJob?.cancel()
        flashStopJob = null
        exposureLockJob?.cancel()
        exposureLockJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        roomEventsJob?.cancel()
        roomEventsJob = null
        setPendingCameraRequest(null)
        cameraStopJob?.cancel()
        cameraStopJob = null

        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putBoolean("remote_camera_armed", false).apply()
        scope.launch {
            if (endingSessionId != null) {
                runCatching { publishCameraPresence("ended", endingSessionId) }
            }
            // Fully stop the dedicated camera-audio publisher before shutting down
            // the standby service. Do not leave a microphone capture session alive.
            stopCameraAudio()
            try { projectionCallback?.let { mediaProjection?.unregisterCallback(it) } } catch (_: Exception) { }
            projectionCallback = null
            try { mediaProjection?.stop() } catch (_: Exception) { }
            mediaProjection = null
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("remote_camera_audio_consent", false).apply()
            val participant = room?.localParticipant
            try { participant?.setMicrophoneEnabled(false) } catch (_: Exception) { }
            val track = cameraTrack
            cameraTrack = null
            if (track != null) {
                try { participant?.unpublishTrack(track) } catch (_: Exception) { }
                try { track.dispose() } catch (_: Exception) { }
            } else {
                try { participant?.setCameraEnabled(false) } catch (_: Exception) { }
            }
            try { room?.disconnect() } catch (_: Exception) { }
            try { room?.release() } catch (_: Exception) { }
            room = null
            cameraTrack = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun handleParentCameraPresence(event: RoomEvent.DataReceived) {
        if (event.participant == null || event.topic != CameraLiveSessionProtocol.TOPIC) return
        val message = CameraLiveSessionProtocol.decode(event.data) ?: return
        val (type, sessionId) = message
        when (type) {
            "start" -> if (isArmed()) beginChildCameraSession(sessionId)
            "heartbeat" -> {
                if (activeCameraSessionId == sessionId) {
                    lastParentHeartbeatAt = SystemClock.elapsedRealtime()
                } else if (activeCameraSessionId == null && isArmed()) {
                    // A heartbeat is also proof that the parent session is still live.
                    // It recovers the start if the first data packet or FCM command was missed.
                    beginChildCameraSession(sessionId)
                }
            }
            "end" -> if (activeCameraSessionId == sessionId || switchingCameraSessionId == sessionId) {
                stopCamera("Sesi Camera Live dihentikan orang tua", sessionId)
            }
            else -> Unit
        }
    }

    private fun beginChildCameraSession(sessionId: String) {
        if (sessionId == endedCameraSessionId || switchingCameraSessionId == sessionId) return

        // The authenticated LiveKit start signal is the primary camera-start trigger.
        // Do not depend on the separate FCM command arriving before the camera can start.
        // Keep duplicate start messages idempotent while still allowing a failed start to retry.
        if (activeCameraSessionId == sessionId) {
            lastParentHeartbeatAt = SystemClock.elapsedRealtime()
            if (cameraTrack == null && cameraStopJob?.isActive != true && room != null) {
                startCamera(sessionId, pendingCameraFacing)
            }
            return
        }

        setPendingCameraRequest(sessionId)
        val previousSessionId = activeCameraSessionId
        if (previousSessionId != null && previousSessionId != sessionId) {
            // A new explicit parent session replaces the previous lease. Stop the old
            // track first so the new session cannot inherit a stale camera publisher.
            stopCamera("Sesi Camera Live sebelumnya ditutup")
            scheduleChildCameraSessionSwitch(sessionId)
            return
        }
        if (switchingCameraSessionId != null) {
            // A still-newer session supersedes a switch already waiting for track cleanup.
            pendingSessionSwitchJob?.cancel()
            pendingSessionSwitchJob = null
            switchingCameraSessionId = null
            scheduleChildCameraSessionSwitch(sessionId)
            return
        }
        activateChildCameraSession(sessionId)
    }

    private fun scheduleChildCameraSessionSwitch(sessionId: String) {
        switchingCameraSessionId = sessionId
        setPendingCameraRequest(sessionId)
        pendingSessionSwitchJob = scope.launch {
            while (isArmed() && switchingCameraSessionId == sessionId && cameraTrack != null) {
                delay(100L)
            }
            if (isArmed() && switchingCameraSessionId == sessionId &&
                pendingCameraRequestId == sessionId
            ) {
                switchingCameraSessionId = null
                pendingSessionSwitchJob = null
                activateChildCameraSession(sessionId)
            }
        }
    }

    private fun activateChildCameraSession(sessionId: String) {
        if (sessionId == endedCameraSessionId) return
        activeCameraSessionId = sessionId
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("remote_camera_active_session", sessionId).apply()
        lastParentHeartbeatAt = SystemClock.elapsedRealtime()
        parentPresenceWatchdogJob?.cancel()
        parentPresenceWatchdogJob = scope.launch {
            while (isArmed() && activeCameraSessionId == sessionId) {
                delay(1000L)
                if (SystemClock.elapsedRealtime() - lastParentHeartbeatAt >= CameraLiveSessionProtocol.TIMEOUT_MS) {
                    runCatching { publishCameraPresence("ended", sessionId) }
                    if (activeCameraSessionId == sessionId) {
                        stopCamera("Sesi Camera Live berakhir • orang tua tidak lagi terhubung")
                    }
                    break
                }
            }
        }
        if (pendingCameraRequestId == sessionId && room != null) {
            setPendingCameraRequest(null)
            startCamera(sessionId, pendingCameraFacing)
        }
    }

    private fun startChildPresenceHeartbeat(sessionId: String) {
        childPresenceHeartbeatJob?.cancel()
        childPresenceHeartbeatJob = scope.launch {
            while (isArmed() && activeCameraSessionId == sessionId) {
                delay(CameraLiveSessionProtocol.HEARTBEAT_INTERVAL_MS)
                if (cameraTrack != null && room != null && activeCameraSessionId == sessionId) {
                    runCatching { publishCameraPresence("heartbeat", sessionId) }
                }
            }
        }
    }

    private suspend fun publishCameraPresence(type: String, sessionId: String) {
        val activeRoom = room ?: return
        activeRoom.localParticipant.publishData(
            CameraLiveSessionProtocol.encode(type, sessionId),
            DataPublishReliability.RELIABLE,
            CameraLiveSessionProtocol.TOPIC
        ).getOrThrow()
    }

    private fun setPendingCameraRequest(requestId: String?) {
        pendingCameraRequestId = requestId
        val editor = getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
        if (requestId.isNullOrBlank()) editor.remove("remote_camera_pending_session")
        else editor.putString("remote_camera_pending_session", requestId)
        editor.apply()
    }

    private fun isArmed(): Boolean =
        getSharedPreferences("parent_audio", MODE_PRIVATE).getBoolean("remote_camera_armed", false)

    private fun requestCameraToken(idToken: String, code: String, preferredServerId: String?): JSONObject {
        val connection = URL(CAMERA_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use {
                it.write(JSONObject().put("idToken", idToken).put("code", code)
                    .put("preferredServerId", preferredServerId ?: "")
                    .toString().toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
            if (status !in 200..299) throw IllegalStateException(response.optString("error", "Server menolak akses"))
            return response
        } finally {
            connection.disconnect()
        }
    }

    private fun notification(message: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 43, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disarmIntent = PendingIntent.getService(
            this, 44, Intent(this, RemoteCameraService::class.java).apply {
                action = ACTION_DISARM
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val revokeAudioIntent = PendingIntent.getService(
            this, 45, Intent(this, RemoteCameraService::class.java).apply {
                action = ACTION_REVOKE_AUDIO
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("SantetHP • Kamera Jarak Jauh")
            .setContentText(message)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_lock_silent_mode, "Matikan suara", revokeAudioIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan siaga", disarmIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(message))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Siaga kamera jarak jauh", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Status layanan kamera jarak jauh SantetHP" }
            )
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Removing the app task from Recents must not end the child's
        // foreground camera service or its active parent-controlled session.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        activeCameraSessionId = null
        parentPresenceWatchdogJob?.cancel()
        parentPresenceWatchdogJob = null
        childPresenceHeartbeatJob?.cancel()
        childPresenceHeartbeatJob = null
        pendingSessionSwitchJob?.cancel()
        pendingSessionSwitchJob = null
        switchingCameraSessionId = null
        setCameraTorch(false)
        flashStopJob?.cancel()
        flashStopJob = null
        cameraStopJob?.cancel()

        reconnectJob?.cancel()
        roomEventsJob?.cancel()
        stopCameraAudioDuringDestroy()
        scope.cancel()
        try { projectionCallback?.let { mediaProjection?.unregisterCallback(it) } } catch (_: Exception) { }
        projectionCallback = null
        try { mediaProjection?.stop() } catch (_: Exception) { }
        mediaProjection = null
        val activeRoom = room
        room = null
        cameraTrack = null
        if (activeRoom != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try { activeRoom.localParticipant.setMicrophoneEnabled(false) } catch (_: Exception) { }
                try { activeRoom.localParticipant.setCameraEnabled(false) } catch (_: Exception) { }
                try { activeRoom.disconnect() } finally { activeRoom.release() }
            }
        }
        exposureLockJob?.cancel()
        exposureLockJob = null
        cameraXProvider?.let { CameraCapturerUtils.unregisterCameraProvider(it) }
        cameraXProvider = null
        super.onDestroy()
    }

}

private suspend fun <T> Task<T>.await(): T =
    suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (!continuation.isActive) return@addOnCompleteListener
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(task.exception ?: IllegalStateException("Operasi Firebase gagal"))
        }
    }
