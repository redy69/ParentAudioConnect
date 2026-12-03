package com.santethp

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.media.AudioManager
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.core.content.ContextCompat
import android.widget.Toast
import com.google.firebase.auth.FirebaseAuth
import com.google.android.gms.tasks.Task
import io.livekit.android.AudioOptions
import io.livekit.android.AudioType
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.renderer.SurfaceViewRenderer
import livekit.org.webrtc.RendererCommon
import io.livekit.android.room.Room
import io.livekit.android.room.track.VideoTrack
import io.livekit.android.room.track.RemoteAudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class CameraViewerActivity : Activity() {
    companion object {
        const val EXTRA_CODE = "camera_pairing_code"
        private const val WORKER_BASE = "https://parent-audio-token.yudhis-r15.workers.dev"
        private const val CAMERA_AUDIO_RECEIVE_GAIN = 2.0
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var room: Room? = null
    private var cameraAudioRoom: Room? = null
    private var cameraAudioEventsJob: kotlinx.coroutines.Job? = null
    private var cameraAudioReconnectJob: kotlinx.coroutines.Job? = null
    private var cameraAudioConnecting = false
    private var cameraAudioServerId: String? = null
    private var roomEventsJob: kotlinx.coroutines.Job? = null
    private var reconnectJob: kotlinx.coroutines.Job? = null
    private var connecting = false
    private var connectionAttemptJob: kotlinx.coroutines.Job? = null
    private var cameraSessionHeartbeatJob: kotlinx.coroutines.Job? = null
    private var cameraSessionId: String? = null
    private var lastChildHeartbeatAt = 0L
    private var sessionExpired = false
    private var connectionRadar: CameraRadarView? = null
    private lateinit var renderer: SurfaceViewRenderer
    // A failed LiveKit candidate may already have initialized this view.
    // Release it before sharing the renderer with the next candidate's EGL context.
    private var rendererInitAttempted = false
    private lateinit var status: TextView
    private lateinit var cameraContent: LinearLayout
    private lateinit var connectionOverlay: LinearLayout
    private lateinit var connectionMessage: TextView
    private lateinit var connectionSpinner: ProgressBar
    private var videoReceived = false
    private val connectionTimeout = Runnable {
        if (!videoReceived && !isFinishing && !isDestroyed) {
            expireCameraSession(cameraSessionId, "Kamera anak tidak mengirim video dalam batas waktu. Sesi dihentikan.")
        }
    }
    private var code: String = ""
    private var facing = "front"
    private var selectedResolution = "360"
    private var resolutionSpinnerInitialized = false
    private var stopping = false
    private var microphoneAudioEnabled = false
    private var internalAudioEnabled = false
    private var cameraAudioPermissionGranted = false
    private var flashEnabled = false
    private lateinit var microphoneAudioButton: Button
    private lateinit var internalAudioButton: Button
    private lateinit var flashButton: Button
    private val remoteAudioTracks = linkedSetOf<RemoteAudioTrack>()
    private val backupPauseHandler = Handler(Looper.getMainLooper())
    private val backupPauseHeartbeat = object : Runnable {
        override fun run() {
            ParentDriveBackupMediaGate.pause(this@CameraViewerActivity, ParentDriveBackupMediaGate.REASON_CAMERA_LIVE)
            backupPauseHandler.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        code = intent.getStringExtra(EXTRA_CODE).orEmpty()
        if (code.isBlank()) {
            finish()
            return
        }
        ParentDriveBackupMediaGate.pause(this, ParentDriveBackupMediaGate.REASON_CAMERA_LIVE)
        backupPauseHandler.postDelayed(backupPauseHeartbeat, 30_000L)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
        }
        cameraContent = root
        status = TextView(this).apply {
            text = "Menghubungkan kamera anak…"
            setTextColor(Color.rgb(220, 245, 235))
            textSize = 13.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.025f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(18, 31, 27), Color.rgb(8, 17, 14))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(35, 105, 78))
            }
        }
        renderer = SurfaceViewRenderer(this).apply {
            // Fill the portrait 3:4 viewing window, matching the AirDroid-style framing.
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
        }
        val videoFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            elevation = dp(2).toFloat()
            addView(renderer, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        flashButton = Button(this).apply {
            text = ""
            val icon = ContextCompat.getDrawable(this@CameraViewerActivity, R.drawable.ic_santethp_flash)
            icon?.setTint(Color.WHITE)
            setCompoundDrawablesWithIntrinsicBounds(null, icon, null, null)
            textSize = 21f
            isAllCaps = false
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minWidth = dp(46)
            minHeight = dp(46)
            setPadding(0, 0, 0, 0)
            elevation = dp(5).toFloat()
            stateListAnimator = null
            contentDescription = "Flash kamera"
            setOnClickListener {
                if (facing != "back") return@setOnClickListener
                flashEnabled = !flashEnabled
                updateFlashControl()
                sendCameraCommand(if (flashEnabled) "camera_torch_on" else "camera_torch_off", facing, closeAfter = false)
            }
        }
        updateFlashControl()
        val resolutionSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@CameraViewerActivity, android.R.layout.simple_spinner_item, arrayOf("240p", "360p", "480p", "540p", "720p")).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(1)
            minimumWidth = dp(88)
            setPadding(dp(6), 0, dp(6), 0)
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val value = arrayOf("240", "360", "480", "540", "720")[position]
                    if (!resolutionSpinnerInitialized) { resolutionSpinnerInitialized = true; selectedResolution = value; return }
                    if (value != selectedResolution) { selectedResolution = value; sendCameraCommand("resolution", facing, closeAfter = false, resolution = value) }
                }
            }
        }
        val cameraHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(7))
            val liveLabel = TextView(this@CameraViewerActivity).apply {
                text = "● LIVE"
                setTextColor(Color.rgb(20, 145, 83))
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                includeFontPadding = false
            }
            val cameraCredit = TextView(this@CameraViewerActivity).apply {
                text = "Camera by: lim45ekawan"
                setTextColor(Color.rgb(57, 125, 91))
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                includeFontPadding = false
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            addView(liveLabel)
            addView(cameraCredit)
        }
        val cameraInfoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(5), dp(4), dp(1))
            addView(flashButton, LinearLayout.LayoutParams(dp(44), dp(40)))
            addView(View(this@CameraViewerActivity), LinearLayout.LayoutParams(0, dp(1), 1f))
            addView(resolutionSpinner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)))
        }
        val cameraBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.rgb(235, 248, 239))
                cornerRadius = dp(17).toFloat()
                setStroke(dp(1), Color.rgb(4, 78, 56))
            }
            elevation = dp(2).toFloat()
            addView(cameraHeaderRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30)))
            addView(videoFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(cameraInfoRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)))
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val switch = createCameraControl("BELAKANG", Color.rgb(20, 116, 91))
        switch.setOnClickListener {
            facing = if (facing == "back") "front" else "back"
            switch.text = if (facing == "front") "DEPAN" else "BELAKANG"
            switch.background = cameraControlBackground(
                if (facing == "front") Color.rgb(31, 139, 103) else Color.rgb(20, 116, 91)
            )
            if (facing == "front" && flashEnabled) {
                flashEnabled = false
                sendCameraCommand("camera_torch_off", "back", closeAfter = false)
            }
            updateFlashControl()
            sendCameraCommand("switch", facing, closeAfter = false)
        }
        microphoneAudioButton = createCameraControl("MIC OFF", Color.rgb(190, 42, 52)).apply {
            contentDescription = "Suara lingkungan"
            val icon = ContextCompat.getDrawable(this@CameraViewerActivity, R.drawable.ic_santethp_mic)
            icon?.setTint(Color.WHITE)
            setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = dp(3)
        }
        microphoneAudioButton.setOnClickListener { setCameraAudioSource(internal = false, enabled = !microphoneAudioEnabled) }
        internalAudioButton = createCameraControl("INT OFF", Color.rgb(190, 42, 52)).apply {
            contentDescription = "Audio internal"
            val icon = ContextCompat.getDrawable(this@CameraViewerActivity, R.drawable.ic_santethp_internal_audio)
            icon?.setTint(Color.WHITE)
            setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            compoundDrawablePadding = dp(3)
        }
        internalAudioButton.setOnClickListener { setCameraAudioSource(internal = true, enabled = !internalAudioEnabled) }
        val stop = createCameraControl("HENTIKAN", Color.rgb(190, 42, 52))
        stop.setOnClickListener { confirmStopCamera() }
        val controlParams = LinearLayout.LayoutParams(0, dp(50), 1f)
        controls.addView(switch, LinearLayout.LayoutParams(controlParams).apply { marginEnd = dp(3) })
        controls.addView(microphoneAudioButton, LinearLayout.LayoutParams(controlParams).apply { marginStart = dp(2); marginEnd = dp(2) })
        controls.addView(stop, LinearLayout.LayoutParams(controlParams).apply { marginStart = dp(3) })
        // Status card removed from the visible Live Camera layout.
        // Match AirDroid's visible portrait video window at 2:3 (width:height).
        // Keep the 4:3 camera framing consistent across the selectable presets.
        val previewWidthPx = resources.displayMetrics.widthPixels - dp(24)
        val previewHeightPx = (previewWidthPx * 3f / 2f).toInt()
        // Keep the preview vertically centered in the available space between
        // the connection status and the controls on the parent's phone.
        root.addView(View(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        videoFrame.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, previewHeightPx)
        root.addView(cameraBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(12)
        })
        root.addView(View(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(controls, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val host = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(root, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        connectionOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(3, 28, 19), Color.rgb(0, 12, 9), Color.rgb(4, 40, 25))
            )
        }
        connectionSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.rgb(69, 235, 145))
            visibility = View.GONE
        }
        connectionMessage = TextView(this).apply {
            text = "Menyiapkan koneksi kamera anak…"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(22), dp(8), dp(18))
        }
        val retry = Button(this).apply {
            text = "COBA LAGI"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = cameraControlBackground(Color.rgb(20, 122, 78))
            setOnClickListener { retryCameraConnection() }
        }
        val cancel = Button(this).apply {
            text = "BATAL"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = cameraControlBackground(Color.rgb(100, 100, 100))
            setOnClickListener { cancelCameraConnection() }
        }
        connectionRadar = CameraRadarView(this)
        connectionOverlay.addView(connectionRadar, LinearLayout.LayoutParams(dp(220), dp(220)))
        connectionOverlay.addView(connectionMessage, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        connectionOverlay.addView(retry, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
        ).apply { topMargin = dp(10) })
        connectionOverlay.addView(cancel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
        ).apply { topMargin = dp(8) })
        host.addView(connectionOverlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(host)
        showConnectionLoading("Menghubungkan ke kamera HP anak…")
        connectToCameraRoom()
    }

    private fun showConnectionLoading(message: String) {
        if (isFinishing || isDestroyed) return
        cameraContent.visibility = View.GONE
        connectionOverlay.visibility = View.VISIBLE
        connectionSpinner.visibility = View.VISIBLE
        connectionMessage.text = message
        if (connectionOverlay.childCount >= 4) {
            connectionOverlay.getChildAt(2).visibility = View.GONE
            connectionOverlay.getChildAt(3).visibility = View.GONE
        }
        backupPauseHandler.removeCallbacks(connectionTimeout)
        connectionRadar?.setAnimating(true)
        backupPauseHandler.postDelayed(connectionTimeout, 22_000L)
    }

    private fun showCameraConnectedSuccess() {
        if (isFinishing || isDestroyed) return
        videoReceived = true
        backupPauseHandler.removeCallbacks(connectionTimeout)
        connectionRadar?.setAnimating(false)
        connectionSpinner.visibility = View.GONE
        connectionMessage.text = "✓  Koneksi Berhasil!\\nMenampilkan video dari HP anak…"
        connectionMessage.setTextColor(Color.rgb(125, 255, 174))
        if (connectionOverlay.childCount >= 4) {
            connectionOverlay.getChildAt(2).visibility = View.GONE
            connectionOverlay.getChildAt(3).visibility = View.GONE
        }
        Handler(Looper.getMainLooper()).postDelayed({
            if (!isFinishing && !isDestroyed) {
                connectionOverlay.visibility = View.GONE
                cameraContent.visibility = View.VISIBLE
            }
        }, 850L)
    }

    private fun showCameraContent() {
        if (isFinishing || isDestroyed) return
        videoReceived = true
        backupPauseHandler.removeCallbacks(connectionTimeout)
        connectionRadar?.setAnimating(false)
        connectionOverlay.visibility = View.GONE
        cameraContent.visibility = View.VISIBLE
    }

    private fun showConnectionFailure(message: String) {
        if (isFinishing || isDestroyed || videoReceived) return
        backupPauseHandler.removeCallbacks(connectionTimeout)
        connectionRadar?.setAnimating(false)
        reconnectJob?.cancel()
        reconnectJob = null
        cameraContent.visibility = View.GONE
        connectionOverlay.visibility = View.VISIBLE
        connectionSpinner.visibility = View.GONE
        connectionMessage.text = "Gagal terhubung:\n$message"
        if (connectionOverlay.childCount >= 4) {
            connectionOverlay.getChildAt(2).visibility = View.VISIBLE
            connectionOverlay.getChildAt(3).visibility = View.VISIBLE
        }
    }

    private fun retryCameraConnection() {
        if (connecting || isFinishing || isDestroyed) return
        videoReceived = false
        sessionExpired = false
        cameraSessionHeartbeatJob?.cancel()
        cameraSessionHeartbeatJob = null
        cameraSessionId = null
        lastChildHeartbeatAt = 0L
        connectionAttemptJob?.cancel()
        reconnectJob?.cancel()
        reconnectJob = null
        showConnectionLoading("Mencoba menghubungkan kembali…")
        val oldRoom = room
        room = null
        roomEventsJob?.cancel()
        roomEventsJob = null
        scope.launch {
            if (oldRoom != null) withContext(Dispatchers.IO) {
                try { oldRoom.disconnect() } catch (_: Exception) { }
                try { oldRoom.release() } catch (_: Exception) { }
            }
            connectToCameraRoom()
        }
    }

    private fun cancelCameraConnection() {
        if (stopping || isFinishing) return
        stopping = true
        sessionExpired = true
        connectionAttemptJob?.cancel()
        connectionAttemptJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        cameraSessionHeartbeatJob?.cancel()
        cameraSessionHeartbeatJob = null
        sendCameraStopInBackground()
        finish()
    }

    private fun connectToCameraRoom() {
        if (connecting || isFinishing || isDestroyed) return
        connecting = true
        showConnectionLoading("Menghubungkan ke kamera HP anak…")
        connectionAttemptJob = scope.launch {
            try {
                kotlinx.coroutines.withTimeout(22_000L) {
                status.text = "Meminta akses tayangan kamera…"
                val idToken = FirebaseAuth.getInstance().currentUser
                    ?.getIdToken(false)?.awaitResult()?.token
                    ?: throw IllegalStateException("Sesi Firebase orang tua tidak tersedia")
                val response = withContext(Dispatchers.IO) {
                    postJson("$WORKER_BASE/camera-token", JSONObject()
                        .put("idToken", idToken).put("code", code), timeoutMs = 8000)
                }
                if (response.optString("role") != "parent") {
                    throw IllegalStateException("Akun ini bukan anggota keluarga untuk perangkat tersebut")
                }
                cameraAudioPermissionGranted = response.optJSONObject("permissions")
                    ?.optBoolean("audio", false) ?: false
                runOnUiThread {
                    microphoneAudioButton.visibility = if (cameraAudioPermissionGranted) View.VISIBLE else View.GONE
                    internalAudioButton.visibility = if (cameraAudioPermissionGranted) View.VISIBLE else View.GONE
                }
                val liveKitConnection = LiveKitFailover.connectWithServer(
                    response = response,
                    createRoom = {
                        LiveKit.create(
                            appContext = applicationContext,
                            overrides = LiveKitOverrides(
                                audioOptions = AudioOptions(
                                    audioOutputType = AudioType.MediaAudioType()
                                )
                            )
                        )
                    },
                    prepareRoom = { candidateRoom ->
                        // Publish the candidate reference before connect so an immediate
                        // disconnect during the handshake is observable by the event collector.
                        room = candidateRoom
                        if (rendererInitAttempted) {
                            try {
                                renderer.release()
                            } catch (_: Exception) {
                                // Continue with a fresh initialization attempt.
                            }
                        }
                        rendererInitAttempted = true
                        candidateRoom.initVideoRenderer(renderer)
                        roomEventsJob?.cancel()
                        roomEventsJob = launch {
                            candidateRoom.events.collect { event ->
                                when (event) {
                                    is RoomEvent.TrackSubscribed -> {
                                        when (val subscribedTrack = event.track) {
                                            is VideoTrack -> runOnUiThread {
                                                subscribedTrack.addRenderer(renderer)
                                                status.text = "KAMERA ANAK TERHUBUNG"
                                                showCameraConnectedSuccess()
                                            }
                                            is RemoteAudioTrack -> runOnUiThread {
                                                remoteAudioTracks.add(subscribedTrack)
                                                updateRemoteAudioOutput()
                                            }
                                        }
                                    }
                                    is RoomEvent.DataReceived -> handleCameraSessionData(event)
                                    is RoomEvent.Disconnected -> {
                                        if (room === candidateRoom && !sessionExpired) {
                                            room = null
                                            remoteAudioTracks.clear()
                                            runOnUiThread {
                                                videoReceived = false
                                                showConnectionLoading("Koneksi kamera terputus • mencoba menyambungkan kembali…")
                                                status.text = "Koneksi kamera terputus • menyambungkan kembali…"
                                            }
                                            // Always queue recovery. The reconnect coroutine waits for
                                            // the current candidate loop to finish before starting again,
                                            // avoiding a lost disconnect event during the connect/finally race.
                                            scheduleCameraReconnect(candidateRoom)
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                )
                val activeRoom = liveKitConnection.room
                if (room !== activeRoom) {
                    // The room disconnected just as connect() completed.
                    try { activeRoom.disconnect() } catch (_: Exception) { }
                    try { activeRoom.release() } catch (_: Exception) { }
                    scheduleCameraReconnect(null)
                    return@launch
                }
                val selection = JSONObject().put("idToken", idToken).put("code", code)
                    .put("kind", "camera").put("serverId", liveKitConnection.serverId)
                withContext(Dispatchers.IO) {
                    postJson("$WORKER_BASE/select-server", selection, timeoutMs = 5000)
                }
                cameraAudioServerId = liveKitConnection.serverId
                room = activeRoom
                if (isCameraAudioEnabled()) {
                    val audioToken = FirebaseAuth.getInstance().currentUser?.getIdToken(false)?.awaitResult()?.token
                    if (audioToken != null) connectToCameraAudioRoom(audioToken, liveKitConnection.serverId)
                }
                status.text = "Server disamakan • meminta kamera HP anak…"
                val sessionId = cameraSessionId ?: UUID.randomUUID().toString().also {
                    cameraSessionId = it
                    lastChildHeartbeatAt = android.os.SystemClock.elapsedRealtime()
                }
                startCameraSessionHeartbeat(sessionId)
                sendCameraCommand("start", "front", closeAfter = false, requestIdOverride = sessionId)
                }
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                val timedOutRoom = room
                room = null
                roomEventsJob?.cancel()
                roomEventsJob = null
                if (timedOutRoom != null) {
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        try { timedOutRoom.disconnect() } finally { timedOutRoom.release() }
                    }
                }
                showConnectionFailure("Waktu penyambungan habis. Periksa jaringan lalu tekan Coba Lagi.")
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                // LiveKitFailover releases failed candidate rooms, but clear the
                // activity reference too so the retry guard does not mistake a
                // failed candidate for an active connection.
                room = null
                remoteAudioTracks.clear()
                roomEventsJob?.cancel()
                roomEventsJob = null
                val reason = error.localizedMessage ?: "periksa koneksi internet dan akun orang tua"
                status.text = "Gagal menghubungkan kamera: $reason"
                showConnectionFailure(reason)
            } finally {
                connecting = false
                connectionAttemptJob = null
            }
        }
    }

    private fun connectToCameraAudioRoom(idToken: String, serverId: String) {
        if (!isCameraAudioEnabled() || cameraAudioConnecting || isFinishing || isDestroyed) return
        cameraAudioConnecting = true
        cameraAudioReconnectJob?.cancel()
        cameraAudioReconnectJob = null
        scope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    postJson("$WORKER_BASE/camera-audio-token", JSONObject()
                        .put("idToken", idToken)
                        .put("code", code)
                        .put("preferredServerId", serverId))
                }
                if (response.optString("role") != "parent") {
                    throw IllegalStateException("Akun ini tidak memiliki akses audio kamera")
                }
                val connection = LiveKitFailover.connectWithServer(
                    response = response,
                    createRoom = {
                        LiveKit.create(
                            appContext = applicationContext,
                            overrides = LiveKitOverrides(
                                audioOptions = AudioOptions(
                                    audioOutputType = AudioType.MediaAudioType()
                                )
                            )
                        )
                    },
                    prepareRoom = { candidateRoom ->
                        cameraAudioRoom = candidateRoom
                        cameraAudioEventsJob?.cancel()
                        cameraAudioEventsJob = launch {
                            candidateRoom.events.collect { event ->
                                when (event) {
                                    is RoomEvent.TrackSubscribed -> {
                                        val track = event.track
                                        if (track is RemoteAudioTrack) runOnUiThread {
                                            remoteAudioTracks.add(track)
                                            updateRemoteAudioOutput()
                                        }
                                    }
                                    is RoomEvent.Disconnected -> {
                                        if (cameraAudioRoom === candidateRoom) {
                                            cameraAudioRoom = null
                                            remoteAudioTracks.clear()
                                            scheduleCameraAudioReconnect()
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                )
                if (!isCameraAudioEnabled() || isFinishing || isDestroyed || cameraAudioRoom !== connection.room) {
                    try { connection.room.disconnect() } catch (_: Exception) { }
                    try { connection.room.release() } catch (_: Exception) { }
                    throw IllegalStateException("Koneksi audio kamera terputus saat proses penyambungan")
                }
                runOnUiThread {
                    if (isCameraAudioEnabled()) updateRemoteAudioOutput()
                    if (remoteAudioTracks.isEmpty()) status.text = "Kamera terhubung • menunggu audio HP anak…"
                }
            } catch (error: Exception) {
                cameraAudioRoom = null
                cameraAudioEventsJob?.cancel()
                cameraAudioEventsJob = null
                runOnUiThread {
                    status.text = "Kamera terhubung • audio terpisah sedang menyambung ulang"
                }
                if (isCameraAudioEnabled()) scheduleCameraAudioReconnect()
            } finally {
                cameraAudioConnecting = false
            }
        }
    }

    private fun scheduleCameraAudioReconnect() {
        if (!isCameraAudioEnabled() || cameraAudioReconnectJob?.isActive == true || isFinishing || isDestroyed) return
        val serverId = cameraAudioServerId ?: return
        cameraAudioReconnectJob = scope.launch {
            kotlinx.coroutines.delay(2500)
            while (cameraAudioConnecting && !isFinishing && !isDestroyed) {
                kotlinx.coroutines.delay(400)
            }
            if (isCameraAudioEnabled() && !isFinishing && !isDestroyed && cameraAudioRoom == null) {
                val idToken = FirebaseAuth.getInstance().currentUser
                    ?.getIdToken(false)?.awaitResult()?.token ?: return@launch
                connectToCameraAudioRoom(idToken, serverId)
            }
        }
    }

    private fun scheduleCameraReconnect(disconnectedRoom: Room?) {
        if (reconnectJob?.isActive == true || isFinishing || isDestroyed) return
        reconnectJob = scope.launch {
            kotlinx.coroutines.delay(2_000)
            // Do not drop the recovery attempt if the previous failover loop is
            // still unwinding. Wait until it exits, then reconnect only if no room
            // has become active in the meantime.
            while (connecting && !isFinishing && !isDestroyed) {
                kotlinx.coroutines.delay(500)
            }
            if (isFinishing || isDestroyed) return@launch
            val oldRoom = disconnectedRoom
            if (oldRoom != null) {
                roomEventsJob?.cancel()
                roomEventsJob = null
                try { oldRoom.disconnect() } catch (_: Exception) { }
                try { oldRoom.release() } catch (_: Exception) { }
            }
            if (room == null) connectToCameraRoom()
        }
    }

    private fun confirmStopCamera() {
        if (stopping || isFinishing) return
        val dialog = AlertDialog.Builder(this)
            .setTitle("Hentikan Camera Live?")
            .setMessage("Tayangan kamera akan dihentikan dan halaman Camera Live akan ditutup.")
            .setNegativeButton("BATAL", null)
            .setPositiveButton("YA, HENTIKAN") { _, _ ->
                stopCameraAndClose()
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                .setTextColor(Color.rgb(30, 105, 76))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setTextColor(Color.rgb(176, 47, 60))
        }
        dialog.show()
    }

    private fun stopCameraAndClose() {
        if (stopping) return
        stopping = true

        // Close the parent viewer immediately. The remote stop request must never
        // hold the UI open while a weak or unavailable network is timing out.
        val stopRequestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stopRequestScope.launch {
            try {
                val idToken = FirebaseAuth.getInstance().currentUser
                    ?.getIdToken(false)?.awaitResult()?.token
                    ?: throw IllegalStateException("Sesi Firebase orang tua tidak tersedia")
                postJson(
                    "$WORKER_BASE/request-camera",
                    JSONObject()
                        .put("idToken", idToken)
                        .put("code", code)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("action", "stop")
                        .put("facing", facing)
                        .put("resolution", selectedResolution),
                    timeoutMs = 3500
                )
            } catch (error: Exception) {
                android.util.Log.w(
                    "SantetHP-Camera",
                    "Remote camera stop request could not be delivered; viewer was already closed",
                    error
                )
            } finally {
                stopRequestScope.cancel()
            }
        }

        finish()
    }

    private fun sendCameraCommand(action: String, requestedFacing: String, closeAfter: Boolean, resolution: String? = null, requestIdOverride: String? = null) {
        scope.launch {
            try {
                val idToken = FirebaseAuth.getInstance().currentUser
                    ?.getIdToken(false)?.awaitResult()?.token
                    ?: throw IllegalStateException("Sesi Firebase orang tua tidak tersedia")
                withContext(Dispatchers.IO) {
                    postJson("$WORKER_BASE/request-camera", JSONObject()
                        .put("idToken", idToken)
                        .put("code", code)
                        .put("requestId", requestIdOverride ?: UUID.randomUUID().toString())
                        .put("action", action)
                        .put("facing", requestedFacing)
                        .put("resolution", resolution ?: selectedResolution),
                    timeoutMs = if (action == "start") 6000 else 15000)
                }
                status.text = if (action == "resolution") "Mengubah resolusi kamera…" else if (closeAfter) "Perintah menghentikan kamera dikirim" else
                    "Perintah kamera " + (if (requestedFacing == "front") "depan" else "belakang") + " dikirim"
                if (closeAfter) finish()
            } catch (error: Exception) {
                if (action == "start" && requestIdOverride != null) {
                    expireCameraSession(requestIdOverride, "Permintaan kamera ke HP anak gagal dikirim. Periksa jaringan lalu coba lagi.")
                } else {
                    stopping = false
                    Toast.makeText(this@CameraViewerActivity,
                        "Perintah gagal: ${error.localizedMessage ?: "koneksi bermasalah"}",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun postJson(
        endpoint: String,
        body: JSONObject,
        timeoutMs: Int = 15000
    ): JSONObject {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            val response = JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
            if (statusCode !in 200..299) {
                throw IllegalStateException(response.optString("error", "Server menolak permintaan"))
            }
            return response
        } finally {
            connection.disconnect()
        }
    }

    private fun startCameraSessionHeartbeat(sessionId: String) {
        if (cameraSessionHeartbeatJob?.isActive == true) return
        sessionExpired = false
        lastChildHeartbeatAt = android.os.SystemClock.elapsedRealtime()
        cameraSessionHeartbeatJob = scope.launch {
            while (cameraSessionId == sessionId && !sessionExpired && !isFinishing && !isDestroyed) {
                val taskStillPresent = getSystemService(android.app.ActivityManager::class.java)
                    ?.appTasks?.any { it.taskInfo.id == taskId } ?: true
                if (!taskStillPresent) {
                    expireCameraSession(sessionId, "Aplikasi orang tua ditutup. Sesi Camera Live dihentikan.")
                    break
                }
                if (android.os.SystemClock.elapsedRealtime() - lastChildHeartbeatAt > 25_000L) {
                    expireCameraSession(sessionId, "HP anak tidak merespons. Sesi Camera Live telah diakhiri.")
                    break
                }
                val packet = JSONObject()
                    .put("type", "heartbeat")
                    .put("from", "parent")
                    .put("sessionId", sessionId)
                    .toString().toByteArray(Charsets.UTF_8)
                val activeRoom = room
                if (activeRoom != null) {
                    runCatching {
                        activeRoom.localParticipant.publishData(packet, topic = "camera-session-v1")
                    }
                }
                kotlinx.coroutines.delay(5_000L)
            }
        }
    }

    private fun handleCameraSessionData(event: RoomEvent.DataReceived) {
        if (event.topic != "camera-session-v1" || event.participant == null) return
        val activeId = cameraSessionId ?: return
        try {
            val packet = JSONObject(event.data.toString(Charsets.UTF_8))
            if (packet.optString("type") == "heartbeat" &&
                packet.optString("from") == "child" &&
                packet.optString("sessionId") == activeId
            ) {
                lastChildHeartbeatAt = android.os.SystemClock.elapsedRealtime()
            }
        } catch (_: Exception) { }
    }

    private fun expireCameraSession(sessionId: String?, message: String) {
        if (sessionExpired || isFinishing || isDestroyed) return
        if (sessionId != null && cameraSessionId != sessionId) return
        sessionExpired = true
        cameraSessionId = null
        lastChildHeartbeatAt = 0L
        cameraSessionHeartbeatJob?.cancel()
        cameraSessionHeartbeatJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        connectionAttemptJob?.cancel()
        connectionAttemptJob = null
        videoReceived = false
        val oldRoom = room
        room = null
        roomEventsJob?.cancel()
        roomEventsJob = null
        if (oldRoom != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try { oldRoom.disconnect() } finally { oldRoom.release() }
            }
        }
        showConnectionFailure(message)
        sendCameraStopInBackground()
    }

    private fun sendCameraStopInBackground() {
        val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stopScope.launch {
            try {
                val idToken = FirebaseAuth.getInstance().currentUser
                    ?.getIdToken(false)?.awaitResult()?.token ?: return@launch
                postJson(
                    "$WORKER_BASE/request-camera",
                    JSONObject()
                        .put("idToken", idToken)
                        .put("code", code)
                        .put("requestId", UUID.randomUUID().toString())
                        .put("action", "stop")
                        .put("facing", facing)
                        .put("resolution", selectedResolution),
                    timeoutMs = 2500
                )
            } catch (_: Exception) {
                // The child also enforces the 25-second heartbeat lease locally.
            } finally {
                stopScope.cancel()
            }
        }
    }

    private fun disconnectCameraAudioRoom() {
        cameraAudioReconnectJob?.cancel()
        cameraAudioReconnectJob = null
        cameraAudioEventsJob?.cancel()
        cameraAudioEventsJob = null
        val oldRoom = cameraAudioRoom
        cameraAudioRoom = null
        remoteAudioTracks.clear()
        if (oldRoom != null) {
            scope.launch(Dispatchers.IO) {
                try { oldRoom.disconnect() } finally { oldRoom.release() }
            }
        }
    }

    private fun isCameraAudioEnabled(): Boolean = microphoneAudioEnabled

    private fun setCameraAudioSource(internal: Boolean, enabled: Boolean) {
        if (!cameraAudioPermissionGranted) {
            Toast.makeText(this, "Izin audio kamera belum diberikan oleh Pemilik.", Toast.LENGTH_SHORT).show()
            return
        }
        if (internal) internalAudioEnabled = enabled else microphoneAudioEnabled = enabled
        updateCameraAudioControls()
        updateRemoteAudioOutput()
        val action = when {
            internal && enabled -> "camera_audio_internal_start"
            internal -> "camera_audio_internal_stop"
            enabled -> "camera_audio_mic_start"
            else -> "camera_audio_mic_stop"
        }
        sendCameraCommand(action, facing, closeAfter = false)
        if (isCameraAudioEnabled()) {
            val serverId = cameraAudioServerId
            if (serverId != null) {
                scope.launch {
                    val idToken = FirebaseAuth.getInstance().currentUser
                        ?.getIdToken(false)?.awaitResult()?.token ?: return@launch
                    connectToCameraAudioRoom(idToken, serverId)
                }
            }
        } else {
            disconnectCameraAudioRoom()
            status.text = "Kamera aktif • kedua sumber audio dimatikan"
        }
    }

    private fun updateCameraAudioControls() {
        microphoneAudioButton.text = if (microphoneAudioEnabled) "MIC ON" else "MIC OFF"
        microphoneAudioButton.background = cameraControlBackground(
            if (microphoneAudioEnabled) Color.rgb(20, 122, 78) else Color.rgb(190, 42, 52)
        )
        internalAudioButton.text = if (internalAudioEnabled) "INT ON" else "INT OFF"
        internalAudioButton.background = cameraControlBackground(
            if (internalAudioEnabled) Color.rgb(20, 122, 78) else Color.rgb(190, 42, 52)
        )
    }

    private fun updateFlashControl() {
        flashButton.isEnabled = facing == "back"
        flashButton.alpha = if (facing == "back") 1f else 0.45f
        flashButton.background = cameraControlBackground(
            if (facing != "back") Color.rgb(85, 85, 85)
            else if (flashEnabled) Color.rgb(20, 122, 78) else Color.rgb(190, 42, 52)
        )
    }

    private fun updateRemoteAudioOutput() {
        val gain = if (isCameraAudioEnabled()) CAMERA_AUDIO_RECEIVE_GAIN else 0.0
        remoteAudioTracks.toList().forEach { track ->
            try { track.setVolume(gain) } catch (_: Exception) { }
        }
    }

    private fun createCameraControl(label: String, color: Int): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 10.5f
        letterSpacing = 0.025f
        setTypeface(null, android.graphics.Typeface.BOLD)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        minHeight = dp(50)
        setPadding(dp(4), dp(8), dp(4), dp(8))
        background = cameraControlBackground(color)
        elevation = dp(2).toFloat()
        stateListAnimator = null
    }


    private fun cameraControlBackground(color: Int) = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(
            Color.rgb(
                (Color.red(color) * 0.84f + 255 * 0.16f).toInt(),
                (Color.green(color) * 0.84f + 255 * 0.16f).toInt(),
                (Color.blue(color) * 0.84f + 255 * 0.16f).toInt()
            ),
            color
        )
    ).apply {
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.argb(115, 255, 255, 255))
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() {
        confirmStopCamera()
    }

    override fun onDestroy() {
        reconnectJob?.cancel()
        reconnectJob = null
        connectionAttemptJob?.cancel()
        connectionAttemptJob = null
        cameraSessionHeartbeatJob?.cancel()
        cameraSessionHeartbeatJob = null
        cameraSessionId = null
        cameraAudioReconnectJob?.cancel()
        cameraAudioReconnectJob = null
        cameraAudioEventsJob?.cancel()
        cameraAudioEventsJob = null
        scope.cancel()
        roomEventsJob?.cancel()
        roomEventsJob = null
        val activeRoom = room
        room = null
        val activeAudioRoom = cameraAudioRoom
        cameraAudioRoom = null
        remoteAudioTracks.clear()
        try { renderer.release() } catch (_: Exception) { }
        if (activeAudioRoom != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try { activeAudioRoom.disconnect() } finally { activeAudioRoom.release() }
            }
        }
        if (activeRoom != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try { activeRoom.disconnect() } finally { activeRoom.release() }
            }
        }
        backupPauseHandler.removeCallbacks(backupPauseHeartbeat)
        backupPauseHandler.removeCallbacks(connectionTimeout)
        ParentDriveBackupMediaGate.resume(this, ParentDriveBackupMediaGate.REASON_CAMERA_LIVE)
        super.onDestroy()
    }
}

/** Animated radar/lens artwork for the camera connection screen. */
private class CameraRadarView(context: android.content.Context) : View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val startedAt = android.os.SystemClock.uptimeMillis()
    @Volatile private var animating = true
    fun setAnimating(value: Boolean) {
        if (animating == value) return
        animating = value
        invalidate()
    }
    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) * 0.43f
        val angle = ((android.os.SystemClock.uptimeMillis() - startedAt) % 2400L) / 2400f * 360f
        paint.style = android.graphics.Paint.Style.STROKE
        for (i in 1..4) {
            paint.strokeWidth = if (i == 4) 2.2f else 1.3f
            paint.color = Color.argb(if (i == 4) 190 else 95, 30, 230, 130)
            canvas.drawCircle(cx, cy, r * i / 4f, paint)
        }
        paint.shader = android.graphics.SweepGradient(cx, cy,
            intArrayOf(Color.TRANSPARENT, Color.rgb(0, 255, 120), Color.TRANSPARENT),
            floatArrayOf(0f, 0.78f, 1f))
        paint.style = android.graphics.Paint.Style.FILL
        canvas.save()
        canvas.rotate(angle, cx, cy)
        val sector = android.graphics.Path().apply {
            moveTo(cx, cy)
            arcTo(cx-r, cy-r, cx+r, cy+r, -38f, 76f, false)
            close()
        }
        canvas.drawPath(sector, paint)
        canvas.restore()
        paint.shader = null
        paint.color = Color.rgb(0, 235, 112)
        canvas.drawCircle(cx, cy, r * 0.34f, paint)
        paint.color = Color.rgb(3, 35, 24)
        canvas.drawCircle(cx, cy, r * 0.29f, paint)
        paint.color = Color.rgb(25, 190, 224)
        canvas.drawCircle(cx, cy, r * 0.12f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, r * 0.045f, paint)
        val a = Math.toRadians(angle.toDouble())
        paint.color = Color.rgb(70, 255, 178)
        canvas.drawCircle(cx + kotlin.math.cos(a).toFloat()*r*0.91f,
            cy + kotlin.math.sin(a).toFloat()*r*0.91f, 5f*resources.displayMetrics.density, paint)
        if (animating) postInvalidateDelayed(32L)
    }
}

private suspend fun <T> Task<T>.awaitResult(): T =
    suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (!continuation.isActive) return@addOnCompleteListener
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(
                task.exception ?: IllegalStateException("Autentikasi Firebase gagal")
            )
        }
    }
