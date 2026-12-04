package com.santethp

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.TextView
import io.livekit.android.AudioOptions
import io.livekit.android.AudioType
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.renderer.SurfaceViewRenderer
import io.livekit.android.room.Room
import io.livekit.android.room.track.VideoTrack
import io.livekit.android.room.track.DataPublishReliability
import com.google.firebase.auth.FirebaseAuth
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.*
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Minimal owner-side Camera Live viewer, independent from Audio Live. */
class CameraLiveViewerActivity : Activity() {
    companion object {
        const val EXTRA_CODE = "camera_pairing_code"
        private const val WORKER = "https://parent-audio-token.yudhis-r15.workers.dev"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var room: Room? = null
    private var eventsJob: Job? = null
    private var leaseJob: Job? = null
    private var diagnosticsJob: Job? = null
    private val diagnostics = CameraDiagnosticsRecorder()
    private var diagnosticsServerId = "unknown"
    private var activeVideoTrack: VideoTrack? = null
    private var requestId: String = System.currentTimeMillis().toString(36) + "_" + UUID.randomUUID().toString()
    private var stopped = false
    private var gotVideo = false
    private var rendererInitAttempted = false
    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var status: TextView
    private lateinit var stopButton: Button
    private lateinit var exportButton: Button
    private lateinit var switchButton: Button
    private lateinit var qualityButton: Button
    private lateinit var fpsButton: Button
    private lateinit var focusLockButton: Button
    private lateinit var aeLockButton: Button
    private lateinit var autofocusButton: Button
    private lateinit var whiteBalanceButton: Button
    private lateinit var adaptiveExposureButton: Button
    private lateinit var objectTrackingButton: Button
    private lateinit var exposureSeek: SeekBar
    private lateinit var exposureLabel: TextView
    private lateinit var trackingOverlay: CameraTrackingOverlay
    private lateinit var objectTracker: CameraObjectTracker
    private var exposureMinIndex = -6
    private var exposureMaxIndex = 6
    private var adaptiveExposureEnabled = true
    private var objectTrackingEnabled = false
    private var selectedObjectTrackingId: Int? = null
    private var lastTrackingFocusAt = 0L
    private var lastTrackingFocusX = -1f
    private var lastTrackingFocusY = -1f
    private var currentFacing = "front"
    private var selectedResolution = "360"
    private var selectedFps = 24
    private var focusLocked = false
    private var aeLocked = false
    private var autofocusEnabled = true
    private var whiteBalanceMode = 0
    private val diagnosticsCreateRequest = 9201
    private val timeout = Handler(Looper.getMainLooper())
    private val videoTimeout = Runnable {
        if (!gotVideo && !isFinishing) {
            status.text = "Kamera belum mengirim video. Periksa siaga kamera dan koneksi HP anggota."
            stopButton.text = "TUTUP"
        }
    }

    private var code = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        code = intent.getStringExtra(EXTRA_CODE).orEmpty()
        if (code.isBlank()) { finish(); return }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.WHITE)
        }
        status = TextView(this).apply {
            text = "Menghubungkan ke kamera anggota…"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(20, 90, 62))
            setPadding(dp(8), dp(12), dp(8), dp(12))
        }
        renderer = SurfaceViewRenderer(this)
        trackingOverlay = CameraTrackingOverlay(this)
        objectTracker = CameraObjectTracker(
            onObjects = { found ->
                runOnUiThread {
                    trackingOverlay.updateObjects(found)
                    val selected = selectedObjectTrackingId
                    if (objectTrackingEnabled && selected != null) {
                        val target = found.firstOrNull { it.trackingId == selected }
                        if (target != null) {
                            val now = SystemClock.elapsedRealtime()
                            val dx = kotlin.math.abs(target.centerX - lastTrackingFocusX)
                            val dy = kotlin.math.abs(target.centerY - lastTrackingFocusY)
                            if (now - lastTrackingFocusAt >= 550L && (dx + dy) >= 0.025f) {
                                lastTrackingFocusAt = now
                                lastTrackingFocusX = target.centerX
                                lastTrackingFocusY = target.centerY
                                sendCameraControl("focus_lock", 1.0, x = target.centerX.toDouble(), y = target.centerY.toDouble())
                            }
                        }
                    }
                }
            },
            onError = { message ->
                runOnUiThread { if (objectTrackingEnabled) status.text = "Object Tracking: $message" }
            }
        )
        val video = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(renderer, FrameLayout.LayoutParams(-1, -1))
            addView(trackingOverlay, FrameLayout.LayoutParams(-1, -1))
            setOnTouchListener { view, event ->
                if (event.action == MotionEvent.ACTION_UP && room != null && view.width > 0 && view.height > 0) {
                    val nx = (event.x / view.width).toDouble().coerceIn(0.0, 1.0)
                    val ny = (event.y / view.height).toDouble().coerceIn(0.0, 1.0)
                    if (objectTrackingEnabled) {
                        val selected = trackingOverlay.selectAt(event.x, event.y)
                        if (selected != null) {
                            selectedObjectTrackingId = selected.trackingId
                            lastTrackingFocusX = selected.centerX
                            lastTrackingFocusY = selected.centerY
                            lastTrackingFocusAt = SystemClock.elapsedRealtime()
                            status.text = "Objek dipilih • fokus mengikuti objek"
                            sendCameraControl("focus_lock", 1.0, x = selected.centerX.toDouble(), y = selected.centerY.toDouble())
                        } else {
                            status.text = "Arahkan dan sentuh salah satu kotak objek"
                        }
                    } else {
                        sendCameraControl("focus_lock", 1.0, x = nx, y = ny)
                    }
                    true
                } else true
            }
        }
        val cameraControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }
        val profileRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        qualityButton = Button(this).apply {
            text = "🖥 RESOLUSI 360p"
            textSize = 11f
            setOnClickListener {
                val choices = listOf("240", "360", "480", "540", "720")
                selectedResolution = choices[(choices.indexOf(selectedResolution) + 1) % choices.size]
                text = "🖥 RESOLUSI " + selectedResolution + "p"
                sendCameraControl("profile", selectedResolution.toDouble(), selectedFps.toDouble())
            }
        }
        fpsButton = Button(this).apply {
            text = "🎞 FPS 24"
            textSize = 11f
            setOnClickListener {
                selectedFps = when (selectedFps) { 15 -> 24; 24 -> 30; else -> 15 }
                text = "🎞 FPS " + selectedFps
                sendCameraControl("profile", selectedResolution.toDouble(), selectedFps.toDouble())
            }
        }
        profileRow.addView(qualityButton, LinearLayout.LayoutParams(0, dp(42), 1f))
        profileRow.addView(fpsButton, LinearLayout.LayoutParams(0, dp(42), 1f))
        cameraControls.addView(profileRow)

        val zoomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        zoomRow.addView(TextView(this).apply { text = "🔍 ZOOM"; textSize = 11f }, LinearLayout.LayoutParams(dp(54), dp(36)))
        val zoomSeek = SeekBar(this).apply { max = 100; progress = 0 }
        zoomRow.addView(zoomSeek, LinearLayout.LayoutParams(0, dp(36), 1f))
        cameraControls.addView(zoomRow)
        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                sendCameraControl("zoom", 1.0 + ((seekBar?.progress ?: 0) / 100.0) * 3.0)
            }
        })

        val exposureRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        exposureLabel = TextView(this).apply { text = "☀ EXPOSURE"; textSize = 11f }
        exposureRow.addView(exposureLabel, LinearLayout.LayoutParams(dp(100), dp(36)))
        exposureSeek = SeekBar(this).apply { max = 12; progress = 6 }
        exposureRow.addView(exposureSeek, LinearLayout.LayoutParams(0, dp(36), 1f))
        cameraControls.addView(exposureRow)
        exposureSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                sendCameraControl("exposure", (exposureMinIndex + (seekBar?.progress ?: 0)).toDouble())
            }
        })

        val focusRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        focusLockButton = Button(this).apply {
            text = "🎯 KUNCI FOKUS: OFF"
            textSize = 10f
            setOnClickListener {
                focusLocked = !focusLocked
                text = if (focusLocked) "🎯 KUNCI FOKUS: ON" else "🎯 KUNCI FOKUS: OFF"
                sendCameraControl("focus_lock", if (focusLocked) 1.0 else 0.0)
            }
        }
        aeLockButton = Button(this).apply {
            text = "🔒 AE LOCK: OFF"
            textSize = 10f
            setOnClickListener {
                aeLocked = !aeLocked
                text = if (aeLocked) "🔒 AE LOCK: ON" else "🔒 AE LOCK: OFF"
                sendCameraControl("ae_lock", if (aeLocked) 1.0 else 0.0)
            }
        }
        autofocusButton = Button(this).apply {
            text = "◎ AUTOFOCUS: ON"
            textSize = 10f
            setOnClickListener {
                autofocusEnabled = !autofocusEnabled
                text = if (autofocusEnabled) "◎ AUTOFOCUS: ON" else "◎ AUTOFOCUS: OFF"
                sendCameraControl("autofocus", if (autofocusEnabled) 1.0 else 0.0)
            }
        }
        focusRow.addView(focusLockButton, LinearLayout.LayoutParams(0, dp(40), 1f))
        focusRow.addView(aeLockButton, LinearLayout.LayoutParams(0, dp(40), 1f))
        focusRow.addView(autofocusButton, LinearLayout.LayoutParams(0, dp(40), 1f))
        cameraControls.addView(focusRow)

        whiteBalanceButton = Button(this).apply {
            text = "🎨 WHITE BALANCE: AUTO"
            textSize = 10f
            setOnClickListener {
                whiteBalanceMode = (whiteBalanceMode + 1) % 5
                val names = listOf("AUTO", "DAYLIGHT", "CLOUDY", "INCANDESCENT", "FLUORESCENT")
                text = "🎨 WHITE BALANCE: " + names[whiteBalanceMode]
                sendCameraControl("white_balance", whiteBalanceMode.toDouble())
            }
        }
        cameraControls.addView(whiteBalanceButton, LinearLayout.LayoutParams(-1, dp(38)))

        adaptiveExposureButton = Button(this).apply {
            text = "☀ ADAPTIVE EXPOSURE: ON"
            textSize = 11f
            setOnClickListener {
                adaptiveExposureEnabled = !adaptiveExposureEnabled
                text = if (adaptiveExposureEnabled) "☀ ADAPTIVE EXPOSURE: ON" else "☀ ADAPTIVE EXPOSURE: HOLD"
                sendCameraControl("adaptive_exposure", if (adaptiveExposureEnabled) 1.0 else 0.0)
            }
        }
        cameraControls.addView(adaptiveExposureButton, LinearLayout.LayoutParams(-1, dp(38)))

        objectTrackingButton = Button(this).apply {
            text = "◎ OBJECT TRACKING: OFF"
            textSize = 11f
            setOnClickListener {
                objectTrackingEnabled = !objectTrackingEnabled
                selectedObjectTrackingId = null
                trackingOverlay.clearSelection()
                objectTracker.setEnabled(objectTrackingEnabled)
                val track = activeVideoTrack
                if (objectTrackingEnabled) {
                    track?.addRenderer(objectTracker)
                    text = "◎ OBJECT TRACKING: PILIH OBJEK"
                    status.text = "Object Tracking aktif • sentuh objek pada gambar"
                } else {
                    track?.removeRenderer(objectTracker)
                    text = "◎ OBJECT TRACKING: OFF"
                    status.text = "Object Tracking dimatikan"
                }
            }
        }
        cameraControls.addView(objectTrackingButton, LinearLayout.LayoutParams(-1, dp(38)))

        exportButton = Button(this).apply {
            text = "EKSPOR DIAGNOSTIK (.JSON)"
            setOnClickListener { exportDiagnostics() }
        }
        switchButton = Button(this).apply {
            text = "GANTI KE KAMERA BELAKANG"
            isEnabled = false
            setOnClickListener { switchCamera() }
        }
        stopButton = Button(this).apply {
            text = "BATALKAN / HENTIKAN"
            setOnClickListener { stopAndClose() }
        }
        root.addView(status, LinearLayout.LayoutParams(-1, dp(48)))
        root.addView(video, LinearLayout.LayoutParams(-1, 0, 1f))
        val settingsScroll = ScrollView(this).apply {
            setBackgroundColor(0xEFFFFFFF.toInt())
            visibility = View.GONE
            isFillViewport = true
            addView(cameraControls)
        }
        video.addView(settingsScroll, FrameLayout.LayoutParams(-1, dp(250), Gravity.BOTTOM))
        val settingsButton = Button(this).apply {
            text = "⚙"
            textSize = 22f
            contentDescription = "Pengaturan kamera"
            setOnClickListener {
                settingsScroll.visibility = if (settingsScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        video.addView(settingsButton, FrameLayout.LayoutParams(dp(54), dp(50), Gravity.TOP or Gravity.END))
        root.addView(switchButton, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(exportButton, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(stopButton, LinearLayout.LayoutParams(-1, dp(48)))
        setContentView(root)
        timeout.postDelayed(videoTimeout, 45_000L)
        connect()
    }

    private fun connect() {
        scope.launch {
            try {
                status.text = "Meminta akses kamera…"
                val user = FirebaseAuth.getInstance().currentUser
                    ?: error("Sesi akun pemilik tidak tersedia")
                val idToken = user.getIdToken(false).await().token ?: error("Token akun kosong")

                // Camera Live starts with the main project. If it is unavailable,
                // the owner may fail over and persist the successful project.
                withContext(Dispatchers.IO) {
                    postJson("$WORKER/select-server", JSONObject()
                        .put("idToken", idToken).put("code", code)
                        .put("kind", "camera").put("serverId", "main"))
                }
                val tokenResponse = withContext(Dispatchers.IO) {
                    postJson("$WORKER/camera-token", JSONObject()
                        .put("idToken", idToken).put("code", code)
                        .put("preferredServerId", "main").put("sessionId", requestId))
                }
                check(tokenResponse.optString("role") == "parent") {
                    "Akun ini tidak memiliki akses sebagai pemilik perangkat"
                }

                val connection = withTimeout(42_000L) {
                    LiveKitFailover.connectWithServer(
                        response = tokenResponse,
                        createRoom = {
                            LiveKit.create(
                                appContext = applicationContext,
                                options = RoomOptions(adaptiveStream = true),
                                overrides = LiveKitOverrides(
                                    audioOptions = AudioOptions(audioOutputType = AudioType.MediaAudioType())
                                )
                            )
                        },
                        prepareRoom = { candidate ->
                            room = candidate
                            if (rendererInitAttempted) {
                                try { renderer.release() } catch (_: Exception) {}
                            }
                            rendererInitAttempted = true
                            candidate.initVideoRenderer(renderer)
                            eventsJob?.cancel()
                            eventsJob = scope.launch {
                                candidate.events.collect { event ->
                                    when (event) {
                                        is RoomEvent.TrackSubscribed -> {
                                            val videoTrack = event.track
                                            if (videoTrack is VideoTrack) {
                                                videoTrack.addRenderer(renderer)
                                                if (objectTrackingEnabled) videoTrack.addRenderer(objectTracker)
                                                activeVideoTrack = videoTrack
                                                sendCameraControl("exposure_range")
                                                gotVideo = true
                                                timeout.removeCallbacks(videoTimeout)
                                                status.text = "KAMERA ANGGOTA TERHUBUNG"
                                            }
                                        }
                                        is RoomEvent.DataReceived -> {
                                            val message = CameraLiveLeaseProtocol.decode(event.data)
                                            if (message != null && message.type == "capability" &&
                                                message.sessionId == requestId && message.control == "exposure_range"
                                            ) {
                                                val min = (message.value ?: -6.0).toInt()
                                                val max = (message.value2 ?: 6.0).toInt()
                                                if (max >= min) {
                                                    exposureMinIndex = min
                                                    exposureMaxIndex = max
                                                    exposureSeek.max = (max - min).coerceAtLeast(0)
                                                    exposureSeek.progress = (0 - min).coerceIn(0, exposureSeek.max)
                                                    exposureLabel.text = "☀ EXPOSURE ($min…$max)"
                                                }
                                            }
                                        }
                                        is RoomEvent.TrackUnsubscribed -> {
                                            if (event.track is VideoTrack && room === candidate) {
                                                runCatching { (event.track as VideoTrack).removeRenderer(objectTracker) }
                                                gotVideo = false
                                                activeVideoTrack = null
                                                status.text = "Siaran kamera anggota berhenti • menunggu sesi baru"
                                            }
                                        }
                                        is RoomEvent.ParticipantDisconnected -> {
                                            if (room === candidate && !stopped) {
                                                gotVideo = false
                                                activeVideoTrack = null
                                                status.text = "HP anggota terputus • kamera menunggu permintaan baru"
                                            }
                                        }
                                        is RoomEvent.Disconnected -> if (room === candidate && !stopped) {
                                            gotVideo = false
                                            activeVideoTrack = null
                                            status.text = "Koneksi terputus. Tutup lalu sambungkan kembali."
                                        }
                                        else -> Unit
                                    }
                                }
                            }
                        },
                        allowFallbackWhenPreferred = true
                    )
                }
                if (stopped || isFinishing || room !== connection.room) {
                    try { connection.room.disconnect() } catch (_: Exception) {}
                    try { connection.room.release() } catch (_: Exception) {}
                    return@launch
                }
                room = connection.room
                diagnosticsServerId = connection.serverId
                startDiagnostics(connection.room)
                withContext(Dispatchers.IO) {
                    postJson("$WORKER/select-server", JSONObject()
                        .put("idToken", idToken).put("code", code)
                        .put("kind", "camera").put("serverId", connection.serverId))
                    postJson("$WORKER/request-camera", JSONObject()
                        .put("idToken", idToken).put("code", code)
                        .put("requestId", requestId).put("sessionId", requestId)
                        .put("action", "start").put("facing", "front").put("resolution", selectedResolution))
                }
                currentFacing = "front"
                switchButton.isEnabled = true
                qualityButton.isEnabled = true
                fpsButton.isEnabled = true
                focusLockButton.isEnabled = true
                aeLockButton.isEnabled = true
                autofocusButton.isEnabled = true
                whiteBalanceButton.isEnabled = true
                adaptiveExposureButton.isEnabled = true
                objectTrackingButton.isEnabled = true
                switchButton.text = "GANTI KE KAMERA BELAKANG"
                publishLease(connection.room, "start")
                sendCameraControl("exposure_range")
                sendCameraControl("adaptive_exposure", 1.0)
                leaseJob?.cancel()
                leaseJob = scope.launch {
                    while (!stopped && !isFinishing && room === connection.room) {
                        delay(5_000L)
                        runCatching { publishLease(connection.room, "heartbeat") }
                    }
                }
                status.text = if (gotVideo) {
                    "KAMERA ANGGOTA TERHUBUNG"
                } else {
                    "Terhubung ke server kamera • menunggu video anggota…"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failedRoom = room
                room = null
                eventsJob?.cancel()
                eventsJob = null
                leaseJob?.cancel()
                leaseJob = null
                diagnosticsJob?.cancel()
                diagnosticsJob = null
                if (failedRoom != null) {
                    // If the request reached the Worker but the response/lease failed,
                    // send an explicit end plus a session-scoped stop. This also blocks
                    // a delayed START FCM from opening a camera after the viewer failed.
                    val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    cleanup.launch {
                        try { publishLease(failedRoom, "end") } catch (_: Exception) {}
                        try {
                            val token = FirebaseAuth.getInstance().currentUser
                                ?.getIdToken(false)?.await()?.token
                            if (!token.isNullOrBlank()) {
                                postJson("$WORKER/request-camera", JSONObject()
                                    .put("idToken", token).put("code", code)
                                    .put("requestId", UUID.randomUUID().toString())
                                    .put("sessionId", requestId)
                                    .put("action", "stop").put("facing", "front")
                                    .put("resolution", "360"))
                            }
                        } catch (_: Exception) {}
                        try { failedRoom.disconnect() } catch (_: Exception) {}
                        try { failedRoom.release() } catch (_: Exception) {}
                        cleanup.cancel()
                    }
                }
                if (!isFinishing) status.text = "Gagal menghubungkan kamera: " + (e.localizedMessage ?: "periksa jaringan")
                stopButton.text = "TUTUP"
            }
        }
    }


    private fun startDiagnostics(targetRoom: Room) {
        diagnosticsJob?.cancel()
        diagnosticsJob = scope.launch {
            while (!stopped && !isFinishing && room === targetRoom) {
                val track = activeVideoTrack
                val report = if (track != null) {
                    runCatching { track.getRTCStats() }.getOrNull()
                } else null
                diagnostics.record(report, targetRoom.state.toString(), gotVideo)
                delay(2_000L)
            }
        }
    }

    private fun exportDiagnostics() {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "SantetHP-camera-diagnostics-$stamp.json")
        }
        startActivityForResult(intent, diagnosticsCreateRequest)
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != diagnosticsCreateRequest || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            val json = diagnostics.toJson(diagnosticsServerId, requestId)
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(json) }
                ?: error("Tidak dapat membuka berkas tujuan")
            status.text = "Diagnostik berhasil diekspor • kirim berkas JSON ini kepada saya"
        } catch (e: Exception) {
            status.text = "Ekspor diagnostik gagal: " + (e.localizedMessage ?: "penyimpanan tidak tersedia")
        }
    }

    private fun stopAndClose() {
        if (stopped) { finish(); return }
        stopped = true
        switchButton.isEnabled = false
        qualityButton.isEnabled = false
        fpsButton.isEnabled = false
        focusLockButton.isEnabled = false
        aeLockButton.isEnabled = false
        autofocusButton.isEnabled = false
        whiteBalanceButton.isEnabled = false
        adaptiveExposureButton.isEnabled = false
        objectTrackingButton.isEnabled = false
        timeout.removeCallbacks(videoTimeout)
        val active = room
        room = null
        eventsJob?.cancel()
        leaseJob?.cancel()
        diagnosticsJob?.cancel()
        leaseJob = null
        val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stopScope.launch {
            try { if (active != null) publishLease(active, "end") } catch (_: Exception) {}
            try {
                val idToken = FirebaseAuth.getInstance().currentUser?.getIdToken(false)?.await()?.token
                if (!idToken.isNullOrBlank()) {
                    postJson("$WORKER/request-camera", JSONObject()
                        .put("idToken", idToken).put("code", code)
                        .put("requestId", UUID.randomUUID().toString()).put("sessionId", requestId)
                        .put("action", "stop").put("facing", "front").put("resolution", "360"))
                }
            } catch (_: Exception) {}
            try { active?.disconnect() } catch (_: Exception) {}
            try { active?.release() } catch (_: Exception) {}
            stopScope.cancel()
        }
        finish()
    }

    private fun switchCamera() {
        val activeRoom = room ?: return
        if (stopped || !switchButton.isEnabled) return
        val nextFacing = if (currentFacing == "front") "back" else "front"
        switchButton.isEnabled = false
        scope.launch {
            try {
                publishLease(activeRoom, "switch", nextFacing)
                currentFacing = nextFacing
                switchButton.text = if (nextFacing == "front") {
                    "GANTI KE KAMERA BELAKANG"
                } else {
                    "GANTI KE KAMERA DEPAN"
                }
                status.text = if (nextFacing == "front") {
                    "Memindahkan ke kamera depan…"
                } else {
                    "Memindahkan ke kamera belakang…"
                }
            } catch (e: Exception) {
                status.text = "Gagal mengganti kamera: " + (e.localizedMessage ?: "koneksi data terputus")
            } finally {
                if (!stopped && room === activeRoom) switchButton.isEnabled = true
            }
        }
    }

    private fun sendCameraControl(
        control: String,
        value: Double? = null,
        value2: Double? = null,
        x: Double? = null,
        y: Double? = null,
    ) {
        val target = room ?: return
        if (stopped) return
        scope.launch {
            runCatching {
                target.localParticipant.publishData(
                    CameraLiveLeaseProtocol.encodeControl(requestId, control, value, value2, x, y),
                    DataPublishReliability.RELIABLE,
                    CameraLiveLeaseProtocol.TOPIC
                ).getOrThrow()
            }.onFailure {
                if (!isFinishing) status.text = "Kontrol kamera gagal dikirim: " + (it.localizedMessage ?: "koneksi data")
            }
        }
    }

    private suspend fun publishLease(target: Room, type: String, facing: String? = null) {
        target.localParticipant.publishData(
            CameraLiveLeaseProtocol.encode(type, requestId, facing),
            DataPublishReliability.RELIABLE,
            CameraLiveLeaseProtocol.TOPIC
        ).getOrThrow()
    }

    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() { stopAndClose() }

    private fun postJson(endpoint: String, body: JSONObject): JSONObject {
        val c = URL(endpoint).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 12000; c.readTimeout = 12000
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val statusCode = c.responseCode
            val stream = if (statusCode in 200..299) c.inputStream else c.errorStream
            val json = JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
            if (statusCode !in 200..299) error(json.optString("error", "Server menolak permintaan"))
            return json
        } finally { c.disconnect() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        timeout.removeCallbacks(videoTimeout)
        if (::objectTracker.isInitialized) {
            activeVideoTrack?.let { runCatching { it.removeRenderer(objectTracker) } }
            objectTracker.close()
        }
        eventsJob?.cancel()
        leaseJob?.cancel()
        diagnosticsJob?.cancel()
        val active = room
        room = null
        if (active != null && !stopped && requestId.isNotBlank()) {
            val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            cleanup.launch {
                try { publishLease(active, "end") } catch (_: Exception) {}
                try {
                    val idToken = FirebaseAuth.getInstance().currentUser?.getIdToken(false)?.await()?.token
                    if (!idToken.isNullOrBlank()) {
                        postJson("$WORKER/request-camera", JSONObject()
                            .put("idToken", idToken).put("code", code)
                            .put("requestId", UUID.randomUUID().toString()).put("sessionId", requestId)
                            .put("action", "stop").put("facing", "front").put("resolution", "360"))
                    }
                } catch (_: Exception) {}
                try { active.disconnect() } catch (_: Exception) {}
                try { active.release() } catch (_: Exception) {}
                cleanup.cancel()
            }
        } else if (active != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try { active.disconnect() } catch (_: Exception) {}
                try { active.release() } catch (_: Exception) {}
            }
        }
        scope.cancel()
        super.onDestroy()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnCompleteListener { task ->
        if (!c.isActive) return@addOnCompleteListener
        if (task.isSuccessful) c.resume(task.result)
        else c.resumeWithException(task.exception ?: IllegalStateException("Operasi Firebase gagal"))
    }
}
