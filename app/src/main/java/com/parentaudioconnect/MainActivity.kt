
package com.santethp
import android.content.Intent
import android.content.ContentValues
import android.content.ComponentName
import android.provider.Settings
import android.provider.MediaStore
import android.net.Uri
import android.os.Build
import java.io.File
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Path
import android.graphics.Movie
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.ScrollView
import android.widget.PopupWindow
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.work.WorkManager

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.Timestamp
import com.google.firebase.messaging.FirebaseMessaging

import io.livekit.android.AudioOptions
import io.livekit.android.AudioType
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.room.Room
import io.livekit.android.events.collect
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.Track

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import org.json.JSONObject
import org.json.JSONArray

import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.Date

class MainActivity : Activity(), LifecycleOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    private val activityScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Refresh presence labels locally so stale ONLINE states expire even without
    // a new Firestore snapshot arriving while the parent dashboard is open.
    private val childPresenceRefreshRunnable = object : Runnable {
        override fun run() {
            if (currentRole != "parent" || isFinishing) return
            if (::childrenContainer.isInitialized && isChildrenPanelExpanded) {
                renderChildrenList()
            }
            if (::selectedChildButton.isInitialized) updateSelectedChildButton()
            if (::rootLayout.isInitialized) rootLayout.postDelayed(this, 30_000L)
        }
    }

    // Firestore's realtime listener remains the primary unlink signal. This
    // foreground-only server check is a fallback for devices that miss it.
    private var childPairingVerificationInFlight = false
    private val childPairingVerificationRunnable = object : Runnable {
        override fun run() {
            if (currentRole != "child" || isFinishing || isDestroyed) return
            val code = getSharedPreferences("parent_audio", MODE_PRIVATE)
                .getString("pair_code", null)
            if (code.isNullOrBlank()) return
            verifyChildPairingBeforeShowing(code)
            rootLayout.postDelayed(this, 30_000L)
        }
    }

    private fun startChildPairingVerification() {
        if (currentRole != "child" || !::rootLayout.isInitialized) return
        rootLayout.removeCallbacks(childPairingVerificationRunnable)
        rootLayout.postDelayed(childPairingVerificationRunnable, 30_000L)
    }

    private fun stopChildPairingVerification() {
        if (::rootLayout.isInitialized) rootLayout.removeCallbacks(childPairingVerificationRunnable)
    }

    private fun startChildPresenceRefresh() {
        if (currentRole != "parent" || !::rootLayout.isInitialized) return
        rootLayout.removeCallbacks(childPresenceRefreshRunnable)
        rootLayout.postDelayed(childPresenceRefreshRunnable, 30_000L)
    }

    private fun stopChildPresenceRefresh() {
        if (::rootLayout.isInitialized) rootLayout.removeCallbacks(childPresenceRefreshRunnable)
    }

    private lateinit var auth: FirebaseAuth
    private val db = FirebaseFirestore.getInstance()

    private lateinit var statusText: TextView
    private lateinit var statusTickerContainer: android.widget.FrameLayout
    private var shodiqTickerAnimator: android.animation.ValueAnimator? = null
    private var shodiqTickerRunning = false

    private val shodiqAttributionMessage = "Aplikasi ini dikembangkan oleh SHODIQ. Gunakan aplikasi dengan bijak. Segala risiko menjadi tanggung jawab masing-masing pengguna. Butuh bantuan? Hubungi admin melalui tombol WhatsApp di bawah."

    // Animated ellipsis makes active MP3/photo-video transfers visibly busy
    // without changing the terminal success or failure messages.
    private val mediaStatusHandler = Handler(Looper.getMainLooper())
    private var animatedMediaStatus: String? = null
    private var mediaStatusDotCount = 0
    private val restoreTickerRunnable = Runnable { showShodiqAttributionTicker() }
    private val mediaStatusRunnable = object : Runnable {
        override fun run() {
            val message = animatedMediaStatus ?: return
            mediaStatusDotCount = (mediaStatusDotCount % 3) + 1
            statusText.text = message + ".".repeat(mediaStatusDotCount)
            mediaStatusHandler.postDelayed(this, 450L)
        }
    }

    private fun stopShodiqTicker() {
        shodiqTickerAnimator?.cancel()
        shodiqTickerAnimator = null
        shodiqTickerRunning = false
        if (::statusText.isInitialized) statusText.translationX = 0f
    }

    private fun showShodiqAttributionTicker() {
        mediaStatusHandler.removeCallbacks(mediaStatusRunnable)
        mediaStatusHandler.removeCallbacks(restoreTickerRunnable)
        animatedMediaStatus = null
        // Ignore repeated status refreshes while the same sentence is already
        // travelling; otherwise it would jump back to the beginning mid-cycle.
        if (shodiqTickerRunning &&
            statusText.text.toString() == shodiqAttributionMessage &&
            shodiqTickerAnimator?.isRunning == true
        ) return

        stopShodiqTicker()
        statusText.setTextColor(Color.rgb(161, 54, 65))
        statusText.isSingleLine = true
        statusText.ellipsize = null
        statusText.setHorizontallyScrolling(false)
        statusText.text = shodiqAttributionMessage
        statusText.setPadding(dp(12), dp(6), dp(12), dp(6))
        statusText.layoutParams = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER_VERTICAL
        )
        statusTickerContainer.post {
            if (isFinishing || isDestroyed ||
                statusText.text.toString() != shodiqAttributionMessage ||
                statusTickerContainer.width <= 0
            ) return@post

            val textWidth = kotlin.math.ceil(statusText.paint.measureText(shodiqAttributionMessage)).toInt() + dp(24)
            statusText.layoutParams = android.widget.FrameLayout.LayoutParams(
                textWidth,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_VERTICAL
            )
            val startX = statusTickerContainer.width.toFloat()
            val endX = -textWidth.toFloat()
            val distance = startX - endX
            val pixelsPerSecond = dp(58).toFloat().coerceAtLeast(1f) // slightly faster ticker
            val duration = ((distance / pixelsPerSecond) * 1000L).toLong().coerceAtLeast(8_000L)

            statusText.translationX = startX
            shodiqTickerRunning = true
            shodiqTickerAnimator = android.animation.ValueAnimator.ofFloat(startX, endX).apply {
                this.duration = duration
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { animation ->
                    statusText.translationX = animation.animatedValue as Float
                }
                start()
            }
        }
    }

    private fun showMediaTransferStatus(message: String, active: Boolean) {
        runOnUiThread {
            mediaStatusHandler.removeCallbacks(restoreTickerRunnable)
            mediaStatusHandler.removeCallbacks(mediaStatusRunnable)
            stopShodiqTicker()
            statusText.setTextColor(Color.rgb(36, 69, 52))
            statusText.ellipsize = android.text.TextUtils.TruncateAt.END
            statusText.setHorizontallyScrolling(false)
            statusText.translationX = 0f
            statusText.setPadding(dp(12), dp(6), dp(12), dp(6))
            statusText.layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL
            )
            if (active) {
                statusText.isSingleLine = true
                animatedMediaStatus = message.trimEnd('.', '…', ' ')
                mediaStatusDotCount = 0
                mediaStatusRunnable.run()
            } else {
                animatedMediaStatus = null
                statusText.isSingleLine = false
                statusText.text = message
                mediaStatusHandler.postDelayed(restoreTickerRunnable, 10_000L)
            }
        }
    }

    private fun stopMediaStatusAnimation() {
        mediaStatusHandler.removeCallbacks(mediaStatusRunnable)
        animatedMediaStatus = null
    }

    private fun isMediaTransferFinished(message: String): Boolean {
        val value = message.lowercase()
        return listOf("berhasil", "gagal", "menolak", "terputus", "dibatalkan", "bukan foto")
            .any { value.contains(it) }
    }
    private lateinit var connectionStatusText: TextView
    private lateinit var updateInfoText: TextView
    private lateinit var childAudioActivityText: AudioVisualizerView
    private lateinit var childDeviceStatusText: LinearLayout
    private lateinit var childAppActivityStatusText: LinearLayout
    private lateinit var childUsageRowsContainer: LinearLayout
    private lateinit var childActivityRowsContainer: LinearLayout
    private lateinit var codeText: TextView
    private lateinit var pairingInstructionText: TextView
    private lateinit var roleIntroText: TextView
    private lateinit var startButton: LinearLayout
    private lateinit var stopButton: LinearLayout
    private lateinit var sendMp3Button: LinearLayout
private lateinit var playMp3Button: Button
    private lateinit var adminWhatsAppButton: LinearLayout
    private lateinit var parentButton: Button
    private lateinit var childButton: Button
    private lateinit var familyMemberButton: Button
    private lateinit var rootLayout: LinearLayout
    private lateinit var childrenContainer: LinearLayout
    private lateinit var actionButtonsRow: LinearLayout
    private lateinit var addChildButton: ImageView
    private lateinit var selectedChildButton: Button
    private lateinit var selectedChildAvatar: ImageView
    private lateinit var childQuickStatusText: TextView
    private lateinit var childBatteryGlyph: StatusGlyphDrawable
    private lateinit var childNetworkGlyph: StatusGlyphDrawable
    private lateinit var cancelPairingButton: Button
    private lateinit var updateButton: Button
    private lateinit var cameraStandbyButton: Button
    private lateinit var additionalControlsHeading: TextView
    private lateinit var cameraLiveButton: LinearLayout
    private lateinit var liveKitTestButton: LinearLayout
    private lateinit var childModePanel: TextView
    private lateinit var childLocationPanel: TextView
    private lateinit var childLocationMapView: ChildLocationMapView
    private lateinit var safeZonesContainer: LinearLayout
    private lateinit var childAppBlockPanel: TextView
    private lateinit var childAppActivityPanel: TextView
    private lateinit var childNotificationPanel: TextView
    private lateinit var childGalleryPanel: TextView
    private lateinit var childGallerySharingSetting: TextView
    private lateinit var childMediaReceiveSetting: TextView
    private lateinit var childDriveBackupSetting: TextView
    private var childGalleryP2pManager: GalleryP2pManager? = null
    private var childGalleryProtocol: GalleryP2pGalleryProtocol? = null
    private var parentGalleryP2pManager: GalleryP2pManager? = null
    private var parentGalleryProtocol: GalleryP2pGalleryProtocol? = null
    private var parentDriveBackupBinder: ParentDriveBackupService.LocalBinder? = null
    private var parentDriveBackupBindRequested = false
    private var parentDriveBackupBound = false
    private var parentGalleryUsingBackupService = false
    private val parentDriveBackupConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName?, service: android.os.IBinder?) {
            parentDriveBackupBinder = service as? ParentDriveBackupService.LocalBinder
            parentDriveBackupBound = parentDriveBackupBinder != null
            parentDriveBackupBindRequested = false
            if (parentDriveBackupBinder != null) rootLayout.post { showParentGalleryStatus() }
        }
        override fun onServiceDisconnected(name: android.content.ComponentName?) {
            parentDriveBackupBinder = null
            parentDriveBackupBound = false
            parentDriveBackupBindRequested = false
        }
    }
    private var parentGalleryDialog: AlertDialog? = null
    private var parentGalleryHost: ViewGroup? = null
    private val activeSantetDialogs = linkedSetOf<AlertDialog>()
    private var mapsPageOverlay: View? = null
    private var mapsPageOriginalIndex: Int = -1
    private var liveConversationPage: LiveConversationPage? = null
    private var isConversationActive = false
    private var parentConversationMuted = false
    private var pendingConversationMicPermission = false
    private var conversationChildAudioTrackActive = false
    private var conversationStartInFlight = false
    private var conversationStartGeneration = 0L
    private var activeConversationCode: String? = null
    private var conversationRoomEventsJob: kotlinx.coroutines.Job? = null
    private var childTalkPermissionRequestInFlight = false
    private var parentGalleryPage: LinearLayout? = null
    private var parentGalleryGridScroll: ScrollView? = null
    private var parentGalleryPreviewContent: LinearLayout? = null
    private var googleDriveAuthorization: GoogleDriveAuthorization? = null
    // Access tokens are short-lived; keep only in memory, never in preferences.
    private var googleDriveAccessToken: String? = null
    private var googleDriveBackupFolderId: String? = null
    private var driveReauthInProgress = false
    private var parentSendP2pManager: GalleryP2pManager? = null
    private var parentSendProtocol: ParentToChildMediaProtocol? = null
    private var parentSendStarted = false
    private var parentDriveBackupPausedForMedia = false
    private var parentDriveBackupPausedForAudioLive = false
    private var parentDriveBackupPausedForMp3Transfer = false
    private var parentDriveBackupPausedForChildAudio = false
    private var pendingParentSendUri: Uri? = null
    private var pendingParentSendName: String = ""
    private var pendingParentSendMime: String = ""
    private var parentGalleryStatus: TextView? = null
    private var parentGalleryList: LinearLayout? = null
    private val parentGalleryRows = linkedMapOf<String, ImageView>()
    private var parentGalleryFilter = "Semua"
    private var parentGalleryFilterRow: LinearLayout? = null
    private val parentGalleryMediaItems = linkedMapOf<String, GalleryP2pGalleryProtocol.RemoteMedia>()
    private val parentGalleryThumbQueue = ArrayDeque<String>()
    private var parentGalleryThumbInFlight: String? = null
    private var parentGalleryIndexRequested = false
    private var notificationHistoryListener: ListenerRegistration? = null
    private var notificationPairingStatusListener: ListenerRegistration? = null
    private var notificationUnreadListener: ListenerRegistration? = null
    private var notificationUnreadChildCode: String? = null
    private lateinit var notificationBadge: TextView
    private lateinit var parentAppBlockPanel: LinearLayout
    private lateinit var parentAppBlockSubtitle: TextView
    private var pendingLocationStart = false
    private val parentOnlyViews = mutableListOf<View>()
    private var pendingPairingCode: String? = null
    private var accountSettingsOverlay: LinearLayout? = null
    private var stickyHeaderView: LinearLayout? = null
    private var childHeaderAnchorView: View? = null
    private var childrenPopupWindow: PopupWindow? = null
    private var childrenPopupDimView: View? = null
    private var accountSettingsDetailCode: String? = null
    private val accountSettingsPreviousVisibility = linkedMapOf<View, Int>()

    private val childNames = linkedMapOf<String, String>()
    private val childConnected = linkedMapOf<String, Boolean>()
    private val childListeners = linkedMapOf<String, ListenerRegistration>()
    private val renamePromptedCodes = mutableSetOf<String>()
    private var selectedChildCode: String? = null
    private var activeRoomCode: String? = null
    private var isChildrenPanelExpanded = false

private var mp3TransferManager: Mp3TransferManager? = null
private var receivedMp3File: File? = null

    private var pairingListener: ListenerRegistration? = null
    private var parentRosterListener: ListenerRegistration? = null
    private var familyMembershipListener: ListenerRegistration? = null
    private var familySignOutInProgress = false
    private var latestPairingSnapshot: DocumentSnapshot? = null
    private val childSnapshots = linkedMapOf<String, DocumentSnapshot>()
    private var lastRenderedChildrenSignature: String? = null
    private val staleStatusRunnable = Runnable {
        selectedChildCode?.let { code ->
            childSnapshots[code]?.let { snapshot ->
                latestPairingSnapshot = snapshot
                renderChildAudioActivity(snapshot)
                renderChildDeviceStatus(snapshot)
            }
        }
    }
    private var room: Room? = null
    private var activeLiveKitServerId: String? = null
    private var isConnecting = false
    private var connectingRoomCode: String? = null
    private var roomConnectionGeneration = 0L
    private val pendingRoomConnectedCallbacks = mutableListOf<() -> Unit>()
    private val pendingRoomFailureCallbacks = mutableListOf<(String) -> Unit>()
    private var isMicrophoneActive = false
    private var currentRole = ""
    private var familyRole = ""
    private var familyOwnerUid: String? = null
    private var pendingFamilyMemberLogin = false
    private var pendingFamilyCodeJoin = false
    private val familyPermissions = mutableMapOf(
        "monitor" to true, "audio" to false, "camera" to false,
        "location" to false, "gallery" to false, "appControl" to false
    )

    private fun isFamilyOwner(): Boolean = currentRole == "parent" && familyRole == "owner"
    private fun isFamilyMember(): Boolean = currentRole == "parent" && familyRole == "member"

    private val characters = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    private val workerUrl =
        "https://parent-audio-token.yudhis-r15.workers.dev/token"

    companion object {
    private const val MIC_PERMISSION = 1001
    private const val MP3_PICKER = 1002
    private const val CAMERA_PERMISSION = 1003
    private const val LOCATION_PERMISSION = 1004
    private const val LOCATION_NOTIFICATION_PERMISSION = 1005
    private const val SCHEDULE_NOTIFICATION_PERMISSION = 1006
    private const val OPERATOR_PERMISSION = 1007
    private const val SAFE_ZONE_NOTIFICATION_PERMISSION = 1008
    private const val GALLERY_MEDIA_PERMISSION = 1009
    private const val PARENT_MEDIA_WRITE_PERMISSION = 1010
    private const val PARENT_MEDIA_PICKER = 1011
    private const val BACKUP_MEDIA_PERMISSION = 1012
    private const val CAMERA_AUDIO_PERMISSION = 1013
    private const val CAMERA_AUDIO_PROJECTION = 1017
    private const val CHILD_TALK_MIC_PERMISSION = 1014
    private const val GOOGLE_PARENT_SIGN_IN = 1015
    private const val GOOGLE_PARENT_LOGIN = 1016
    private const val PARENT_ACCOUNT_AVATAR_PICKER = 1018
    private const val HEADER_BACKGROUND_PICKER = 1019
}
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashDiagnostics.install(applicationContext)
        CrashDiagnostics.collectHistoricalExits(applicationContext)

        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        lifecycleRegistry.currentState = Lifecycle.State.STARTED

        auth = FirebaseAuth.getInstance()

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(dp(11), dp(7), dp(11), dp(11))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(244, 249, 246), Color.rgb(250, 252, 250), Color.rgb(238, 246, 241))
            )
        }

        val title = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(15), dp(10), dp(15), dp(10))
            background = null
            elevation = 0f

            val brandRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, 0)
            }
            brandRow.addView(TextView(this@MainActivity).apply {
                text = "lim45ekawan"
                tag = "santethp_brand_title"
                textSize = 24f
                letterSpacing = 0.025f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.rgb(13, 91, 53))
                setShadowLayer(1.5f, 0f, 1f, Color.argb(35, 12, 91, 53))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            brandRow.addView(TextView(this@MainActivity).apply {
                text = "BantengMati"
                textSize = 10f
                letterSpacing = 0.045f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(13), dp(8), dp(13), dp(8))
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.rgb(22, 145, 75), Color.rgb(8, 105, 54))
                ).apply {
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), Color.rgb(133, 221, 157))
                }
            })
            addView(brandRow)

        }
        title.tag = "santethp_brand_header"

        statusText = TextView(this).apply {
            text = shodiqAttributionMessage
            textSize = 13.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.01f
            setTextColor(Color.rgb(161, 54, 65))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(2).toFloat(), 1f)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            setHorizontallyScrolling(true)
            isSelected = true
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(255, 255, 255), Color.rgb(242, 249, 247))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(194, 220, 211))
            }
            elevation = dp(2).toFloat()
            minHeight = dp(42)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        statusTickerContainer = android.widget.FrameLayout(this).apply {
            background = statusText.background
            elevation = statusText.elevation
            clipChildren = true
            clipToPadding = true
            minimumHeight = dp(42)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(2), 0, dp(4)) }
            addView(statusText, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42), Gravity.CENTER_VERTICAL
            ))
        }
        statusText.background = null
        statusText.elevation = 0f

        connectionStatusText = TextView(this).apply {
            text = "○ OFFLINE"
            textSize = 10.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.015f
            setTextColor(Color.rgb(105, 116, 137))
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(241, 246, 253), Color.rgb(235, 243, 250))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(207, 220, 237))
            }
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)
            ).apply { setMargins(dp(4), 0, dp(3), 0) }
        }

        childBatteryGlyph = StatusGlyphDrawable(true)
        childNetworkGlyph = StatusGlyphDrawable(false)
        childQuickStatusText = TextView(this).apply {
            tag = "santethp_child_quick_status_box"
            text = "--    ·    Menunggu jaringan"
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.008f
            setTextColor(Color.rgb(43, 76, 54))
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(11), dp(4), dp(11), dp(4))
            compoundDrawablePadding = dp(7)
            // Keep battery at the leading edge; network glyph is placed inline before its label. 
            val batteryDrawable = resources.getDrawable(R.drawable.battery_icon, theme).mutate()
            batteryDrawable.setBounds(0, 0, dp(19), dp(19))
            setCompoundDrawablesRelative(batteryDrawable, null, null, null)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(247, 251, 255), Color.rgb(239, 248, 244))
            ).apply {
                cornerRadius = dp(13).toFloat()
                setStroke(dp(1), Color.rgb(197, 218, 231))
            }
        }

        updateInfoText = TextView(this).apply {
            text = "Belum ada pemeriksaan pembaruan."
            textSize = 11.5f
            setTextColor(Color.rgb(91, 108, 137))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(249, 251, 255), Color.rgb(241, 247, 253))
            ).apply {
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(211, 224, 240))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(3), 0, dp(7)) }
            visibility = View.GONE
        }

        childAudioActivityText = AudioVisualizerView().apply {
            contentDescription = "Aktivitas audio anak"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { setMargins(0, 0, 0, dp(8)) }
        }

        childUsageRowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        childActivityRowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        childDeviceStatusText = createChildActivityCard("📊", "RIWAYAT PENGGUNAAN (24 JAM)", childUsageRowsContainer)
        childAppActivityStatusText = createChildActivityCard("📱", "APLIKASI TERAKHIR DIBUKA", childActivityRowsContainer)
        addChildActivityRow(childUsageRowsContainer, "Menunggu data dari perangkat anak...")
        addChildActivityRow(childActivityRowsContainer, "Menunggu data dari perangkat anak...")

        childLocationMapView = ChildLocationMapView(this)
        codeText = TextView(this).apply {
            textSize = 28f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.12f
            setTextColor(Color.rgb(39, 78, 180))
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(17), dp(16), dp(17))
            background = roundedPanel(Color.argb(195, 239, 246, 255), 19)
            elevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(5), 0, dp(7)) }
        }

        pairingInstructionText = TextView(this).apply {
            text = "HUBUNGKAN HP ANAK\nMasukkan kode ini pada aplikasi SantetHP di perangkat anak. Kode berlaku selama 5 menit."
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.005f
            setTextColor(Color.rgb(38, 59, 99))
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(19), dp(18), dp(19), dp(18))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 245, 255))
            ).apply {
                cornerRadius = dp(19).toFloat()
                setStroke(dp(1), Color.rgb(202, 219, 247))
            }
            elevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, dp(4)) }
            visibility = View.GONE
        }

        roleIntroText = TextView(this).apply {
            text = "SELAMAT DATANG DI SANTETHP\nPilih cara masuk untuk melanjutkan."
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(48, 67, 103))
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(18), dp(20), dp(18), dp(20))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(237, 244, 255))
            ).apply {
                cornerRadius = dp(21).toFloat()
                setStroke(dp(1), Color.rgb(205, 220, 246))
            }
            elevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(24), 0, dp(12)) }
            visibility = View.GONE
        }
        parentButton = createButton("G  LOGIN DENGAN GOOGLE\nAnggota otomatis jika diundang, selain itu Pemilik")
        childButton = createButton("📱  MASUK SEBAGAI ANAK\nHubungkan ke orang tua")
        familyMemberButton = createButton("🔑  GABUNG DENGAN KODE\nMasuk sebagai Anggota keluarga")
        listOf(parentButton, childButton, familyMemberButton).forEach { button ->
            button.textSize = 14f
            button.gravity = Gravity.CENTER
            button.setLineSpacing(dp(3).toFloat(), 1f)
            button.minHeight = dp(76)
            button.setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        parentButton.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(35, 73, 174), Color.rgb(55, 105, 220))
        ).apply { cornerRadius = dp(18).toFloat() }
        childButton.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(20, 135, 163), Color.rgb(34, 105, 190))
        ).apply { cornerRadius = dp(18).toFloat() }
        familyMemberButton.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(28, 125, 78), Color.rgb(18, 96, 59))
        ).apply { cornerRadius = dp(18).toFloat() }
        startButton = createActionButton("🎙", "BICARA LIVE", Color.rgb(25, 91, 67))
        stopButton = createActionButton("⏹", "HENTIKAN LIVE", Color.rgb(190, 55, 55))
        sendMp3Button = createActionButton("♫", "PUTAR MP3", Color.rgb(25, 91, 67))
        playMp3Button = createButton("PUTAR MP3 DITERIMA")
        adminWhatsAppButton = createActionButton("WA", "CHAT ADMIN", Color.rgb(37, 211, 102))
        cameraLiveButton = createActionButton("📷", "KAMERA LIVE", Color.rgb(40, 116, 84))
        actionButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val microphoneSlot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val firstActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val secondActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val actionParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(2), dp(2), dp(2), dp(2))
        }
        microphoneSlot.addView(startButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        microphoneSlot.addView(stopButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        firstActionRow.addView(microphoneSlot, LinearLayout.LayoutParams(actionParams))
        firstActionRow.addView(sendMp3Button, LinearLayout.LayoutParams(actionParams))
        secondActionRow.addView(cameraLiveButton, LinearLayout.LayoutParams(actionParams))
        actionButtonsRow.addView(firstActionRow)
        addChildButton = ImageView(this).apply {
            setImageResource(R.drawable.account_add)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Tambah anak"
            minimumHeight = dp(42)
            minimumWidth = dp(42)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        }
        selectedChildAvatar = createMenuIconView(R.drawable.menu_boy_icon)
        selectedChildButton = createButton("Pilih anak  ▾")
        selectedChildButton.gravity = Gravity.CENTER_VERTICAL
        selectedChildButton.setOnClickListener { toggleChildrenPanel() }
        selectedChildButton.setTextColor(Color.rgb(31, 83, 56))
        selectedChildButton.textSize = 14.5f
        selectedChildButton.maxLines = 1
        selectedChildButton.ellipsize = android.text.TextUtils.TruncateAt.END
        selectedChildButton.contentDescription = "Pilih perangkat anak"
        selectedChildButton.background = null
        selectedChildButton.setPadding(dp(13), dp(2), dp(10), dp(2))
        selectedChildButton.elevation = dp(1).toFloat()
        selectedChildButton.minimumHeight = dp(40)
        selectedChildButton.setTypeface(null, android.graphics.Typeface.BOLD)
        // Keep the add-child icon clean and transparent; no Dark Emerald tile.
        addChildButton.background = null
        addChildButton.elevation = 0f
        cancelPairingButton = createButton("BATALKAN KODE")
        updateButton = createButton("PERIKSA PEMBARUAN")
        cameraStandbyButton = createButton("AKTIFKAN SIAGA KAMERA")
        liveKitTestButton = createActionButton("▤", "SERVER", Color.rgb(25, 91, 67))
        listOf(playMp3Button, cameraStandbyButton).forEach { button ->
            button.textSize = 12.5f
            button.minHeight = dp(44)
            button.setPadding(dp(12), dp(5), dp(12), dp(5))
            button.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }
        }
        liveKitTestButton.setOnClickListener { showLiveKitServerTestDialog() }
        childrenContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        parentButton.setOnClickListener {
            pendingFamilyMemberLogin = false
            pendingFamilyCodeJoin = false
            startParentGoogleSignIn()
        }
        childButton.setOnClickListener { enterChildMode() }
        familyMemberButton.setOnClickListener {
            pendingFamilyMemberLogin = false
            pendingFamilyCodeJoin = true
            startParentGoogleSignIn()
        }
        startButton.setOnClickListener { showLiveConversationPage() }
        stopButton.setOnClickListener { showLiveConversationPage() }
        sendMp3Button.setOnClickListener { openMp3Picker() }
        playMp3Button.setOnClickListener { playReceivedMp3() }
        adminWhatsAppButton.setOnClickListener { openAdminWhatsApp() }
        addChildButton.setOnClickListener { createPairingCode() }
        cameraStandbyButton.setOnClickListener { toggleRemoteCameraStandby() }
        cameraLiveButton.setOnClickListener { requestRemoteCamera() }
        cancelPairingButton.setOnClickListener { cancelPendingPairingCode() }
        updateButton.setOnClickListener {
            val versionCode = packageManager.getPackageInfo(packageName, 0).versionCode
            AppUpdateManager.checkForUpdates(this, versionCode) { message ->
                val styledMessage = android.text.SpannableString(message)
                val detailStart = message.indexOf('\n')
                if (detailStart >= 0 && detailStart < message.length - 1) {
                    styledMessage.setSpan(
                        android.text.style.RelativeSizeSpan(0.78f),
                        detailStart + 1,
                        message.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    styledMessage.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.NORMAL),
                        detailStart + 1,
                        message.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                updateInfoText.text = styledMessage
            }
        }

        rootLayout.addView(title, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(9) })
        childModePanel = TextView(this).apply {
            text = "🛡️  HP ANAK SIAP\n\nPerangkat berhasil terhubung\nMenunggu perintah dari HP orang tua"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(35, 53, 88))
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(18), dp(22), dp(18), dp(22))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 247, 242))
            ).apply {
                cornerRadius = dp(19).toFloat()
                setStroke(dp(1), Color.rgb(201, 222, 210))
            }
            elevation = dp(3).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, dp(10)) }
            visibility = View.GONE
        }
        childModePanel.setOnClickListener {
            SantetHpDialogBuilder()
                .setTitle("Riwayat penggunaan aplikasi")
                .setMessage(
                    "SantetHP perlu izin khusus Android bernama Akses penggunaan aplikasi (Usage Access). Ketuk Buka pengaturan, cari SantetHP, lalu aktifkan sakelarnya. Setelah kembali ke SantetHP, status izin akan diperiksa langsung oleh Android. Yang dibagikan hanya nama aplikasi dan perkiraan durasi penggunaan 24 jam terakhir."
                )
                .setNegativeButton("Nanti", null)
                .setPositiveButton("Buka pengaturan") { _, _ ->
                    getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                        .putBoolean("child_usage_audit_enabled", true).apply()
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Pengaturan Usage Access tidak tersedia di perangkat ini", Toast.LENGTH_LONG).show()
                    }
                }
                .show()
        }
        updateChildUsageAccessPanel()
        rootLayout.addView(roleIntroText)
        rootLayout.addView(childModePanel)
        childLocationPanel = TextView(this).apply {
            text = "📍  BERBAGI LOKASI HP INI\nNonaktif • Ketuk untuk membaca penjelasan dan mengaktifkan berbagi lokasi"
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(36, 70, 56))
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 247, 242))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(201, 222, 210))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(3), 0, dp(7)) }
            visibility = View.GONE
            setOnClickListener { showChildLocationConsentDialog() }
        }
        rootLayout.addView(childLocationPanel)
        childAppBlockPanel = TextView(this).apply {
            text = "🚫  BLOKIR APLIKASI\nNonaktif • Ketuk untuk membaca penjelasan dan mengaktifkan kontrol aplikasi"
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(36, 70, 56))
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 247, 242))).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(201, 222, 210))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(2), 0, dp(5)) }
            visibility = View.GONE
            setOnClickListener { showChildAppBlockConsent() }
        }
        rootLayout.addView(childAppBlockPanel)
        childAppActivityPanel = TextView(this).apply {
            text = "📱  PEMANTAUAN APLIKASI AKTIF\nNonaktif • Ketuk untuk membaca penjelasan dan memberi persetujuan"
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(36, 70, 56))
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 247, 242))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(201, 222, 210))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(2), 0, dp(5)) }
            visibility = View.GONE
            setOnClickListener { showChildAppActivityConsent() }
        }
        rootLayout.addView(childAppActivityPanel)
        childNotificationPanel = TextView(this).apply {
            text = "🔔  PEMANTAUAN NOTIFIKASI\nNonaktif • Ketuk untuk membaca penjelasan dan mengaktifkan akses notifikasi"
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(36, 70, 56))
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 247, 242))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(201, 222, 210))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(2), 0, dp(5)) }
            visibility = View.GONE
            setOnClickListener { showChildNotificationConsent() }
        }
        rootLayout.addView(childNotificationPanel)
        childGalleryPanel = TextView(this).apply {
            text = "🖼️  BERBAGI GALERI HP INI\nNonaktif • Ketuk untuk membaca penjelasan dan memilih media yang boleh dibagikan"
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(36, 70, 56))
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 247, 242))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(201, 222, 210))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(2), 0, dp(5)) }
            visibility = View.GONE
            setOnClickListener { showChildMediaSettingsMenu() }
        }
        rootLayout.addView(childGalleryPanel)
        childGallerySharingSetting = createChildMediaSettingCard("🖼️  BERBAGI GALERI ANAK") {
            val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            val enabled = prefs.getBoolean("child_gallery_sharing_enabled", false)
            val confirmed = prefs.getBoolean("child_gallery_server_consent_confirmed", false)
            val status = when {
                !enabled -> "NONAKTIF"
                !hasGalleryMediaAccess() -> "PERLU IZIN FOTO/VIDEO"
                !confirmed -> "MENUNGGU KONFIRMASI SERVER"
                else -> "AKTIF"
            }
            showChildMediaDetailPage(
                "Berbagi Galeri Anak", status,
                "Jika diaktifkan, HP orang tua yang sudah dipasangkan dapat melihat daftar foto dan video. Thumbnail ditampilkan lebih dulu; file asli dikirim saat dipilih.",
                if (enabled) "Kelola persetujuan" else "Baca & aktifkan"
            ) { showChildGalleryConsent() }
        }
        childMediaReceiveSetting = createChildMediaSettingCard("📥  PENERIMAAN DARI HP ORANG TUA") {
            val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            val enabled = prefs.getBoolean("child_parent_media_receive_consent", false) &&
                prefs.getBoolean("child_parent_media_server_confirmed", false)
            showChildMediaDetailPage(
                "Penerimaan dari HP Orang Tua", if (enabled) "AKTIF" else "NONAKTIF",
                "Jika diaktifkan, HP orang tua yang sudah dipasangkan dapat mengirim foto dan video ke HP ini. File yang diterima disimpan otomatis ke Galeri.",
                if (enabled) "Kelola persetujuan" else "Baca & aktifkan"
            ) { showChildParentMediaReceiveConsent() }
        }
        childDriveBackupSetting = createChildMediaSettingCard("☁️  BACKUP GOOGLE DRIVE") {
            val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            val enabled = prefs.getBoolean("child_drive_backup_consent", false)
            val status = when {
                !enabled -> "NONAKTIF"
                !hasFullGalleryMediaAccessForBackup() -> "PERLU AKSES PENUH FOTO/VIDEO"
                else -> "AKTIF"
            }
            showChildMediaDetailPage(
                "Backup Google Drive", status,
                "Backup hanya memproses foto dan video baru setelah persetujuan diberikan. File lama dikecualikan. Upload dilakukan melalui koneksi HP orang tua dan akun Drive yang diotorisasi.",
                if (enabled) "Kelola persetujuan" else "Baca & aktifkan"
            ) { showChildDriveBackupConsent() }
        }
        // Feature entries are shown only inside the gallery/media popup.
        val deviceSectionTitle = TextView(this).apply {
            text = "PERANGKAT ANAK"
            textSize = 11.5f
            setTextColor(Color.rgb(49, 82, 145))
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.085f
            setPadding(dp(4), dp(7), dp(4), dp(3))
        }
        rootLayout.addView(deviceSectionTitle)
        parentOnlyViews.add(deviceSectionTitle)
        val childHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val childIdentityColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val childIdentityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        childIdentityRow.tag = "santethp_child_identity_box"
        childIdentityRow.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.rgb(255, 255, 255), Color.rgb(240, 248, 243))
        ).apply {
            cornerRadius = dp(13).toFloat()
            setStroke(dp(1), Color.rgb(192, 219, 204))
        }
        childIdentityRow.setPadding(dp(9), 0, dp(6), 0)
        childIdentityRow.elevation = dp(1).toFloat()
        childIdentityRow.isClickable = true
        childIdentityRow.isFocusable = true
        childIdentityRow.setOnClickListener { toggleChildrenPanel() }
        childIdentityRow.addView(selectedChildAvatar, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
            marginEnd = dp(5)
        })
        childIdentityRow.addView(selectedChildButton, LinearLayout.LayoutParams(0, dp(42), 1f))
        childIdentityColumn.addView(childIdentityRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
        ))
        childHeaderRow.addView(childIdentityColumn, LinearLayout.LayoutParams(0, dp(42), 1f).apply { weight = 1f })
        val notificationBellContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        }
        val notificationsBellButton = ImageView(this).apply {
            setImageResource(R.drawable.account_notif)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Lihat notifikasi HP anak"
            background = null
        }
        notificationBellContainer.addView(notificationsBellButton, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        notificationBadge = TextView(this).apply {
            textSize = 9.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(17)
            minHeight = dp(17)
            setPadding(dp(4), 0, dp(4), 0)
            background = GradientDrawable().apply {
                setColor(Color.rgb(220, 53, 69))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.WHITE)
            }
            visibility = View.GONE
            elevation = dp(4).toFloat()
        }
        notificationBellContainer.addView(notificationBadge, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(18), Gravity.END or Gravity.TOP
        ))
        notificationsBellButton.setOnClickListener { showChildNotificationsDialog() }
        notificationBellContainer.tag = "family_notification_action"
        childHeaderRow.addView(notificationBellContainer)
        val parentAccountButton = ImageView(this).apply {
            setImageResource(R.drawable.account_settings)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Pengaturan Akun"
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { setMargins(dp(3), 0, dp(3), 0) }
            setPadding(0, 0, 0, 0)
            setOnClickListener { showParentAccountSettings() }
        }
        parentAccountButton.setPadding(dp(6), dp(6), dp(6), dp(6))
        parentAccountButton.scaleType = ImageView.ScaleType.FIT_CENTER
        childHeaderRow.addView(parentAccountButton)
        parentOnlyViews.add(parentAccountButton)
        parentOnlyViews.add(notificationBellContainer)
        childHeaderRow.addView(addChildButton)
        rootLayout.addView(childHeaderRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)))
        parentOnlyViews.add(childHeaderRow)
        rootLayout.addView(childQuickStatusText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(32)
        ).apply { setMargins(dp(3), dp(4), dp(3), dp(3)) })
        parentOnlyViews.add(childQuickStatusText)
        rootLayout.addView(childrenContainer)
        parentOnlyViews.add(childrenContainer)
        rootLayout.addView(parentButton)
        rootLayout.addView(childButton)
        rootLayout.addView(familyMemberButton)
        val statusHeading = TextView(this).apply {
            text = "STATUS APLIKASI"
            textSize = 11.5f
            setTextColor(Color.rgb(49, 82, 145))
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.085f
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        rootLayout.addView(statusHeading)
        parentOnlyViews.add(statusHeading)
        rootLayout.addView(statusTickerContainer)
        parentOnlyViews.add(statusTickerContainer)
        rootLayout.addView(pairingInstructionText)
        rootLayout.addView(codeText)
        rootLayout.addView(childAudioActivityText)
        parentOnlyViews.add(childAudioActivityText)
        val featureHeading = TextView(this).apply {
            text = "8 FITUR UTAMA"
            textSize = 11.5f
            setTextColor(Color.rgb(25, 91, 67))
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.085f
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        parentAppBlockPanel = createActionButton("🚫", "BLOKIR APLIKASI", Color.rgb(25, 91, 67))
        parentAppBlockSubtitle = ((parentAppBlockPanel.getChildAt(1) as LinearLayout).getChildAt(1) as TextView)
        parentAppBlockPanel.setOnClickListener { showParentAppBlockDialog() }

        val parentGalleryButton = createActionButton("🖼️", "GALERI", Color.rgb(25, 91, 67)).apply {
            tag = "family_gallery_action"
            setOnClickListener { showGaleriBackupMenu() }
        }
        parentGalleryButton.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        }
        secondActionRow.addView(parentGalleryButton, LinearLayout.LayoutParams(actionParams))

        val mapsButton = createActionButton("🗺️", "MAPS", Color.rgb(25, 91, 67)).apply {
            tag = "family_location_action"
            setOnClickListener { showMapsPage() }
        }
        mapsButton.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        }
        liveKitTestButton.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        }

        val firstFeatureRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        firstFeatureRow.addView(parentAppBlockPanel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        })
        firstFeatureRow.addView(liveKitTestButton)
        val secondFeatureRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        secondFeatureRow.addView(mapsButton)
        adminWhatsAppButton.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        }
        secondFeatureRow.addView(adminWhatsAppButton)

        val featureGroupCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.rgb(251, 253, 252))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(211, 230, 221))
            }
            elevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(2), 0, dp(5)) }
        }
        featureGroupCard.addView(featureHeading)
        featureGroupCard.addView(actionButtonsRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(68)
        ))
        featureGroupCard.addView(secondActionRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(68)
        ))
        featureGroupCard.addView(firstFeatureRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(68)
        ))
        featureGroupCard.addView(secondFeatureRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(68)
        ))
        rootLayout.addView(featureGroupCard)
        parentOnlyViews.add(featureGroupCard)
        rootLayout.addView(childAppActivityStatusText)
        rootLayout.addView(childDeviceStatusText)
        parentOnlyViews.add(childAppActivityStatusText)
        parentOnlyViews.add(childDeviceStatusText)

        rootLayout.addView(cancelPairingButton)
        additionalControlsHeading = TextView(this).apply {
            text = "KONTROL TAMBAHAN"
            textSize = 11.5f
            setTextColor(Color.rgb(49, 82, 145))
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.085f
            setPadding(dp(4), dp(8), dp(4), dp(4))
            visibility = View.GONE
        }
        rootLayout.addView(additionalControlsHeading)
        rootLayout.addView(playMp3Button)
        rootLayout.addView(cameraStandbyButton)
        // All eight dashboard actions are grouped together as equal main features.

        val mapsPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(18))
            setBackgroundColor(Color.rgb(244, 249, 246))
            visibility = View.GONE
        }
        val mapsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(12))
        }
        val mapsTitle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        mapsTitle.addView(TextView(this@MainActivity).apply {
            text = "Maps"
            textSize = 23f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(24, 86, 64))
        })
        mapsTitle.addView(TextView(this@MainActivity).apply {
            text = "Lokasi perangkat anak"
            textSize = 12f
            setTextColor(Color.rgb(104, 117, 140))
        })
        mapsHeader.addView(mapsTitle)
        mapsPage.addView(mapsHeader)
        mapsPage.addView(childLocationMapView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        childLocationMapView.onMapPointSelected = { latitude, longitude ->
            childLocationMapView.setMapTapMode(false)
            showSafeZoneEditor(selectedLatitude = latitude, selectedLongitude = longitude)
        }
        val addSafeZoneButton = Button(this).apply {
            text = "＋ TAMBAH TITIK AMAN"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(32, 119, 84), Color.rgb(20, 91, 65))
            ).apply {
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(104, 166, 137))
            }
            elevation = dp(2).toFloat()
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { setMargins(0, dp(9), 0, dp(6)) }
            setOnClickListener { startSafeZoneMapSelection() }
        }
        mapsPage.addView(addSafeZoneButton)
        mapsPage.addView(TextView(this).apply {
            text = "Pilih lokasi langsung pada peta. Setiap titik dapat diberi nama dan radius 50–5.000 meter."
            textSize = 11.5f
            setTextColor(Color.rgb(77, 105, 91))
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.rgb(235, 245, 239))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.rgb(211, 230, 221))
            }
        })
        safeZonesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        mapsPage.addView(safeZonesContainer)
        rootLayout.addView(mapsPage)
        mapsPage.tag = "santethp_maps_page"
        updateButton.textSize = 12.5f
        updateButton.minHeight = dp(46)
        updateButton.background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.rgb(202, 218, 242))
        }
        updateButton.setTextColor(Color.rgb(45, 79, 143))
        updateButton.elevation = dp(1).toFloat()
        updateButton.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { setMargins(0, dp(8), 0, dp(4)) }
        rootLayout.addView(updateButton)
        rootLayout.addView(updateInfoText)

        showRoleSelection()
        // Keep the brand and selected-child status visible while dashboard content scrolls.
        // Move these existing views out of the scrolling content without recreating them,
        // preserving their listeners and parent-only visibility behavior.
        rootLayout.removeView(title)
        rootLayout.removeView(deviceSectionTitle)
        rootLayout.removeView(childHeaderRow)
        rootLayout.removeView(childQuickStatusText)

        val stickyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), dp(7), dp(11), dp(3))
        }
        // Keep the sticky header below the Android status bar on edge-to-edge devices.
        // Use the actual system inset so clock, Wi-Fi, signal and battery icons never
        // overlap the SantetHP brand header.
        ViewCompat.setOnApplyWindowInsetsListener(stickyHeader) { view, insets ->
            val statusBarTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.setPadding(dp(11), dp(7) + statusBarTop, dp(11), dp(3))
            insets
        }
        stickyHeader.tag = "santethp_sticky_header"
        stickyHeaderView = stickyHeader
        stickyHeader.clipChildren = true
        stickyHeader.clipToPadding = true
        stickyHeader.addView(title, title.layoutParams)
        stickyHeader.addView(deviceSectionTitle, deviceSectionTitle.layoutParams)
        stickyHeader.addView(childHeaderRow, childHeaderRow.layoutParams)
        childHeaderAnchorView = childHeaderRow
        stickyHeader.addView(childQuickStatusText, childQuickStatusText.layoutParams)

        // Keep the child selector dropdown beside its sticky-header trigger (always visible).
        // If left in the scrolling dashboard, it is off-screen when expanded
        // after the user has scrolled to the bottom.
        rootLayout.removeView(childrenContainer)
        stickyHeader.addView(childrenContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val scrollView = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            background = GradientDrawable().apply {
                setColor(Color.rgb(248, 253, 249))
                cornerRadii = floatArrayOf(dp(30).toFloat(), dp(30).toFloat(), dp(30).toFloat(), dp(30).toFloat(), 0f, 0f, 0f, 0f)
            }
            // Keep the rounded top edge visible by letting the ScrollView own the
            // panel background and clipping the transparent dashboard content to it.
            rootLayout.background = ColorDrawable(Color.TRANSPARENT)
            clipToOutline = true
            clipChildren = true
            elevation = 0f
            addView(rootLayout)
            setOnTouchListener(object : View.OnTouchListener {
                private var startY = 0f
                private var dragging = false
                override fun onTouch(view: View, event: android.view.MotionEvent): Boolean {
                    when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            startY = event.rawY
                            dragging = scrollY <= 0
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val distance = event.rawY - startY
                            if (dragging && scrollY <= 0 && distance > 0f) {
                                parent?.requestDisallowInterceptTouchEvent(true)
                                val pull = (distance * 0.48f).coerceAtMost(dp(112).toFloat())
                                // Pull only the dashboard content; the sticky header stays fixed.
                                rootLayout.translationY = pull
                            }
                        }
                        android.view.MotionEvent.ACTION_UP -> {
                            val distance = event.rawY - startY
                            if (dragging && scrollY <= 0 && distance > dp(72)) {
                                refreshParentDashboardFromGesture()
                            }
                            rootLayout.animate().translationY(0f).setDuration(230L).start()
                            dragging = false
                        }
                        android.view.MotionEvent.ACTION_CANCEL -> {
                            rootLayout.animate().translationY(0f).setDuration(180L).start()
                            dragging = false
                        }
                    }
                    return false
                }
            })
        }
        val screenLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(244, 249, 246), Color.rgb(250, 252, 250), Color.rgb(238, 246, 241))
            )
            addView(stickyHeader, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(scrollView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }
        setContentView(screenLayout)
        window.statusBarColor = Color.rgb(239, 252, 244)
        window.navigationBarColor = Color.rgb(248, 253, 249)
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        ViewCompat.requestApplyInsets(stickyHeader)
        applyHeaderCustomization()

        connectFirebase()
        rootLayout.postDelayed({ showPendingCrashReportPrompt() }, 1800L)
    }

    override fun onResume() {
        super.onResume()
        startChildPresenceRefresh()
        AppUpdateManager.resumePendingInstall(this)
        reauthorizeParentDriveBackupIfNeeded()
        // Retry registration whenever the child app returns to foreground.
        val childPrefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (childPrefs.getString("pair_role", null) == "child") {
            if (childPrefs.getBoolean("child_gallery_sharing_enabled", false) && !hasGalleryMediaAccess()) {
                childPrefs.edit()
                    .putBoolean("child_gallery_sharing_enabled", false)
                    .putBoolean("child_gallery_server_consent_confirmed", false)
                    .apply()
                updateGalleryConsentOnServer(false)
            } else if (
                childPrefs.getBoolean("child_gallery_sharing_enabled", false) &&
                hasGalleryMediaAccess() &&
                !childPrefs.getBoolean("child_gallery_server_consent_confirmed", false)
            ) {
                // Retry a consent write that may have been skipped or failed previously.
                updateGalleryConsentOnServer(true) { startChildGalleryP2pIfAllowed() }
            } else if (
                childPrefs.getBoolean("child_parent_media_receive_consent", false) &&
                !childPrefs.getBoolean("child_parent_media_server_confirmed", false)
            ) {
                updateParentMediaReceiveConsentOnServer(true)
                startChildGalleryP2pIfAllowed()
            } else {
                startChildGalleryP2pIfAllowed()
            }
            updateChildUsageAccessPanel()
            maybeRequestScheduleNotificationPermission()
            rootLayout.postDelayed({ maybeRequestOperatorPermission() }, 1200)
            updateCameraStandbyButton()
            updateChildAppBlockPanel()
            updateChildAppActivityPanel()
            updateChildNotificationPanel()
            updateChildGalleryPanel()
            // Verify the pairing on the server before restoring the connected child page.
            // This also recovers when a remote unlink was missed while the app was paused.
            val savedPairCode = childPrefs.getString("pair_code", null)
            if (!savedPairCode.isNullOrBlank()) {
                verifyChildPairingBeforeShowing(savedPairCode)
                startChildPairingVerification()
            }
            // Device battery/network reporting is independent of Usage Access.
            // Always re-enqueue the lightweight status worker when the child app resumes.
            ChildDeviceStatusWorker.schedule(this)
            publishChildDeviceStatusNow()
            refreshFcmToken()
            restoreCameraStandbyIfNeeded()
            ensureChildConversationServiceReady()
        }
    }

    override fun onPause() {
        stopChildPresenceRefresh()
        stopChildPairingVerification()
        if (currentRole == "parent" && isParentGalleryPageVisible()) {
            closeParentGalleryPage()
        }
        super.onPause()
    }

    private fun reauthorizeParentDriveBackupIfNeeded() {
        if (currentRole != "parent" || driveReauthInProgress) return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (!prefs.getBoolean("parent_drive_backup_service_active", false)) return
        val lastAuthorized = prefs.getLong("parent_drive_backup_authorized_at", 0L)
        val needsToken = prefs.getBoolean("parent_drive_backup_reauth_required", false) ||
            googleDriveAccessToken.isNullOrBlank() ||
            System.currentTimeMillis() - lastAuthorized >= 45L * 60L * 1000L
        if (!needsToken) return
        val code = prefs.getString("parent_drive_backup_pair_code", null) ?: return
        driveReauthInProgress = true
        val authorization = GoogleDriveAuthorization(this)
        googleDriveAuthorization = authorization
        authorization.authorize { token, error ->
            runOnUiThread {
                driveReauthInProgress = false
                if (token.isNullOrBlank()) {
                    statusText.text = "Backup Drive menunggu otorisasi ulang: ${error ?: "buka menu Backup Google Drive"}"
                    return@runOnUiThread
                }
                googleDriveAccessToken = token
                prefs.edit().putLong("parent_drive_backup_authorized_at", System.currentTimeMillis())
                    .putBoolean("parent_drive_backup_reauth_required", false).apply()
                val intent = Intent(this, ParentDriveBackupService::class.java).apply {
                    action = ParentDriveBackupService.ACTION_START
                    putExtra(ParentDriveBackupService.EXTRA_PAIR_CODE, code)
                    putExtra(ParentDriveBackupService.EXTRA_ACCESS_TOKEN, token)
                    putExtra(ParentDriveBackupService.EXTRA_CHILD_NAME, prefs.getString("parent_drive_backup_child_name", "HP Anak") ?: "HP Anak")
                    prefs.getString("parent_drive_backup_child_queue_json", null)?.let {
                        putExtra(ParentDriveBackupService.EXTRA_CHILD_QUEUE_JSON, it)
                    }
                }
                try {
                    ContextCompat.startForegroundService(this, intent)
                    statusText.text = "Izin Google Drive diperbarui • backup dilanjutkan"
                } catch (exception: Exception) {
                    statusText.text = "Izin Drive diperbarui, tetapi layanan belum dapat dilanjutkan: ${exception.localizedMessage ?: "coba lagi"}"
                }
            }
        }
    }

    private fun startChildGalleryP2pIfAllowed() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val galleryConsent = prefs.getBoolean("child_gallery_sharing_enabled", false) &&
            prefs.getBoolean("child_gallery_server_consent_confirmed", false)
        val backupConsent = prefs.getBoolean("child_drive_backup_consent", false)
        // Backup has its own explicit child consent. It may keep the transport
        // ready without enabling parent browsing of the child's gallery.
        val receiveConsent = prefs.getBoolean("child_parent_media_receive_consent", false) &&
            prefs.getBoolean("child_parent_media_server_confirmed", false)
        if (!galleryConsent && !backupConsent && !receiveConsent) return
        val code = prefs.getString("pair_code", null)
        if (code.isNullOrBlank()) return

        // The foreground service owns WebRTC and the media observer. It survives
        // Activity.onPause(), so switching apps or locking the screen won't close P2P.
        val serviceIntent = Intent(this, ChildGalleryP2pService::class.java)
            .setAction(ChildGalleryP2pService.ACTION_START)
        try {
            ContextCompat.startForegroundService(this, serviceIntent)
        } catch (error: Exception) {
            Toast.makeText(
                this,
                "Layanan galeri tidak dapat dimulai: ${error.localizedMessage ?: "periksa izin notifikasi dan pengaturan baterai"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun stopChildGalleryP2p() {
        stopService(Intent(this, ChildGalleryP2pService::class.java))
    }

    private fun updateChildUsageAccessPanel() {
        if (!this::childModePanel.isInitialized) return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val optedIn = prefs.getBoolean("child_usage_audit_enabled", false)
        val granted = AppUsageReporter.hasUsageAccess(this)
        childModePanel.text = when {
            !optedIn ->
                "🛡️  HP ANAK SIAP\n\nPerangkat berhasil terhubung\nRiwayat penggunaan aplikasi: BELUM DIAKTIFKAN\n\nKetuk untuk membaca penjelasan dan mengatur izin secara opsional."
            granted ->
                "🛡️  HP ANAK SIAP\n\nPerangkat berhasil terhubung\nRIWAYAT PENGGUNAAN: IZIN ANDROID AKTIF ✓\nSantetHP telah memverifikasi Akses penggunaan aplikasi dari Android."
            else ->
                "🛡️  HP ANAK SIAP\n\nPerangkat berhasil terhubung\nRIWAYAT PENGGUNAAN: IZIN ANDROID BELUM AKTIF\nKetuk di sini, pilih Buka pengaturan, lalu aktifkan sakelar SantetHP pada halaman Akses penggunaan aplikasi Android."
        }
        if (optedIn) ChildDeviceStatusWorker.schedule(this)
    }

    private fun maybeRequestScheduleNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33) return

        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (!prefs.getBoolean("child_schedule_config_enabled", false)) return
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        if (prefs.getBoolean("child_schedule_notification_prompted", false)) return

        SantetHpDialogBuilder()
            .setTitle("Aktifkan notifikasi jadwal")
            .setMessage(
                "Jadwal penggunaan HP dari orang tua sudah tersimpan. Izinkan notifikasi agar SantetHP dapat memberi pengingat saat waktu belajar atau istirahat dimulai dan berakhir. Pengingat ini hanya berjalan sesuai jadwal yang tersimpan di HP anak."
            )
            .setPositiveButton("Aktifkan") { _, _ ->
                prefs.edit()
                    .putBoolean("child_schedule_notification_prompted", true)
                    .apply()
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    SCHEDULE_NOTIFICATION_PERMISSION
                )
            }
            .setNegativeButton("Nanti") { _, _ ->
                prefs.edit()
                    .putBoolean("child_schedule_notification_prompted", true)
                    .apply()
            }
            .show()
    }

    private fun maybeRequestOperatorPermission() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        if (prefs.getBoolean("child_operator_permission_prompted", false)) return

        SantetHpDialogBuilder()
            .setTitle("Izin nama operator seluler")
            .setMessage(
                "SantetHP dapat menampilkan nama operator SIM pada HP orang tua, misalnya Telkomsel atau Indosat. Izin ini hanya digunakan untuk membaca nama operator jaringan. SantetHP tidak membaca nomor telepon, SMS, atau isi komunikasi. Izin ini opsional; pemantauan baterai dan jenis jaringan tetap berjalan jika ditolak."
            )
            .setNegativeButton("Nanti") { _, _ ->
                prefs.edit().putBoolean("child_operator_permission_prompted", true).apply()
            }
            .setPositiveButton("Izinkan") { _, _ ->
                prefs.edit().putBoolean("child_operator_permission_prompted", true).apply()
                requestPermissions(
                    arrayOf(Manifest.permission.READ_PHONE_STATE),
                    OPERATOR_PERMISSION
                )
            }
            .show()
    }

    private fun showRoleSelection() {
        roleIntroText.visibility = View.VISIBLE
        childModePanel.visibility = View.GONE
        childLocationPanel.visibility = View.GONE
        childAppBlockPanel.visibility = View.GONE
        childAppActivityPanel.visibility = View.GONE
        childNotificationPanel.visibility = View.GONE
        childGalleryPanel.visibility = View.GONE
        parentOnlyViews.forEach { it.visibility = View.GONE }
        additionalControlsHeading.visibility = View.GONE
        actionButtonsRow.visibility = View.GONE
        parentButton.visibility = View.VISIBLE
        childButton.visibility = View.VISIBLE
        familyMemberButton.visibility = View.VISIBLE
        selectedChildButton.visibility = View.GONE
        connectionStatusText.visibility = View.GONE
        updateInfoText.visibility = View.GONE
        pairingInstructionText.visibility = View.GONE
        codeText.visibility = View.GONE
        childAudioActivityText.visibility = View.GONE
        startButton.visibility = View.GONE
        stopButton.visibility = View.GONE
        sendMp3Button.visibility = View.GONE
        playMp3Button.visibility = View.GONE
        adminWhatsAppButton.visibility = View.GONE
        childrenContainer.visibility = View.GONE
        addChildButton.visibility = View.GONE
        cancelPairingButton.visibility = View.GONE
        cameraStandbyButton.visibility = View.GONE
        cameraLiveButton.visibility = View.GONE
        updateButton.visibility = View.GONE
    }

    private fun showPairingCodeScreen() {
        roleIntroText.visibility = View.GONE
        childModePanel.visibility = View.GONE
        childLocationPanel.visibility = View.GONE
        childAppActivityPanel.visibility = View.GONE
        childNotificationPanel.visibility = View.GONE
        childGalleryPanel.visibility = View.GONE
        parentOnlyViews.forEach { it.visibility = View.GONE }
        additionalControlsHeading.visibility = View.GONE
        actionButtonsRow.visibility = View.GONE
        parentButton.visibility = View.GONE
        childButton.visibility = View.GONE
        familyMemberButton.visibility = View.GONE
        selectedChildButton.visibility = View.GONE
        connectionStatusText.visibility = View.GONE
        updateInfoText.visibility = View.GONE
        pairingInstructionText.visibility = View.VISIBLE
        codeText.visibility = View.VISIBLE
        childAudioActivityText.visibility = View.GONE
        startButton.visibility = View.GONE
        stopButton.visibility = View.GONE
        sendMp3Button.visibility = View.GONE
        playMp3Button.visibility = View.GONE
        adminWhatsAppButton.visibility = View.GONE
        childrenContainer.visibility = View.GONE
        addChildButton.visibility = View.GONE
        cancelPairingButton.visibility = View.VISIBLE
        cameraStandbyButton.visibility = View.GONE
        cameraLiveButton.visibility = View.GONE
        updateButton.visibility = View.GONE
    }

    private data class SafeZone(
        val id: String,
        val name: String,
        val latitude: Double,
        val longitude: Double,
        val radiusM: Int
    )

    private fun readSafeZones(snapshot: DocumentSnapshot): MutableList<SafeZone> {
        val result = mutableListOf<SafeZone>()
        val raw = snapshot.get("safeZones") as? List<*>
        if (raw != null) {
            raw.forEachIndexed { index, value ->
                val item = value as? Map<*, *> ?: return@forEachIndexed
                val lat = (item["latitude"] as? Number)?.toDouble() ?: return@forEachIndexed
                val lon = (item["longitude"] as? Number)?.toDouble() ?: return@forEachIndexed
                val radius = (item["radiusM"] as? Number)?.toInt() ?: return@forEachIndexed
                if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || radius !in 50..5000) return@forEachIndexed
                result.add(
                    SafeZone(
                        (item["id"] as? String) ?: "zone-" + index,
                        (item["name"] as? String) ?: "Area aman " + (index + 1),
                        lat, lon, radius
                    )
                )
            }
        } else if (snapshot.getBoolean("geofenceEnabled") == true) {
            val lat = snapshot.getDouble("geofenceLatitude")
            val lon = snapshot.getDouble("geofenceLongitude")
            val radius = snapshot.getLong("geofenceRadiusM")?.toInt() ?: 0
            if (lat != null && lon != null && radius in 50..5000) {
                result.add(SafeZone("legacy-geofence", "Area aman lama", lat, lon, radius))
            }
        }
        return result
    }

    private fun safeZonesJson(snapshot: DocumentSnapshot): String {
        val array = JSONArray()
        readSafeZones(snapshot).forEach { zone ->
            array.put(
                JSONObject().put("id", zone.id).put("name", zone.name)
                    .put("latitude", zone.latitude).put("longitude", zone.longitude)
                    .put("radiusM", zone.radiusM)
            )
        }
        return array.toString()
    }

    private fun renderSafeZoneList(snapshot: DocumentSnapshot) {
        if (!this::safeZonesContainer.isInitialized) return
        safeZonesContainer.removeAllViews()
        val zones = readSafeZones(snapshot)
        safeZonesContainer.addView(TextView(this).apply {
            text = "📍  TITIK AMAN TERSIMPAN  " + zones.size + "/10"
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.035f
            setTextColor(Color.rgb(25, 91, 67))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.rgb(235, 246, 239))
                cornerRadius = dp(11).toFloat()
                setStroke(dp(1), Color.rgb(198, 222, 207))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(5), 0, dp(7)) }
        })
        if (zones.isEmpty()) {
            safeZonesContainer.addView(TextView(this).apply {
                text = "Belum ada titik aman. Tekan tombol tambah, lalu pilih lokasi pada peta."
                textSize = 12f
                setTextColor(Color.rgb(83, 108, 99))
                gravity = Gravity.CENTER_VERTICAL
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(248, 251, 249))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.rgb(216, 231, 221))
                }
            })
            renderSafeZoneHistory(snapshot)
            return
        }
        zones.forEach { zone ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.rgb(255, 255, 255), Color.rgb(241, 249, 244))
                ).apply {
                    cornerRadius = dp(15).toFloat()
                    setStroke(dp(1), Color.rgb(191, 219, 203))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(3), 0, dp(3)) }
            }
            card.addView(TextView(this).apply {
                text = zone.name + "  •  radius " + zone.radiusM + " m"
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.rgb(27, 65, 48))
            })
            card.addView(TextView(this).apply {
                text = String.format(java.util.Locale.US, "%.5f, %.5f", zone.latitude, zone.longitude)
                textSize = 10.5f
                setTextColor(Color.rgb(104, 117, 140))
                setPadding(0, dp(3), 0, dp(5))
            })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(this).apply {
                text = "Edit"
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.rgb(24, 96, 70))
                setTypeface(null, android.graphics.Typeface.BOLD)
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.rgb(233, 247, 238), Color.rgb(239, 247, 255))
                ).apply {
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.rgb(190, 220, 205))
                }
                stateListAnimator = null
                setOnClickListener {
                    childLocationMapView.focusLocation(zone.latitude, zone.longitude)
                    showSafeZoneEditor(zone)
                }
            }, LinearLayout.LayoutParams(0, dp(40), 1f))
            row.addView(Button(this).apply {
                text = "Hapus"
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.rgb(157, 48, 60))
                setTypeface(null, android.graphics.Typeface.BOLD)
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.rgb(255, 249, 249), Color.rgb(255, 237, 239))
                ).apply {
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.rgb(231, 190, 195))
                }
                stateListAnimator = null
                setOnClickListener {
                    SantetHpDialogBuilder()
                        .setTitle("Hapus titik aman?")
                        .setMessage("Area " + zone.name + " akan dihapus.")
                        .setNegativeButton("Batal", null)
                        .setPositiveButton("Hapus") { _, _ ->
                            val latest = selectedChildCode?.let { childSnapshots[it] } ?: return@setPositiveButton
                            saveSafeZones(readSafeZones(latest).filterNot { it.id == zone.id })
                        }.show()
                }
            }, LinearLayout.LayoutParams(0, dp(40), 1f))
            card.addView(row)
            safeZonesContainer.addView(card)
        }
        renderSafeZoneHistory(snapshot)
    }

    private fun renderSafeZoneHistory(snapshot: DocumentSnapshot) {
        val events = (snapshot.get("safeZoneEvents") as? List<*>)
            ?.filterIsInstance<Map<String, Any>>()
            ?.takeLast(30)?.reversed() ?: emptyList()
        safeZonesContainer.addView(TextView(this).apply {
            text = "🕘  RIWAYAT AKTIVITAS ZONA AMAN"
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.025f
            setTextColor(Color.rgb(45, 79, 112))
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(237, 245, 253), Color.rgb(244, 249, 255))
            ).apply {
                cornerRadius = dp(11).toFloat()
                setStroke(dp(1), Color.rgb(201, 219, 239))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, dp(6)) }
        })
        if (events.isEmpty()) {
            safeZonesContainer.addView(TextView(this).apply {
                text = "Belum ada aktivitas masuk atau keluar zona aman."
                textSize = 11.5f
                setTextColor(Color.rgb(91, 108, 124))
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(10), dp(11), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(249, 251, 253))
                    cornerRadius = dp(11).toFloat()
                    setStroke(dp(1), Color.rgb(222, 231, 239))
                }
            })
            return
        }
        val formatter = java.text.SimpleDateFormat("dd MMM, HH:mm", java.util.Locale("id", "ID"))
        events.take(10).forEach { event ->
            val entering = event["transition"] == "ENTER"
            val zoneName = event["zoneName"]?.toString() ?: "Zona aman"
            val timestamp = event["occurredAt"] as? Timestamp
            val dateText = timestamp?.toDate()?.let { formatter.format(it) } ?: "Waktu tidak tersedia"
            safeZonesContainer.addView(TextView(this).apply {
                val eventTitle = (if (entering) "● MASUK  " else "○ KELUAR  ") + zoneName
                val eventText = android.text.SpannableString(eventTitle + "\n" + dateText)
                eventText.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    0, eventTitle.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                eventText.setSpan(
                    android.text.style.RelativeSizeSpan(0.9f),
                    eventTitle.length + 1, eventText.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                eventText.setSpan(
                    android.text.style.ForegroundColorSpan(Color.rgb(111, 126, 143)),
                    eventTitle.length + 1, eventText.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                text = eventText
                textSize = 11.5f
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(if (entering) Color.rgb(27, 91, 62) else Color.rgb(151, 65, 68))
                setPadding(dp(11), dp(9), dp(11), dp(9))
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    if (entering)
                        intArrayOf(Color.rgb(241, 249, 244), Color.rgb(247, 251, 255))
                    else
                        intArrayOf(Color.rgb(255, 248, 248), Color.rgb(255, 243, 245))
                ).apply {
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), if (entering) Color.rgb(201, 225, 211) else Color.rgb(235, 205, 209))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(2), 0, dp(2)) }
            })
        }
    }

    private fun saveSafeZones(zones: List<SafeZone>) {
        val code = selectedChildCode ?: return
        if (zones.size > 10) {
            Toast.makeText(this, "Maksimal 10 titik aman.", Toast.LENGTH_LONG).show()
            return
        }
        val values = zones.map { zone ->
            mapOf(
                "id" to zone.id, "name" to zone.name,
                "latitude" to zone.latitude, "longitude" to zone.longitude,
                "radiusM" to zone.radiusM
            )
        }
        db.collection("pairings").document(code).update(
            mapOf(
                "safeZones" to values,
                "geofenceEnabled" to false,
                "geofenceUpdatedAt" to Timestamp(Date())
            )
        ).addOnSuccessListener {
            Toast.makeText(this, "Titik aman berhasil disimpan.", Toast.LENGTH_LONG).show()
        }.addOnFailureListener { error ->
            Toast.makeText(
                this,
                "Gagal menyimpan titik aman: " + (error.localizedMessage ?: "Periksa aturan Firestore."),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showSafeZoneEditor(
        existing: SafeZone? = null,
        selectedLatitude: Double? = null,
        selectedLongitude: Double? = null
    ) {
        val code = selectedChildCode ?: return
        val snapshot = childSnapshots[code]
        if (snapshot?.getBoolean("childLocationSharingEnabled") != true) {
            Toast.makeText(this, "Aktifkan berbagi lokasi di HP anak terlebih dahulu.", Toast.LENGTH_LONG).show()
            return
        }
        val lat = selectedLatitude ?: existing?.latitude ?: snapshot.getDouble("childLatitude")
        val lon = selectedLongitude ?: existing?.longitude ?: snapshot.getDouble("childLongitude")
        if (lat == null || lon == null) {
            Toast.makeText(this, "Lokasi belum tersedia. Pilih titik pada peta.", Toast.LENGTH_LONG).show()
            return
        }

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(4))
        }
        val nameInput = EditText(this).apply {
            hint = "Contoh: Rumah, Sekolah, Les"
            setSingleLine(true)
            setText(existing?.name ?: "")
        }
        val radiusInput = EditText(this).apply {
            hint = "Radius 50–5000 meter"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText((existing?.radiusM ?: 250).toString())
        }
        form.addView(TextView(this).apply { text = "Nama titik aman"; textSize = 12f })
        form.addView(nameInput)
        form.addView(TextView(this).apply {
            text = "Radius dalam meter"
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        })
        form.addView(radiusInput)
        form.addView(TextView(this).apply {
            text = String.format(java.util.Locale.US, "Koordinat: %.6f, %.6f", lat, lon)
            textSize = 10.5f
            setTextColor(Color.rgb(104, 117, 140))
            setPadding(0, dp(8), 0, 0)
        })

        val dialog = SantetHpDialogBuilder()
            .setTitle(if (existing == null) "Tambah titik aman" else "Edit titik aman")
            .setView(popupContentCard(form)).setNegativeButton("Batal", null)
            .setPositiveButton("Simpan", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim()
                val radius = radiusInput.text.toString().toIntOrNull()
                if (name.isBlank()) {
                    nameInput.error = "Isi nama lokasi"
                } else if (radius == null || radius !in 50..5000) {
                    radiusInput.error = "Masukkan 50 sampai 5000 meter"
                } else {
                    val latest = selectedChildCode?.let { childSnapshots[it] }
                    val zones = latest?.let { readSafeZones(it) }?.toMutableList() ?: mutableListOf()
                    if (existing == null && zones.size >= 10) {
                        Toast.makeText(this, "Maksimal 10 titik aman.", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    val zone = SafeZone(
                        existing?.id ?: java.util.UUID.randomUUID().toString(),
                        name, lat, lon, radius
                    )
                    val index = zones.indexOfFirst { it.id == zone.id }
                    if (index >= 0) zones[index] = zone else zones.add(zone)
                    dialog.dismiss()
                    saveSafeZones(zones)
                }
            }
        }
        dialog.show()
    }

    private fun startSafeZoneMapSelection() {
        val snapshot = selectedChildCode?.let { childSnapshots[it] }
        if (snapshot?.getBoolean("childLocationSharingEnabled") != true) {
            Toast.makeText(this, "Berbagi lokasi harus aktif di HP anak.", Toast.LENGTH_LONG).show()
            return
        }
        childLocationMapView.setMapTapMode(true)
        Toast.makeText(this, "Geser peta lalu ketuk lokasi untuk membuat titik aman.", Toast.LENGTH_LONG).show()
    }


    @Deprecated("Deprecated in Android API")
    override fun onBackPressed() {
        if (accountSettingsOverlay?.parent != null) {
            if (accountSettingsDetailCode != null) renderAccountSettingsHome()
            else closeParentAccountSettings()
            return
        }
        if (isParentGalleryPageVisible()) {
            if (parentGalleryPreviewContent != null) {
                parentGalleryPreviewContent?.let { parentGalleryPage?.removeView(it) }
                parentGalleryPreviewContent = null
                parentGalleryGridScroll?.visibility = View.VISIBLE
            } else {
                closeParentGalleryPage()
            }
            return
        }
        if (liveConversationPage?.parent != null) {
            closeLiveConversationPage()
            return
        }
        if (mapsPageOverlay?.parent != null) {
            restoreMapsPageToDashboard()
            showParentDashboard()
            return
        }

        // On the parent home screen, ask before leaving SantetHP.
        if (currentRole == "parent") {
            SantetHpDialogBuilder()
                .setTitle("Keluar dari SantetHP?")
                .setMessage("Apakah kamu yakin ingin keluar dari aplikasi?")
                .setNegativeButton("BATAL", null)
                .setPositiveButton("KELUAR") { _, _ ->
                    finish()
                }
                .show()
        } else {
            super.onBackPressed()
        }
    }

    private fun showMapsPage() {
        if (currentRole != "parent") return
        val page = rootLayout.findViewWithTag<View>("santethp_maps_page") ?: return
        dismissSantetDialogsForFullPage()
        if (page.parent is ViewGroup) {
            val originalParent = page.parent as ViewGroup
            mapsPageOriginalIndex = originalParent.indexOfChild(page)
            originalParent.removeView(page)
        }
        val host = findViewById<ViewGroup>(android.R.id.content)
        mapsPageOverlay = page
        page.visibility = View.VISIBLE
        page.elevation = dp(24).toFloat()
        host.addView(page, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
    }

    private fun restoreMapsPageToDashboard() {
        val page = mapsPageOverlay ?: return
        (page.parent as? ViewGroup)?.removeView(page)
        page.visibility = View.GONE
        val index = mapsPageOriginalIndex.coerceIn(0, rootLayout.childCount)
        rootLayout.addView(page, index)
        mapsPageOverlay = null
        mapsPageOriginalIndex = -1
    }

    private fun dismissSantetDialogsForFullPage() {
        activeSantetDialogs.toList().forEach { dialog ->
            try { if (dialog.isShowing) dialog.dismiss() } catch (_: Exception) { }
        }
        activeSantetDialogs.clear()
    }

    private fun requestParentNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33 || currentRole != "parent") return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (prefs.getBoolean("safe_zone_notification_prompted", false)) return
        SantetHpDialogBuilder()
            .setTitle("Aktifkan notifikasi zona aman")
            .setMessage("Izinkan SantetHP menampilkan pemberitahuan saat HP anak masuk atau keluar dari titik aman.")
            .setNegativeButton("Nanti") { _, _ ->
                prefs.edit().putBoolean("safe_zone_notification_prompted", true).apply()
            }
            .setPositiveButton("Izinkan") { _, _ ->
                prefs.edit().putBoolean("safe_zone_notification_prompted", true).apply()
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    SAFE_ZONE_NOTIFICATION_PERMISSION
                )
            }
            .show()
    }

    private fun returnParentToRoleSelection() {
        // No linked child devices remain: leave the parent dashboard and reset
        // only the pairing/role state, preserving unrelated app preferences.
        parentRosterListener?.remove()
        parentRosterListener = null
        childListeners.values.forEach { it.remove() }
        childListeners.clear()
        childNames.clear()
        childConnected.clear()
        childSnapshots.clear()
        renamePromptedCodes.clear()
        selectedChildCode = null
        pendingPairingCode = null
        invalidatePendingRoomConnection()
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .remove("pair_role")
            .remove("pair_code")
            .remove("selected_child_code")
            .putString("parent_children", "{}")
            .apply()
        currentRole = ""
        isMicrophoneActive = false
        activeRoomCode = null
        activityScope.launch {
            try {
                room?.localParticipant?.setMicrophoneEnabled(false)
                room?.disconnect()
                room?.release()
            } catch (_: Exception) { }
            room = null
            mp3TransferManager = null
        }
        showRoleSelection()
        statusText.text = "Tidak ada perangkat anak yang terhubung. Silakan pilih peran."
        Toast.makeText(this, "Semua perangkat anak telah dilepaskan.", Toast.LENGTH_LONG).show()
    }

    private fun showParentDashboard() {
        if (mapsPageOverlay?.parent != null) restoreMapsPageToDashboard()
        rootLayout.findViewWithTag<View>("santethp_brand_header")?.visibility = View.VISIBLE
        requestParentNotificationPermission()
        childLocationMapView.setMapTapMode(false)
        roleIntroText.visibility = View.GONE
        rootLayout.findViewWithTag<View>("santethp_maps_page")?.visibility = View.GONE
        childModePanel.visibility = View.GONE
        childLocationPanel.visibility = View.GONE
        childGalleryPanel.visibility = View.GONE
        childGallerySharingSetting.visibility = View.GONE
        childMediaReceiveSetting.visibility = View.GONE
        childDriveBackupSetting.visibility = View.GONE
        childAppActivityPanel.visibility = View.GONE
        parentOnlyViews.forEach { it.visibility = View.VISIBLE }
        additionalControlsHeading.visibility = View.GONE
        updateButton.visibility = View.VISIBLE
        actionButtonsRow.visibility = View.VISIBLE
        parentButton.visibility = View.GONE
        childButton.visibility = View.GONE
        familyMemberButton.visibility = View.GONE
        selectedChildButton.visibility = View.VISIBLE
        connectionStatusText.visibility = View.VISIBLE
        updateInfoText.visibility = View.VISIBLE
        statusText.visibility = View.VISIBLE
        pairingInstructionText.visibility = View.GONE
        codeText.visibility = View.GONE
        childAudioActivityText.visibility = View.VISIBLE
        startButton.visibility = if (isConversationActive) View.GONE else View.VISIBLE
        stopButton.visibility = if (isConversationActive) View.VISIBLE else View.GONE
        sendMp3Button.visibility = View.VISIBLE
        playMp3Button.visibility = View.GONE
        adminWhatsAppButton.visibility = View.VISIBLE
        childrenContainer.visibility = if (isChildrenPanelExpanded) View.VISIBLE else View.GONE
        addChildButton.visibility = View.VISIBLE
        cancelPairingButton.visibility = View.GONE
        cameraStandbyButton.visibility = View.GONE
        cameraLiveButton.visibility = View.VISIBLE
        renderChildrenList()
        updateSelectedChildButton()
        applyFamilyMemberPermissions()
    }

    /**
     * Only permissions for features explicitly enabled on this child device
     * are required. Optional features that were never enabled do not block
     * the simplified child screen.
     */
    private fun childPermissionIssues(): List<String> {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val issues = mutableListOf<String>()

        if (prefs.getBoolean("child_location_sharing_enabled", false)) {
            val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!fine && !coarse) issues.add("Izin lokasi")
        }

        if ((prefs.getBoolean("child_usage_audit_enabled", false) ||
             prefs.getBoolean("child_app_activity_consent", false)) &&
            !AppUsageReporter.hasUsageAccess(this)
        ) issues.add("Akses penggunaan aplikasi (Usage Access)")

        if (prefs.getBoolean("child_app_block_consent", false) &&
            !isAppBlockAccessibilityEnabled()
        ) issues.add("Aksesibilitas SantetHP")

        if (prefs.getBoolean("child_notification_monitoring_enabled", false) &&
            !notificationListenerAccessEnabled()
        ) issues.add("Akses pemantauan notifikasi")

        if (prefs.getBoolean("child_gallery_sharing_enabled", false) &&
            !hasGalleryMediaAccess()
        ) issues.add("Akses foto dan video untuk berbagi galeri")

        if (prefs.getBoolean("child_drive_backup_consent", false) &&
            !hasFullGalleryMediaAccessForBackup()
        ) issues.add("Akses penuh foto dan video untuk backup Drive")

        if (prefs.getBoolean("remote_camera_armed", false) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) issues.add("Izin kamera")

        return issues
    }

    private fun showChildConnectedScreen() {
        // A delayed audio/pairing callback must never reopen child mode after unlink.
        // The simplified screen is valid only while both in-memory and persisted role
        // state still identify this device as a paired child.
        val pairingPrefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (currentRole != "child" ||
            pairingPrefs.getString("pair_role", null) != "child" ||
            pairingPrefs.getString("pair_code", null).isNullOrBlank()
        ) {
            return
        }
        childModePanel.setOnClickListener {
            val usagePrefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            if (!usagePrefs.getBoolean("child_usage_audit_enabled", false) ||
                !AppUsageReporter.hasUsageAccess(this)
            ) {
                SantetHpDialogBuilder()
                    .setTitle("Riwayat penggunaan aplikasi")
                    .setMessage(
                        "SantetHP perlu izin khusus Android bernama Akses penggunaan aplikasi (Usage Access). Ketuk Buka pengaturan, cari SantetHP, lalu aktifkan sakelarnya. Setelah kembali ke SantetHP, status izin akan diperiksa langsung oleh Android. Yang dibagikan hanya nama aplikasi dan perkiraan durasi penggunaan 24 jam terakhir."
                    )
                    .setNegativeButton("Nanti", null)
                    .setPositiveButton("Buka pengaturan") { _, _ ->
                        usagePrefs.edit().putBoolean("child_usage_audit_enabled", true).apply()
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        } catch (_: Exception) {
                            Toast.makeText(this, "Pengaturan Usage Access tidak tersedia di perangkat ini", Toast.LENGTH_LONG).show()
                        }
                    }
                    .show()
            } else {
                ensureChildConversationServiceReady(forcePrompt = true)
            }
        }

        roleIntroText.visibility = View.GONE
        parentOnlyViews.forEach { it.visibility = View.GONE }
        updateChildUsageAccessPanel()
        updateChildGalleryPanel()
        updateChildLocationPanel()
        updateChildAppBlockPanel()
        updateChildAppActivityPanel()
        updateChildNotificationPanel()

        val issues = childPermissionIssues()
        val needsSetup = issues.isNotEmpty()
        // Always show the optional feature/settings cards after a successful child pairing.
        // A fresh install has all opt-in preferences set to false, which must not hide
        // the setup page and incorrectly make the device look fully configured.
        additionalControlsHeading.text = "IZIN & FITUR PERANGKAT ANAK"
        additionalControlsHeading.visibility = View.VISIBLE
        childModePanel.visibility = View.VISIBLE
        childLocationPanel.visibility = View.VISIBLE
        childAppBlockPanel.visibility = View.VISIBLE
        childAppActivityPanel.visibility = View.VISIBLE
        childNotificationPanel.visibility = View.VISIBLE
        childGalleryPanel.visibility = View.VISIBLE
        childGallerySharingSetting.visibility = View.VISIBLE
        childMediaReceiveSetting.visibility = View.VISIBLE
        childDriveBackupSetting.visibility = View.VISIBLE

        statusText.text = if (needsSetup) {
            "Periksa izin Android untuk fitur yang sudah disetujui: " + issues.joinToString(", ") + ". Kartu pengaturan tetap tersedia untuk mengaktifkan atau mengelola fitur lainnya."
        } else {
            "Pilih dan atur fitur yang ingin digunakan pada perangkat ini. Semua fitur opsional tetap nonaktif sampai disetujui dari HP anak."
        }
        statusText.visibility = View.VISIBLE
        updateButton.visibility = View.VISIBLE
        updateInfoText.visibility = View.VISIBLE
        updateButton.text = "PERIKSA PEMBARUAN APLIKASI"
        actionButtonsRow.visibility = View.GONE
        parentButton.visibility = View.GONE
        childButton.visibility = View.GONE
        familyMemberButton.visibility = View.GONE
        selectedChildButton.visibility = View.GONE
        codeText.visibility = View.GONE
        childAudioActivityText.visibility = View.GONE
        startButton.visibility = View.GONE
        stopButton.visibility = View.GONE
        sendMp3Button.visibility = View.GONE
        playMp3Button.visibility = View.GONE
        adminWhatsAppButton.visibility = View.GONE
        childrenContainer.visibility = View.GONE
        addChildButton.visibility = View.GONE
        cancelPairingButton.visibility = View.GONE
        cameraLiveButton.visibility = View.GONE
        updateCameraStandbyButton()
    }

    // Send one foreground status report after Firebase authentication is ready.
    // WorkManager may be enqueued during onResume before anonymous sign-in finishes.
    private fun publishChildDeviceStatusNow() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (prefs.getString("pair_role", null) != "child") return
        if (auth.currentUser == null) {
            android.util.Log.w("ChildDeviceStatus", "Foreground report deferred: Firebase auth is not ready")
            return
        }
        activityScope.launch {
            try {
                ChildDeviceStatusReporter.publish(applicationContext)
                android.util.Log.i("ChildDeviceStatus", "Foreground status report completed")
            } catch (error: Exception) {
                android.util.Log.e("ChildDeviceStatus", "Foreground status report failed", error)
            }
        }
    }

    private fun showPendingCrashReportPrompt() {
        val report = CrashDiagnostics.readReport(this) ?: return
        val reportUpdatedAt = CrashDiagnostics.reportLastModified(this)
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (reportUpdatedAt <= prefs.getLong("crash_diag_prompted_at", 0L)) return
        prefs.edit().putLong("crash_diag_prompted_at", reportUpdatedAt).apply()

        AlertDialog.Builder(this)
            .setTitle("Catatan error SantetHP tersedia")
            .setMessage(
                "SantetHP pernah berhenti secara tiba-tiba. Catatan teknis sudah disimpan di HP ini. " +
                    "Bagikan catatan tersebut agar penyebabnya bisa diperiksa."
            )
            .setPositiveButton("Bagikan catatan") { _, _ ->
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Catatan error SantetHP")
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                startActivity(Intent.createChooser(shareIntent, "Bagikan catatan error"))
            }
            .setNegativeButton("Nanti", null)
            .show()
    }

    private fun showParentAccountSettings() {
        if (currentRole != "parent") return
        if (accountSettingsOverlay?.parent == null) {
            // Keep the dashboard views untouched underneath this opaque full-screen page.
            // Hiding rootLayout children here would leave the home screen blank on close.
            val settingsPage = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(18))
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.rgb(239, 252, 244), Color.rgb(248, 255, 250), Color.WHITE)
                )
                minimumHeight = resources.displayMetrics.heightPixels
            }
            settingsPage.visibility = View.GONE
            accountSettingsOverlay = settingsPage
            rootLayout.addView(settingsPage, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        val page = accountSettingsOverlay ?: return
        if (page.parent === rootLayout) {
            rootLayout.removeView(page)
        }
        val host = findViewById<ViewGroup>(android.R.id.content)
        page.visibility = View.VISIBLE
        page.elevation = dp(30).toFloat()
        host.addView(page, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        accountSettingsDetailCode = null
        renderAccountSettingsHome()
    }

    private fun closeParentAccountSettings() {
        val page = accountSettingsOverlay ?: return
        (page.parent as? ViewGroup)?.removeView(page)
        page.visibility = View.GONE
        accountSettingsOverlay = null
        accountSettingsDetailCode = null
        rootLayout.invalidate()
    }

    private fun accountPageHeader(title: String, onBack: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(10))
            addView(TextView(this@MainActivity).apply {
                text = "‹"
                textSize = 34f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(20, 94, 58))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(15).toFloat()
                    setStroke(dp(1), Color.rgb(188, 222, 199))
                }
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) }
                setOnClickListener { onBack() }
            })
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 19f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.rgb(18, 83, 51))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
        }

    private fun accountCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(13), dp(14), dp(13))
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.WHITE, Color.rgb(244, 252, 247))
        ).apply {
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), Color.rgb(194, 225, 204))
        }
        elevation = dp(2).toFloat()
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, dp(12)) }
    }

    private fun accountSectionTitle(label: String) = TextView(this).apply {
        text = label
        textSize = 11f
        setTypeface(null, android.graphics.Typeface.BOLD)
        letterSpacing = 0.09f
        setTextColor(Color.rgb(38, 111, 71))
        setPadding(dp(3), dp(8), dp(3), dp(8))
    }

    private fun accountActionRow(
        title: String,
        subtitle: String,
        trailing: String = "›",
        destructive: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(11), dp(11), dp(9), dp(11))
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), if (destructive) Color.rgb(238, 202, 205) else Color.rgb(222, 237, 226))
        }
        isClickable = true
        isFocusable = true
        val column = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(if (destructive) Color.rgb(161, 54, 65) else Color.rgb(35, 73, 49))
            })
            addView(TextView(this@MainActivity).apply {
                text = subtitle
                textSize = 10.5f
                setTextColor(Color.rgb(112, 133, 119))
                setPadding(0, dp(3), 0, 0)
            })
        }
        addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(this@MainActivity).apply {
            text = trailing
            textSize = if (trailing == "›") 23f else 9f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(if (destructive) Color.rgb(177, 63, 73) else Color.rgb(30, 117, 72))
            gravity = Gravity.CENTER
        })
        setOnClickListener { onClick() }
    }

    private fun renderAccountSettingsHome() {
        val page = accountSettingsOverlay ?: return
        accountSettingsDetailCode = null
        page.removeAllViews()
        page.addView(accountPageHeader("Pengaturan Akun") { closeParentAccountSettings() })
        val scroll = ScrollView(this).apply { clipToPadding = false }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val profile = accountCard()
        val profileRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val profileImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(231, 246, 237))
                setStroke(dp(2), Color.rgb(161, 211, 178))
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(82), dp(82)).apply { rightMargin = dp(13) }
        }
        loadParentProfilePhoto(profileImage)
        profileRow.addView(profileImage)
        val user = auth.currentUser
        val googleLinked = user?.providerData?.any { it.providerId == "google.com" } == true
        val identity = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        identity.addView(TextView(this).apply {
            text = user?.displayName?.takeIf { it.isNotBlank() } ?: "Akun SantetHP"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(23, 80, 49))
            maxLines = 2
        })
        identity.addView(TextView(this).apply {
            text = user?.email ?: "Email Google belum terhubung"
            textSize = 11f
            setTextColor(Color.rgb(103, 126, 111))
            setPadding(0, dp(4), 0, dp(4))
            maxLines = 2
        })
        identity.addView(TextView(this).apply {
            text = if (googleLinked) "AKUN GOOGLE TERHUBUNG" else "AKUN BELUM TERHUBUNG KE GOOGLE"
            textSize = 8.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(if (googleLinked) Color.rgb(24, 132, 76) else Color.rgb(153, 112, 46))
        })
        profileRow.addView(identity, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        profile.addView(profileRow)
        profile.addView(accountActionRow(
            "Ganti Foto Profil", "Pilih foto dari galeri HP ini", "UBAH"
        ) { chooseParentAccountAvatar() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        body.addView(profile)

        body.addView(accountSectionTitle("PERSONALISASI HEADER"))
        val headerCustomization = accountCard()
        headerCustomization.addView(accountActionRow("Ubah Tulisan Header", "Ganti nama yang tampil di bagian atas aplikasi", "UBAH") { promptHeaderTitle() })
        headerCustomization.addView(accountActionRow("Foto Latar Header", "Pilih foto galeri untuk seluruh area header", "PILIH") { chooseHeaderBackground() })
        headerCustomization.addView(accountActionRow("Warna Latar Header", "Pilih warna polos atau gradien", "WARNA") { showHeaderColorPicker() })
        headerCustomization.addView(accountActionRow("Warna Tulisan", "Atur warna teks identitas header", "WARNA") { showHeaderTextColorPicker() })
        headerCustomization.addView(accountActionRow("Kotak Nama Perangkat", "Tampilkan atau hilangkan kotak nama perangkat", "UBAH") { toggleHeaderBox("header_hide_device_box") })
        headerCustomization.addView(accountActionRow("Kotak Status Wi-Fi", "Tampilkan atau hilangkan kotak status Wi-Fi", "UBAH") { toggleHeaderBox("header_hide_wifi_box") })
        headerCustomization.addView(accountActionRow("Warna Kotak", "Atur warna kotak nama perangkat dan status", "WARNA") { showHeaderBoxColorPicker() })
        headerCustomization.addView(accountActionRow("Kembalikan ke Default", "Hapus penyesuaian header di HP ini", "RESET", destructive = true) { resetHeaderCustomization() })
        body.addView(headerCustomization)

        body.addView(accountSectionTitle("ANGGOTA KELUARGA"))
        val family = accountCard()
        if (isFamilyOwner()) {
            family.addView(accountActionRow(
                "Undang dengan Kode",
                "Buat kode undangan satu kali yang berlaku 24 jam",
                "BUAT"
            ) { createFamilyCodeInvitation() })
            family.addView(accountActionRow(
                "Undang dengan Email",
                "Tentukan email Google yang akan otomatis bergabung",
                "UNDANG"
            ) { promptFamilyEmailInvitation() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            })
            val membersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            family.addView(TextView(this).apply {
                text = "ANGGOTA TERDAFTAR"
                textSize = 10f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.rgb(55, 112, 75))
                setPadding(dp(3), dp(12), dp(3), dp(6))
            })
            family.addView(membersBox)
            val ownerUid = auth.currentUser?.uid
            if (ownerUid != null) {
                db.collection("familyMembers").whereEqualTo("familyId", ownerUid).get()
                    .addOnSuccessListener { members ->
                        membersBox.removeAllViews()
                        if (members.isEmpty) {
                            membersBox.addView(TextView(this).apply {
                                text = "Belum ada anggota keluarga."
                                textSize = 11f
                                setTextColor(Color.rgb(110, 130, 116))
                                setPadding(dp(3), dp(6), dp(3), dp(6))
                            })
                        } else {
                            members.documents.forEach { member ->
                                val memberUid = member.id
                                val email = member.getString("email") ?: "Email tidak tersedia"
                                val name = member.getString("displayName") ?: email
                                val memberCard = accountCard()
                                memberCard.addView(TextView(this).apply {
                                    text = name
                                    textSize = 13f
                                    setTypeface(null, android.graphics.Typeface.BOLD)
                                    setTextColor(Color.rgb(32, 78, 48))
                                })
                                memberCard.addView(TextView(this).apply {
                                    text = email
                                    textSize = 10.5f
                                    setTextColor(Color.rgb(108, 128, 114))
                                    setPadding(0, dp(3), 0, dp(8))
                                })
                                memberCard.addView(accountActionRow(
                                    "Atur Hak Akses",
                                    "Pilih fitur yang boleh digunakan anggota",
                                    "ATUR"
                                ) { showFamilyMemberPermissions(memberUid, email) })
                                memberCard.addView(accountActionRow(
                                    "Hapus Anggota",
                                    "Cabut akses tanpa melepas perangkat anak",
                                    "HAPUS",
                                    destructive = true
                                ) { removeFamilyMember(memberUid, email) }.apply {
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply { topMargin = dp(7) }
                                })
                                membersBox.addView(memberCard)
                            }
                        }
                    }
                    .addOnFailureListener { error ->
                        membersBox.addView(TextView(this).apply {
                            text = "Daftar anggota belum dapat dimuat: ${error.localizedMessage ?: "koneksi"}"
                            textSize = 11f
                            setTextColor(Color.rgb(150, 75, 75))
                        })
                    }
            }
        } else {
            val ownerUid = familyOwnerUid
            family.addView(TextView(this).apply {
                text = "Anda bergabung sebagai Anggota. Perangkat anak tetap berada di bawah kepemilikan Pemilik."
                textSize = 11.5f
                setTextColor(Color.rgb(88, 117, 98))
                setPadding(dp(3), dp(4), dp(3), dp(9))
            })
            if (ownerUid != null) {
                db.collection("families").document(ownerUid).get().addOnSuccessListener { owner ->
                    val ownerEmail = owner.getString("ownerEmail") ?: "Pemilik keluarga"
                    family.addView(TextView(this).apply {
                        text = "Pemilik: $ownerEmail"
                        textSize = 11f
                        setTextColor(Color.rgb(76, 105, 85))
                    })
                }
            }
            family.addView(accountActionRow(
                "Keluar dari Keluarga",
                "Cabut akses Anda; perangkat anak tetap tersimpan pada Pemilik",
                "KELUAR",
                destructive = true
            ) { leaveFamily() })
        }
        body.addView(family)
        body.addView(accountActionRow(
            "Keluar dari Akun",
            "Sign out tanpa menghapus keanggotaan atau perangkat anak",
            "KELUAR",
            destructive = true
        ) { confirmFamilySignOut() })

        body.addView(accountSectionTitle("PERANGKAT ANAK"))
        val devices = accountCard()
        if (childNames.isEmpty()) {
            devices.addView(TextView(this).apply {
                text = "Belum ada perangkat anak yang terhubung."
                textSize = 12f
                setTextColor(Color.rgb(105, 128, 112))
                setPadding(dp(4), dp(8), dp(4), dp(8))
            })
        } else {
            childNames.forEach { (code, name) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(15).toFloat()
                        setStroke(dp(1), Color.rgb(222, 237, 226))
                    }
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                row.addView(createMenuIconView(getChildAvatarResource(code)).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply { rightMargin = dp(10) }
                })
                val detail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                detail.addView(TextView(this).apply {
                    text = name
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(Color.rgb(34, 75, 49))
                })
                val presence = childPresence(code)
                detail.addView(TextView(this).apply {
                    text = presence.first
                    textSize = 10f
                    setTextColor(if (presence.second) Color.rgb(26, 133, 80) else Color.rgb(118, 130, 121))
                    setPadding(0, dp(3), 0, 0)
                })
                row.addView(detail, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(TextView(this).apply {
                    text = "KELOLA  ›"
                    textSize = 9f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(Color.rgb(31, 116, 70))
                })
                row.setOnClickListener { renderAccountChildDeviceDetail(code) }
                devices.addView(row)
            }
        }
        body.addView(devices)
        body.addView(TextView(this).apply {
            text = "SantetHP • lim45ekawan"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(130, 151, 137))
            setPadding(0, dp(7), 0, dp(10))
        })
    }

    private fun renderAccountChildDeviceDetail(code: String) {
        val page = accountSettingsOverlay ?: return
        val name = childNames[code] ?: "Perangkat Anak"
        accountSettingsDetailCode = code
        page.removeAllViews()
        page.addView(accountPageHeader("Detail Perangkat") { renderAccountSettingsHome() })
        val scroll = ScrollView(this).apply { clipToPadding = false }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val profile = accountCard()
        profile.addView(ImageView(this).apply {
            setImageResource(getChildAvatarResource(code))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(100), dp(100)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            }
        })
        profile.addView(TextView(this).apply {
            text = name
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(22, 83, 51))
            gravity = Gravity.CENTER
        })
        profile.addView(TextView(this).apply {
            text = childPresence(code).first + "\n" + childLastSeen(code)
            textSize = 10.5f
            setTextColor(Color.rgb(108, 129, 115))
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        })
        body.addView(profile)

        body.addView(accountSectionTitle("PENGELOLAAN PERANGKAT"))
        val actions = accountCard()
        if (isFamilyOwner()) {
            actions.addView(accountActionRow("Ganti Nama", "Ubah nama tampilan perangkat anak", "UBAH") {
                promptRenameChild(code)
            })
        }
        actions.addView(accountActionRow("Ganti Avatar", "Pilih salah satu dari enam avatar", "PILIH") {
            showChildAvatarPicker(code)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        actions.addView(accountActionRow(
            "Kunci Perangkat",
            "Belum tersedia • nantinya hanya pemilik akun utama yang dapat mengakses perangkat ini",
            "SEGERA"
        ) { showFeaturePlaceholder(
            "Kunci Perangkat",
            "Fitur kunci perangkat belum aktif. Nantinya perangkat yang dikunci hanya dapat dilihat dan diakses oleh pemilik akun utama. Anggota keluarga yang diundang tidak dapat melihat perangkat tersebut."
        ) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        body.addView(actions)

        if (isFamilyOwner()) {
            body.addView(accountSectionTitle("TINDAKAN PERANGKAT"))
            val danger = accountCard()
            danger.addView(accountActionRow(
                "Lepas Perangkat",
                "Putuskan hubungan perangkat anak dari akun yang terhubung",
                "LEPAS",
                destructive = true
            ) { promptRemoveChild(code) })
            body.addView(danger)
        } else {
            body.addView(TextView(this).apply {
                text = "Perangkat ini berada dalam keluarga Pemilik. Anggota tidak dapat mengganti nama atau melepaskan perangkat."
                textSize = 11f
                setTextColor(Color.rgb(95, 119, 103))
                setPadding(dp(10), dp(8), dp(10), dp(8))
            })
        }
    }

    private fun showFeaturePlaceholder(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("Mengerti", null).show()
    }

    private fun getChildAvatarResource(code: String): Int {
        val ids = intArrayOf(
            R.drawable.account_avatar1, R.drawable.account_avatar2,
            R.drawable.account_avatar3, R.drawable.account_avatar4,
            R.drawable.account_avatar5, R.drawable.account_avatar6
        )
        val raw = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getString("parent_child_avatars", null)
        val index = try { JSONObject(raw ?: "{}").optInt(code, 0) } catch (_: Exception) { 0 }
        return ids[index.coerceIn(0, ids.lastIndex)]
    }

    private fun saveChildAvatar(code: String, index: Int) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val json = try { JSONObject(prefs.getString("parent_child_avatars", null) ?: "{}") }
            catch (_: Exception) { JSONObject() }
        json.put(code, index.coerceIn(0, 5))
        prefs.edit().putString("parent_child_avatars", json.toString()).apply()
        lastRenderedChildrenSignature = null
        renderChildrenList()
        updateSelectedChildButton()
        renderAccountChildDeviceDetail(code)
    }

    private fun showChildAvatarPicker(code: String) {
        var pickerDialog: AlertDialog? = null
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(4))
        }
        val ids = intArrayOf(
            R.drawable.account_avatar1, R.drawable.account_avatar2,
            R.drawable.account_avatar3, R.drawable.account_avatar4,
            R.drawable.account_avatar5, R.drawable.account_avatar6
        )
        for (r in 0 until 2) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            for (c in 0 until 3) {
                val index = r * 3 + c
                row.addView(ImageView(this).apply {
                    setImageResource(ids[index])
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(5), dp(5), dp(5), dp(5))
                    background = GradientDrawable().apply {
                        setColor(if (getChildAvatarResource(code) == ids[index]) Color.rgb(221, 244, 229) else Color.WHITE)
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), Color.rgb(193, 222, 202))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(78), dp(78)).apply {
                        setMargins(dp(5), dp(5), dp(5), dp(5))
                    }
                    contentDescription = "Avatar " + (index + 1)
                    setOnClickListener {
                        saveChildAvatar(code, index)
                        pickerDialog?.dismiss()
                    }
                })
            }
            grid.addView(row)
        }
        pickerDialog = AlertDialog.Builder(this).setTitle("Pilih Avatar Anak").setView(grid)
            .setNegativeButton("Tutup", null).show()
    }


    private fun promptHeaderTitle() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val input = EditText(this).apply {
            setText(prefs.getString("header_custom_title", "lim45ekawan"))
            hint = "Nama header"
            isSingleLine = true
        }
        AlertDialog.Builder(this).setTitle("Ubah tulisan header").setView(input)
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan") { _, _ ->
                val value = input.text.toString().trim().take(32)
                if (value.isNotEmpty()) {
                    prefs.edit().putString("header_custom_title", value).apply()
                    applyHeaderCustomization()
                }
            }.show()
    }

    private fun chooseHeaderBackground() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, HEADER_BACKGROUND_PICKER)
    }

    private fun showHeaderColorPicker() {
        val names = arrayOf("Pale Mint", "Putih", "Emerald", "Biru lembut", "Lavender", "Hitam elegan")
        val colors = intArrayOf(Color.rgb(232,247,237), Color.WHITE, Color.rgb(19,91,57), Color.rgb(225,239,250), Color.rgb(241,235,250), Color.rgb(35,42,39))
        AlertDialog.Builder(this).setTitle("Warna latar header").setItems(names) { _, i ->
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit().putInt("header_custom_color", colors[i]).remove("header_custom_photo_uri").apply()
            applyHeaderCustomization()
        }.setNegativeButton("Batal", null).show()
    }

    private fun showHeaderTextColorPicker() {
        val names = arrayOf("Hijau gelap", "Putih", "Hitam", "Emerald", "Biru")
        val colors = intArrayOf(Color.rgb(13,91,53), Color.WHITE, Color.BLACK, Color.rgb(22,145,75), Color.rgb(36,75,135))
        AlertDialog.Builder(this).setTitle("Warna tulisan header").setItems(names) { _, i ->
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit().putInt("header_custom_text_color", colors[i]).apply()
            applyHeaderCustomization()
        }.setNegativeButton("Batal", null).show()
    }

    private fun showHeaderBoxColorPicker() {
        val names = arrayOf("Putih", "Pale Mint", "Emerald", "Biru lembut")
        val colors = intArrayOf(Color.WHITE, Color.rgb(218,242,225), Color.rgb(22,104,66), Color.rgb(225,239,250))
        AlertDialog.Builder(this).setTitle("Warna kotak header").setItems(names) { _, i ->
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit().putInt("header_custom_box_color", colors[i]).apply()
            applyHeaderCustomization()
        }.setNegativeButton("Batal", null).show()
    }

    private fun toggleHeaderBox(key: String) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val hidden = !prefs.getBoolean(key, false)
        prefs.edit().putBoolean(key, hidden).apply()
        applyHeaderCustomization()
        Toast.makeText(this, if (hidden) "Kotak disembunyikan" else "Kotak ditampilkan", Toast.LENGTH_SHORT).show()
    }

    private fun resetHeaderCustomization() {
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .remove("header_custom_title").remove("header_custom_color").remove("header_custom_text_color")
            .remove("header_custom_box_color").remove("header_custom_photo_uri")
            .remove("header_hide_device_box").remove("header_hide_wifi_box").apply()
        applyHeaderCustomization()
        Toast.makeText(this, "Header dikembalikan ke tampilan awal", Toast.LENGTH_SHORT).show()
    }

    private fun applyHeaderCustomization() {
        if (!::rootLayout.isInitialized || !::childQuickStatusText.isInitialized) return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val host = findViewById<ViewGroup>(android.R.id.content) ?: return
        val sticky = host.findViewWithTag<LinearLayout>("santethp_sticky_header") ?: return
        val brand = sticky.findViewWithTag<TextView>("santethp_brand_title")
        brand?.text = prefs.getString("header_custom_title", "lim45ekawan")
        val textColor = prefs.getInt("header_custom_text_color", Color.rgb(13, 91, 53))
        brand?.setTextColor(textColor)
        brand?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        val color = prefs.getInt("header_custom_color", Color.rgb(239, 252, 244))

        // Always establish a size-independent background first. A BitmapDrawable
        // decoded at its original photo size can contribute its intrinsic height
        // during measurement and push the dashboard down.
        sticky.minimumHeight = 0
        sticky.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(color, Color.rgb(248, 255, 250))
        )

        var photoApplied = false
        val savedPhoto = prefs.getString("header_custom_photo_uri", null)
        if (!savedPhoto.isNullOrBlank()) {
            try {
                val bitmap = contentResolver.openInputStream(Uri.parse(savedPhoto))?.use {
                    BitmapFactory.decodeStream(it)
                }
                if (bitmap != null) {
                    photoApplied = true
                    sticky.post {
                        val targetWidth = sticky.width.coerceAtLeast(1)
                        val targetHeight = sticky.height.coerceAtLeast(1)
                        val headerBitmap = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
                        sticky.background = BitmapDrawable(resources, headerBitmap).apply {
                            gravity = Gravity.FILL
                        }
                        sticky.invalidate()
                    }
                }
            } catch (_: Exception) { }
        }

        sticky.clipChildren = true
        sticky.clipToPadding = true
        sticky.findViewWithTag<View>("santethp_brand_header")?.background = null
        sticky.findViewWithTag<View>("santethp_brand_header")?.elevation = 0f
        val boxColor = prefs.getInt("header_custom_box_color", Color.WHITE)
        val deviceBox = sticky.findViewWithTag<View>("santethp_child_identity_box")
        deviceBox?.background = if (prefs.getBoolean("header_hide_device_box", false)) null else GradientDrawable().apply {
            setColor(boxColor); cornerRadius = dp(13).toFloat(); setStroke(dp(1), Color.argb(105, 90, 145, 108))
        }
        val wifiBox = sticky.findViewWithTag<View>("santethp_child_quick_status_box")
        wifiBox?.background = if (prefs.getBoolean("header_hide_wifi_box", false)) null else GradientDrawable().apply {
            setColor(boxColor); cornerRadius = dp(13).toFloat(); setStroke(dp(1), Color.argb(105, 90, 145, 108))
        }
        childQuickStatusText.setTextColor(if (photoApplied) Color.WHITE else textColor)
        window.statusBarColor = color
        if (Build.VERSION.SDK_INT >= 23) {
            val flags = window.decorView.systemUiVisibility
            window.decorView.systemUiVisibility = if (Color.luminance(color) > 0.55f) {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            } else {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            }
        }
        window.navigationBarColor = Color.rgb(248, 253, 249)
    }

    private fun refreshParentDashboardFromGesture() {
        if (currentRole != "parent" || accountSettingsOverlay?.parent != null) return
        statusText.text = "MEMPERBARUI DATA PERANGKAT…"
        lastRenderedChildrenSignature = null
        updateSelectedChildButton()
        val codes = childNames.keys.toList()
        if (codes.isEmpty()) {
            renderChildrenList()
            statusText.text = "Dashboard sudah diperbarui"
            return
        }
        var remaining = codes.size
        var hadFailure = false
        codes.forEach { code ->
            db.collection("pairings").document(code).get()
                .addOnSuccessListener { snapshot ->
                    if (snapshot.exists()) {
                        childSnapshots[code] = snapshot
                        if (selectedChildCode == code) {
                            latestPairingSnapshot = snapshot
                            renderChildAudioActivity(snapshot)
                            renderChildDeviceStatus(snapshot)
                        }
                    }
                    remaining--
                    if (remaining == 0) {
                        lastRenderedChildrenSignature = null
                        renderChildrenList()
                        updateSelectedChildButton()
                        statusText.text = if (hadFailure) {
                            "Sebagian data diperbarui • sinkronisasi otomatis tetap aktif"
                        } else {
                            "Dashboard berhasil diperbarui"
                        }
                    }
                }
                .addOnFailureListener {
                    hadFailure = true
                    remaining--
                    if (remaining == 0) {
                        lastRenderedChildrenSignature = null
                        renderChildrenList()
                        updateSelectedChildButton()
                        statusText.text = "Sebagian data belum dapat diperbarui"
                    }
                }
        }
    }

    private fun chooseParentAccountAvatar() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, PARENT_ACCOUNT_AVATAR_PICKER)
    }

    private fun loadParentProfilePhoto(image: ImageView) {
        val saved = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getString("parent_account_avatar_uri", null)
        if (!saved.isNullOrBlank()) {
            try { image.setImageURI(Uri.parse(saved)); return } catch (_: Exception) { }
        }
        val url = auth.currentUser?.photoUrl?.toString()
        if (url.isNullOrBlank()) {
            image.setImageResource(R.drawable.account_avatar6)
            return
        }
        image.setImageResource(R.drawable.account_avatar6)
        image.tag = url
        Thread {
            try {
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                val bitmap = connection.inputStream.use { BitmapFactory.decodeStream(it) }
                connection.disconnect()
                if (bitmap != null) runOnUiThread {
                    if (image.tag == url && accountSettingsOverlay != null) image.setImageBitmap(bitmap)
                }
            } catch (_: Exception) { }
        }.start()
    }

    private fun enterChildMode() {
        val current = auth.currentUser
        if (current?.isAnonymous == true) {
            showCodeDialog()
            return
        }
        statusText.text = "Menyiapkan identitas perangkat anak..."
        auth.signOut()
        auth.signInAnonymously().addOnCompleteListener(this) { task ->
            if (task.isSuccessful) showCodeDialog()
            else {
                statusText.text = "Gagal menyiapkan mode anak"
                Toast.makeText(this, task.exception?.localizedMessage ?: "Coba lagi", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun promptFamilyMemberEmailLogin() {
        pendingFamilyMemberLogin = true
        val emailInput = EditText(this).apply {
            hint = "Email undangan"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            isSingleLine = true
        }
        val passwordInput = EditText(this).apply {
            hint = "Kata sandi"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
            addView(emailInput, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(passwordInput, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
            addView(TextView(this@MainActivity).apply {
                text = "Gunakan email yang diundang Pemilik. Akun baru dapat dibuat di sini tanpa tautan verifikasi atau OTP."
                textSize = 10.5f
                setTextColor(Color.rgb(93, 117, 101))
                setPadding(0, dp(8), 0, 0)
            })
        }
        val dialog = SantetHpDialogBuilder()
            .setTitle("Login Anggota Keluarga")
            .setView(popupContentCard(content))
            .setNegativeButton("Google", null)
            .setNeutralButton("Daftar", null)
            .setPositiveButton("Masuk", null)
            .show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val email = emailInput.text.toString().trim().lowercase()
            val password = passwordInput.text.toString()
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
                emailInput.error = "Email tidak valid"
                return@setOnClickListener
            }
            if (password.length < 6) {
                passwordInput.error = "Kata sandi minimal 6 karakter"
                return@setOnClickListener
            }
            auth.signInWithEmailAndPassword(email, password)
                .addOnSuccessListener {
                    dialog.dismiss()
                    onParentIdentityAuthenticated()
                }
                .addOnFailureListener { error ->
                    val authCode = (error as? com.google.firebase.auth.FirebaseAuthException)?.errorCode
                    val message = if (authCode == "ERROR_OPERATION_NOT_ALLOWED") {
                        "Login Email/Kata Sandi belum diaktifkan pada Firebase Authentication. Gunakan tombol Google atau aktifkan provider Email/Password."
                    } else error.localizedMessage ?: "Login gagal"
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val email = emailInput.text.toString().trim().lowercase()
            val password = passwordInput.text.toString()
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
                emailInput.error = "Email tidak valid"
                return@setOnClickListener
            }
            if (password.length < 6) {
                passwordInput.error = "Kata sandi minimal 6 karakter"
                return@setOnClickListener
            }
            auth.createUserWithEmailAndPassword(email, password)
                .addOnSuccessListener {
                    dialog.dismiss()
                    onParentIdentityAuthenticated()
                }
                .addOnFailureListener { error ->
                    val authCode = (error as? com.google.firebase.auth.FirebaseAuthException)?.errorCode
                    val message = when (authCode) {
                        "ERROR_OPERATION_NOT_ALLOWED" ->
                            "Provider Email/Password belum diaktifkan pada Firebase Authentication."
                        "ERROR_EMAIL_ALREADY_IN_USE" ->
                            "Email sudah terdaftar. Tekan Masuk atau gunakan tombol Google."
                        else -> error.localizedMessage ?: "Pendaftaran gagal"
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            dialog.dismiss()
            pendingFamilyMemberLogin = true
            startParentGoogleSignIn()
        }
    }

    private fun startParentGoogleSignIn() {
        val webClientIdResource = resources.getIdentifier("default_web_client_id", "string", packageName)
        if (webClientIdResource == 0) {
            Toast.makeText(this, "Konfigurasi Google belum tersedia", Toast.LENGTH_LONG).show()
            return
        }
        val options = com.google.android.gms.auth.api.signin.GoogleSignInOptions.Builder(
            com.google.android.gms.auth.api.signin.GoogleSignInOptions.DEFAULT_SIGN_IN
        ).requestEmail().requestIdToken(getString(webClientIdResource)).build()
        val client = com.google.android.gms.auth.api.signin.GoogleSignIn.getClient(this, options)
        client.signOut().addOnCompleteListener(this) {
            startActivityForResult(client.signInIntent, GOOGLE_PARENT_LOGIN)
        }
    }

    private fun finishParentGoogleSignIn(data: Intent?) {
        try {
            val account = com.google.android.gms.auth.api.signin.GoogleSignIn
                .getSignedInAccountFromIntent(data)
                .getResult(com.google.android.gms.common.api.ApiException::class.java)
            val token = account.idToken
            if (token.isNullOrBlank()) {
                Toast.makeText(this, "Token Google tidak tersedia", Toast.LENGTH_LONG).show()
                return
            }
            val credential = com.google.firebase.auth.GoogleAuthProvider.getCredential(token, null)
            val anonymousUser = auth.currentUser?.takeIf { it.isAnonymous }
            val signInAction: () -> Unit = {
                auth.signInWithCredential(credential).addOnCompleteListener(this) { signIn ->
                    if (signIn.isSuccessful) onParentIdentityAuthenticated()
                    else {
                        pendingFamilyMemberLogin = false
                        Toast.makeText(this, signIn.exception?.localizedMessage ?: "Login Google gagal", Toast.LENGTH_LONG).show()
                    }
                }
            }
            if (anonymousUser != null) {
                anonymousUser.linkWithCredential(credential).addOnCompleteListener(this) { linked ->
                    if (linked.isSuccessful) onParentIdentityAuthenticated()
                    else if (linked.exception is com.google.firebase.auth.FirebaseAuthUserCollisionException) {
                        SantetHpDialogBuilder()
                            .setTitle("Akun Google sudah terdaftar")
                            .setMessage("Login akan membuka perangkat yang tersimpan pada akun Google ini. Perangkat yang masih terikat pada akun anonim lama yang belum ditautkan mungkin tidak ikut dipulihkan.")
                            .setNegativeButton("Batal", null)
                            .setPositiveButton("Login akun ini") { _, _ -> signInAction() }
                            .show()
                    } else {
                        Toast.makeText(this, linked.exception?.localizedMessage ?: "Gagal menghubungkan akun Google", Toast.LENGTH_LONG).show()
                    }
                }
            } else signInAction()
        } catch (error: com.google.android.gms.common.api.ApiException) {
            if (error.statusCode != 12501) {
                Toast.makeText(this, "Login Google gagal: ${error.localizedMessage ?: "coba lagi"}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun familyHash(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun onParentIdentityAuthenticated() {
        val user = auth.currentUser ?: return
        if (user.isAnonymous || user.email.isNullOrBlank()) {
            pendingFamilyMemberLogin = false
            Toast.makeText(this, "Akun Google tidak memiliki alamat email.", Toast.LENGTH_LONG).show()
            auth.signOut()
            showRoleSelection()
            return
        }
        val joinByCode = pendingFamilyCodeJoin
        pendingFamilyMemberLogin = false
        pendingFamilyCodeJoin = false
        val uid = user.uid
        db.collection("families").document(uid).get()
            .addOnSuccessListener { ownerFamily ->
                if (ownerFamily.exists()) {
                    activateParentAccount()
                    return@addOnSuccessListener
                }
                db.collection("familyMembers").document(uid).get()
                    .addOnSuccessListener { membership ->
                        if (membership.exists() && membership.getString("status") == "active") {
                            activateFamilyMember(membership)
                            return@addOnSuccessListener
                        }
                        val email = user.email!!.trim().lowercase()
                        if (joinByCode) {
                            promptFamilyInviteCode(email)
                            return@addOnSuccessListener
                        }
                        db.collection("familyInvitations")
                            .whereEqualTo("invitedEmail", email)
                            .whereEqualTo("type", "email")
                            .whereEqualTo("status", "pending")
                            .limit(1)
                            .get()
                            .addOnSuccessListener { invitations ->
                                val invitation = invitations.documents.firstOrNull()
                                if (invitation != null) {
                                    redeemFamilyInvitation(invitation.reference, email)
                                } else {
                                    activateParentAccount()
                                }
                            }
                            .addOnFailureListener { error ->
                                // Never turn a failed invitation lookup into Owner access.
                                // That would silently place an invited account in the wrong family.
                                Toast.makeText(
                                    this,
                                    "Tidak dapat memeriksa undangan. Periksa koneksi atau aturan akses Firebase, lalu coba lagi.",
                                    Toast.LENGTH_LONG
                                ).show()
                                showRoleSelection()
                            }
                    }
                    .addOnFailureListener { error ->
                        Toast.makeText(this, "Gagal memeriksa keanggotaan: ${error.localizedMessage ?: "koneksi"}", Toast.LENGTH_LONG).show()
                        showRoleSelection()
                    }
            }
            .addOnFailureListener { error ->
                Toast.makeText(this, "Gagal memeriksa akun keluarga: ${error.localizedMessage ?: "koneksi"}", Toast.LENGTH_LONG).show()
                showRoleSelection()
            }
    }

    private fun activateFamilyMember(membership: DocumentSnapshot) {
        val user = auth.currentUser ?: return
        familySignOutInProgress = false
        val ownerUid = membership.getString("familyId")
        if (ownerUid.isNullOrBlank() || membership.getString("status") != "active") {
            Toast.makeText(this, "Keanggotaan keluarga sudah tidak aktif.", Toast.LENGTH_LONG).show()
            auth.signOut()
            showRoleSelection()
            return
        }
        currentRole = "parent"
        familyRole = "member"
        familyOwnerUid = ownerUid
        familyPermissions.clear()
        familyPermissions.putAll(mapOf(
            "monitor" to true, "audio" to false, "camera" to false,
            "location" to false, "gallery" to false, "appControl" to false
        ))
        val savedPermissions = membership.get("permissions") as? Map<*, *>
        savedPermissions?.forEach { (key, value) ->
            if (key is String && value is Boolean) familyPermissions[key] = value
        }
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("pair_role", "parent")
            .putString("family_role", "member")
            .putString("family_owner_uid", ownerUid)
            .remove("pair_code")
            .apply()
        familyMembershipListener?.remove()
        familyMembershipListener = db.collection("familyMembers").document(user.uid)
            .addSnapshotListener { latest, error ->
                if (error != null || familySignOutInProgress) return@addSnapshotListener
                if (latest == null || !latest.exists() ||
                    latest.getString("status") != "active" ||
                    latest.getString("familyId") != ownerUid
                ) {
                    Toast.makeText(this, "Akses keluarga telah dicabut oleh Pemilik.", Toast.LENGTH_LONG).show()
                    performFamilySignOut()
                    return@addSnapshotListener
                }
                familyPermissions.clear()
                familyPermissions.putAll(mapOf(
                    "monitor" to true, "audio" to false, "camera" to false,
                    "location" to false, "gallery" to false, "appControl" to false
                ))
                val latestPermissions = latest.get("permissions") as? Map<*, *>
                latestPermissions?.forEach { (key, value) ->
                    if (key is String && value is Boolean) familyPermissions[key] = value
                }
                if (currentRole == "parent") applyFamilyMemberPermissions()
            }
        restoreParentChildrenFromFirebase()
    }

    private fun promptFamilyInviteCode(email: String) {
        val input = EditText(this).apply {
            hint = "Kode undangan keluarga"
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(9))
        }
        SantetHpDialogBuilder()
            .setTitle("Masukkan Kode Undangan")
            .setMessage("Masukkan kode undangan yang diberikan Pemilik. Kode berlaku 24 jam dan hanya dapat digunakan satu kali.")
            .setView(popupContentCard(input))
            .setNegativeButton("Batal") { _, _ ->
                auth.signOut()
                showRoleSelection()
            }
            .setPositiveButton("Gabung", null)
            .show()
            .also { dialog ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val code = input.text.toString().trim().uppercase()
                    if (code.length != 9 || code.any { it !in characters }) {
                        input.error = "Kode undangan tidak valid"
                        return@setOnClickListener
                    }
                    val ref = db.collection("familyInvitations").document(familyHash(code))
                    ref.get().addOnSuccessListener { invitation ->
                        if (!invitation.exists() || invitation.getString("type") != "code") {
                            input.error = "Kode undangan tidak ditemukan"
                            return@addOnSuccessListener
                        }
                        dialog.dismiss()
                        redeemFamilyInvitation(ref, email)
                    }.addOnFailureListener { error ->
                        Toast.makeText(this, error.localizedMessage ?: "Gagal memeriksa kode", Toast.LENGTH_LONG).show()
                    }
                }
            }
    }

    private fun redeemFamilyInvitation(invitationRef: com.google.firebase.firestore.DocumentReference, email: String) {
        val user = auth.currentUser ?: return
        val memberRef = db.collection("familyMembers").document(user.uid)
        statusText.text = "Memeriksa undangan keluarga..."
        db.runTransaction { transaction ->
            val invitation = transaction.get(invitationRef)
            val existingMember = transaction.get(memberRef)
            val familyId = invitation.getString("familyId")
            val type = invitation.getString("type")
            val invitedEmail = invitation.getString("invitedEmail").orEmpty()
            val expiry = invitation.getTimestamp("expiresAt")
            if (!invitation.exists() || invitation.getString("status") != "pending" ||
                familyId.isNullOrBlank() || expiry == null || expiry.toDate().time <= System.currentTimeMillis() ||
                (type == "email" && invitedEmail != email) ||
                (existingMember.exists() && existingMember.getString("status") == "active")
            ) {
                return@runTransaction false
            }
            transaction.update(invitationRef, mapOf(
                "status" to "accepted",
                "usedBy" to user.uid,
                "usedAt" to Timestamp.now()
            ))
            transaction.set(memberRef, mapOf(
                "familyId" to familyId,
                "uid" to user.uid,
                "email" to email,
                "displayName" to (user.displayName ?: email),
                "role" to "member",
                "status" to "active",
                "invitationId" to invitationRef.id,
                "permissions" to mapOf(
                    "monitor" to true, "audio" to false, "camera" to false,
                    "location" to false, "gallery" to false, "appControl" to false
                ),
                "joinedAt" to Timestamp.now()
            ))
            true
        }.addOnSuccessListener { joined ->
            if (joined) {
                val fresh = memberRef.get()
                fresh.addOnSuccessListener { membership -> activateFamilyMember(membership) }
            } else {
                Toast.makeText(this, "Undangan sudah digunakan, kedaluwarsa, atau tidak cocok dengan akun ini.", Toast.LENGTH_LONG).show()
                auth.signOut()
                showRoleSelection()
            }
        }.addOnFailureListener { error ->
            Toast.makeText(this, "Gagal bergabung: ${error.localizedMessage ?: "aturan akses Firebase"}", Toast.LENGTH_LONG).show()
            auth.signOut()
            showRoleSelection()
        }
    }

    private fun ensureOwnerFamily(uid: String, onReady: () -> Unit) {
        val familyRef = db.collection("families").document(uid)
        val user = auth.currentUser
        familyRef.set(mapOf(
            "ownerUid" to uid,
            "ownerEmail" to (user?.email ?: ""),
            "updatedAt" to Timestamp.now()
        ), com.google.firebase.firestore.SetOptions.merge())
            .addOnSuccessListener {
                db.collection("parentPairingCodes").whereEqualTo("parentUid", uid).limit(1).get()
                    .addOnSuccessListener { codes ->
                        val existing = codes.documents.firstOrNull()
                        if (existing != null) {
                            familyRef.set(mapOf("parentCode" to existing.id), com.google.firebase.firestore.SetOptions.merge())
                                .addOnCompleteListener { onReady() }
                        } else {
                            createOwnerParentCodeSilently(uid, familyRef, onReady)
                        }
                    }
                    .addOnFailureListener { onReady() }
            }
            .addOnFailureListener { error ->
                Toast.makeText(this, "Gagal menyiapkan keluarga: ${error.localizedMessage ?: "Firestore"}", Toast.LENGTH_LONG).show()
                onReady()
            }
    }

    private fun createOwnerParentCodeSilently(
        uid: String,
        familyRef: com.google.firebase.firestore.DocumentReference,
        onReady: () -> Unit,
        attempt: Int = 0
    ) {
        if (attempt >= 8) { onReady(); return }
        val code = generatePermanentParentCode()
        val ref = db.collection("parentPairingCodes").document(code)
        db.runTransaction { transaction ->
            if (transaction.get(ref).exists()) false else {
                transaction.set(ref, mapOf("parentUid" to uid, "createdAt" to Timestamp.now()))
                true
            }
        }.addOnSuccessListener { created ->
            if (created) {
                familyRef.set(mapOf("parentCode" to code), com.google.firebase.firestore.SetOptions.merge())
                    .addOnCompleteListener { onReady() }
            } else createOwnerParentCodeSilently(uid, familyRef, onReady, attempt + 1)
        }.addOnFailureListener { onReady() }
    }

    private fun createFamilyCodeInvitation() {
        if (!isFamilyOwner()) return
        val ownerUid = auth.currentUser?.uid ?: return
        val code = buildString {
            val random = SecureRandom()
            repeat(9) { append(characters[random.nextInt(characters.length)]) }
        }
        val now = System.currentTimeMillis()
        val invitationRef = db.collection("familyInvitations").document(familyHash(code))
        invitationRef.set(mapOf(
            "familyId" to ownerUid,
            "ownerUid" to ownerUid,
            "type" to "code",
            "invitedEmail" to "",
            "status" to "pending",
            "createdAt" to Timestamp.now(),
            "expiresAt" to Timestamp(Date(now + 24L * 60L * 60L * 1000L))
        )).addOnSuccessListener {
            SantetHpDialogBuilder()
                .setTitle("Kode Undangan Keluarga")
                .setMessage("Kode: $code\n\nBerlaku 24 jam dan hanya dapat digunakan satu kali. Berikan kode ini kepada anggota yang akan bergabung.")
                .setPositiveButton("Selesai", null)
                .show()
            renderAccountSettingsHome()
        }.addOnFailureListener { error ->
            Toast.makeText(this, "Gagal membuat undangan: ${error.localizedMessage ?: "Firestore"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun createFamilyEmailInvitation(rawEmail: String) {
        if (!isFamilyOwner()) return
        val ownerUid = auth.currentUser?.uid ?: return
        val email = rawEmail.trim().lowercase()
        if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
            Toast.makeText(this, "Alamat email tidak valid.", Toast.LENGTH_LONG).show()
            return
        }
        val invitationRef = db.collection("familyInvitations").document(java.util.UUID.randomUUID().toString())
        invitationRef.set(mapOf(
            "familyId" to ownerUid,
            "ownerUid" to ownerUid,
            "type" to "email",
            "invitedEmail" to email,
            "status" to "pending",
            "createdAt" to Timestamp.now(),
            "expiresAt" to Timestamp(Date(System.currentTimeMillis() + 24L * 60L * 60L * 1000L))
        )).addOnSuccessListener {
            SantetHpDialogBuilder()
                .setTitle("Undangan Email Dibuat")
                .setMessage("Undangan untuk $email sudah aktif selama 24 jam. Penerima cukup login dengan akun Google yang menggunakan email tersebut. Tidak ada tautan verifikasi atau OTP.")
                .setPositiveButton("Selesai", null)
                .show()
            renderAccountSettingsHome()
        }.addOnFailureListener { error ->
            Toast.makeText(this, "Gagal membuat undangan email: ${error.localizedMessage ?: "Firestore"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun promptFamilyEmailInvitation() {
        val input = EditText(this).apply {
            hint = "nama@email.com"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            isSingleLine = true
        }
        SantetHpDialogBuilder()
            .setTitle("Undang dengan Email")
            .setView(popupContentCard(input))
            .setNegativeButton("Batal", null)
            .setPositiveButton("Buat Undangan", null)
            .show()
            .also { dialog ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val email = input.text.toString().trim()
                    if (!android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()) {
                        input.error = "Email tidak valid"
                    } else {
                        dialog.dismiss()
                        createFamilyEmailInvitation(email)
                    }
                }
            }
    }

    private fun showFamilyMemberPermissions(memberUid: String, memberEmail: String) {
        if (!isFamilyOwner()) return
        val labels = arrayOf("Audio Live dan MP3", "Kamera Live", "Lokasi dan Maps", "Galeri", "Kontrol aplikasi")
        val keys = arrayOf("audio", "camera", "location", "gallery", "appControl")
        db.collection("familyMembers").document(memberUid).get().addOnSuccessListener { member ->
            val saved = member.get("permissions") as? Map<*, *>
            val selected = BooleanArray(keys.size) { index -> saved?.get(keys[index]) as? Boolean ?: false }
            SantetHpDialogBuilder()
                .setTitle("Hak Akses Anggota")
                .setMultiChoiceItems(labels, selected) { _, which, checked -> selected[which] = checked }
                .setNegativeButton("Batal", null)
                .setPositiveButton("Simpan") { _, _ ->
                    val permissions = mutableMapOf<String, Boolean>("monitor" to true)
                    keys.indices.forEach { permissions[keys[it]] = selected[it] }
                    db.collection("familyMembers").document(memberUid)
                        .update("permissions", permissions, "permissionsUpdatedAt", Timestamp.now())
                        .addOnSuccessListener {
                            Toast.makeText(this, "Hak akses $memberEmail diperbarui.", Toast.LENGTH_LONG).show()
                        }
                        .addOnFailureListener { error ->
                            Toast.makeText(this, error.localizedMessage ?: "Gagal menyimpan hak akses", Toast.LENGTH_LONG).show()
                        }
                }
                .show()
        }
    }

    private fun removeFamilyMember(memberUid: String, memberEmail: String) {
        if (!isFamilyOwner()) return
        SantetHpDialogBuilder()
            .setTitle("Hapus Anggota Keluarga?")
            .setMessage("Akses $memberEmail akan dicabut. Perangkat anak yang pernah ditambahkan anggota ini tetap berada dalam keluarga Pemilik dan tidak akan dilepas.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Hapus Anggota") { _, _ ->
                db.collection("familyMembers").document(memberUid).delete()
                    .addOnSuccessListener { renderAccountSettingsHome() }
                    .addOnFailureListener { error ->
                        Toast.makeText(this, error.localizedMessage ?: "Gagal menghapus anggota", Toast.LENGTH_LONG).show()
                    }
            }
            .show()
    }

    private fun leaveFamily() {
        if (!isFamilyMember()) return
        val uid = auth.currentUser?.uid ?: return
        SantetHpDialogBuilder()
            .setTitle("Keluar dari Keluarga?")
            .setMessage("Akses pemantauan akan dicabut. Perangkat anak yang pernah Anda tambahkan tetap terhubung ke keluarga Pemilik.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Keluar") { _, _ ->
                db.collection("familyMembers").document(uid).delete()
                    .addOnSuccessListener { performFamilySignOut() }
                    .addOnFailureListener { error ->
                        Toast.makeText(this, error.localizedMessage ?: "Gagal keluar dari keluarga", Toast.LENGTH_LONG).show()
                    }
            }
            .show()
    }

    private fun confirmFamilySignOut() {
        SantetHpDialogBuilder()
            .setTitle("Keluar dari Akun?")
            .setMessage("Anda akan keluar dari akun ini. Keanggotaan keluarga dan semua perangkat anak tetap tersimpan.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Keluar") { _, _ -> performFamilySignOut() }
            .show()
    }

    private fun performFamilySignOut() {
        if (familySignOutInProgress) return
        familySignOutInProgress = true
        closeParentAccountSettings()
        familyMembershipListener?.remove()
        familyMembershipListener = null
        parentRosterListener?.remove()
        parentRosterListener = null
        childListeners.values.forEach { it.remove() }
        childListeners.clear()
        invalidatePendingRoomConnection()
        activityScope.launch {
            try {
                room?.localParticipant?.setMicrophoneEnabled(false)
                room?.disconnect()
                room?.release()
            } catch (_: Exception) { }
            room = null
            mp3TransferManager = null
        }
        auth.signOut()
        familyRole = ""
        familyOwnerUid = null
        familyPermissions.clear()
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .remove("pair_role")
            .remove("pair_code")
            .remove("family_role")
            .remove("family_owner_uid")
            .remove("selected_child_code")
            .putString("parent_children", "{}")
            .apply()
        childNames.clear()
        childConnected.clear()
        childSnapshots.clear()
        selectedChildCode = null
        currentRole = ""
        showRoleSelection()
        statusText.text = "Anda sudah keluar dari akun."
    }

    private fun applyFamilyMemberPermissions() {
        if (!isFamilyMember()) return
        val audioAllowed = familyPermissions["audio"].orFalse()
        val cameraAllowed = familyPermissions["camera"].orFalse()
        val monitorAllowed = familyPermissions["monitor"].orFalse()
        startButton.visibility = if (audioAllowed && !isConversationActive) View.VISIBLE else View.GONE
        stopButton.visibility = if (audioAllowed && isConversationActive) View.VISIBLE else View.GONE
        sendMp3Button.visibility = if (audioAllowed) View.VISIBLE else View.GONE
        cameraLiveButton.visibility = if (cameraAllowed) View.VISIBLE else View.GONE
        cameraStandbyButton.visibility = View.GONE
        parentAppBlockPanel.visibility = if (familyPermissions["appControl"].orFalse()) View.VISIBLE else View.GONE
        childDeviceStatusText.visibility = if (monitorAllowed) View.VISIBLE else View.GONE
        childAppActivityStatusText.visibility = if (monitorAllowed) View.VISIBLE else View.GONE
        childAudioActivityText.visibility = if (monitorAllowed) View.VISIBLE else View.GONE
        selectedChildButton.visibility = if (monitorAllowed) View.VISIBLE else View.GONE
        childrenContainer.visibility = if (monitorAllowed && isChildrenPanelExpanded) View.VISIBLE else View.GONE
        rootLayout.findViewWithTag<View>("family_gallery_action")?.visibility =
            if (familyPermissions["gallery"].orFalse()) View.VISIBLE else View.GONE
        rootLayout.findViewWithTag<View>("family_location_action")?.visibility =
            if (familyPermissions["location"].orFalse()) View.VISIBLE else View.GONE
        rootLayout.findViewWithTag<View>("family_notification_action")?.visibility =
            if (monitorAllowed) View.VISIBLE else View.GONE
        liveKitTestButton.visibility = View.GONE
    }

    private fun Boolean?.orFalse(): Boolean = this == true

    private fun activateParentAccount() {
        val user = auth.currentUser ?: return
        familySignOutInProgress = false
        familyMembershipListener?.remove()
        familyMembershipListener = null
        if (user.isAnonymous) {
            Toast.makeText(this, "Login Google belum selesai", Toast.LENGTH_LONG).show()
            return
        }
        currentRole = "parent"
        familyRole = "owner"
        familyOwnerUid = user.uid
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("pair_role", "parent")
            .putString("family_role", "owner")
            .putString("family_owner_uid", user.uid)
            .remove("pair_code")
            .apply()
        ensureOwnerFamily(user.uid) { restoreParentChildrenFromFirebase() }
    }

    private fun restoreParentChildrenFromFirebase() {
        val uid = familyOwnerUid ?: auth.currentUser?.uid ?: return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val localNames = linkedMapOf<String, String>()
        try {
            val saved = prefs.getString("parent_children", null)
            if (!saved.isNullOrBlank()) {
                val json = JSONObject(saved)
                json.keys().forEach { code -> localNames[code] = json.optString(code, "Anak") }
            }
        } catch (_: Exception) { }
        statusText.text = "Memulihkan perangkat anak..."
        db.collection("pairings").whereEqualTo("parentUid", uid).get()
            .addOnSuccessListener { snapshots ->
                childNames.clear()
                val paired = snapshots.documents.filter { !it.getString("childUid").isNullOrBlank() }
                    .sortedBy { it.getTimestamp("createdAt")?.toDate()?.time ?: 0L }
                paired.forEachIndexed { index, document ->
                    childNames[document.id] = localNames[document.id] ?: "Anak ${index + 1}"
                    childConnected[document.id] = false
                }
                persistChildren()
                val prior = prefs.getString("selected_child_code", null)
                selectedChildCode = prior?.takeIf { it in childNames.keys } ?: childNames.keys.firstOrNull()
                prefs.edit().putString("selected_child_code", selectedChildCode).apply()
                loadSavedChildren()
                showParentDashboard()
                codeText.text = selectedChildCode.orEmpty()
                statusText.text = if (childNames.isEmpty()) {
                    "Belum ada HP anak terhubung. Tekan TAMBAH ANAK untuk menampilkan kode Parent."
                } else "Menampilkan ${childNames.size} perangkat anak"
                listenForParentDevices(uid)
            }
            .addOnFailureListener { error ->
                showParentDashboard()
                statusText.text = "Gagal memulihkan perangkat anak. Periksa koneksi dan aturan Firebase."
                Toast.makeText(this, error.localizedMessage ?: "Pemulihan gagal", Toast.LENGTH_LONG).show()
            }
    }

    private fun startParentGoogleLink() {
        if (currentRole != "parent") {
            Toast.makeText(this, "Login Google hanya tersedia di mode orang tua", Toast.LENGTH_SHORT).show()
            return
        }
        val webClientIdResource = resources.getIdentifier("default_web_client_id", "string", packageName)
        if (webClientIdResource == 0) {
            SantetHpDialogBuilder()
                .setTitle("Konfigurasi Google belum tersedia")
                .setMessage("Login Google belum dapat digunakan. Firebase Console perlu mengaktifkan provider Google dan konfigurasi OAuth terlebih dahulu.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val clientId = getString(webClientIdResource)
        val options = com.google.android.gms.auth.api.signin.GoogleSignInOptions.Builder(
            com.google.android.gms.auth.api.signin.GoogleSignInOptions.DEFAULT_SIGN_IN
        ).requestEmail().requestIdToken(clientId).build()
        val client = com.google.android.gms.auth.api.signin.GoogleSignIn.getClient(this, options)
        // Clear the cached Google chooser selection so the user can choose another account.
        client.signOut().addOnCompleteListener(this) {
            startActivityForResult(client.signInIntent, GOOGLE_PARENT_SIGN_IN)
        }
    }

    private fun finishParentGoogleLink(data: Intent?) {
        if (currentRole != "parent") return
        val task = com.google.android.gms.auth.api.signin.GoogleSignIn.getSignedInAccountFromIntent(data)
        try {
            val account = task.getResult(com.google.android.gms.common.api.ApiException::class.java)
            val idToken = account.idToken
            if (idToken.isNullOrBlank()) {
                Toast.makeText(this, "Token Google tidak tersedia. Periksa konfigurasi OAuth.", Toast.LENGTH_LONG).show()
                return
            }
            val credential = com.google.firebase.auth.GoogleAuthProvider.getCredential(idToken, null)
            val user = auth.currentUser
            if (user == null) {
                Toast.makeText(this, "Firebase belum siap. Coba lagi setelah koneksi pulih.", Toast.LENGTH_LONG).show()
                return
            }
            if (user.isAnonymous) {
                user.linkWithCredential(credential).addOnCompleteListener(this) { linkTask ->
                    if (linkTask.isSuccessful) {
                        Toast.makeText(this, "Akun Google berhasil dihubungkan. UID Firebase tetap dipertahankan.", Toast.LENGTH_LONG).show()
                        showParentAccountSettings()
                    } else {
                        val error = linkTask.exception
                        Toast.makeText(this, error?.localizedMessage ?: "Gagal menghubungkan akun Google. Akun yang sudah digunakan tidak akan digabung otomatis.", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                Toast.makeText(this, "Akun Firebase sudah terhubung. Tidak ada perubahan identitas.", Toast.LENGTH_LONG).show()
            }
        } catch (e: com.google.android.gms.common.api.ApiException) {
            if (e.statusCode != com.google.android.gms.common.api.CommonStatusCodes.CANCELED) {
                Toast.makeText(this, "Login Google gagal: ${e.localizedMessage ?: "coba lagi"}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun connectFirebase() {
        if (auth.currentUser != null) {
            refreshFcmToken()
            statusText.text = "Firebase terhubung!"
            restoreSavedPairing()
            publishChildDeviceStatusNow()
            return
        }

        statusText.text = "Menghubungkan ke Firebase..."

        auth.signInAnonymously()
            .addOnCompleteListener(this) { task ->

                if (task.isSuccessful) {
                    refreshFcmToken()
                    statusText.text = "Firebase terhubung!"
                    restoreSavedPairing()
                    // Retry telemetry now that anonymous Firebase authentication is ready.
                    publishChildDeviceStatusNow()

                    Toast.makeText(
                        this,
                        "Identitas perangkat berhasil dibuat",
                        Toast.LENGTH_SHORT
                    ).show()

                } else {
                    statusText.text = "Gagal terhubung ke Firebase"

                    Toast.makeText(
                        this,
                        task.exception?.localizedMessage ?: "Koneksi gagal",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
    }

    private fun refreshFcmToken() {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                getSharedPreferences("parent_audio", MODE_PRIVATE)
                    .edit()
                    .putString("fcm_token", token)
                    .apply()
                statusText.text = "Firebase terhubung • notifikasi siap"
                val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
                val savedRole = prefs.getString("pair_role", null)
                if (savedRole == "parent") {
                    loadSavedChildren()
                    childNames.keys.forEach { registerDeviceToken(it, "parent", token) }
                } else {
                    val savedCode = prefs.getString("pair_code", null)
                    if (!savedCode.isNullOrBlank() && savedRole == "child") {
                        registerDeviceToken(savedCode, savedRole, token)
                    }
                }
            }
            .addOnFailureListener {
                // Keep the app usable if token retrieval is temporarily unavailable.
            }
    }

    private inner class SantetHpDialogBuilder : AlertDialog.Builder(this@MainActivity) {
        override fun create(): AlertDialog {
            val dialog = super.create()
            styleDialogWhenLaidOut(dialog)
            return dialog
        }

        override fun show(): AlertDialog {
            val dialog = super.show()
            activeSantetDialogs.add(dialog)
            dialog.setOnDismissListener { activeSantetDialogs.remove(dialog) }
            styleDialogWhenLaidOut(dialog)
            return dialog
        }
    }

    private fun styleDialogWhenLaidOut(dialog: AlertDialog) {
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_santethp_popup)
        val decor = dialog.window?.decorView ?: return
        val observer = decor.viewTreeObserver
        observer.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val message = dialog.findViewById<TextView>(android.R.id.message)
                if (message != null) {
                    message.setTextColor(Color.rgb(35, 55, 91))
                    message.setPadding(dp(12), dp(11), dp(12), dp(11))
                    message.background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.rgb(247, 250, 255), Color.rgb(235, 243, 255))
                    ).apply {
                        cornerRadius = dp(13).toFloat()
                        setStroke(dp(1), Color.rgb(177, 202, 238))
                    }
                    val params = message.layoutParams as? ViewGroup.MarginLayoutParams
                    params?.setMargins(dp(8), dp(5), dp(8), dp(5))
                    if (params != null) message.layoutParams = params
                }
                if (observer.isAlive) observer.removeOnGlobalLayoutListener(this)
            }
        })
    }

    private fun popupInfoCards(sections: List<Pair<String, String>>): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            sections.forEachIndexed { index, section ->
                val card = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(13), dp(11), dp(13), dp(11))
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.rgb(249, 252, 255), Color.rgb(239, 246, 255))
                    ).apply {
                        cornerRadius = dp(13).toFloat()
                        setStroke(dp(1), Color.rgb(190, 210, 238))
                    }
                    val heading = TextView(this@MainActivity).apply {
                        text = section.first
                        setTextColor(Color.rgb(25, 91, 67))
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    }
                    val body = TextView(this@MainActivity).apply {
                        text = section.second
                        setTextColor(Color.rgb(35, 55, 91))
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                        setLineSpacing(dp(2).toFloat(), 1f)
                        setPadding(0, dp(5), 0, 0)
                    }
                    addView(heading, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                    addView(body, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                }
                addView(card, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (index < sections.lastIndex) bottomMargin = dp(9)
                })
            }
        }

    private fun popupChoiceCards(
        items: List<Pair<String, String>>,
        selectedIndex: Int = -1,
        onSelect: (Int) -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(2), dp(2), dp(2), dp(2))
        items.forEachIndexed { index, item ->
            val selected = index == selectedIndex
            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    if (selected) intArrayOf(Color.rgb(225, 245, 235), Color.rgb(238, 249, 243))
                    else intArrayOf(Color.rgb(247, 250, 255), Color.rgb(235, 243, 255))
                ).apply {
                    cornerRadius = dp(13).toFloat()
                    setStroke(dp(1), if (selected) Color.rgb(91, 174, 132) else Color.rgb(185, 207, 235))
                }
                val heading = TextView(this@MainActivity).apply {
                    text = item.first
                    setTextColor(Color.rgb(35, 73, 60))
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                }
                val detail = TextView(this@MainActivity).apply {
                    text = item.second
                    setTextColor(Color.rgb(91, 111, 126))
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(0, dp(3), 0, 0)
                }
                addView(heading)
                if (item.second.isNotBlank()) addView(detail)
                isClickable = true
                isFocusable = true
                setOnClickListener { onSelect(index) }
            }
            addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (index < items.lastIndex) bottomMargin = dp(8) })
        }
    }

    private fun popupContentCard(content: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.rgb(248, 251, 255), Color.rgb(232, 241, 255))
        ).apply {
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.rgb(190, 210, 238))
        }
        addView(content, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun dp(value: Float): Float =
        value * resources.displayMetrics.density

    private fun blendWithWhite(color: Int, amount: Float): Int {
        val inverse = 1f - amount
        return Color.rgb(
            (Color.red(color) * inverse + 255 * amount).toInt(),
            (Color.green(color) * inverse + 255 * amount).toInt(),
            (Color.blue(color) * inverse + 255 * amount).toInt()
        )
    }

    private inner class ChildAvatarView : View(this@MainActivity) {
        private val brush = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val side = minOf(width, height).toFloat()
            if (side <= 0f) return
            val cx = width / 2f
            val cy = height / 2f
            val scale = side / 100f

            canvas.save()
            canvas.translate(cx - 50f * scale, cy - 50f * scale)
            canvas.scale(scale, scale)

            brush.style = Paint.Style.FILL
            brush.color = Color.rgb(231, 239, 255)
            canvas.drawCircle(50f, 50f, 49f, brush)

            brush.color = Color.rgb(55, 91, 190)
            canvas.drawRoundRect(RectF(13f, 61f, 87f, 105f), 25f, 25f, brush)

            brush.color = Color.rgb(225, 171, 133)
            canvas.drawRoundRect(RectF(42f, 53f, 58f, 72f), 7f, 7f, brush)
            canvas.drawCircle(50f, 39f, 23f, brush)

            brush.color = Color.rgb(48, 43, 47)
            val hair = Path().apply {
                moveTo(27f, 39f)
                cubicTo(24f, 12f, 40f, 8f, 53f, 14f)
                cubicTo(70f, 13f, 79f, 28f, 73f, 43f)
                lineTo(67f, 34f)
                cubicTo(55f, 27f, 43f, 28f, 32f, 38f)
                close()
            }
            canvas.drawPath(hair, brush)

            brush.color = Color.rgb(55, 45, 42)
            canvas.drawCircle(42f, 43f, 1.8f, brush)
            canvas.drawCircle(58f, 43f, 1.8f, brush)
            brush.style = Paint.Style.STROKE
            brush.strokeWidth = 2f
            brush.strokeCap = Paint.Cap.ROUND
            canvas.drawArc(RectF(43f, 46f, 57f, 58f), 15f, 150f, false, brush)
            brush.style = Paint.Style.FILL
            canvas.restore()
        }
    }

    private fun roundedPanel(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            // Lapisan kaca transparan dengan garis putih seperti widget referensi.
            val glassColor = when (Color.alpha(color)) {
                255 -> Color.argb(
                    if (color == Color.WHITE) 174 else 190,
                    Color.red(color), Color.green(color), Color.blue(color)
                )
                else -> color
            }
            setColor(glassColor)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.argb(185, 255, 255, 255))
        }

    /**
     * Lightweight animated audio-style visualizer for the parent dashboard.
     * It animates locally and only while attached to the visible window.
     */
    private inner class AudioVisualizerView : View(this@MainActivity) {
        private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(32, 55, 92)
            textSize = dp(12.5f).toFloat()
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        }
        private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(104, 117, 140)
            textSize = dp(11f).toFloat()
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private var statusLabel = "Tidak sedang memutar audio"
        private var audioActive = false
        private var framePosted = false

        fun setActivityState(label: String, active: Boolean) {
            if (statusLabel == label && audioActive == active) return
            statusLabel = label
            audioActive = active
            contentDescription = "Aktivitas audio anak: $label"
            invalidate()
            updateAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val radius = dp(16).toFloat()
            panelPaint.style = Paint.Style.FILL
            panelPaint.color = Color.argb(248, 255, 255, 255)
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, panelPaint)
            panelPaint.style = Paint.Style.STROKE
            panelPaint.strokeWidth = dp(1).toFloat()
            panelPaint.color = Color.rgb(218, 229, 246)
            canvas.drawRoundRect(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f), radius, radius, panelPaint)

            // Musik divisualisasikan hanya dengan batang equalizer; teks status
            // tetap dipakai untuk aksesibilitas, tetapi tidak ditampilkan.
            val barCount = 15
            val gap = dp(3).toFloat()
            val barWidth = dp(3.5f).toFloat()
            val totalBarsWidth = barCount * barWidth + (barCount - 1) * gap
            // Center the equalizer horizontally within the entire panel.
            val startX = (w - totalBarsWidth) * 0.5f
            val centerY = h * 0.5f
            val now = android.os.SystemClock.uptimeMillis()
            for (i in 0 until barCount) {
                val wave = if (audioActive) {
                    (kotlin.math.sin(now / 175.0 + i * 0.72) * 0.5 + 0.5).toFloat()
                } else {
                    // Keep a gentle equalizer silhouette while idle, not a row of loading dots.
                    listOf(0.18f, 0.30f, 0.48f, 0.34f, 0.66f, 0.43f, 0.24f, 0.58f, 0.78f, 0.46f, 0.29f, 0.62f, 0.40f, 0.22f, 0.50f)[i]
                }
                val barHeight = dp(5).toFloat() + wave * dp(if (audioActive) 31 else 14)
                val x = startX + i * (barWidth + gap)
                barPaint.color = if (audioActive) {
                    // Active playback uses a vivid, animated green equalizer.
                    Color.rgb(28, 150 + (wave * 75).toInt(), 55 + (wave * 22).toInt())
                } else {
                    Color.argb(112, 174, 194, 211)
                }
                canvas.drawRoundRect(
                    x, centerY - barHeight / 2f, x + barWidth, centerY + barHeight / 2f,
                    barWidth, barWidth, barPaint
                )
            }
        }

        private val animationTick = object : Runnable {
            override fun run() {
                framePosted = false
                if (!audioActive || !isAttachedToWindow || visibility != View.VISIBLE) return
                invalidate()
                postAnimationFrame()
            }
        }

        private fun postAnimationFrame() {
            if (framePosted || !audioActive || !isAttachedToWindow || visibility != View.VISIBLE) return
            framePosted = true
            postDelayed(animationTick, 45L)
        }

        private fun updateAnimation() {
            if (audioActive) postAnimationFrame()
            else {
                removeCallbacks(animationTick)
                framePosted = false
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            updateAnimation()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(animationTick)
            framePosted = false
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == View.VISIBLE) updateAnimation()
            else {
                removeCallbacks(animationTick)
                framePosted = false
            }
        }
    }

    private inner class StatusGlyphDrawable(private val isBattery: Boolean) : android.graphics.drawable.Drawable() {
        private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        var levelPercent: Int = -1
            set(value) { field = value.coerceIn(-1, 100); invalidateSelf() }
        var isCharging: Boolean = false
            set(value) { field = value; invalidateSelf() }
        var mode: String = "wifi"
            set(value) { field = value; invalidateSelf() }
        override fun getIntrinsicWidth(): Int = dp(20)
        override fun getIntrinsicHeight(): Int = dp(20)
        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            glyphPaint.color = Color.rgb(29, 112, 77)
            glyphPaint.style = Paint.Style.STROKE
            glyphPaint.strokeWidth = dp(1.9f)
            glyphPaint.strokeCap = Paint.Cap.ROUND
            glyphPaint.strokeJoin = Paint.Join.ROUND
            glyphPaint.colorFilter = null
            if (isBattery) {
                val left = cx - w * 0.34f
                val top = cy - h * 0.25f
                val right = cx + w * 0.27f
                val bottom = cy + h * 0.25f
                canvas.drawRoundRect(left, top, right, bottom, dp(2f), dp(2f), glyphPaint)
                glyphPaint.style = Paint.Style.FILL
                canvas.drawRoundRect(right, cy - h * 0.09f, right + w * 0.10f, cy + h * 0.09f, dp(1f), dp(1f), glyphPaint)
                if (levelPercent >= 0) {
                    glyphPaint.color = when { levelPercent <= 15 -> Color.rgb(218, 76, 76); levelPercent <= 30 -> Color.rgb(221, 155, 49); else -> Color.rgb(38, 159, 105) }
                    val inset = dp(1.5f)
                    val fillWidth = (right - left - inset * 2) * levelPercent / 100f
                    if (fillWidth > 0f) canvas.drawRoundRect(left + inset, top + inset, left + inset + fillWidth, bottom - inset, dp(1f), dp(1f), glyphPaint)
                }
                if (isCharging) {
                    val bolt = Path().apply {
                        moveTo(cx + w * 0.03f, cy - h * 0.19f)
                        lineTo(cx - w * 0.13f, cy + h * 0.02f)
                        lineTo(cx - w * 0.01f, cy + h * 0.02f)
                        lineTo(cx - w * 0.06f, cy + h * 0.19f)
                        lineTo(cx + w * 0.14f, cy - h * 0.04f)
                        lineTo(cx + w * 0.03f, cy - h * 0.04f)
                        close()
                    }
                    glyphPaint.color = Color.rgb(255, 255, 255)
                    glyphPaint.style = Paint.Style.FILL
                    canvas.drawPath(bolt, glyphPaint)
                    glyphPaint.color = Color.rgb(24, 155, 98)
                    glyphPaint.style = Paint.Style.STROKE
                    glyphPaint.strokeWidth = dp(0.8f)
                    canvas.drawPath(bolt, glyphPaint)
                }
            } else when (mode) {
                "cellular" -> {
                    glyphPaint.style = Paint.Style.FILL
                    val barW = w * 0.13f
                    val gap = w * 0.055f
                    for (i in 0..3) {
                        val barH = h * (0.25f + i * 0.17f)
                        val x = cx - (barW * 2f + gap * 1.5f) + i * (barW + gap)
                        canvas.drawRoundRect(x, cy + h * 0.32f - barH, x + barW, cy + h * 0.32f, dp(1f), dp(1f), glyphPaint)
                    }
                }
                "ethernet" -> {
                    val p = Path().apply { moveTo(cx - w * 0.24f, cy - h * 0.10f); lineTo(cx + w * 0.24f, cy - h * 0.10f); lineTo(cx + w * 0.24f, cy + h * 0.12f); lineTo(cx - w * 0.24f, cy + h * 0.12f); close() }
                    canvas.drawPath(p, glyphPaint)
                    canvas.drawLine(cx - w * 0.12f, cy - h * 0.32f, cx - w * 0.12f, cy - h * 0.10f, glyphPaint)
                    canvas.drawLine(cx + w * 0.12f, cy - h * 0.32f, cx + w * 0.12f, cy - h * 0.10f, glyphPaint)
                    canvas.drawLine(cx, cy + h * 0.12f, cx, cy + h * 0.31f, glyphPaint)
                }
                else -> {
                    for (r in listOf(0.20f, 0.36f, 0.51f)) {
                        val oval = android.graphics.RectF(cx - w * r, cy - h * r, cx + w * r, cy + h * r)
                        canvas.drawArc(oval, 225f, 90f, false, glyphPaint)
                    }
                    glyphPaint.style = Paint.Style.FILL
                    canvas.drawCircle(cx, cy + h * 0.28f, dp(1.1f), glyphPaint)
                }
            }
        }
        override fun setAlpha(alpha: Int) { glyphPaint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { glyphPaint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Android graphics")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private inner class WhatsAppBrandIconView : View(this@MainActivity) {
        private val iconPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val side = minOf(width, height).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            val radius = side * 0.47f

            iconPaint.style = android.graphics.Paint.Style.FILL
            iconPaint.color = Color.rgb(37, 211, 102)
            canvas.drawCircle(cx, cy, radius, iconPaint)

            // White WhatsApp-style chat bubble with a handset silhouette.
            iconPaint.color = Color.WHITE
            iconPaint.style = android.graphics.Paint.Style.STROKE
            iconPaint.strokeWidth = side * 0.085f
            iconPaint.strokeCap = android.graphics.Paint.Cap.ROUND
            iconPaint.strokeJoin = android.graphics.Paint.Join.ROUND
            val bubble = android.graphics.Path().apply {
                moveTo(cx - side * 0.25f, cy - side * 0.20f)
                cubicTo(cx - side * 0.39f, cy - side * 0.02f, cx - side * 0.30f, cy + side * 0.22f, cx - side * 0.10f, cy + side * 0.28f)
                cubicTo(cx + side * 0.08f, cy + side * 0.35f, cx + side * 0.30f, cy + side * 0.19f, cx + side * 0.29f, cy - side * 0.04f)
                cubicTo(cx + side * 0.28f, cy - side * 0.28f, cx + side * 0.02f, cy - side * 0.38f, cx - side * 0.18f, cy - side * 0.27f)
                close()
            }
            canvas.drawPath(bubble, iconPaint)

            iconPaint.style = android.graphics.Paint.Style.STROKE
            iconPaint.strokeWidth = side * 0.105f
            val handset = android.graphics.Path().apply {
                moveTo(cx - side * 0.15f, cy - side * 0.14f)
                cubicTo(cx - side * 0.20f, cy - side * 0.05f, cx - side * 0.02f, cy + side * 0.15f, cx + side * 0.10f, cy + side * 0.12f)
                lineTo(cx + side * 0.17f, cy + side * 0.04f)
            }
            canvas.drawPath(handset, iconPaint)
        }
    }

    private inner class AnimatedGifButton(resourceId: Int) : Button(this@MainActivity) {
        private val gif: Movie = resources.openRawResource(resourceId).use { stream ->
            Movie.decodeStream(stream)
        } ?: throw IllegalStateException("GIF tombol SantetHP tidak dapat dibaca")
        private val startedAt = SystemClock.uptimeMillis()
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        init {
            text = ""
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val duration = gif.duration().takeIf { it > 0 } ?: 1000
            gif.setTime(((SystemClock.uptimeMillis() - startedAt) % duration).toInt())
            val side = dp(34).toFloat()
            val scale = minOf(side / gif.width().coerceAtLeast(1), side / gif.height().coerceAtLeast(1))
            canvas.save()
            canvas.translate((width - gif.width() * scale) / 2f, (height - gif.height() * scale) / 2f)
            canvas.scale(scale, scale)
            gif.draw(canvas, 0f, 0f, iconPaint)
            canvas.restore()
            postInvalidateDelayed(40L)
        }
    }

    private fun createMenuIconView(drawableId: Int): ImageView {
        return ImageView(this).apply {
            setImageResource(drawableId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                marginEnd = dp(7)
            }
        }
    }

    private fun createActionButton(icon: String, label: String, accent: Int): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
            minimumHeight = dp(58)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                if (label == "HENTIKAN LIVE")
                    intArrayOf(Color.rgb(255, 255, 255), Color.rgb(255, 247, 247))
                else
                    intArrayOf(Color.rgb(255, 255, 255), Color.rgb(243, 249, 245))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(
                    dp(1),
                    if (label == "HENTIKAN LIVE") Color.rgb(235, 204, 207)
                    else Color.rgb(201, 223, 209)
                )
            }
            elevation = dp(2).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = label
        }
        val iconView: View = when (label) {
            "CHAT ADMIN" -> createMenuIconView(R.drawable.menu_whatsapp_icon)
            "BICARA LIVE" -> createMenuIconView(R.drawable.menu_audio_icon)
            "PUTAR MP3" -> createMenuIconView(R.drawable.menu_mp3_icon)
            "KAMERA LIVE" -> createMenuIconView(R.drawable.menu_camera_icon)
            "BLOKIR APLIKASI" -> createMenuIconView(R.drawable.menu_blocked_icon)
            "GALERI" -> createMenuIconView(R.drawable.menu_gallery_icon)
            "MAPS" -> createMenuIconView(R.drawable.menu_map_icon)
            "SERVER" -> createMenuIconView(R.drawable.menu_server_icon)
            else -> TextView(this).apply {
                text = icon
                textSize = if (label == "SERVER") 20f else 19f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                val tileAccent = if (label == "HENTIKAN LIVE") Color.rgb(177, 55, 58) else Color.rgb(24, 105, 77)
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(blendWithWhite(tileAccent, 0.12f), tileAccent, blendWithWhite(tileAccent, 0.28f))
                ).apply {
                    cornerRadius = dp(11).toFloat()
                    setStroke(dp(1), Color.argb(105, 255, 255, 255))
                }
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                    marginEnd = dp(7)
                }
            }
        }
        val helper = when (label) {
            "BICARA LIVE" -> "Dengarkan suara sekitar"
            "HENTIKAN LIVE" -> "Akhiri sesi audio"
            "PUTAR MP3" -> "Kirim audio ke perangkat"
            "KAMERA LIVE" -> "Lihat kamera perangkat"
            "BLOKIR APLIKASI" -> "Atur aplikasi HP anak"
            "GALERI" -> "Galeri dan backup"
            "SERVER" -> "Server utama dan cadangan"
            "MAPS" -> "Lokasi dan geo-fence"
            "CHAT ADMIN" -> "Bantuan dan dukungan"
            else -> "Kontrol perangkat"
        }
        val textStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(1), 0, dp(1))
        }
        textStack.addView(TextView(this).apply {
            text = label
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.012f
            setTextColor(Color.rgb(28, 48, 42))
            maxLines = 2
            setLineSpacing(dp(1).toFloat(), 1f)
        })
        textStack.addView(TextView(this).apply {
            text = helper
            textSize = 9.5f
            setTextColor(Color.rgb(91, 111, 101))
            setPadding(0, dp(2), 0, 0)
            maxLines = 2
            setLineSpacing(dp(1).toFloat(), 1f)
        })
        card.addView(iconView)
        card.addView(textStack, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    private fun createButton(label: String): Button {
        return Button(this).apply {
            text = label
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(35, 132, 91), Color.rgb(24, 99, 69), Color.rgb(31, 119, 84))
            ).apply {
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(115, 255, 255, 255))
            }
            elevation = dp(2).toFloat()
            minHeight = dp(52)
            stateListAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, dp(7), 0, dp(7))
            }
        }
    }

    private fun savePairing(code: String, role: String) {
        val editor = getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("pair_role", role)
        if (role == "child") editor.putString("pair_code", code)
        editor.apply()
        if (role == "child") {
            ChildDeviceStatusWorker.schedule(this)
        } else {
            ChildDeviceStatusWorker.cancel(this)
        }

        val token = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getString("fcm_token", null)
        if (!token.isNullOrBlank()) registerDeviceToken(code, role, token)
    }

    private fun loadSavedChildren() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        childNames.clear()
        val stored = prefs.getString("parent_children", null)
        if (!stored.isNullOrBlank()) {
            try {
                val json = JSONObject(stored)
                json.keys().forEach { code -> childNames[code] = json.optString(code, "Anak") }
            } catch (_: Exception) { }
        }
        // Migrate the single-child format used by earlier SantetHP builds.
        val legacyCode = prefs.getString("pair_code", null)
        if (childNames.isEmpty() && !legacyCode.isNullOrBlank()) {
            childNames[legacyCode] = "Anak 1"
            persistChildren()
        }
        // Restore the parent's last selected child across app restarts.
        val savedSelectedCode = prefs.getString("selected_child_code", null)
        selectedChildCode = savedSelectedCode?.takeIf { it in childNames.keys }
            ?: childNames.keys.firstOrNull()
        if (selectedChildCode != savedSelectedCode) {
            prefs.edit().putString("selected_child_code", selectedChildCode).apply()
        }
        childNames.keys.forEach { code ->
            childConnected.putIfAbsent(code, false)
            listenForChild(code)
        }
        renderChildrenList()
    }

    private fun persistChildren() {
        val json = JSONObject()
        childNames.forEach { (code, name) -> json.put(code, name) }
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("parent_children", json.toString()).apply()
    }

    private fun addParentChild(code: String) {
        val index = childNames.size + 1
        childNames[code] = "Anak $index"
        childConnected[code] = false
        selectedChildCode = code
        persistChildren()
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("selected_child_code", code).apply()
        renderChildrenList()
    }

    private fun childPresence(code: String): Pair<String, Boolean> {
        val statusAt = childSnapshots[code]?.getTimestamp("deviceStatusAt")
            ?: return "○ STATUS BELUM TERSEDIA" to false
        val age = System.currentTimeMillis() - statusAt.toDate().time
        val recentlySeen = age in -60_000L..35 * 60 * 1000L
        return if (recentlySeen) "● ONLINE" to true else "○ OFFLINE" to false
    }

    private fun childLastSeen(code: String): String {
        val statusAt = childSnapshots[code]?.getTimestamp("deviceStatusAt")
            ?: return "Belum ada laporan perangkat"
        val age = System.currentTimeMillis() - statusAt.toDate().time
        if (age < -60_000L) return "Waktu perangkat belum sinkron"
        if (age < 60_000L) return "Terakhir terlihat: baru saja"
        val minutes = age / 60_000L
        if (minutes < 60L) return "Terakhir terlihat: $minutes menit lalu"
        val hours = minutes / 60L
        if (hours < 24L) return "Terakhir terlihat: $hours jam lalu"
        val days = hours / 24L
        return "Terakhir terlihat: $days hari lalu"
    }

    private fun updateSelectedChildButton() {
        selectedChildCode?.let { selectedChildAvatar.setImageResource(getChildAvatarResource(it)) }
            ?: selectedChildAvatar.setImageResource(R.drawable.menu_boy_icon)
        val name = selectedChildCode?.let { childNames[it] }
        val arrow = if (isChildrenPanelExpanded) "▴" else "▾"
        val presence = selectedChildCode?.let { childPresence(it) }
            ?: ("○ STATUS BELUM TERSEDIA" to false)
        val connected = presence.second
        val childLabel = if (name.isNullOrBlank()) "Pilih perangkat anak" else name
        val connectionLabel = presence.first
        val childDisplay = android.text.SpannableString("$childLabel   $arrow")
        val nameStart = 0
        val nameEnd = (nameStart + childLabel.length).coerceAtMost(childDisplay.length)
        childDisplay.setSpan(
            android.text.style.ForegroundColorSpan(Color.rgb(31, 83, 56)),
            nameStart, nameEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        childDisplay.setSpan(
            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
            nameStart, nameEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        selectedChildButton.text = childDisplay
        watchSelectedChildNotificationCount()
        val selectedSnapshot = selectedChildCode?.let { childSnapshots[it] }
        if (selectedSnapshot == null) {
            childBatteryGlyph.levelPercent = -1
            childNetworkGlyph.mode = "wifi"
            childQuickStatusText.text = android.text.SpannableString("--    ·    OFFLINE").apply {
                val start = indexOf("OFFLINE")
                if (start >= 0) setSpan(
                    android.text.style.ForegroundColorSpan(Color.rgb(177, 95, 102)),
                    start, start + "OFFLINE".length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        } else {
            val battery = selectedSnapshot.getLong("deviceBatteryPercent")?.toInt() ?: -1
            val network = selectedSnapshot.getString("deviceNetworkType")
                ?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
            val batteryLabel = if (battery in 0..100) "$battery%" else "--"
            childBatteryGlyph.levelPercent = battery
            childBatteryGlyph.isCharging = selectedSnapshot.getBoolean("deviceCharging") == true
            val networkStatus = if (!connected) "OFFLINE" else when {
                network.contains("wi-fi") || network.contains("wifi") -> {
                    childNetworkGlyph.mode = "wifi"
                    val ssid = selectedSnapshot.getString("deviceWifiSsid")
                        ?.trim()
                        ?.takeIf {
                            it.isNotBlank() &&
                                !it.equals("<unknown ssid>", ignoreCase = true) &&
                                !it.equals("unknown ssid", ignoreCase = true)
                        }
                    ssid?.let { if (it.length > 18) "${it.take(17)}…" else it } ?: "Wi-Fi"
                }
                network.contains("data seluler") || network.contains("seluler") ||
                    network.contains("cellular") || network.contains("mobile") -> {
                    val operator = selectedSnapshot.getString("deviceOperatorName")
                        ?.trim()?.takeIf {
                            it.isNotBlank() &&
                                !it.equals("Tidak terdeteksi / tanpa SIM", ignoreCase = true) &&
                                !it.equals("Tidak tersedia", ignoreCase = true)
                        }
                    childNetworkGlyph.mode = "cellular"
                    val compactOperator = operator?.let {
                        if (it.length > 14) "${it.take(13)}…" else it
                    }
                    if (compactOperator.isNullOrBlank()) "Data seluler" else compactOperator
                }
                network.contains("ethernet") -> {
                    childNetworkGlyph.mode = "ethernet"
                    "Ethernet"
                }
                else -> {
                    childNetworkGlyph.mode = "wifi"
                    "Jaringan"
                }
            }
            val statusLine = when {
                !connected -> "$batteryLabel    ·    OFFLINE"
                networkStatus.isBlank() -> batteryLabel
                else -> "$batteryLabel    ·    ◇  $networkStatus"
            }
            val statusDisplay = android.text.SpannableString(statusLine)
            if (!connected) {
                val offlineStart = statusLine.indexOf("OFFLINE")
                if (offlineStart >= 0) statusDisplay.setSpan(
                    android.text.style.ForegroundColorSpan(Color.rgb(177, 95, 102)),
                    offlineStart, offlineStart + "OFFLINE".length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (networkStatus.isNotBlank() && connected) {
                val glyphIndex = statusLine.indexOf('◇')
                if (glyphIndex >= 0) {
                    val isWifi = network.contains("wi-fi") || network.contains("wifi")
                    val networkIcon: android.graphics.drawable.Drawable = if (isWifi) {
                        resources.getDrawable(R.drawable.wifi_icon, theme).mutate().apply {
                            setBounds(0, 0, dp(20), dp(20))
                        }
                    } else {
                        resources.getDrawable(R.drawable.signal_icon, theme).mutate().apply { setBounds(0, 0, dp(20), dp(20)) }
                    }
                    statusDisplay.setSpan(
                        android.text.style.ImageSpan(networkIcon, android.text.style.ImageSpan.ALIGN_CENTER),
                        glyphIndex, glyphIndex + 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            childQuickStatusText.text = statusDisplay
        }

    }

    private fun watchSelectedChildNotificationCount() {
        if (currentRole != "parent" || !::notificationBadge.isInitialized) return
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            notificationUnreadListener?.remove()
            notificationUnreadListener = null
            notificationUnreadChildCode = null
            updateNotificationBadge(0)
            return
        }
        if (notificationUnreadChildCode == code && notificationUnreadListener != null) return
        notificationUnreadListener?.remove()
        notificationUnreadChildCode = code
        updateNotificationBadge(0)
        notificationUnreadListener = db.collection("pairings").document(code)
            .collection("notifications")
            .orderBy("postedAt", com.google.firebase.firestore.Query.Direction.DESCENDING)
            .limit(100)
            .addSnapshotListener { snapshot, error ->
                if (selectedChildCode != code || notificationUnreadChildCode != code) return@addSnapshotListener
                if (error != null) return@addSnapshotListener
                val lastReadAt = getSharedPreferences("parent_audio", MODE_PRIVATE)
                    .getLong("notification_last_read_$code", 0L)
                val unread = snapshot?.documents.orEmpty().count { document ->
                    val postedAt = document.getTimestamp("postedAt")?.toDate()?.time ?: 0L
                    postedAt > lastReadAt
                }
                updateNotificationBadge(unread)
            }
    }

    private fun updateNotificationBadge(count: Int) {
        if (!::notificationBadge.isInitialized) return
        notificationBadge.post {
            if (count <= 0) {
                notificationBadge.visibility = View.GONE
            } else {
                notificationBadge.text = if (count > 99) "99+" else count.toString()
                notificationBadge.visibility = View.VISIBLE
            }
            notificationBadge.contentDescription = if (count > 0) "$count notifikasi belum dibaca" else "Tidak ada notifikasi baru"
        }
    }

    private fun toggleChildrenPanel() {
        if (childrenPopupWindow?.isShowing == true) {
            childrenPopupWindow?.dismiss()
            return
        }
        val anchor = childHeaderAnchorView ?: return
        val sticky = stickyHeaderView ?: return
        renderChildrenList()
        (childrenContainer.parent as? ViewGroup)?.removeView(childrenContainer)
        childrenContainer.visibility = View.VISIBLE
        val popupContent = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(1), dp(1), dp(1), dp(1))
            addView(childrenContainer, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            background = ColorDrawable(Color.TRANSPARENT)
        }
        val host = findViewById<FrameLayout>(android.R.id.content)
        val dim = View(this).apply {
            setBackgroundColor(Color.argb(72, 17, 34, 25))
            setOnClickListener { childrenPopupWindow?.dismiss() }
        }
        childrenPopupDimView = dim
        host?.addView(dim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        val popup = PopupWindow(
            popupContent,
            resources.displayMetrics.widthPixels - dp(24),
            minOf(dp(430), (resources.displayMetrics.heightPixels * 0.58f).toInt()),
            true
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            isClippingEnabled = true
            elevation = dp(18).toFloat()
            setOnDismissListener {
                isChildrenPanelExpanded = false
                childrenPopupWindow = null
                childrenPopupDimView?.let { overlay ->
                    (overlay.parent as? ViewGroup)?.removeView(overlay)
                }
                childrenPopupDimView = null
                (childrenContainer.parent as? ViewGroup)?.removeView(childrenContainer)
                childrenContainer.visibility = View.GONE
                sticky.addView(childrenContainer, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                updateSelectedChildButton()
            }
        }
        childrenPopupWindow = popup
        isChildrenPanelExpanded = true
        popup.showAsDropDown(anchor, 0, dp(7), Gravity.START)
        updateSelectedChildButton()
    }

    private fun renderChildrenList() {
        if (!::childrenContainer.isInitialized) return
        // Avoid clearing and rebuilding identical rows on every periodic refresh.
        // This is especially important while offline, when cached Firestore data
        // can remain unchanged for long periods.
        val renderSignature = buildString {
            append(selectedChildCode.orEmpty()).append('|')
            childNames.forEach { (code, name) ->
                append(code).append('=').append(name).append('|')
                append(childPresence(code).first).append('|')
                append(childLastSeen(code)).append(';')
            }
        }
        if (renderSignature == lastRenderedChildrenSignature) return
        childrenContainer.removeAllViews()
        childrenContainer.orientation = LinearLayout.VERTICAL
        childrenContainer.setPadding(dp(6), dp(6), dp(6), dp(6))
        childrenContainer.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.WHITE, Color.rgb(244, 250, 246))
        ).apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Color.rgb(207, 226, 214))
        }
        childrenContainer.elevation = dp(2).toFloat()

        if (childNames.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(16), dp(14), dp(16))
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.WHITE, Color.rgb(245, 250, 247))
                ).apply {
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), Color.rgb(216, 232, 221))
                }
            }
            empty.addView(TextView(this).apply {
                text = "📱"
                textSize = 30f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(7))
                contentDescription = "Ilustrasi perangkat anak"
            })
            empty.addView(TextView(this).apply {
                text = "Belum ada perangkat anak"
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.rgb(36, 76, 56))
                gravity = Gravity.CENTER
            })
            empty.addView(TextView(this).apply {
                text = "Tekan tombol + untuk mulai menghubungkan HP anak."
                textSize = 11f
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextColor(Color.rgb(104, 123, 111))
                setPadding(0, dp(5), 0, 0)
                gravity = Gravity.CENTER
            })
            childrenContainer.addView(empty)
        }

        childNames.forEach { (code, name) ->
            val presence = childPresence(code)
            val connected = presence.second
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(6), dp(6))
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    if (selectedChildCode == code)
                        intArrayOf(Color.rgb(231, 246, 238), Color.rgb(242, 248, 255))
                    else
                        intArrayOf(Color.WHITE, Color.rgb(247, 250, 248))
                ).apply {
                    cornerRadius = dp(17).toFloat()
                    setStroke(
                        dp(if (selectedChildCode == code) 1.5f.toInt() else 1),
                        if (selectedChildCode == code) Color.rgb(111, 164, 157)
                        else Color.rgb(216, 230, 221)
                    )
                }
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(3), 0, dp(3)) }
            }
            val phoneIcon = createMenuIconView(getChildAvatarResource(code)).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    rightMargin = dp(8)
                }
                contentDescription = "Ilustrasi profil perangkat anak"
            }
            row.addView(phoneIcon)
            val details = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            details.addView(TextView(this).apply {
                text = name
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                letterSpacing = 0.005f
                setTextColor(Color.rgb(34, 62, 46))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            details.addView(TextView(this).apply {
                text = presence.first
                textSize = 9f
                setTypeface(null, android.graphics.Typeface.BOLD)
                letterSpacing = 0.005f
                setPadding(dp(7), dp(3), dp(7), dp(3))
                setTextColor(if (connected) Color.rgb(24, 128, 82) else Color.rgb(105, 116, 137))
                background = GradientDrawable().apply {
                    setColor(if (connected) Color.rgb(226, 247, 237) else Color.rgb(239, 243, 249))
                    cornerRadius = dp(8).toFloat()
                }
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            details.addView(TextView(this).apply {
                text = childLastSeen(code)
                textSize = 9.5f
                setTextColor(Color.rgb(111, 128, 116))
                setPadding(dp(1), dp(3), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(details)
            if (selectedChildCode == code) row.addView(TextView(this).apply {
                text = "✓"
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(6), dp(3), dp(6), dp(3))
                background = GradientDrawable().apply {
                    setColor(Color.rgb(25, 91, 67))
                    cornerRadius = dp(20).toFloat()
                }
            })
            row.setOnClickListener { selectChild(code) }
            childrenContainer.addView(row)
        }

        val addRow = TextView(this).apply {
            text = "＋    Tambahkan perangkat anak"
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.005f
            setTextColor(Color.rgb(35, 82, 151))
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(242, 247, 255), Color.rgb(231, 240, 255))
            ).apply {
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(194, 214, 244))
            }
            elevation = dp(1).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(2), dp(6), dp(2), dp(2)) }
            isClickable = true
            isFocusable = true
        }
        addRow.setOnClickListener { createPairingCode() }
        childrenContainer.addView(addRow)
        updateSelectedChildButton()
        lastRenderedChildrenSignature = renderSignature
    }

    private fun promptRenameChild(code: String) {
        if (!isFamilyOwner()) {
            Toast.makeText(this, "Hanya Pemilik yang dapat mengganti nama perangkat anak.", Toast.LENGTH_LONG).show()
            return
        }
        val input = EditText(this).apply {
            setText(childNames[code] ?: "Anak")
            setSelection(text.length)
            hint = "Nama anak"
            isSingleLine = true
        }
        SantetHpDialogBuilder()
            .setTitle("Beri nama anak")
            .setView(popupContentCard(input))
            .setNegativeButton("Batal", null)
            .setPositiveButton("Simpan") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    childNames[code] = name
                    persistChildren()
                    renderChildrenList()
                    if (accountSettingsOverlay != null && accountSettingsDetailCode == code) {
                        renderAccountChildDeviceDetail(code)
                    }
                }
            }.show()
    }

    private fun promptRemoveChild(code: String) {
        if (!isFamilyOwner()) {
            Toast.makeText(this, "Hanya Pemilik yang dapat melepaskan perangkat anak.", Toast.LENGTH_LONG).show()
            return
        }
        val childName = childNames[code] ?: "Anak"
        SantetHpDialogBuilder()
            .setTitle("Lepas Perangkat?")
            .setMessage("Perangkat $childName akan diputuskan dari akun yang terhubung. Perangkat anak lainnya tidak akan terpengaruh.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Lepas Perangkat") { _, _ ->
                statusText.text = "Melepaskan hubungan dengan $childName..."
                db.collection("pairings").document(code)
                    .delete()
                    .addOnSuccessListener {
                        childListeners.remove(code)?.remove()
                        childNames.remove(code)
                        childConnected.remove(code)
                        renamePromptedCodes.remove(code)
                        if (pendingPairingCode == code) pendingPairingCode = null
                        persistChildren()
                        if (accountSettingsOverlay != null) closeParentAccountSettings()

                        val wasSelected = selectedChildCode == code
                        if (wasSelected && activeRoomCode == code) {
                            activityScope.launch {
                                try {
                                    room?.localParticipant?.setMicrophoneEnabled(false)
                                    room?.disconnect()
                                    room?.release()
                                } catch (_: Exception) { }
                                room = null
                                activeRoomCode = null
                                mp3TransferManager = null
                                isMicrophoneActive = false
                            }
                        }

                        if (wasSelected) selectedChildCode = childNames.keys.firstOrNull()
                        if (childNames.isEmpty()) {
                            returnParentToRoleSelection()
                        } else {
                            showParentDashboard()
                            val nextCode = selectedChildCode
                            if (nextCode != null && childConnected[nextCode] == true) {
                                selectChild(nextCode)
                            } else {
                                statusText.text = "Hubungan dengan $childName berhasil dilepaskan."
                            }
                        }
                        Toast.makeText(this, "Perangkat $childName berhasil dilepas", Toast.LENGTH_LONG).show()
                    }
                    .addOnFailureListener { error ->
                        statusText.text = "Gagal melepaskan hubungan anak"
                        Toast.makeText(
                            this,
                            error.localizedMessage ?: "Tidak dapat menghapus hubungan. Periksa izin Firestore.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
            }
            .show()
    }

    private fun watchChildPairingRemoval(code: String) {
        pairingListener?.remove()
        pairingListener = db.collection("pairings").document(code)
            // A missing cached document is not enough to unlink locally. Confirm it
            // against the server so both cached and live deletion events are handled.
            .addSnapshotListener(com.google.firebase.firestore.MetadataChanges.INCLUDE) { snapshot, error ->
                if (error != null || snapshot == null || snapshot.exists()) return@addSnapshotListener
                db.collection("pairings").document(code)
                    .get(com.google.firebase.firestore.Source.SERVER)
                    .addOnSuccessListener { serverSnapshot ->
                        if (!serverSnapshot.exists()) handleChildPairingRemoved(code)
                    }
            }
    }

    private fun verifyChildPairingBeforeShowing(code: String) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (currentRole != "child" || prefs.getString("pair_code", null) != code) return
        if (childPairingVerificationInFlight) return
        childPairingVerificationInFlight = true

        db.collection("pairings").document(code)
            .get(com.google.firebase.firestore.Source.SERVER)
            .addOnSuccessListener { snapshot ->
                childPairingVerificationInFlight = false
                val currentCode = prefs.getString("pair_code", null)
                if (currentRole != "child" || currentCode != code) return@addOnSuccessListener

                if (!snapshot.exists()) {
                    handleChildPairingRemoved(code)
                } else {
                    // Remember the stable parent identity before a future unlink removes this pairing.
                    snapshot.getString("parentUid")?.takeIf { it.isNotBlank() }?.let { parentUid ->
                        prefs.edit().putString("child_last_parent_uid", parentUid).apply()
                        migrateChildDeviceIdentity(code, snapshot, parentUid)
                    }
                    // Only restore the connected screen after the server confirms the pairing.
                    showChildConnectedScreen()
                    watchChildPairingRemoval(code)
                }
            }
            .addOnFailureListener { error ->
                childPairingVerificationInFlight = false
                // Never enter the simplified paired-child screen based only on local
                // preferences. That allowed a stale pairing to reappear after unlink
                // when the server verification failed or was temporarily unavailable.
                if (currentRole == "child" && prefs.getString("pair_code", null) == code) {
                    showRoleSelection()
                    statusText.text = "Belum dapat memverifikasi hubungan. Periksa koneksi lalu coba lagi."
                    android.util.Log.w("ParentAudio", "Pairing verification failed for child", error)
                }
            }
    }

    // Migrate already-paired devices to the hashed Android-ID mapping before
    // users ever need to clear app data. Existing pairing UUIDs are preserved.
    private fun migrateChildDeviceIdentity(code: String, pairing: DocumentSnapshot, parentUid: String) {
        val parentCode = pairing.getString("parentCode") ?: return
        val deviceUuid = pairing.getString("deviceUuid")
            ?: getSharedPreferences("parent_audio", MODE_PRIVATE).getString("child_device_uuid", null)
            ?: return
        val fingerprint = try { hashDeviceFingerprint(parentUid) } catch (_: Exception) { return }
        val identityRef = db.collection("deviceIdentities").document(fingerprint)
        val pairingRef = db.collection("pairings").document(code)
        identityRef.get().addOnSuccessListener { identity ->
            if (identity.exists()) {
                if (identity.getString("parentUid") == parentUid &&
                    identity.getString("parentCode") == parentCode &&
                    identity.getString("pairingId") == code &&
                    identity.getString("deviceUuid") == deviceUuid &&
                    pairing.getString("deviceFingerprint") != fingerprint
                ) {
                    pairingRef.update("deviceFingerprint", fingerprint)
                        .addOnFailureListener { error -> android.util.Log.w("SantetHP-Pairing", "Could not attach existing device fingerprint", error) }
                }
                return@addOnSuccessListener
            }
            identityRef.set(mapOf(
                "parentUid" to parentUid,
                "parentCode" to parentCode,
                "pairingId" to code,
                "deviceUuid" to deviceUuid,
                "createdAt" to Timestamp.now()
            )).addOnSuccessListener {
                pairingRef.update("deviceFingerprint", fingerprint)
                    .addOnFailureListener { error -> android.util.Log.w("SantetHP-Pairing", "Could not migrate device fingerprint", error) }
            }.addOnFailureListener { error ->
                android.util.Log.w("SantetHP-Pairing", "Could not create device identity mapping", error)
            }
        }.addOnFailureListener { error ->
            android.util.Log.w("SantetHP-Pairing", "Could not check device identity mapping", error)
        }
    }
    private fun prepareChildConsentsForPairing(parentUid: String?) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val previousParentUid = prefs.getString("child_last_parent_uid", null)
        val sameParent = !parentUid.isNullOrBlank() && previousParentUid == parentUid

        val editor = prefs.edit()
        // Keep the last verified identity if the pairing response is incomplete.
        if (!parentUid.isNullOrBlank()) editor.putString("child_last_parent_uid", parentUid)
        editor.putBoolean("child_location_sharing_enabled", false)
            .putBoolean("remote_camera_armed", false)

        if (!sameParent) {
            // No consent is transferred to a different or unverified parent account.
            editor
                .putBoolean("child_usage_audit_enabled", false)
                .putBoolean("child_permission_audit_enabled", false)
                .putBoolean("child_app_block_consent", false)
                .putBoolean("child_app_activity_consent", false)
                .putBoolean("child_notification_monitoring_enabled", false)
                .putBoolean("child_gallery_sharing_enabled", false)
                .putBoolean("child_gallery_server_consent_confirmed", false)
                .putBoolean("child_drive_backup_consent", false)
                .putBoolean("child_parent_media_receive_consent", false)
                .putBoolean("child_parent_media_server_confirmed", false)
        } else {
            // The new pairing document is empty, so force previously approved
            // gallery/receive consents to be written again for this same parent.
            editor
                .putBoolean("child_gallery_server_consent_confirmed", false)
                .putBoolean("child_parent_media_server_confirmed", false)
        }
        editor.apply()

        if (!sameParent) {
            stopChildGalleryP2p()
            db.collection("pairings").document(prefs.getString("pair_code", "") ?: "")
                .update(
                    mapOf(
                        "appActivityConsent" to false,
                        "childLocationSharingEnabled" to false
                    )
                )
            return
        }

        val code = prefs.getString("pair_code", null) ?: return
        if (prefs.getBoolean("child_app_activity_consent", false)) {
            db.collection("pairings").document(code)
                .update("appActivityConsent", true, "childLocationSharingEnabled", false)
        } else {
            db.collection("pairings").document(code)
                .update("appActivityConsent", false, "childLocationSharingEnabled", false)
        }

        if (prefs.getBoolean("child_gallery_sharing_enabled", false) && hasGalleryMediaAccess()) {
            updateGalleryConsentOnServer(true) { startChildGalleryP2pIfAllowed() }
        }
        if (prefs.getBoolean("child_drive_backup_consent", false)) {
            updateDriveBackupConsentOnServer(true)
        }
        if (prefs.getBoolean("child_parent_media_receive_consent", false)) {
            updateParentMediaReceiveConsentOnServer(true)
        }
        // Usage history and app-block consent are republished by the initial
        // ChildDeviceStatusWorker scheduled by savePairing().
    }

    private fun handleChildPairingRemoved(code: String) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val savedCode = prefs.getString("pair_code", null)
        if (currentRole != "child" || (!savedCode.isNullOrBlank() && savedCode != code)) return

        stopChildPairingVerification()
        childPairingVerificationInFlight = false
        pairingListener?.remove()
        pairingListener = null
        // Keep explicit feature consents locally for a possible re-pair with the
        // same verified parent. A different parent is handled by
        // prepareChildConsentsForPairing(), which clears these consents safely.
        // Active location sharing and remote camera standby are always stopped on unlink.
        prefs.edit()
            .remove("pair_role")
            .remove("pair_code")
            .putBoolean("remote_camera_armed", false)
            .putBoolean("child_location_sharing_enabled", false)
            .apply()
        ChildDeviceStatusWorker.cancel(this)
        ChildUsageScheduleWorker.cancel(this)
        // Stop any media transport immediately while the device is unpaired.
        // It can be restarted after the next pairing only if the stored consent allows it.
        stopChildGalleryP2p()
        prefs.edit()
            .putBoolean("child_location_sharing_enabled", false)
            .remove("child_schedule_config_enabled")
            .remove("child_schedule_start")
            .remove("child_schedule_end")
            .remove("child_schedule_days")
            .remove("child_schedule_zone")
            .remove("child_schedule_state_known")
            .remove("child_schedule_quiet")
            .remove("child_schedule_enabled")
            .apply()
        (getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .cancel(2510)
        stopService(Intent(this, ChildLocationSharingService::class.java))

        try {
            startService(Intent(this, RemoteCameraService::class.java).apply {
                action = RemoteCameraService.ACTION_DISARM
            })
        } catch (_: Exception) { }
        stopService(Intent(this, ChildAudioConnectionService::class.java))
        stopService(Intent(this, AudioPlaybackService::class.java))

        currentRole = ""
        activeRoomCode = null
        isMicrophoneActive = false
        activityScope.launch {
            try {
                room?.localParticipant?.setMicrophoneEnabled(false)
                room?.disconnect()
                room?.release()
            } catch (_: Exception) { }
            room = null
            mp3TransferManager = null
        }
        showRoleSelection()
        statusText.text = "Hubungan dengan orang tua telah dilepaskan."
        Toast.makeText(this, "Perangkat ini tidak lagi terhubung ke orang tua.", Toast.LENGTH_LONG).show()
    }

    private fun selectChild(code: String) {
        // Selecting a child must always close the floating popup and remove its dim layer.
        if (childrenPopupWindow?.isShowing == true) {
            childrenPopupWindow?.dismiss()
        } else {
            childrenPopupDimView?.let { overlay ->
                (overlay.parent as? ViewGroup)?.removeView(overlay)
            }
            childrenPopupDimView = null
        }
        if (selectedChildCode != code) invalidatePendingRoomConnection()
        selectedChildCode = code
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("selected_child_code", code).apply()
        isChildrenPanelExpanded = false
        childrenContainer.visibility = View.GONE
        updateSelectedChildButton()
        renderChildrenList()
        codeText.text = code
        childSnapshots[code]?.let { maybeStartParentDriveBackupForChild(code, it) }

        if (childConnected[code] != true) {
            statusText.text = "Menunggu HP ${childNames[code] ?: "anak"} terhubung..."
            return
        }

        childSnapshots[code]?.let { snapshot ->
            latestPairingSnapshot = snapshot
            renderChildAudioActivity(snapshot)
            renderChildDeviceStatus(snapshot)
            childAudioActivityText.removeCallbacks(staleStatusRunnable)
            childAudioActivityText.postDelayed(staleStatusRunnable, 36_000L)
        } ?: run {
            latestPairingSnapshot = null
            childAudioActivityText.removeCallbacks(staleStatusRunnable)
            childAudioActivityText.setActivityState("Menunggu data perangkat yang dipilih...", false)
            childUsageRowsContainer.removeAllViews()
            childActivityRowsContainer.removeAllViews()
            addChildActivityRow(childUsageRowsContainer, "Menunggu data dari perangkat ini...")
            addChildActivityRow(childActivityRowsContainer, "Menunggu data dari perangkat ini...")
            childLocationMapView.showUnavailable(false)
        }

        if (activeRoomCode == code && room != null) {
            statusText.text = if (isMicrophoneActive) {
                "AUDIO LIVE AKTIF"
            } else {
                "HP anak terhubung • audio siap digunakan"
            }
            return
        }

        showShodiqAttributionTicker()
        if (room != null || isConnecting) {
            activityScope.launch {
                try {
                    room?.localParticipant?.setMicrophoneEnabled(false)
                    room?.disconnect()
                    room?.release()
                } catch (_: Exception) { }
                room = null
                activeRoomCode = null
                mp3TransferManager = null
                isMicrophoneActive = false
                isConnecting = false
                startButton.visibility = View.VISIBLE
                stopButton.visibility = View.GONE
            }
        }
    }

    private fun registerDeviceToken(code: String, role: String, fcmToken: String) {
        val user = auth.currentUser ?: return
        user.getIdToken(false).addOnSuccessListener { result ->
            val idToken = result.token ?: return@addOnSuccessListener
            activityScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val connection = URL(workerUrl.replace("/token", "/register-device"))
                            .openConnection() as HttpURLConnection
                        try {
                            connection.requestMethod = "POST"
                            connection.connectTimeout = 15000
                            connection.readTimeout = 15000
                            connection.doOutput = true
                            connection.setRequestProperty("Content-Type", "application/json")
                            val body = JSONObject().apply {
                                put("idToken", idToken)
                                put("code", code)
                                put("fcmToken", fcmToken)
                            }
                            connection.outputStream.use {
                                it.write(body.toString().toByteArray(Charsets.UTF_8))
                            }
                            val status = connection.responseCode
                            if (status !in 200..299) {
                                val stream = connection.errorStream
                                val detail = stream?.bufferedReader()?.use { it.readText() }
                                throw Exception(
                                    JSONObject(detail ?: "{}").optString(
                                        "error", "Server menolak pendaftaran perangkat"
                                    )
                                )
                            }
                        } finally {
                            connection.disconnect()
                        }
                    }
                } catch (error: Exception) {
                    android.util.Log.w("ParentAudioFCM", "Device token registration failed")
                    // Pairing and existing audio features remain usable if registration is unavailable.
                }
            }
        }
    }

    private fun restoreSavedPairing() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val role = prefs.getString("pair_role", null) ?: return
        currentRole = role
        if (role == "parent") {
            if (auth.currentUser?.isAnonymous == false) {
                val uid = auth.currentUser?.uid ?: return
                val prefsRole = prefs.getString("family_role", "owner") ?: "owner"
                if (prefsRole == "member") {
                    val savedOwnerUid = prefs.getString("family_owner_uid", null)
                    db.collection("familyMembers").document(uid).get()
                        .addOnSuccessListener { membership ->
                            if (membership.exists() && membership.getString("status") == "active" &&
                                membership.getString("familyId") == savedOwnerUid
                            ) {
                                activateFamilyMember(membership)
                            } else {
                                Toast.makeText(this, "Akses keluarga sudah dicabut oleh Pemilik.", Toast.LENGTH_LONG).show()
                                performFamilySignOut()
                            }
                        }
                        .addOnFailureListener {
                            statusText.text = "Gagal memeriksa akses anggota keluarga."
                        }
                } else {
                    familyRole = "owner"
                    familyOwnerUid = uid
                    ensureOwnerFamily(uid) { restoreParentChildrenFromFirebase() }
                }
                return
            }
            loadSavedChildren()
            showParentDashboard()
            if (childNames.isEmpty()) {
                selectedChildCode = null
                codeText.text = ""
                statusText.text = "Belum ada HP anak terhubung. Tekan TAMBAH ANAK untuk membuat kode."
            } else {
                // Keep the last selected child restored by loadSavedChildren().
                codeText.text = selectedChildCode.orEmpty()
                statusText.text = "Menampilkan data ${selectedChildCode?.let { childNames[it] } ?: "anak"}"
            }
        } else {
            val code = prefs.getString("pair_code", null) ?: return
            ChildDeviceStatusWorker.schedule(this)
            codeText.text = code
            // Never restore the simplified child screen from local preferences alone.
            // The server must still contain this pairing.
            verifyChildPairingBeforeShowing(code)
        }
    }



    private fun updateChildLocationPanel() {
        if (!::childLocationPanel.isInitialized) return
        val enabled = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("child_location_sharing_enabled", false)
        childLocationPanel.text = if (enabled) {
            "📍  BERBAGI LOKASI AKTIF\nLokasi perangkat ini dibagikan ke HP orang tua. Ketuk untuk menghentikan."
        } else {
            "📍  BERBAGI LOKASI HP INI\nNonaktif • Ketuk untuk membaca penjelasan dan mengaktifkan berbagi lokasi"
        }
        childLocationPanel.setTextColor(
            if (enabled) Color.rgb(28, 130, 83) else Color.rgb(35, 53, 88)
        )
    }

    private fun showChildLocationConsentDialog() {
        if (currentRole != "child") return
        val enabled = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("child_location_sharing_enabled", false)
        val fineGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val permissionMissing = enabled && !fineGranted && !coarseGranted
        val message = buildString {
            append(if (permissionMissing) "STATUS: IZIN LOKASI DICABUT" else if (enabled) "STATUS: BERBAGI LOKASI AKTIF" else "STATUS: BERBAGI LOKASI NONAKTIF")
            append("\\n\\nCARA KERJA\\n")
            append("Koordinat perangkat ini dikirim ke HP orang tua yang sudah dipasangkan, kira-kira setiap 15 menit saat layanan aktif. Akurasi mengikuti izin lokasi Android (perkiraan atau presisi).")
            append("\\n\\nKENDALI DAN PRIVASI\\n")
            append("Lokasi tidak dikirim sebelum Anda mengaktifkannya. Notifikasi SantetHP akan terlihat selama berbagi berlangsung, dan Anda dapat menghentikannya kapan saja.")
            if (permissionMissing) append("\\n\\nAktifkan kembali izin lokasi Android untuk melanjutkan fitur yang sebelumnya Anda setujui.")
        }
        SantetHpDialogBuilder()
            .setTitle(if (permissionMissing) "Izin lokasi diperlukan" else if (enabled) "Berbagi lokasi sedang aktif" else "Izin berbagi lokasi")
            .setMessage(message)
            .setNegativeButton("Tutup", null)
            .setPositiveButton(if (permissionMissing) "Aktifkan izin lokasi" else if (enabled) "Hentikan berbagi" else "Aktifkan berbagi") { _, _ ->
                if (permissionMissing || !enabled) requestChildLocationSharing() else stopChildLocationSharing()
            }
            .show()
    }

    private fun requestChildLocationSharing() {
        if (currentRole != "child") return
        pendingLocationStart = true
        val fineGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                LOCATION_PERMISSION
            )
            return
        }
        continueStartingChildLocationSharing()
    }

    private fun continueStartingChildLocationSharing() {
        if (!pendingLocationStart) return
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                LOCATION_NOTIFICATION_PERMISSION
            )
            return
        }
        pendingLocationStart = false
        try {
            val intent = Intent(this, ChildLocationSharingService::class.java).apply {
                action = ChildLocationSharingService.ACTION_START
            }
            ContextCompat.startForegroundService(this, intent)
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("child_location_sharing_enabled", true).apply()
            updateChildLocationPanel()
            Toast.makeText(this, "Berbagi lokasi dimulai. Notifikasi SantetHP akan tetap terlihat.", Toast.LENGTH_LONG).show()
        } catch (error: Exception) {
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("child_location_sharing_enabled", false).apply()
            updateChildLocationPanel()
            Toast.makeText(this, "Tidak dapat memulai berbagi lokasi: ${error.localizedMessage ?: "coba lagi"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopChildLocationSharing() {
        pendingLocationStart = false
        try {
            startService(Intent(this, ChildLocationSharingService::class.java).apply {
                action = ChildLocationSharingService.ACTION_STOP
            })
        } catch (_: Exception) {
            stopService(Intent(this, ChildLocationSharingService::class.java))
        }
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putBoolean("child_location_sharing_enabled", false).apply()
        updateChildLocationPanel()
        Toast.makeText(this, "Berbagi lokasi dihentikan.", Toast.LENGTH_SHORT).show()
    }

    private fun isAppBlockAccessibilityEnabled(): Boolean {
        val expected = android.content.ComponentName(
            this, ChildAppBlockAccessibilityService::class.java
        )
        val enabled = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { entry ->
            android.content.ComponentName.unflattenFromString(entry) == expected
        }
    }

    private fun updateChildAppBlockPanel() {
        if (!::childAppBlockPanel.isInitialized) return
        val enabled = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("child_app_block_consent", false)
        val serviceEnabled = isAppBlockAccessibilityEnabled()
        childAppBlockPanel.text = when {
            !enabled -> "🚫  BLOKIR APLIKASI\nNonaktif • Ketuk untuk membaca penjelasan dan memberi persetujuan"
            !serviceEnabled -> "🚫  BLOKIR APLIKASI\nPersetujuan diberikan, tetapi Aksesibilitas belum diaktifkan • Ketuk untuk pengaturan"
            else -> "🚫  BLOKIR APLIKASI\nAktif • HP anak dapat mencegah aplikasi pilihan orang tua dibuka • Ketuk untuk mengelola"
        }
    }

    private fun showChildAppBlockConsent() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val enabled = prefs.getBoolean("child_app_block_consent", false)
        SantetHpDialogBuilder()
            .setTitle("Kontrol blokir aplikasi")
            .setView(popupInfoCards(listOf(
                "CARA KERJA" to "HP anak mengirim daftar nama aplikasi yang tersedia agar orang tua dapat memilih aplikasi yang dibatasi. Saat aplikasi yang diblokir dibuka, SantetHP mengembalikan ke layar utama.",
                "BATASAN AKSES" to "Android meminta Accessibility Service diaktifkan secara manual. Layanan hanya memeriksa nama paket aplikasi yang sedang tampil; tidak membaca isi layar, pesan, foto, kata sandi, atau mengetik untuk pengguna.",
                "KENDALI DAN PRIVASI" to "Persetujuan ini dapat dimatikan kapan saja dari HP anak atau aksesnya dicabut melalui Pengaturan Android."
            )))
            .setNegativeButton("Tutup", null)
            .setNeutralButton(if (enabled) "Matikan fitur" else "Setuju") { _, _ ->
                prefs.edit().putBoolean("child_app_block_consent", !enabled).apply()
                if (enabled) {
                    val code = prefs.getString("pair_code", null)
                    if (prefs.getString("pair_role", null) == "child" && !code.isNullOrBlank()) {
                        com.google.firebase.firestore.FirebaseFirestore.getInstance()
                            .collection("pairings")
                            .document(code)
                            .update(
                                mapOf(
                                    "appBlockConsent" to false,
                                    "appBlockInstalledApps" to emptyList<Map<String, String>>(),
                                    "blockedApps" to emptyList<String>(),
                                    "appBlockUpdatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                                )
                            )
                    }
                }
                ChildDeviceStatusWorker.schedule(this)
                updateChildAppBlockPanel()
            }
            .setPositiveButton("Pengaturan Aksesibilitas") { _, _ ->
                if (!enabled) {
                    prefs.edit().putBoolean("child_app_block_consent", true).apply()
                    ChildDeviceStatusWorker.schedule(this)
                }
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this, "Pengaturan Aksesibilitas tidak tersedia", Toast.LENGTH_LONG).show()
                }
                updateChildAppBlockPanel()
            }
            .show()
    }

    private fun updateChildAppActivityPanel() {
        if (!::childAppActivityPanel.isInitialized) return
        val enabled = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("child_app_activity_consent", false)
        val usageAccessEnabled = AppUsageReporter.hasUsageAccess(this)
        childAppActivityPanel.text = when {
            !enabled ->
                "📱  10 APLIKASI TERAKHIR DIBUKA\nNonaktif • Ketuk untuk membaca penjelasan dan memberi persetujuan"
            !usageAccessEnabled ->
                "📱  10 APLIKASI TERAKHIR DIBUKA\nPersetujuan diberikan, tetapi Usage Access belum aktif • Ketuk untuk pengaturan"
            else ->
                "📱  10 APLIKASI TERAKHIR DIBUKA\nAktif • Dipantau melalui Usage Access Android • Ketuk untuk menghentikan"
        }
    }

    private fun showChildAppActivityConsent() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val enabled = prefs.getBoolean("child_app_activity_consent", false)
        val usageAccessEnabled = AppUsageReporter.hasUsageAccess(this)
        val infoCards = if (enabled) listOf(
            "STATUS" to if (usageAccessEnabled) "Pemantauan 10 aplikasi terakhir aktif menggunakan Usage Access." else "Persetujuan diberikan, tetapi izin Usage Access Android belum aktif.",
            "DATA YANG DIBAGIKAN" to "SantetHP membagikan nama maksimal 10 aplikasi yang terakhir dibuka beserta waktu terakhir dibuka.",
            "PRIVASI DAN KENDALI" to "SantetHP hanya membaca riwayat penggunaan aplikasi dari Android, bukan isi layar, pesan, foto, kata sandi, atau ketikan. Anda dapat menghentikannya kapan saja."
        ) else listOf(
            "CARA KERJA" to "Jika disetujui, SantetHP memakai izin khusus Android bernama Usage Access untuk membaca riwayat aplikasi yang terakhir dibuka dan mengirim maksimal 10 nama aplikasi ke HP orang tua.",
            "PENGATURAN IZIN" to "Aktifkan sakelar SantetHP pada halaman Akses penggunaan aplikasi Android. Izin yang sama juga dapat digunakan untuk Riwayat Penggunaan 24 Jam.",
            "PRIVASI DAN KENDALI" to "Tidak perlu mengaktifkan Aksesibilitas untuk pemantauan ini. SantetHP tidak membaca isi layar, pesan, foto, kata sandi, atau ketikan. Pemantauan dapat dihentikan kapan saja dari HP anak."
        )
        val dialog = SantetHpDialogBuilder()
            .setTitle("Pemantauan aplikasi aktif")
            .setView(popupInfoCards(infoCards))
            .setNegativeButton("Tutup", null)
        if (enabled) {
            dialog.setPositiveButton("Hentikan pemantauan") { _, _ ->
                prefs.edit().putBoolean("child_app_activity_consent", false).apply()
                val code = prefs.getString("pair_code", null)
                if (prefs.getString("pair_role", null) == "child" && !code.isNullOrBlank()) {
                    db.collection("pairings").document(code).update("appActivityConsent", false)
                }
                updateChildAppActivityPanel()
                Toast.makeText(this, "Pemantauan aplikasi aktif dihentikan.", Toast.LENGTH_LONG).show()
            }
        } else {
            dialog.setPositiveButton(if (usageAccessEnabled) "Saya setuju, aktifkan" else "Setuju & buka Usage Access") { _, _ ->
                prefs.edit().putBoolean("child_app_activity_consent", true).apply()
                val code = prefs.getString("pair_code", null)
                if (prefs.getString("pair_role", null) == "child" && !code.isNullOrBlank()) {
                    db.collection("pairings").document(code).update("appActivityConsent", true)
                }
                ChildDeviceStatusWorker.schedule(this)
                updateChildAppActivityPanel()
                if (!usageAccessEnabled) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Pengaturan Usage Access tidak tersedia", Toast.LENGTH_LONG).show()
                    }
                } else {
                    Toast.makeText(this, "Pemantauan 10 aplikasi terakhir diizinkan.", Toast.LENGTH_LONG).show()
                }
            }
        }
        dialog.show()
    }

    private fun showParentAppBlockDialog() {
        if (currentRole != "parent") return
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            Toast.makeText(this, "Pilih perangkat anak terlebih dahulu.", Toast.LENGTH_SHORT).show()
            return
        }
        db.collection("pairings").document(code).get()
            .addOnSuccessListener { snapshot ->
                if (snapshot.getBoolean("appBlockConsent") != true) {
                    SantetHpDialogBuilder()
                        .setTitle("Blokir aplikasi")
                        .setMessage("Fitur ini menunggu persetujuan dari HP anak dan aktivasi Accessibility Service secara manual.")
                        .setPositiveButton("Mengerti", null).show()
                    return@addOnSuccessListener
                }
                val apps = (snapshot.get("appBlockInstalledApps") as? List<*>)
                    .orEmpty().mapNotNull { raw ->
                        val item = raw as? Map<*, *> ?: return@mapNotNull null
                        val pkg = item["packageName"] as? String ?: return@mapNotNull null
                        val name = item["appName"] as? String ?: pkg
                        pkg to name
                    }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
                if (apps.isEmpty()) {
                    Toast.makeText(this, "Daftar aplikasi belum tersedia. Pastikan HP anak online.", Toast.LENGTH_LONG).show()
                    return@addOnSuccessListener
                }
                val now = System.currentTimeMillis()
                val existingRules = (snapshot.get("blockedApps") as? List<*>)
                    .orEmpty().mapNotNull { raw ->
                        val item = raw as? Map<*, *> ?: return@mapNotNull null
                        val pkg = item["packageName"] as? String ?: return@mapNotNull null
                        val name = item["appName"] as? String ?: pkg
                        val until = (item["blockedUntilMillis"] as? Number)?.toLong()
                            ?: return@mapNotNull null
                        if (until > now) Triple(pkg, name, until) else null
                    }
                val activeByPackage = existingRules.associateBy { it.first }
                val labels = apps.map { (pkg, name) ->
                    val until = activeByPackage[pkg]?.third
                    if (until != null) {
                        val time = android.text.format.DateFormat.getTimeFormat(this@MainActivity)
                            .format(Date(until))
                        "$name • diblokir sampai $time"
                    } else {
                        name
                    }
                }.toTypedArray()

                val appAdapter = object : android.widget.ArrayAdapter<String>(
                    this@MainActivity, android.R.layout.simple_list_item_1, labels
                ) {
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val active = labels[position].contains("• diblokir sampai")
                        return LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(11), dp(7), dp(11), dp(7))
                            background = GradientDrawable(
                                GradientDrawable.Orientation.TL_BR,
                                if (active) intArrayOf(Color.rgb(225, 245, 235), Color.rgb(238, 249, 243))
                                else intArrayOf(Color.rgb(247, 250, 255), Color.rgb(235, 243, 255))
                            ).apply {
                                cornerRadius = dp(12).toFloat()
                                setStroke(dp(1), if (active) Color.rgb(91, 174, 132) else Color.rgb(185, 207, 235))
                            }
                            addView(TextView(this@MainActivity).apply {
                                text = labels[position]
                                setTextColor(if (active) Color.rgb(29, 112, 76) else Color.rgb(35, 55, 72))
                                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
                                setTypeface(typeface, android.graphics.Typeface.BOLD)
                            })
                        }
                    }
                }
                val appDialog = SantetHpDialogBuilder()
                    .setTitle("Pilih aplikasi • atur durasi masing-masing")
                    .setAdapter(appAdapter) { _, which ->
                        val (pkg, name) = apps[which]
                        val currentUntil = activeByPackage[pkg]?.third
                        val durationInput = EditText(this).apply {
                            inputType = android.text.InputType.TYPE_CLASS_NUMBER
                            hint = "Contoh: 60"
                            setText("60")
                            selectAll()
                        }
                        val durationDialog = SantetHpDialogBuilder()
                            .setTitle("Durasi untuk $name")
                            .setMessage(
                                if (currentUntil != null) {
                                    "Aplikasi ini sedang diblokir. Masukkan durasi baru dalam menit (1 sampai 10080) untuk memulai ulang hitungan waktunya."
                                } else {
                                    "Masukkan durasi blokir dalam menit (1 sampai 10080). Setelah waktunya habis, aplikasi otomatis dapat dibuka kembali."
                                }
                            )
                            .setView(popupContentCard(durationInput))
                            .setNegativeButton("Batal", null)
                            .setPositiveButton("Blokir") { _, _ ->
                                val minutes = durationInput.text.toString().toLongOrNull()
                                if (minutes == null || minutes !in 1L..10080L) {
                                    Toast.makeText(this, "Durasi harus 1–10080 menit.", Toast.LENGTH_LONG).show()
                                } else {
                                    val retained = existingRules.filter { it.first != pkg }
                                        .map { (oldPkg, oldName, oldUntil) ->
                                            mapOf<String, Any>(
                                                "packageName" to oldPkg,
                                                "appName" to oldName,
                                                "blockedUntilMillis" to oldUntil
                                            )
                                        }
                                    val newRule = mapOf<String, Any>(
                                        "packageName" to pkg,
                                        "appName" to name,
                                        "blockedUntilMillis" to System.currentTimeMillis() + minutes * 60_000L
                                    )
                                    db.collection("pairings").document(code).update(
                                        "blockedApps", retained + newRule,
                                        "appBlockUpdatedAt", com.google.firebase.firestore.FieldValue.serverTimestamp()
                                    ).addOnSuccessListener {
                                        Toast.makeText(this, "$name diblokir selama $minutes menit.", Toast.LENGTH_LONG).show()
                                    }.addOnFailureListener {
                                        Toast.makeText(this, "Gagal menyimpan pemblokiran.", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        if (currentUntil != null) {
                            durationDialog.setNeutralButton("Hapus blokir", null)
                        }
                        durationDialog.show().apply {
                            if (currentUntil != null) {
                                getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                                    val retained = existingRules.filter { it.first != pkg }
                                        .map { (oldPkg, oldName, oldUntil) ->
                                            mapOf<String, Any>(
                                                "packageName" to oldPkg,
                                                "appName" to oldName,
                                                "blockedUntilMillis" to oldUntil
                                            )
                                        }
                                    db.collection("pairings").document(code).update(
                                        "blockedApps", retained,
                                        "appBlockUpdatedAt", com.google.firebase.firestore.FieldValue.serverTimestamp()
                                    ).addOnSuccessListener {
                                        Toast.makeText(this@MainActivity, "Blokir $name dihentikan.", Toast.LENGTH_SHORT).show()
                                        dismiss()
                                    }.addOnFailureListener {
                                        Toast.makeText(this@MainActivity, "Gagal menghapus blokir.", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        }
                    }
                    .setPositiveButton("Tutup", null)
                    .create()
                appDialog.setOnShowListener {
                    appDialog.listView?.apply {
                        divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                        dividerHeight = dp(6)
                    }
                }
                appDialog.show()
            }
            .addOnFailureListener {
                Toast.makeText(this, "Gagal mengambil daftar aplikasi anak.", Toast.LENGTH_LONG).show()
            }
    }

    private fun requestRemoteCamera() {
        if (currentRole != "parent") return
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            statusText.text = "Pilih HP anak terlebih dahulu"
            return
        }
        startActivity(Intent(this, CameraViewerActivity::class.java)
            .putExtra(CameraViewerActivity.EXTRA_CODE, code))
    }

    /**
     * Restore an explicitly enabled camera standby only while the child app is visible.
     * This repairs a stale preference when Android has stopped the foreground service.
     */
    private fun restoreCameraStandbyIfNeeded() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (prefs.getString("pair_role", null) != "child" ||
            !prefs.getBoolean("remote_camera_armed", false)
        ) return

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("remote_camera_armed", false).apply()
            updateCameraStandbyButton()
            statusText.text = "Izin kamera tidak tersedia. Aktifkan siaga kamera kembali."
            return
        }

        try {
            val serviceIntent = Intent(this, RemoteCameraService::class.java).apply {
                action = RemoteCameraService.ACTION_ARM
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            rootLayout.postDelayed({
                if (!isFinishing && !isDestroyed) updateCameraStandbyButton()
            }, 1200)
        } catch (error: Exception) {
            statusText.text = "Pemulihan siaga kamera gagal: ${error.localizedMessage ?: "izin Android"}"
        }
    }

    private fun updateCameraStandbyButton() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val isPairedChild = currentRole == "child" &&
            prefs.getString("pair_role", null) == "child" &&
            !prefs.getString("pair_code", null).isNullOrBlank()
        val armed = prefs.getBoolean("remote_camera_armed", false)
        cameraStandbyButton.text = "AKTIFKAN SIAGA KAMERA"
        // Delayed service callbacks must not reveal this child-only control on
        // the role-selection or parent screens after an unlink.
        cameraStandbyButton.visibility = if (isPairedChild && !armed) View.VISIBLE else View.GONE
    }

    private fun toggleRemoteCameraStandby() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (prefs.getBoolean("remote_camera_armed", false)) {
            startService(Intent(this, RemoteCameraService::class.java).apply {
                action = RemoteCameraService.ACTION_DISARM
            })
            cameraStandbyButton.visibility = View.VISIBLE
            cameraStandbyButton.text = "AKTIFKAN SIAGA KAMERA"
            statusText.text = "Siaga kamera dinonaktifkan"
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION)
            return
        }
        requestCameraAudioConsent()
    }

    private fun requestCameraAudioConsent() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val micPermissionGranted =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        SantetHpDialogBuilder()
            .setTitle("Suara saat Kamera Live")
            .setMessage("Apakah Anda mengizinkan mikrofon HP ini mengirim suara lingkungan ke HP orang tua saat Kamera Live berlangsung? Suara hanya aktif selama kamera berjalan. Notifikasi SantetHP akan menampilkan statusnya, dan suara dapat dimatikan kapan saja dari notifikasi.")
            .setNegativeButton("Kamera saja") { _, _ ->
                prefs.edit().putBoolean("remote_camera_audio_consent", false).apply()
                armRemoteCameraStandby()
            }
            .setPositiveButton("Izinkan suara") { _, _ ->
                if (micPermissionGranted) {
                    requestCameraPlaybackCaptureConsent()
                } else {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), CAMERA_AUDIO_PERMISSION)
                }
            }
            .setNeutralButton("Batal", null)
            .show()
    }

    private fun requestCameraPlaybackCaptureConsent() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("remote_camera_audio_consent", true).apply()
            armRemoteCameraStandby()
            return
        }
        try {
            val manager = getSystemService(android.media.projection.MediaProjectionManager::class.java)
                ?: throw IllegalStateException("Layanan perekaman audio Android tidak tersedia")
            startActivityForResult(manager.createScreenCaptureIntent(), CAMERA_AUDIO_PROJECTION)
        } catch (error: Exception) {
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("remote_camera_audio_consent", false).apply()
            statusText.text = "Izin audio internal tidak dapat dibuka: ${error.localizedMessage ?: "Android"}"
        }
    }

    private fun armRemoteCameraStandby(projectionResultCode: Int? = null, projectionData: Intent? = null) {
        if (currentRole != "child") return
        try {
            val serviceIntent = Intent(this, RemoteCameraService::class.java).apply {
                action = RemoteCameraService.ACTION_ARM
                if (projectionResultCode != null && projectionData != null) {
                    putExtra(RemoteCameraService.EXTRA_PROJECTION_RESULT_CODE, projectionResultCode)
                    putExtra(RemoteCameraService.EXTRA_PROJECTION_DATA, projectionData)
                }
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            // Return to the original connected-child page after the foreground service confirms arming.
            statusText.text = "Menyiapkan siaga kamera..."
            rootLayout.postDelayed({
                updateCameraStandbyButton()
                val armed = getSharedPreferences("parent_audio", MODE_PRIVATE)
                    .getBoolean("remote_camera_armed", false)
                statusText.text = if (armed) {
                    "Siaga kamera aktif di latar belakang."
                } else {
                    "Siaga kamera belum berhasil aktif. Periksa izin kamera dan notifikasi."
                }
            }, 1000)
        } catch (error: Exception) {
            statusText.text = "Gagal mengaktifkan siaga kamera: ${error.localizedMessage ?: "izin Android"}"
        }
    }

    private fun generateCode(): String {
        val random = SecureRandom()
        return (1..8).map { characters[random.nextInt(characters.length)] }.joinToString("")
    }

    private fun generatePermanentParentCode(): String {
        val random = SecureRandom()
        return (1..8).map { if (it == 1) ('1'.code + random.nextInt(9)).toChar() else ('0'.code + random.nextInt(10)).toChar() }.joinToString("")
    }

    private fun generateDeviceUuid(): String = java.util.UUID.randomUUID().toString()

    private fun showPermanentParentCode(code: String) {
        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
            .putString("pair_role", "parent")
            .remove("pair_code")
            .apply()
        ChildDeviceStatusWorker.cancel(this)
        currentRole = "parent"
        pendingPairingCode = code
        showPairingCodeScreen()
        codeText.text = code
        pairingInstructionText.text = "Kode Parent permanen. Masukkan kode ini pada setiap HP anak yang ingin dihubungkan."
        statusText.text = "Kode Parent tetap berlaku dan dapat digunakan untuk beberapa perangkat."
        listenForParentDevices(familyOwnerUid ?: auth.currentUser?.uid ?: return)
    }

    private fun createPermanentParentCode(uid: String, attempt: Int = 0) {
        if (attempt >= 8) {
            statusText.text = "Belum berhasil membuat kode unik. Coba lagi."
            return
        }
        val code = generatePermanentParentCode()
        val ref = db.collection("parentPairingCodes").document(code)
        db.runTransaction { transaction ->
            if (transaction.get(ref).exists()) false else {
                transaction.set(ref, mapOf("parentUid" to uid, "createdAt" to Timestamp.now()))
                true
            }
        }.addOnSuccessListener { created ->
            if (created) {
                db.collection("families").document(uid).set(
                    mapOf("parentCode" to code, "updatedAt" to Timestamp.now()),
                    com.google.firebase.firestore.SetOptions.merge()
                )
                getSharedPreferences("parent_audio", MODE_PRIVATE).edit().putString("parent_pairing_code", code).apply()
                showPermanentParentCode(code)
            } else createPermanentParentCode(uid, attempt + 1)
        }.addOnFailureListener { error ->
            statusText.text = "Gagal membuat kode Parent"
            Toast.makeText(this, error.localizedMessage ?: "Periksa koneksi dan izin Firestore.", Toast.LENGTH_LONG).show()
        }
    }

    private fun createPairingCode() {
        val uid = familyOwnerUid ?: auth.currentUser?.uid
        if (uid == null) {
            statusText.text = "Firebase belum terhubung!"
            return
        }
        statusText.text = "Memeriksa kode Parent permanen..."
        codeText.text = ""
        if (isFamilyMember()) {
            db.collection("families").document(uid).get()
                .addOnSuccessListener { family ->
                    val parentCode = family.getString("parentCode")
                    if (parentCode.isNullOrBlank()) {
                        statusText.text = "Kode Parent utama belum tersedia. Minta Pemilik membuka menu Tambah Anak."
                        return@addOnSuccessListener
                    }
                    getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                        .putString("parent_pairing_code", parentCode).apply()
                    showPermanentParentCode(parentCode)
                }
                .addOnFailureListener {
                    Toast.makeText(this, "Gagal membaca keluarga Pemilik.", Toast.LENGTH_LONG).show()
                }
            return
        }
        db.collection("parentPairingCodes").whereEqualTo("parentUid", uid).limit(1).get()
            .addOnSuccessListener { snapshots ->
                val existing = snapshots.documents.firstOrNull()
                if (existing != null) {
                    getSharedPreferences("parent_audio", MODE_PRIVATE).edit().putString("parent_pairing_code", existing.id).apply()
                    showPermanentParentCode(existing.id)
                } else createPermanentParentCode(uid)
            }
            .addOnFailureListener { error ->
                Toast.makeText(this, "Gagal memeriksa kode Parent: " + (error.localizedMessage ?: "periksa koneksi/Firebase"), Toast.LENGTH_LONG).show()
                Toast.makeText(this, error.localizedMessage ?: "Periksa aturan Firestore.", Toast.LENGTH_LONG).show()
            }
    }

    private fun listenForParentDevices(parentUid: String) {
        parentRosterListener?.remove()
        parentRosterListener = db.collection("pairings").whereEqualTo("parentUid", parentUid)
            .addSnapshotListener { snapshots, error ->
                if (error != null || snapshots == null || currentRole != "parent") return@addSnapshotListener
                var changed = false
                snapshots.documents.forEach { document ->
                    if (!document.getString("childUid").isNullOrBlank() && !childNames.containsKey(document.id)) {
                        childNames[document.id] = "Anak ${childNames.size + 1}"
                        childConnected[document.id] = true
                        listenForChild(document.id)
                        changed = true
                    }
                }
                if (changed) {
                    persistChildren()
                    if (selectedChildCode == null) selectedChildCode = childNames.keys.firstOrNull()
                    renderChildrenList()
                    updateSelectedChildButton()
                    statusText.text = "Perangkat anak baru berhasil terhubung."
                }
            }
    }

    private fun cancelPendingPairingCode() {
        pendingPairingCode = null
        showParentDashboard()
        statusText.text = "Kode Parent tetap tersimpan dan dapat digunakan kapan saja."
    }

    private fun renderChildAudioActivity(snapshot: DocumentSnapshot) {
        val now = System.currentTimeMillis()
        val staleAfterMs = 35_000L
        val liveTimestamp = snapshot.getTimestamp("liveAudioActivityAt")
            ?: snapshot.getTimestamp("audioActivityAt")
        val mp3Timestamp = snapshot.getTimestamp("mp3AudioActivityAt")
            ?: snapshot.getTimestamp("audioActivityAt")
        val liveAge = liveTimestamp?.toDate()?.time?.let { now - it }
        val mp3Age = mp3Timestamp?.toDate()?.time?.let { now - it }
        val liveFresh = liveAge != null && liveAge in -60_000L..staleAfterMs
        val mp3Fresh = mp3Age != null && mp3Age in -60_000L..staleAfterMs
        val liveAudioActive =
            snapshot.getBoolean("liveAudioActive") == true && liveFresh
        val mp3AudioActive =
            snapshot.getBoolean("mp3AudioActive") == true && mp3Fresh

        val activityLabel = when {
            liveAudioActive && mp3AudioActive -> "MP3 dan Audio Live sedang aktif"
            liveAudioActive -> "Audio Live sedang aktif"
            mp3AudioActive -> "MP3 sedang diputar"
            else -> "Tidak sedang memutar audio"
        }
        childAudioActivityText.setActivityState(
            activityLabel, liveAudioActive || mp3AudioActive
        )
        syncParentDriveBackupChildAudioGate()
    }

    private fun isChildAudioActivityActive(snapshot: DocumentSnapshot, now: Long): Boolean {
        val staleAfterMs = 35_000L
        val liveTimestamp = snapshot.getTimestamp("liveAudioActivityAt")
            ?: snapshot.getTimestamp("audioActivityAt")
        val mp3Timestamp = snapshot.getTimestamp("mp3AudioActivityAt")
            ?: snapshot.getTimestamp("audioActivityAt")
        val liveAge = liveTimestamp?.toDate()?.time?.let { now - it }
        val mp3Age = mp3Timestamp?.toDate()?.time?.let { now - it }
        val liveFresh = liveAge != null && liveAge in -60_000L..staleAfterMs
        val mp3Fresh = mp3Age != null && mp3Age in -60_000L..staleAfterMs
        return (snapshot.getBoolean("liveAudioActive") == true && liveFresh) ||
            (snapshot.getBoolean("mp3AudioActive") == true && mp3Fresh)
    }

    private fun syncParentDriveBackupChildAudioGate() {
        if (currentRole != "parent") return
        val now = System.currentTimeMillis()
        val active = childSnapshots.values.any { isChildAudioActivityActive(it, now) }
        if (active) {
            val paused = ParentDriveBackupMediaGate.pause(
                this, ParentDriveBackupMediaGate.REASON_CHILD_AUDIO
            )
            if (paused) parentDriveBackupPausedForChildAudio = true
        } else {
            ParentDriveBackupMediaGate.resume(
                this, ParentDriveBackupMediaGate.REASON_CHILD_AUDIO
            )
            parentDriveBackupPausedForChildAudio = false
        }
    }

    private fun notificationListenerAccessEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, "enabled_notification_listeners"
        ).orEmpty()
        val component = ComponentName(this, ChildNotificationListenerService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun updateChildNotificationPanel() {
        if (!this::childNotificationPanel.isInitialized || currentRole != "child") return
        val optedIn = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("child_notification_monitoring_enabled", false)
        val access = notificationListenerAccessEnabled()
        childNotificationPanel.text = when {
            !optedIn -> "🔔  PEMANTAUAN NOTIFIKASI\nNonaktif • Ketuk untuk membaca penjelasan dan mengaktifkan akses"
            access -> "🔔  PEMANTAUAN NOTIFIKASI AKTIF\nAkses Android sudah aktif • Notifikasi yang tampil akan dibagikan ke HP orang tua"
            else -> "🔔  PEMANTAUAN NOTIFIKASI\nPersetujuan tersimpan • Aktifkan akses SantetHP pada Pengaturan Android"
        }
        childNotificationPanel.setTextColor(
            if (optedIn && access) Color.rgb(28, 132, 86) else Color.rgb(35, 53, 88)
        )
    }

    private fun showChildNotificationConsent() {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (prefs.getBoolean("child_notification_monitoring_enabled", false)) {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Pengaturan akses notifikasi tidak tersedia.", Toast.LENGTH_LONG).show()
            }
            return
        }
        SantetHpDialogBuilder()
            .setTitle("Pemantauan semua notifikasi")
            .setView(popupInfoCards(listOf(
                "DATA YANG DIBAGIKAN" to "SantetHP dapat membaca nama aplikasi, judul, dan isi notifikasi yang ditampilkan Android pada HP ini, lalu menyimpannya agar dapat dilihat dari HP orang tua.",
                "PERHATIAN PRIVASI" to "Data dapat mencakup isi pesan dan kode verifikasi jika aplikasi menampilkannya. Jangan aktifkan jika Anda tidak setuju membagikan informasi tersebut.",
                "CARA MENGAKTIFKAN" to "Izin khusus harus diaktifkan secara manual melalui Pengaturan Android. Akses dapat dikelola kembali dari pengaturan tersebut."
            )))
            .setNegativeButton("Batal", null)
            .setPositiveButton("Saya setuju • Lanjutkan") { _, _ ->
                prefs.edit().putBoolean("child_notification_monitoring_enabled", true).apply()
                try {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this, "Pengaturan akses notifikasi tidak tersedia.", Toast.LENGTH_LONG).show()
                }
                updateChildNotificationPanel()
            }
            .show()
    }

    private fun galleryMediaPermissions(): Array<String> = when {
        android.os.Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        android.os.Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun hasGalleryMediaAccess(): Boolean =
        galleryMediaPermissions().any { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }

    private fun showChildMediaDetailPage(
        title: String,
        status: String,
        description: String,
        actionLabel: String,
        onAction: () -> Unit
    ) {
        if (currentRole != "child") return
        val page = SantetHpDialogBuilder()
            .setTitle(title)
            .setView(popupInfoCards(listOf(
                "STATUS SAAT INI" to status,
                "CARA KERJA" to description,
                "PRIVASI & KENDALI" to "Persetujuan fitur ini berdiri sendiri. Anda dapat mengaktifkan atau mencabutnya kapan saja dari HP anak."
            )))
            .setNegativeButton("Kembali", null)
            .setPositiveButton(actionLabel, null)
            .create()
        page.setOnShowListener {
            page.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                page.dismiss()
                onAction()
            }
        }
        page.show()
        page.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    private fun createChildMediaSettingCard(title: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = "$title\nMemuat status…"
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(36, 70, 56))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(15), dp(11), dp(15), dp(11))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.WHITE, Color.rgb(239, 247, 242))
            ).apply {
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(201, 222, 210))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(2), 0, dp(5)) }
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun updateChildGalleryPanel() {
        if (!this::childGalleryPanel.isInitialized || currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val enabled = prefs.getBoolean("child_gallery_sharing_enabled", false)
        val backupEnabled = prefs.getBoolean("child_drive_backup_consent", false)
        val mediaAccess = hasGalleryMediaAccess()
        val serverConfirmed = prefs.getBoolean("child_gallery_server_consent_confirmed", false)
        val galleryStatus = when {
            !enabled -> "BERBAGI GALERI: NONAKTIF"
            !mediaAccess -> "BERBAGI GALERI: IZIN FOTO/VIDEO BELUM TERSEDIA"
            !serverConfirmed -> "BERBAGI GALERI: MENUNGGU KONFIRMASI SERVER"
            else -> "BERBAGI GALERI: AKTIF"
        }
        val pendingBackupCount = if (backupEnabled) GalleryBackupTracker(this).pendingItems().size else 0
        val receiveEnabled = prefs.getBoolean("child_parent_media_receive_consent", false) &&
            prefs.getBoolean("child_parent_media_server_confirmed", false)
        val receiveStatus = if (receiveEnabled) {
            "PENERIMAAN DARI ORANG TUA: AKTIF • foto/video tersimpan otomatis setelah diterima"
        } else {
            "PENERIMAAN DARI ORANG TUA: NONAKTIF"
        }
        val backupStatus = when {
            !backupEnabled -> "BACKUP DRIVE: BELUM DISETUJUI"
            !hasFullGalleryMediaAccessForBackup() ->
                "BACKUP DRIVE: PERLU AKSES PENUH FOTO DAN VIDEO • aktifkan kembali izin Android"
            else ->
                "BACKUP DRIVE: PERSETUJUAN AKTIF • hanya file baru\nAntrean lokal: $pendingBackupCount file baru menunggu koneksi HP orang tua dan upload Drive"
        }
        val mediaAccessStatus = when {
            hasFullGalleryMediaAccessForBackup() -> "AKSES MEDIA ANDROID: PENUH • foto dan video"
            mediaAccess -> "AKSES MEDIA ANDROID: TERBATAS • media terpilih saja; backup perlu akses penuh"
            else -> "AKSES MEDIA ANDROID: BELUM DIBERIKAN"
        }
        childGalleryPanel.text = "🖼️  GALERI & MEDIA HP INI\n$mediaAccessStatus\nKetuk untuk membuka pilihan berbagi galeri, penerimaan media, dan backup Drive."
        childGalleryPanel.setTextColor(
            if (enabled && mediaAccess && serverConfirmed) Color.rgb(28, 132, 86) else Color.rgb(35, 53, 88)
        )
        childGallerySharingSetting.text = "🖼️  BERBAGI GALERI ANAK\n" +
            if (enabled && mediaAccess && serverConfirmed) "STATUS: AKTIF  •  Ketuk untuk detail" else "STATUS: NONAKTIF / PERLU TINDAKAN  •  Ketuk untuk detail"
        childMediaReceiveSetting.text = "📥  PENERIMAAN DARI HP ORANG TUA\n" +
            if (receiveEnabled) "STATUS: AKTIF  •  Ketuk untuk detail" else "STATUS: NONAKTIF  •  Ketuk untuk detail"
        childDriveBackupSetting.text = "☁️  BACKUP GOOGLE DRIVE\n" +
            when {
                !backupEnabled -> "STATUS: NONAKTIF  •  Ketuk untuk detail"
                !hasFullGalleryMediaAccessForBackup() -> "STATUS: PERLU AKSES PENUH  •  Ketuk untuk detail"
                else -> "STATUS: AKTIF  •  Ketuk untuk detail"
            }
    }

    private fun updateGalleryConsentOnServer(enabled: Boolean, onSaved: (() -> Unit)? = null) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val code = prefs.getString("pair_code", null)
        if (code.isNullOrBlank()) {
            prefs.edit().putBoolean("child_gallery_server_consent_confirmed", false).apply()
            updateChildGalleryPanel()
            Toast.makeText(this, "Kode pairing tidak ditemukan. Periksa status pasangan perangkat.", Toast.LENGTH_LONG).show()
            return
        }
        if (!enabled) {
            prefs.edit().putBoolean("child_gallery_server_consent_confirmed", false).apply()
            // Gallery browsing can be revoked while the separate Drive-backup
            // consent remains active; keep the transport only for that consent.
            if (!prefs.getBoolean("child_drive_backup_consent", false)) {
                stopChildGalleryP2p()
            }
        }
        db.collection("pairings").document(code).update(
            mapOf("gallerySharingEnabled" to enabled, "gallerySharingUpdatedAt" to Timestamp.now())
        ).addOnSuccessListener {
            prefs.edit().putBoolean("child_gallery_server_consent_confirmed", enabled).apply()
            if (enabled) onSaved?.invoke()
            updateChildGalleryPanel()
        }.addOnFailureListener { error ->
            prefs.edit().putBoolean("child_gallery_server_consent_confirmed", false).apply()
            updateChildGalleryPanel()
            Toast.makeText(this,
                "Status berbagi galeri belum tersimpan: ${error.localizedMessage ?: "periksa koneksi"}",
                Toast.LENGTH_LONG).show()
        }
    }

    private fun showChildMediaSettingsMenu() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val galleryEnabled = prefs.getBoolean("child_gallery_sharing_enabled", false)
        val galleryConfirmed = prefs.getBoolean("child_gallery_server_consent_confirmed", false)
        val galleryStatus = when {
            !galleryEnabled -> "NONAKTIF"
            !hasGalleryMediaAccess() -> "PERLU IZIN FOTO/VIDEO"
            !galleryConfirmed -> "MENUNGGU KONFIRMASI SERVER"
            else -> "AKTIF"
        }
        val receiveEnabled = prefs.getBoolean("child_parent_media_receive_consent", false) &&
            prefs.getBoolean("child_parent_media_server_confirmed", false)
        val backupEnabled = prefs.getBoolean("child_drive_backup_consent", false)
        val backupStatus = when {
            !backupEnabled -> "NONAKTIF"
            !hasFullGalleryMediaAccessForBackup() -> "PERLU AKSES PENUH FOTO/VIDEO"
            else -> "AKTIF"
        }
        val options = listOf(
            "🖼️  Berbagi Galeri Anak" to if (galleryEnabled && galleryConfirmed) {
                "Aktif • kelola media yang dapat dilihat orang tua"
            } else {
                "Nonaktif / perlu tindakan • buka detail pengaturan"
            },
            "📥  Penerimaan dari HP Ortu" to if (receiveEnabled) {
                "Aktif • foto/video kiriman disimpan ke galeri"
            } else {
                "Nonaktif • atur persetujuan penerimaan"
            },
            "☁️  Backup Google Drive" to if (backupEnabled && hasFullGalleryMediaAccessForBackup()) {
                "Aktif • hanya foto dan video baru"
            } else {
                "Nonaktif / perlu akses • atur backup Drive"
            }
        )
        val dialog = SantetHpDialogBuilder()
            .setTitle("GALERI & MEDIA HP INI")
            .setView(popupChoiceCards(options) { which ->
                when (which) {
                    0 -> showChildMediaDetailPage(
                        "Berbagi Galeri Anak", galleryStatus,
                        "Jika diaktifkan, HP orang tua yang sudah dipasangkan dapat melihat daftar foto dan video. Thumbnail ditampilkan lebih dulu; file asli dikirim saat dipilih.",
                        if (galleryEnabled) "Kelola persetujuan" else "Baca & aktifkan"
                    ) { showChildGalleryConsent() }
                    1 -> showChildMediaDetailPage(
                        "Penerimaan dari HP Ortu", if (receiveEnabled) "AKTIF" else "NONAKTIF",
                        "Jika diaktifkan, HP orang tua yang sudah dipasangkan dapat mengirim foto dan video ke HP ini. File yang diterima disimpan otomatis ke Galeri.",
                        if (receiveEnabled) "Kelola persetujuan" else "Baca & aktifkan"
                    ) { showChildParentMediaReceiveConsent() }
                    2 -> showChildMediaDetailPage(
                        "Backup Google Drive", backupStatus,
                        "Backup hanya memproses foto dan video baru setelah persetujuan diberikan. File lama dikecualikan. Upload dilakukan melalui koneksi HP orang tua dan akun Drive yang diotorisasi.",
                        if (backupEnabled) "Kelola persetujuan" else "Baca & aktifkan"
                    ) { showChildDriveBackupConsent() }
                }
            })
            .setNegativeButton("Tutup", null)
            .create()
        dialog.show()
    }

    private fun updateParentMediaReceiveConsentOnServer(enabled: Boolean) {
        val code = getSharedPreferences("parent_audio", MODE_PRIVATE).getString("pair_code", null)
        if (code.isNullOrBlank()) return
        db.collection("pairings").document(code).update(
            "parentMediaReceiveEnabled", enabled,
            "parentMediaReceiveUpdatedAt", Timestamp.now()
        ).addOnSuccessListener {
            val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            prefs.edit().putBoolean("child_parent_media_server_confirmed", enabled).apply()
            updateChildGalleryPanel()
            if (enabled) startChildGalleryP2pIfAllowed()
        }.addOnFailureListener { error ->
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("child_parent_media_server_confirmed", false)
                .putBoolean("child_parent_media_receive_consent", false).apply()
            updateChildGalleryPanel()
            Toast.makeText(this,
                "Persetujuan penerimaan belum tersimpan di server: ${error.localizedMessage ?: "periksa koneksi"}",
                Toast.LENGTH_LONG).show()
        }
    }

    private fun showChildParentMediaReceiveConsent() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val enabled = prefs.getBoolean("child_parent_media_receive_consent", false)
        val infoCards = if (enabled) listOf(
            "STATUS" to "Penerimaan foto dan video dari HP orang tua sedang aktif.",
            "CARA KERJA" to "File yang dikirim melalui perangkat yang sudah dipasangkan akan otomatis disimpan ke galeri HP ini tanpa persetujuan per file.",
            "KENDALI" to "Persetujuan dapat dicabut kapan saja dari HP anak."
        ) else listOf(
            "CARA KERJA" to "Jika diaktifkan, HP orang tua yang sudah dipasangkan dapat mengirim foto dan video ke HP ini.",
            "PENYIMPANAN" to "File otomatis disimpan ke Galeri setelah transfer selesai dan lolos pemeriksaan. Tidak ada persetujuan berulang untuk setiap file.",
            "KENDALI" to "Anda dapat menonaktifkan penerimaan kapan saja dari HP anak."
        )
        SantetHpDialogBuilder()
            .setTitle(if (enabled) "Penerimaan foto/video aktif" else "Izinkan penerimaan foto/video")
            .setView(popupInfoCards(infoCards))
            .setNegativeButton("Tutup", null)
            .setPositiveButton(if (enabled) "Cabut persetujuan" else "Saya setuju • Aktifkan") { _, _ ->
                if (enabled) {
                    prefs.edit().putBoolean("child_parent_media_receive_consent", false)
                        .putBoolean("child_parent_media_server_confirmed", false).apply()
                    updateParentMediaReceiveConsentOnServer(false)
                    if (!prefs.getBoolean("child_gallery_sharing_enabled", false) &&
                        !prefs.getBoolean("child_drive_backup_consent", false)
                    ) stopChildGalleryP2p()
                    updateChildGalleryPanel()
                    Toast.makeText(this, "Persetujuan penerimaan dari orang tua dicabut.", Toast.LENGTH_LONG).show()
                } else if (Build.VERSION.SDK_INT < 29 &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), PARENT_MEDIA_WRITE_PERMISSION)
                } else {
                    prefs.edit().putBoolean("child_parent_media_receive_consent", true)
                        .putBoolean("child_parent_media_server_confirmed", false).apply()
                    updateParentMediaReceiveConsentOnServer(true)
                    Toast.makeText(this, "Mengaktifkan penerimaan foto/video dari HP orang tua…", Toast.LENGTH_LONG).show()
                }
            }.show()
    }

    private fun showChildGalleryConsent() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val enabled = prefs.getBoolean("child_gallery_sharing_enabled", false)
        val backupEnabled = prefs.getBoolean("child_drive_backup_consent", false)
        val infoCards = if (enabled) listOf(
            "STATUS" to "Berbagi galeri dari HP ini sedang aktif untuk HP orang tua yang sudah dipasangkan.",
            "CARA KERJA" to "Thumbnail foto dan video ditampilkan lebih dulu. File asli atau kualitas HD baru dikirim saat orang tua memilih item.",
            "KENDALI" to "Anda dapat menghentikan berbagi kapan saja dari HP anak."
        ) else listOf(
            "CARA KERJA" to "Jika diaktifkan, daftar foto dan video dari HP ini dapat dilihat oleh HP orang tua yang sudah dipasangkan.",
            "PENGIRIMAN FILE" to "Thumbnail ditampilkan lebih dulu. File asli atau kualitas HD baru dikirim saat orang tua memilih item.",
            "KENDALI DAN PRIVASI" to "Berbagi galeri hanya berjalan setelah persetujuan diberikan dan dapat dihentikan kapan saja dari HP anak."
        )
        val dialog = SantetHpDialogBuilder()
            .setTitle(if (enabled) "Berbagi galeri sedang aktif" else "Persetujuan berbagi galeri")
            .setView(popupInfoCards(infoCards))
            .setNegativeButton("Tutup", null)
            .setNeutralButton("Pengaturan Backup Drive", null)
            .setPositiveButton(if (enabled) "Hentikan berbagi" else "Saya setuju • Lanjutkan") { _, _ ->
                if (enabled) {
                    prefs.edit().putBoolean("child_gallery_sharing_enabled", false).apply()
                    // Keep the P2P service running if the child separately
                    // consented to Google Drive backup.
                    if (!prefs.getBoolean("child_drive_backup_consent", false)) {
                        stopChildGalleryP2p()
                    }
                    updateGalleryConsentOnServer(false)
                    updateChildGalleryPanel()
                } else {
                    prefs.edit()
                        .putBoolean("child_gallery_sharing_enabled", true)
                        .putBoolean("child_gallery_server_consent_confirmed", false)
                        .apply()
                    updateChildGalleryPanel()
                    if (hasGalleryMediaAccess()) {
                        updateGalleryConsentOnServer(true) { startChildGalleryP2pIfAllowed() }
                    } else {
                        requestPermissions(galleryMediaPermissions(), GALLERY_MEDIA_PERMISSION)
                    }
                }
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dialog.dismiss()
                showChildDriveBackupConsent()
            }
        }
        dialog.show()
    }

    /**
     * Separate child-side consent for future automatic Drive backup. The complete
     * MediaStore snapshot is captured on IO before enabling the tracker, so media
     * already on the device is never added to the new-file upload queue.
     */
    /**
     * A complete backup baseline must see the full image and video library.
     * Android 14's selected-media permission is intentionally insufficient:
     * otherwise an older, previously unselected file could later look new.
     */
    private fun hasFullGalleryMediaAccessForBackup(): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun updateDriveBackupConsentOnServer(enabled: Boolean) {
        if (currentRole != "child") return
        val code = getSharedPreferences("parent_audio", MODE_PRIVATE).getString("pair_code", null)
        if (code.isNullOrBlank()) return
        db.collection("pairings").document(code)
            .update("driveBackupEnabled", enabled, "driveBackupUpdatedAt", Timestamp.now())
            .addOnFailureListener { error ->
                Toast.makeText(
                    this,
                    "Persetujuan backup tersimpan di HP ini, tetapi status server belum diperbarui: ${error.localizedMessage ?: "periksa koneksi"}",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun enableChildDriveBackupAfterPermission() {
        if (currentRole != "child") return
        if (!hasFullGalleryMediaAccessForBackup()) {
            Toast.makeText(this, "Backup belum diaktifkan. Izin penuh untuk foto dan video masih diperlukan.", Toast.LENGTH_LONG).show()
            updateChildGalleryPanel()
            return
        }
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        Toast.makeText(this, "Sedang mencatat galeri yang sudah ada sebagai batas awal backup…", Toast.LENGTH_LONG).show()
        activityScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val repository = GalleryMediaRepository(this@MainActivity)
                    GalleryBackupTracker(this@MainActivity).enableWithCompleteBaseline(repository)
                }
                prefs.edit().putBoolean("child_drive_backup_consent", true).apply()
                updateDriveBackupConsentOnServer(true)
                GalleryBackupDiscoveryWorker.schedule(this@MainActivity)
                // Backup consent keeps P2P ready without enabling parent gallery browsing.
                startChildGalleryP2pIfAllowed()
                updateChildGalleryPanel()
                Toast.makeText(this@MainActivity, "Persetujuan tersimpan. File lama dikecualikan dari antrean backup.", Toast.LENGTH_LONG).show()
                showChildDriveBackupConsent()
            } catch (error: Exception) {
                GalleryBackupTracker(this@MainActivity).disable()
                Toast.makeText(this@MainActivity, "Gagal mencatat batas awal galeri: ${error.localizedMessage ?: "coba lagi"}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showChildDriveBackupConsent() {
        if (currentRole != "child") return
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val enabled = prefs.getBoolean("child_drive_backup_consent", false)
        val message = if (enabled) {
            "Persetujuan backup foto dan video baru sedang aktif. File yang sudah ada sebelum persetujuan tidak dimasukkan ke antrean. File baru akan dikirim saat HP orang tua terhubung dan Google Drive telah diotorisasi. Anda dapat mencabut persetujuan kapan saja."
        } else {
            "Jika disetujui, hanya foto dan video yang ditambahkan SETELAH persetujuan ini yang akan dipersiapkan untuk backup ke Google Drive orang tua. Semua file lama tetap hanya tampil di Galeri Anak dan tidak akan diunggah. Persetujuan ini terpisah dari Berbagi Galeri dan dapat dicabut kapan saja. Pengiriman dilakukan melalui koneksi P2P dan hanya diunggah setelah akun Google Drive orang tua diotorisasi."
        }
        SantetHpDialogBuilder()
            .setTitle(if (enabled) "Persetujuan Backup Drive aktif" else "Persetujuan Backup Google Drive")
            .setMessage(message)
            .setNegativeButton("Tutup", null)
            .setPositiveButton(if (enabled) "Cabut persetujuan" else "Saya setuju • Catat file lama sebagai awal") { _, _ ->
                if (enabled) {
                    GalleryBackupTracker(this).disable()
                    WorkManager.getInstance(this).cancelUniqueWork("santethp_gallery_backup_discovery")
                    prefs.edit().putBoolean("child_drive_backup_consent", false).apply()
                    updateDriveBackupConsentOnServer(false)
                    if (!prefs.getBoolean("child_gallery_sharing_enabled", false)) {
                        stopChildGalleryP2p()
                    }
                    updateChildGalleryPanel()
                    Toast.makeText(this, "Persetujuan Backup Drive dicabut.", Toast.LENGTH_LONG).show()
                } else if (!hasFullGalleryMediaAccessForBackup()) {
                    val permissions = if (Build.VERSION.SDK_INT >= 33) {
                        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
                    } else {
                        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                    }
                    Toast.makeText(this, "Izinkan akses penuh foto dan video agar file lama dapat dikecualikan dengan aman.", Toast.LENGTH_LONG).show()
                    requestPermissions(permissions, BACKUP_MEDIA_PERMISSION)
                } else {
                    enableChildDriveBackupAfterPermission()
                }
            }
            .show()
    }

    private fun showGaleriBackupMenu() {
        if (currentRole != "parent") return
        val options = listOf(
            "Galeri Anak" to "Lihat foto dan video dari perangkat anak",
            "Kirim ke HP Anak" to "Pilih media untuk dikirim ke perangkat anak",
            "Backup Google Drive" to "Atur pencadangan foto dan video"
        )
        lateinit var dialog: AlertDialog
        dialog = SantetHpDialogBuilder().setTitle("Galeri & Backup")
            .setView(popupChoiceCards(options) { which ->
                // This dialog is created first and shown manually, so it is not
                // tracked by SantetHpDialogBuilder.show(). Dismiss it explicitly
                // before opening another screen or dialog to prevent it floating
                // above the full-screen gallery page.
                if (dialog.isShowing) dialog.dismiss()
                when (which) {
                    0 -> showParentGalleryStatus()
                    1 -> showSendMediaToChildInfo()
                    2 -> showGoogleDriveBackupSettings()
                }
            })
            .setNegativeButton("Tutup", null).create()
        dialog.show()
    }

    private fun showSendMediaToChildInfo() {
        if (currentRole != "parent") return
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            Toast.makeText(this, "Pilih HP anak terlebih dahulu.", Toast.LENGTH_LONG).show()
            return
        }
        if (childSnapshots[code]?.getBoolean("parentMediaReceiveEnabled") != true) {
            SantetHpDialogBuilder().setTitle("Penerimaan belum diaktifkan")
                .setMessage("Aktifkan dan setujui terlebih dahulu menu Penerimaan dari HP Orang Tua pada HP anak. Setelah aktif, foto/video dapat disimpan otomatis tanpa persetujuan per file.")
                .setPositiveButton("Mengerti", null).show()
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, PARENT_MEDIA_PICKER)
    }

    private fun startParentMediaTransfer(uri: Uri) {
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            statusText.text = "Pilih HP anak terlebih dahulu"
            return
        }
        if (childSnapshots[code]?.getBoolean("parentMediaReceiveEnabled") != true) {
            statusText.text = "Penerimaan dari orang tua sudah tidak aktif di HP anak"
            return
        }
        val backupWasActive = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("parent_drive_backup_service_active", false)
        closeParentGalleryPage()
        stopParentGalleryP2p()
        stopParentMediaTransfer()
        if (backupWasActive) {
            // Temporarily release the shared P2P transport; the backup service
            // retains its queue/token and will resume automatically after sending.
            parentDriveBackupPausedForMedia = true
            ParentDriveBackupMediaGate.pause(
                this, ParentDriveBackupMediaGate.REASON_PARENT_MEDIA_SEND
            )
        }
        parentSendStarted = false
        pendingParentSendUri = uri
        val resolver = contentResolver
        val mime = resolver.getType(uri).orEmpty()
        val name = try {
            resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null } ?: "SantetHP-" + System.currentTimeMillis()
        if (!mime.startsWith("image/") && !mime.startsWith("video/")) {
            statusText.text = "File yang dipilih bukan foto atau video"
            return
        }
        pendingParentSendName = name
        pendingParentSendMime = mime
        showMediaTransferStatus("Menghubungkan ke HP anak untuk mengirim $name", active = true)

        lateinit var manager: GalleryP2pManager
        val protocol = ParentToChildMediaProtocol(
            context = applicationContext,
            role = GalleryP2pManager.Role.PARENT,
            sendFrame = { bytes, binary -> manager.send(bytes, binary) },
            onStatus = { message ->
                runOnUiThread {
                    showMediaTransferStatus(message, active = !isMediaTransferFinished(message))
                    if (message.startsWith("Berhasil disimpan") ||
                        message.startsWith("HP anak gagal") ||
                        message.startsWith("HP anak menolak") ||
                        message.startsWith("Pengiriman gagal") ||
                        message.startsWith("Koneksi terputus")
                    ) {
                        rootLayout.postDelayed({ stopParentMediaTransfer() }, 1200)
                    }
                }
            }
        )
        parentSendProtocol = protocol
        manager = GalleryP2pManager(
            context = applicationContext,
            pairingCode = code,
            localRole = GalleryP2pManager.Role.PARENT,
            onState = { message ->
                runOnUiThread {
                    showMediaTransferStatus(message, active = !isMediaTransferFinished(message))
                    if (message.contains("jalur data aktif") && !parentSendStarted) {
                        parentSendStarted = true
                        val accepted = protocol.sendFromUri(uri, name, mime)
                        if (!accepted) {
                            statusText.text = "Transfer belum dapat dimulai"
                            rootLayout.postDelayed({ stopParentMediaTransfer() }, 1000)
                        }
                    } else if (message.contains("P2P gagal") || message.contains("gagal memulai") ||
                        message.contains("terputus") || message.contains("ditutup")
                    ) {
                        rootLayout.postDelayed({ stopParentMediaTransfer() }, 1500)
                    }
                }
            },
            onData = { bytes, binary -> protocol.onFrame(bytes, binary) }
        )
        parentSendP2pManager = manager
        if (backupWasActive) {
            // Let the service process its pause command before opening the send transport.
            rootLayout.postDelayed({ if (parentSendP2pManager === manager) manager.start() }, 350L)
        } else {
            manager.start()
        }
    }

    private fun stopParentMediaTransfer() {
        stopMediaStatusAnimation()
        parentSendProtocol?.close()
        parentSendProtocol = null
        parentSendP2pManager?.close()
        parentSendP2pManager = null
        parentSendStarted = false
        pendingParentSendUri = null
        if (parentDriveBackupPausedForMedia) {
            parentDriveBackupPausedForMedia = false
            ParentDriveBackupMediaGate.resume(
                this, ParentDriveBackupMediaGate.REASON_PARENT_MEDIA_SEND
            )
        }
    }

    private fun showGoogleDriveBackupSettings() {
        if (currentRole != "parent") return
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            Toast.makeText(this, "Pilih HP anak terlebih dahulu.", Toast.LENGTH_LONG).show()
            return
        }
        val childName = childNames[code] ?: "HP Anak"
        val childKey = MessageDigest.getInstance("SHA-256")
            .digest(code.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val backupPrefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val status = TextView(this).apply {
            text = if (googleDriveAccessToken.isNullOrBlank()) "Google Drive belum diotorisasi pada sesi aplikasi ini." else "Izin Google Drive diberikan pada sesi ini. Token akses hanya disimpan sementara di memori."
            textSize = 13f
            setTextColor(Color.rgb(55, 68, 92))
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        val statsView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(35, 53, 88))
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        val folderNameInput = EditText(this).apply {
            hint = "Nama folder anak di Google Drive"
            setSingleLine(true)
            setText(backupPrefs.getString("parent_drive_child_folder_name_$childKey", childName))
        }
        val wifiOnlyCheckBox = CheckBox(this).apply {
            text = "Backup hanya saat HP anak dan HP orang tua terhubung ke Wi-Fi"
            isChecked = childSnapshots[code]?.getBoolean("driveBackupWifiOnly") ?: true
            setTextColor(Color.rgb(35, 53, 88))
            textSize = 13f
        }
        var restoringWifiCheck = false
        fun refreshBackupStats() {
            val successful = backupPrefs.getInt("parent_drive_backup_success_count", 0)
            val failed = backupPrefs.getInt("parent_drive_backup_failed_count", 0)
            val active = backupPrefs.getBoolean("parent_drive_backup_service_active", false)
            val last = backupPrefs.getString("parent_drive_backup_last_result", null)
            statsView.text = "RINGKASAN BACKUP\\nBerhasil: $successful file   •   Gagal: $failed file\\nLayanan: " +
                (if (active) "AKTIF" else "TIDAK AKTIF") +
                (last?.let { "\\nTerakhir: $it" } ?: "")
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            addView(TextView(this@MainActivity).apply {
                text = "Perangkat: $childName"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.rgb(35, 53, 88))
            })
            addView(status)
            addView(statsView)
            addView(TextView(this@MainActivity).apply {
                text = "Nama folder khusus perangkat ini:"
                textSize = 12.5f
                setTextColor(Color.rgb(75, 88, 112))
            })
            addView(folderNameInput)
            addView(wifiOnlyCheckBox)
            addView(TextView(this@MainActivity).apply {
                text = "Backup hanya memasukkan foto dan video BARU setelah diaktifkan dan disetujui dari HP anak. File lama tetap hanya tampil di Galeri Anak dan tidak diunggah otomatis. Akun Google yang dipilih adalah akun Drive milik orang tua.\n\nSetelah akun terhubung, layanan backup berjalan di latar depan. Jika token Google kedaluwarsa, hubungkan ulang akun untuk melanjutkan antrean."
                textSize = 12.5f
                setTextColor(Color.rgb(75, 88, 112))
                setPadding(dp(4), dp(4), dp(4), dp(8))
            })
        }
        val dialog = SantetHpDialogBuilder().setTitle("Backup Google Drive")
            .setView(popupContentCard(content)).setPositiveButton("Hubungkan Google Drive", null)
            .setNegativeButton("Hentikan backup", null)
            .setNeutralButton("Simpan nama folder", null).create()
        val statsRefresh = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                refreshBackupStats()
                rootLayout.postDelayed(this, 1500L)
            }
        }
        dialog.setOnShowListener {
            refreshBackupStats()
            rootLayout.post(statsRefresh)
            dialog.setOnDismissListener { rootLayout.removeCallbacks(statsRefresh) }
            wifiOnlyCheckBox.setOnCheckedChangeListener { _, enabled ->
                if (restoringWifiCheck) return@setOnCheckedChangeListener
                val previous = !enabled
                backupPrefs.edit().putBoolean("drive_backup_wifi_only", enabled).apply()
                db.collection("pairings").document(code)
                    .update("driveBackupWifiOnly", enabled)
                    .addOnSuccessListener {
                        status.text = if (enabled) {
                            "Pengaturan tersimpan • backup menunggu Wi-Fi pada kedua HP."
                        } else {
                            "Pengaturan tersimpan • backup boleh memakai Wi-Fi atau data seluler."
                        }
                    }
                    .addOnFailureListener { error ->
                        restoringWifiCheck = true
                        wifiOnlyCheckBox.isChecked = previous
                        backupPrefs.edit().putBoolean("drive_backup_wifi_only", previous).apply()
                        restoringWifiCheck = false
                        status.text = "Pengaturan jaringan gagal disimpan: ${error.localizedMessage ?: "periksa koneksi"}"
                    }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val newName = folderNameInput.text.toString().trim()
                if (newName.isBlank() || newName.length > 80) {
                    folderNameInput.error = "Nama folder harus 1–80 karakter"
                    return@setOnClickListener
                }
                backupPrefs.edit()
                    .putString("parent_drive_child_folder_name_$childKey", newName)
                    .putBoolean("parent_drive_child_folder_rename_pending_$childKey", true)
                    .apply()
                val folderId = backupPrefs.getString("parent_drive_child_folder_id_$childKey", null)
                val token = googleDriveAccessToken
                if (!folderId.isNullOrBlank() && !token.isNullOrBlank()) {
                    status.text = "Mengubah nama folder Google Drive..."
                    Thread {
                        try {
                            GoogleDriveUploader(token).renameFolder(folderId, newName)
                            backupPrefs.edit().putBoolean("parent_drive_child_folder_rename_pending_$childKey", false).apply()
                            runOnUiThread { status.text = "Nama folder berhasil diubah menjadi: $newName" }
                        } catch (error: Exception) {
                            runOnUiThread { status.text = "Nama disimpan, tetapi perubahan Drive menunggu koneksi/otorisasi: ${error.localizedMessage ?: "coba lagi"}" }
                        }
                    }.start()
                } else {
                    status.text = "Nama folder disimpan. Nama ini akan digunakan saat folder anak dibuat atau backup berikutnya berjalan."
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                startService(Intent(this, ParentDriveBackupService::class.java).setAction(ParentDriveBackupService.ACTION_STOP))
                googleDriveAccessToken = null
                status.text = "Layanan backup dihentikan. Persetujuan di HP anak tetap tersimpan dan dapat dihubungkan kembali kapan saja."
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                status.text = "Meminta izin akses Google Drive..."
                val authorization = GoogleDriveAuthorization(this)
                googleDriveAuthorization = authorization
                authorization.authorize { token, error ->
                    runOnUiThread {
                        if (token.isNullOrBlank()) {
                            status.text = "Belum terhubung: ${error ?: "izin tidak diberikan"}"
                            googleDriveAccessToken = null
                        } else {
                            googleDriveAccessToken = token
                            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                                .putLong("parent_drive_backup_authorized_at", System.currentTimeMillis())
                                .putBoolean("parent_drive_backup_reauth_required", false)
                                .putString("parent_drive_backup_pair_code", code)
                                .putString("parent_drive_backup_child_name", folderNameInput.text.toString().trim().ifBlank { childName })
                                .putString("parent_drive_child_folder_name_$childKey", folderNameInput.text.toString().trim().ifBlank { childName })
                                .apply()
                            googleDriveBackupFolderId = null
                            status.text = "Izin Google Drive berhasil diberikan untuk sesi ini. Token tidak disimpan permanen."
                            Toast.makeText(this, "Izin Google Drive berhasil diberikan.", Toast.LENGTH_LONG).show()
                            if (childSnapshots[code]?.getBoolean("driveBackupEnabled") == true) {
                                // The gallery dialog owns a separate parent P2P session.
                                // Close it before the multi-child backup scheduler takes over.
                                if (isParentGalleryPageVisible()) {
                                    closeParentGalleryPage()
                                    stopParentGalleryP2p()
                                }
                                childSnapshots[code]?.let {
                                    maybeStartParentDriveBackupForChild(code, it)
                                }
                                status.text = "Google Drive terhubung. Antrean backup otomatis bergantian sedang disiapkan."
                            } else {
                                status.text = "Google Drive terhubung. Persetujuan backup belum aktif dari HP anak."
                            }
                        }
                    }
                }
            }
        }
        dialog.show()
    }
    private fun showParentGalleryStatus() {
        if (currentRole != "parent") return
        if (parentSendProtocol != null) {
            Toast.makeText(this, "Selesaikan pengiriman foto/video ke HP anak terlebih dahulu.", Toast.LENGTH_LONG).show()
            return
        }
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            Toast.makeText(this, "Pilih HP anak terlebih dahulu.", Toast.LENGTH_LONG).show()
            return
        }
        val backupServiceActive = getSharedPreferences("parent_audio", MODE_PRIVATE)
            .getBoolean("parent_drive_backup_service_active", false)
        if (backupServiceActive && parentDriveBackupBinder == null) {
            if (!parentDriveBackupBindRequested) {
                parentDriveBackupBindRequested = bindService(
                    Intent(this, ParentDriveBackupService::class.java),
                    parentDriveBackupConnection,
                    BIND_AUTO_CREATE
                )
                parentDriveBackupBound = parentDriveBackupBindRequested
            }
            Toast.makeText(this, "Menghubungkan Galeri Anak ke layanan backup bersama…", Toast.LENGTH_SHORT).show()
            return
        }
        val enabled = childSnapshots[code]?.getBoolean("gallerySharingEnabled") == true
        val backupEnabled = childSnapshots[code]?.getBoolean("driveBackupEnabled") == true
        val name = childNames[code] ?: "HP Anak"
        if (!enabled && !backupEnabled) {
            SantetHpDialogBuilder()
                .setTitle(if (enabled) "Galeri • " + name else "Backup Google Drive • " + name)
                .setMessage("Berbagi galeri belum diaktifkan dari HP anak. Minta anak membuka panel BERBAGI GALERI HP INI, membaca penjelasan, lalu menyetujui izin media Android.")
                .setPositiveButton("Mengerti", null)
                .show()
            return
        }

        stopParentGalleryP2p()
        val status = TextView(this).apply {
            text = "Menyiapkan koneksi P2P langsung…"
            textSize = 12.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(48, 83, 72))
            gravity = Gravity.CENTER_VERTICAL
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(241, 249, 244), Color.rgb(243, 248, 255))
            ).apply {
                cornerRadius = dp(13).toFloat()
                setStroke(dp(1), Color.rgb(207, 225, 218))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(8), dp(4), dp(8), dp(5)) }
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(7), dp(5), dp(14))
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(8))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(list)
        }
        val pageHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "Galeri • " + name
                textSize = 21f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.rgb(34, 91, 57))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@MainActivity).apply {
                text = "↻"
                textSize = 25f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(38, 119, 73))
                contentDescription = "Muat ulang galeri"
                setOnClickListener {
                    clearParentGalleryThumbnailViews()
                    list.removeAllViews()
                    parentGalleryMediaItems.clear()
                    parentGalleryThumbQueue.clear()
                    parentGalleryThumbInFlight = null
                    parentGalleryIndexRequested = if (parentGalleryUsingBackupService) parentDriveBackupBinder?.requestGalleryIndex() == true else parentGalleryProtocol?.requestIndex() == true
                    if (parentGalleryIndexRequested) status.text = "Meminta daftar foto dan video terbaru…"
                    else {
                        status.text = "Sesi P2P tidak aktif. Menghubungkan ulang galeri…"
                        closeParentGalleryPage()
                        rootLayout.post { showParentGalleryStatus() }
                    }
                }
            }, LinearLayout.LayoutParams(dp(42), dp(42)))
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(246, 251, 247))
            addView(pageHeader)
            addView(status)
            addView(filterRow)
            addView(scroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }
        page.tag = "santethp_parent_gallery_page"
        parentGalleryStatus = status
        parentGalleryList = list
        parentGalleryFilter = "Semua"
        parentGalleryFilterRow = filterRow
        parentGalleryGridScroll = scroll
        parentGalleryPreviewContent = null
        renderParentGalleryFilterTabs()
        // Mount the gallery as a true screen overlay above the entire dashboard,
        // not as the last child of the vertical dashboard layout. Close any older
        // in-app dialog window first so it cannot float above this page.
        dismissSantetDialogsForFullPage()
        parentGalleryPage?.let { oldPage ->
            (oldPage.parent as? ViewGroup)?.removeView(oldPage)
        }
        val host = findViewById<ViewGroup>(android.R.id.content)
        parentGalleryHost = host
        parentGalleryPage = page
        page.elevation = dp(24).toFloat()
        host.addView(page, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        if (backupServiceActive) {
            parentGalleryUsingBackupService = backupServiceActive
            parentDriveBackupBinder?.attachGalleryCallbacks(
                onMediaIndex = { items ->
                    runOnUiThread {
                        if (!isParentGalleryPageVisible()) return@runOnUiThread
                        list.removeAllViews()
                        parentGalleryRows.clear()
                        parentGalleryMediaItems.clear()
                        parentGalleryThumbQueue.clear()
                        parentGalleryThumbInFlight = null
                        parentGalleryIndexRequested = true
                        items.forEach { parentGalleryMediaItems[it.key] = it }
                        renderParentGalleryGrid()
                        requestNextParentGalleryThumbnail()
                        status.text = "Daftar diterima: " + items.size +
                            " media • mengambil thumbnail satu per satu"
                    }
                },
                onThumbnail = { key, bytes ->
                    runOnUiThread {
                        if (!isParentGalleryPageVisible()) return@runOnUiThread
                        if (bytes.isNotEmpty()) {
                            val cachedThumb = galleryThumbnailCacheFile(key)
                            try {
                                cachedThumb.parentFile?.mkdirs()
                                cachedThumb.writeBytes(bytes)
                                trimGalleryThumbnailCache()
                            } catch (_: Exception) {
                                // Keep the in-memory preview even if the local cache is full.
                            }
                            val bitmap = decodeGalleryThumbnail(bytes)
                            val image = parentGalleryRows[key]
                            if (bitmap != null) image?.setImageBitmap(bitmap)
                        }
                        if (parentGalleryThumbInFlight == key) parentGalleryThumbInFlight = null
                        requestNextParentGalleryThumbnail()
                    }
                },
                onStatus = { message ->
                    runOnUiThread {
                        if (isParentGalleryPageVisible()) status.text = message
                    }
                },
                onOriginalReady = { key, file, fileName, mime ->
                    runOnUiThread {
                        try {
                            val uri = saveGalleryOriginalToDevice(file, fileName, mime)
                            if (uri != null) {
                                getSharedPreferences("parent_gallery_cache", MODE_PRIVATE).edit()
                                    .putString(gallerySavedUriPreferenceKey(key), uri.toString()).apply()
                                status.text = "File asli tersimpan di galeri HP orang tua."
                                if (!openSavedGalleryMedia(uri, mime)) {
                                    Toast.makeText(this, "File tersimpan di galeri, tetapi tidak ada aplikasi untuk membukanya.", Toast.LENGTH_LONG).show()
                                }
                            }
                        } catch (error: Exception) {
                            file.delete()
                            status.text = "Gagal menyimpan file: " + (error.localizedMessage ?: "kesalahan")
                            Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onState = { message ->
                    runOnUiThread {
                        if (isParentGalleryPageVisible()) status.text = message
                        if (message.contains("jalur data aktif") &&
                            childSnapshots[code]?.getBoolean("gallerySharingEnabled") == true &&
                            !parentGalleryIndexRequested
                        ) {
                            parentGalleryIndexRequested = parentDriveBackupBinder?.requestGalleryIndex() == true
                        }
                        if (message.contains("terputus") || message.contains("ditutup") || message.contains("gagal")) {
                            status.text = message
                        }
                    }
                }
            )
            if (parentDriveBackupBinder?.openGallery(code, name) != true) {
                status.text = "Layanan backup belum siap membuka galeri. Coba muat ulang sebentar lagi."
            }
            parentGalleryProtocol = null
            parentGalleryP2pManager = null
        } else {
            parentGalleryUsingBackupService = false
            lateinit var manager: GalleryP2pManager
            lateinit var protocol: GalleryP2pGalleryProtocol
            protocol = GalleryP2pGalleryProtocol(
                context = this,
                role = GalleryP2pManager.Role.PARENT,
                sendFrame = { bytes, binary -> parentGalleryP2pManager?.send(bytes, binary) ?: false },
                onMediaIndex = { items ->
                    runOnUiThread {
                        if (!isParentGalleryPageVisible()) return@runOnUiThread
                        list.removeAllViews()
                        parentGalleryRows.clear()
                        parentGalleryMediaItems.clear()
                        parentGalleryThumbQueue.clear()
                        parentGalleryThumbInFlight = null
                        parentGalleryIndexRequested = true
                        items.forEach { parentGalleryMediaItems[it.key] = it }
                        renderParentGalleryGrid()
                        requestNextParentGalleryThumbnail()
                        status.text = "Daftar diterima: " + items.size +
                            " media • mengambil thumbnail satu per satu"
                    }
                },
                onThumbnail = { key, bytes ->
                    runOnUiThread {
                        if (!isParentGalleryPageVisible()) return@runOnUiThread
                        if (bytes.isNotEmpty()) {
                            val cachedThumb = galleryThumbnailCacheFile(key)
                            try {
                                cachedThumb.parentFile?.mkdirs()
                                cachedThumb.writeBytes(bytes)
                                trimGalleryThumbnailCache()
                            } catch (_: Exception) {
                                // Keep the in-memory preview even if the local cache is full.
                            }
                            val bitmap = decodeGalleryThumbnail(bytes)
                            val image = parentGalleryRows[key]
                            if (bitmap != null) image?.setImageBitmap(bitmap)
                        }
                        if (parentGalleryThumbInFlight == key) parentGalleryThumbInFlight = null
                        requestNextParentGalleryThumbnail()
                    }
                },
                onStatus = { message ->
                    runOnUiThread {
                        if (isParentGalleryPageVisible()) status.text = message
                    }
                },
                canReceiveBackup = { !googleDriveAccessToken.isNullOrBlank() },
                onBackupFileReady = { key, file, fileName, mime, complete ->
                    val accessToken = googleDriveAccessToken
                    if (accessToken.isNullOrBlank()) {
                        file.delete()
                        runOnUiThread {
                            status.text = "File baru sudah diterima, tetapi akun Google Drive belum dihubungkan. Antrean anak tetap menunggu."
                            complete(false)
                        }
                    } else {
                        Thread {
                            try {
                                val uploader = GoogleDriveUploader(accessToken)
                                val folderId = googleDriveBackupFolderId ?: uploader.ensureBackupFolder().also {
                                    googleDriveBackupFolderId = it
                                }
                                uploader.uploadFile(
                                    file, fileName, mime, folderId, stableKey = key,
                                    progress = GoogleDriveUploader.ProgressListener { sent, total ->
                                        runOnUiThread {
                                            if (isParentGalleryPageVisible()) {
                                                status.text = "Mengunggah ke Google Drive: " +
                                                    android.text.format.Formatter.formatFileSize(this, sent) +
                                                    " / " + android.text.format.Formatter.formatFileSize(this, total)
                                            }
                                        }
                                    }
                                )
                                file.delete()
                                runOnUiThread {
                                    status.text = "Backup berhasil diunggah ke Google Drive: $fileName"
                                    complete(true)
                                }
                            } catch (error: Exception) {
                                file.delete()
                                runOnUiThread {
                                    status.text = "Upload Drive gagal: ${error.localizedMessage ?: "coba hubungkan ulang akun Google"}"
                                    complete(false)
                                }
                            }
                        }.start()
                    }
                },
                onOriginalReady = { key, file, fileName, mime ->
                    runOnUiThread {
                        try {
                            val uri = saveGalleryOriginalToDevice(file, fileName, mime)
                            if (uri != null) {
                                getSharedPreferences("parent_gallery_cache", MODE_PRIVATE).edit()
                                    .putString(gallerySavedUriPreferenceKey(key), uri.toString()).apply()
                                status.text = "File asli tersimpan di galeri HP orang tua."
                                if (!openSavedGalleryMedia(uri, mime)) {
                                    Toast.makeText(this, "File tersimpan di galeri, tetapi tidak ada aplikasi untuk membukanya.", Toast.LENGTH_LONG).show()
                                }
                            }
                        } catch (error: Exception) {
                            file.delete()
                            status.text = "Gagal menyimpan file: " + (error.localizedMessage ?: "kesalahan")
                            Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            )
            parentGalleryProtocol = protocol
            manager = GalleryP2pManager(
                context = this,
                pairingCode = code,
                localRole = GalleryP2pManager.Role.PARENT,
                onState = { message ->
                    runOnUiThread {
                        if (isParentGalleryPageVisible()) status.text = message
                        if (message.contains("jalur data aktif")) {
                            if (childSnapshots[code]?.getBoolean("gallerySharingEnabled") == true &&
                                !parentGalleryIndexRequested
                            ) {
                                parentGalleryIndexRequested = protocol.requestIndex()
                            }
                            if (childSnapshots[code]?.getBoolean("driveBackupEnabled") == true &&
                                !googleDriveAccessToken.isNullOrBlank()
                            ) {
                                protocol.requestNextBackup()
                            }
                        }
                        if (message.contains("terputus") || message.contains("ditutup") || message.contains("gagal")) {
                            protocol.cancelOriginal()
                        }
                    }
                },
                onData = { bytes, binary -> protocol.onFrame(bytes, binary) }
            )
            parentGalleryP2pManager = manager
            manager.start()
        }

    }

    private fun isParentGalleryPageVisible(): Boolean =
        parentGalleryPage?.parent === parentGalleryHost && parentGalleryPage?.visibility == View.VISIBLE

    private fun closeParentGalleryPage() {
        clearParentGalleryThumbnailViews()
        parentGalleryPage?.let { page ->
            page.removeAllViews()
            (page.parent as? ViewGroup)?.removeView(page)
        }
        parentGalleryHost = null
        parentGalleryPage = null
        parentGalleryGridScroll = null
        parentGalleryPreviewContent = null
        parentGalleryStatus = null
        parentGalleryList = null
        parentGalleryFilterRow = null
        if (parentGalleryUsingBackupService) {
            parentDriveBackupBinder?.closeGallery()
            parentGalleryUsingBackupService = false
        } else {
            stopParentGalleryP2p()
        }
        showParentDashboard()
    }

    private fun showParentGalleryPreview(item: GalleryP2pGalleryProtocol.RemoteMedia) {
        val page = parentGalleryPage ?: return
        val grid = parentGalleryGridScroll ?: return
        parentGalleryPreviewContent?.let { page.removeView(it) }
        grid.visibility = View.GONE
        val preview = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
            setBackgroundColor(Color.rgb(246, 251, 247))
        }
        preview.addView(TextView(this).apply {
            text = item.name
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(40, 83, 53))
            setPadding(0, 0, 0, dp(10))
        })
        preview.addView(ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.rgb(231, 241, 233))
            val cached = galleryThumbnailCacheFile(item.key)
            if (item.kind == "VIDEO") setImageResource(android.R.drawable.ic_media_play)
            else if (cached.isFile) decodeGalleryThumbnail(cached)?.let { setImageBitmap(it) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        preview.addView(TextView(this).apply {
            text = (if (item.kind == "VIDEO") "Video" else "Foto") + " • " +
                android.text.format.Formatter.formatFileSize(this@MainActivity, item.sizeBytes)
            textSize = 12f
            setTextColor(Color.rgb(83, 111, 88))
            setPadding(0, dp(10), 0, dp(10))
        })
        preview.addView(Button(this).apply {
            text = "Unduh HD & simpan"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.rgb(42, 132, 78))
                cornerRadius = dp(13).toFloat()
            }
            setOnClickListener { requestParentGalleryOriginal(item) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        page.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        parentGalleryPreviewContent = preview
    }

    private fun requestParentGalleryOriginal(item: GalleryP2pGalleryProtocol.RemoteMedia) {
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "Simpan langsung ke galeri memerlukan Android 10 atau lebih baru.", Toast.LENGTH_LONG).show()
        } else if (item.sizeBytes <= 0 || item.sizeBytes > 200L * 1024L * 1024L) {
            Toast.makeText(this, "File kosong atau lebih besar dari batas transfer 200 MB.", Toast.LENGTH_LONG).show()
        } else {
            val prefs = getSharedPreferences("parent_gallery_cache", MODE_PRIVATE)
            val prefKey = gallerySavedUriPreferenceKey(item.key)
            val savedText = prefs.getString(prefKey, null)
            val savedUri = savedText?.let { Uri.parse(it) }
            val exists = if (savedUri != null) try {
                contentResolver.openFileDescriptor(savedUri, "r")?.use { true } ?: false
            } catch (_: Exception) { false } else false
            if (exists && savedUri != null) openSavedGalleryMedia(savedUri, item.mime)
            else {
                if (savedText != null) prefs.edit().remove(prefKey).apply()
                val requested = if (parentGalleryUsingBackupService)
                    parentDriveBackupBinder?.requestGalleryOriginal(item.key) == true
                else parentGalleryProtocol?.requestOriginal(item.key) == true
                if (!requested) Toast.makeText(this, "Permintaan unduh belum terkirim. Periksa koneksi P2P.", Toast.LENGTH_LONG).show()
                else parentGalleryStatus?.text = "Meminta file asli: " + item.name
            }
        }
    }

    private fun renderParentGalleryFilterTabs() {
        val row = parentGalleryFilterRow ?: return
        row.removeAllViews()
        listOf("Semua", "Foto", "Video").forEach { filter ->
            val tab = TextView(this).apply {
                text = filter
                textSize = 12.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                val selected = parentGalleryFilter == filter
                setTextColor(if (selected) Color.rgb(33, 83, 48) else Color.rgb(67, 104, 73))
                setPadding(dp(17), dp(9), dp(17), dp(9))
                background = GradientDrawable().apply {
                    setColor(if (selected) Color.rgb(210, 235, 214) else Color.rgb(248, 252, 248))
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), if (selected) Color.rgb(189, 220, 194) else Color.rgb(207, 228, 211))
                }
            }
            tab.layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { setMargins(dp(3), 0, dp(3), 0) }
            tab.setOnClickListener {
                parentGalleryFilter = filter
                renderParentGalleryFilterTabs()
                renderParentGalleryGrid()
            }
            row.addView(tab)
        }
    }

    private fun galleryThumbnailDecodeOptions(width: Int, height: Int): BitmapFactory.Options {
        var sampleSize = 1
        val largestEdge = maxOf(width, height)
        while (largestEdge / sampleSize > 144) sampleSize *= 2
        return BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
            inDither = true
        }
    }

    // Gallery tiles are small; decode a reduced RGB_565 bitmap instead of
    // retaining full-size thumbnails for every item in the ScrollView.
    private fun decodeGalleryThumbnail(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            galleryThumbnailDecodeOptions(bounds.outWidth, bounds.outHeight)
        )
    }

    private fun decodeGalleryThumbnail(file: File): Bitmap? {
        if (!file.isFile || file.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeFile(
            file.absolutePath,
            galleryThumbnailDecodeOptions(bounds.outWidth, bounds.outHeight)
        )
    }

    private fun clearParentGalleryThumbnailViews() {
        parentGalleryRows.values.forEach { image -> image.setImageDrawable(null) }
        parentGalleryRows.clear()
        parentGalleryPreviewContent?.let { preview ->
            for (index in 0 until preview.childCount) {
                (preview.getChildAt(index) as? ImageView)?.setImageDrawable(null)
            }
        }
    }

    private fun renderParentGalleryGrid() {
        val list = parentGalleryList ?: return
        clearParentGalleryThumbnailViews()
        list.removeAllViews()
        val items = parentGalleryMediaItems.values.filter {
            parentGalleryFilter == "Semua" ||
                (parentGalleryFilter == "Foto" && it.kind != "VIDEO") ||
                (parentGalleryFilter == "Video" && it.kind == "VIDEO")
        }
        if (items.isEmpty()) {
            list.addView(TextView(this).apply {
                text = if (parentGalleryMediaItems.isEmpty()) "Belum ada foto atau video yang dapat dibagikan." else "Belum ada media pada kategori ini."
                textSize = 13f
                setTextColor(Color.rgb(91, 122, 98))
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(36), dp(18), dp(36))
            })
            return
        }
        val widthDp = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
        val tileWidth = ((widthDp - 52) / 3).coerceAtLeast(86)
        var gridRow: LinearLayout? = null
        items.forEachIndexed { index, item ->
            if (index % 3 == 0) {
                gridRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP }
                list.addView(gridRow)
            }
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.rgb(231, 242, 233))
                layoutParams = FrameLayout.LayoutParams(-1, -1)
            }
            val tile = FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    setColor(Color.rgb(255, 255, 255))
                    cornerRadius = dp(9).toFloat()
                    setStroke(dp(1), Color.rgb(205, 226, 209))
                }
                clipToOutline = true
                addView(image)
                if (item.kind == "VIDEO") {
                    addView(TextView(this@MainActivity).apply {
                        text = "▶ VIDEO"; textSize = 9f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(Color.WHITE); gravity = Gravity.CENTER
                        setPadding(dp(6), dp(4), dp(6), dp(4))
                        background = GradientDrawable().apply {
                            setColor(Color.argb(205, 5, 25, 18)); cornerRadius = dp(8).toFloat()
                        }
                        layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
                            .apply { setMargins(0, 0, dp(5), dp(5)) }
                    })
                }
                layoutParams = LinearLayout.LayoutParams(dp(tileWidth), dp(tileWidth))
                    .apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
            }
            tile.setOnClickListener { showParentGalleryPreview(item) }
            gridRow?.addView(tile)
            parentGalleryRows[item.key] = image
            val cached = galleryThumbnailCacheFile(item.key)
            if (cached.isFile && cached.length() > 0) {
                val bitmap = decodeGalleryThumbnail(cached)
                if (bitmap != null) image.setImageBitmap(bitmap) else parentGalleryThumbQueue.addLast(item.key)
            } else parentGalleryThumbQueue.addLast(item.key)
        }
    }

    private fun requestNextParentGalleryThumbnail() {
        if (parentGalleryThumbInFlight != null || !isParentGalleryPageVisible()) return
        val next = parentGalleryThumbQueue.removeFirstOrNull() ?: return
        parentGalleryThumbInFlight = next
        val requested = if (parentGalleryUsingBackupService) {
            parentDriveBackupBinder?.requestGalleryThumbnail(next) == true
        } else {
            parentGalleryProtocol?.requestThumbnail(next) == true
        }
        if (!requested) {
            parentGalleryThumbInFlight = null
            parentGalleryThumbQueue.addFirst(next)
            parentGalleryStatus?.text = "Koneksi belum siap mengirim thumbnail. Ketuk Muat ulang setelah P2P tersambung."
        }
    }

    private fun gallerySavedUriPreferenceKey(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hash = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "media_" + hash
    }

    private fun openSavedGalleryMedia(uri: Uri, mime: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return try {
            startActivity(Intent.createChooser(intent, "Buka media"))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun trimGalleryThumbnailCache(maxBytes: Long = 40L * 1024L * 1024L) {
        val directory = File(cacheDir, "gallery-thumbnails")
        val files = directory.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    private fun galleryThumbnailCacheFile(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
        val fileKey = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val directory = File(cacheDir, "gallery-thumbnails")
        if (!directory.exists()) directory.mkdirs()
        return File(directory, fileKey + ".jpg")
    }

    private fun saveGalleryOriginalToDevice(file: File, name: String, mime: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) {
            file.delete()
            throw IllegalStateException("Simpan ke galeri memerlukan Android 10 atau lebih baru")
        }
        val safeName = name.substringAfterLast('/').replace(Regex("[\\\\/:*?\\\"<>|]"), "_")
            .ifBlank { "SantetHP-media" }
        val isVideo = mime.startsWith("video/")
        val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, if (isVideo) "Movies/SantetHP" else "Pictures/SantetHP")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore tidak dapat membuat file galeri")
        try {
            val output = contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Tidak dapat membuka tujuan penyimpanan")
            output.use { stream -> file.inputStream().use { input -> input.copyTo(stream) } }
            val finalized = contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            if (finalized <= 0) throw IllegalStateException("File belum dapat dipublikasikan ke galeri")
            file.delete()
            return uri
        } catch (error: Exception) {
            contentResolver.delete(uri, null, null)
            throw error
        }
    }

    private fun stopParentGalleryP2p() {
        parentGalleryProtocol?.close()
        parentGalleryProtocol = null
        parentGalleryP2pManager?.close()
        parentGalleryP2pManager = null
        parentGalleryThumbQueue.clear()
        parentGalleryThumbInFlight = null
        parentGalleryIndexRequested = false
        parentGalleryRows.clear()
    }

    private fun showChildNotificationsDialog() {
        if (currentRole != "parent") return
        val code = selectedChildCode
        if (code.isNullOrBlank()) {
            Toast.makeText(this, "Pilih HP anak terlebih dahulu.", Toast.LENGTH_LONG).show()
            return
        }
        notificationHistoryListener?.remove()
        notificationPairingStatusListener?.remove()
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val listenerStatus = TextView(this).apply {
            text = "Memeriksa koneksi pemantauan notifikasi HP anak…"
            textSize = 11.5f
            setTextColor(Color.rgb(91, 112, 132))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.rgb(241, 247, 253))
                setStroke(dp(1), Color.rgb(211, 224, 240))
            }
        }
        var serverListenerConnected = false
        var serverListenerUpdatedText: String? = null
        var latestNotificationReceivedAt: java.util.Date? = null
        fun refreshNotificationServiceStatus() {
            val recentNotification = latestNotificationReceivedAt?.takeIf {
                System.currentTimeMillis() - it.time <= 10 * 60 * 1000L
            }
            listenerStatus.text = when {
                serverListenerConnected ->
                    "LAYANAN NOTIFIKASI TERHUBUNG" +
                        (serverListenerUpdatedText?.let { " • diperbarui " + it } ?: "")
                recentNotification != null -> {
                    val recentText = java.text.SimpleDateFormat(
                        "HH:mm:ss", java.util.Locale("id", "ID")
                    ).format(recentNotification)
                    "LAYANAN NOTIFIKASI TERDETEKSI AKTIF • notifikasi terbaru " + recentText
                }
                serverListenerUpdatedText != null ->
                    "LAYANAN NOTIFIKASI TIDAK TERHUBUNG • status terakhir " +
                        serverListenerUpdatedText
                else ->
                    "BELUM ADA KONFIRMASI LAYANAN • buka SantetHP di HP anak dan tunggu beberapa saat"
            }
            listenerStatus.setTextColor(
                if (serverListenerConnected || recentNotification != null)
                    Color.rgb(28, 132, 86)
                else Color.rgb(151, 91, 35)
            )
        }
        list.addView(listenerStatus)
        val filterButton = Button(this).apply {
            text = "PILIH APLIKASI YANG DITAMPILKAN"
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.rgb(25, 91, 67))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            letterSpacing = 0.025f
            gravity = android.view.Gravity.CENTER
            minHeight = dp(46)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(248, 253, 249), Color.rgb(232, 246, 237))
            ).apply {
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(164, 205, 177))
            }
            elevation = dp(1).toFloat()
            setOnClickListener { showNotificationAppFilter(code) }
        }
        list.addView(filterButton)
        notificationPairingStatusListener = db.collection("pairings").document(code)
            .addSnapshotListener { pairing, statusError ->
                if (statusError != null) {
                    listenerStatus.text = "Status layanan notifikasi belum dapat diperiksa. Periksa koneksi HP anak."
                    return@addSnapshotListener
                }
                serverListenerConnected =
                    pairing?.getBoolean("notificationListenerConnected") == true
                val updatedAt = pairing?.getTimestamp("notificationListenerUpdatedAt")
                serverListenerUpdatedText = updatedAt?.toDate()?.let {
                    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("id", "ID")).format(it)
                }
                refreshNotificationServiceStatus()
            }
        val scroll = ScrollView(this).apply {
            addView(list)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(460)
            )
        }
        val dialog = SantetHpDialogBuilder()
            .setTitle("Notifikasi • ${childNames[code] ?: "HP Anak"}")
            .setView(scroll)
            .setNegativeButton("Tutup", null)
            .setNeutralButton("Hapus riwayat", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                SantetHpDialogBuilder()
                    .setTitle("Hapus semua riwayat?")
                    .setMessage("Notifikasi yang tersimpan untuk perangkat ini akan dihapus permanen.")
                    .setNegativeButton("Batal", null)
                    .setPositiveButton("Hapus") { _, _ -> clearChildNotificationHistory(code) }
                    .show()
            }
        }
        notificationHistoryListener = db.collection("pairings").document(code)
            .collection("notifications")
            .orderBy("postedAt", com.google.firebase.firestore.Query.Direction.DESCENDING)
            .limit(100)
            .addSnapshotListener { snapshot, error ->
                list.removeAllViews()
                // Re-add fixed controls after rebuilding the live notification history.
                // The history snapshot refresh clears all views, so keep the filter button visible.
                list.addView(listenerStatus)
                list.addView(filterButton)
                if (error != null) {
                    list.addView(TextView(this).apply {
                        text = "Gagal memuat notifikasi: ${error.localizedMessage ?: "periksa aturan Firestore"}"
                        textSize = 12f
                        setTextColor(Color.rgb(170, 55, 55))
                    })
                    return@addSnapshotListener
                }
                val documents = snapshot?.documents.orEmpty()
                latestNotificationReceivedAt = documents
                    .mapNotNull { it.getTimestamp("postedAt")?.toDate() }
                    .maxByOrNull { it.time }
                refreshNotificationServiceStatus()
                val lastReadPrefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
                val lastReadAt = lastReadPrefs.getLong("notification_last_read_$code", 0L)
                val unreadCount = documents.count { document ->
                    (document.getTimestamp("postedAt")?.toDate()?.time ?: 0L) > lastReadAt
                }
                if (selectedChildCode == code) updateNotificationBadge(unreadCount)
                val newestPostedAt = documents.mapNotNull { it.getTimestamp("postedAt")?.toDate()?.time }.maxOrNull()
                if (newestPostedAt != null) {
                    lastReadPrefs.edit().putLong("notification_last_read_$code", newestPostedAt).apply()
                    if (selectedChildCode == code) updateNotificationBadge(0)
                }
                if (documents.isEmpty()) {
                    list.addView(TextView(this).apply {
                        text = "Belum ada notifikasi baru. SantetHP hanya menyimpan notifikasi yang muncul setelah pemantauan aktif; riwayat sebelumnya tidak diimpor."
                        textSize = 12.5f
                        setTextColor(Color.rgb(91, 112, 132))
                        gravity = Gravity.CENTER
                        setLineSpacing(dp(3).toFloat(), 1f)
                        setPadding(dp(14), dp(22), dp(14), dp(22))
                        background = GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            intArrayOf(Color.rgb(248, 251, 255), Color.rgb(241, 247, 253))
                        ).apply {
                            cornerRadius = dp(13).toFloat()
                            setStroke(dp(1), Color.rgb(211, 224, 240))
                        }
                    })
                    return@addSnapshotListener
                }
                val formatter = java.text.SimpleDateFormat("dd MMM yyyy, HH:mm:ss", java.util.Locale("id", "ID"))
                documents.forEach { document ->
                    val appName = document.getString("appName") ?: document.getString("packageName") ?: "Aplikasi"
                    val title = document.getString("title").orEmpty()
                    val body = document.getString("text").orEmpty()
                    if (title.isBlank() && body.isBlank()) return@forEach
                    val timestamp = document.getTimestamp("postedAt")
                    val whenText = timestamp?.toDate()?.let { formatter.format(it) } ?: "Waktu tidak tersedia"
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(11), dp(9), dp(11), dp(9))
                        background = GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            intArrayOf(Color.rgb(248, 251, 255), Color.rgb(237, 245, 255))
                        ).apply {
                            cornerRadius = dp(13).toFloat()
                            setStroke(dp(1), Color.rgb(177, 202, 238))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(3), 0, dp(3)) }
                    }
                    card.addView(TextView(this).apply {
                        text = appName
                        textSize = 12f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(Color.rgb(51, 76, 132))
                    })
                    if (title.isNotBlank()) card.addView(TextView(this).apply {
                        text = title
                        textSize = 13f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(Color.rgb(35, 47, 72))
                        setPadding(0, dp(4), 0, 0)
                    })
                    if (body.isNotBlank()) card.addView(TextView(this).apply {
                        text = body
                        textSize = 12f
                        setTextColor(Color.rgb(62, 73, 94))
                        setPadding(0, dp(3), 0, 0)
                    })
                    card.addView(TextView(this).apply {
                        text = whenText
                        textSize = 10.5f
                        setTextColor(Color.rgb(120, 130, 148))
                        setPadding(0, dp(7), 0, 0)
                    })
                    list.addView(card)
                }
            }
        dialog.setOnDismissListener {
            notificationHistoryListener?.remove()
            notificationHistoryListener = null
            notificationPairingStatusListener?.remove()
            notificationPairingStatusListener = null
        }
        dialog.show()
    }

    private fun showNotificationAppFilter(code: String) {
        val pairingRef = db.collection("pairings").document(code)
        val knownApps = linkedMapOf(
            "WhatsApp" to "com.whatsapp",
            "WhatsApp Business" to "com.whatsapp.w4b",
            "Telegram" to "org.telegram.messenger",
            "Instagram" to "com.instagram.android",
            "Facebook" to "com.facebook.katana",
            "Messenger" to "com.facebook.orca",
            "TikTok" to "com.zhiliaoapp.musically",
            "Gmail" to "com.google.android.gm",
            "YouTube" to "com.google.android.youtube",
            "Chrome" to "com.android.chrome",
            "SMS Google" to "com.google.android.apps.messaging",
            "SMS bawaan Android" to "com.android.mms",
            "Telepon Google" to "com.google.android.dialer"
        )
        pairingRef.collection("notifications").limit(300).get()
            .addOnSuccessListener { history ->
                val options = linkedMapOf<String, String>()
                knownApps.forEach { (name, packageName) -> options[packageName] = name }
                history.documents.forEach { document ->
                    val packageName = document.getString("packageName") ?: return@forEach
                    val appName = document.getString("appName") ?: packageName
                    options[packageName] = appName
                }
                pairingRef.get().addOnSuccessListener { pairing ->
                    val configured = pairing.get("notificationAllowedPackages") as? List<*>
                    val allAllowed = configured.isNullOrEmpty()
                    // Show friendly app names only; package IDs stay internal for filtering.
                    val appEntries = options.entries.sortedBy { it.value.lowercase(java.util.Locale.ROOT) }
                    val selected = appEntries.map { entry ->
                        allAllowed || entry.key in configured.orEmpty()
                    }.toBooleanArray()
                    val labels = appEntries.map { it.value }.toTypedArray()
                    if (labels.isEmpty()) {
                        Toast.makeText(this, "Belum ada daftar aplikasi. Tunggu notifikasi pertama dari HP anak.", Toast.LENGTH_LONG).show()
                        return@addOnSuccessListener
                    }
                    val filterDialog = SantetHpDialogBuilder()
                        .setTitle("Pilih Aplikasi yang Ditampilkan")
                        .setMultiChoiceItems(labels, selected) { _, which, checked ->
                            selected[which] = checked
                        }
                        .setNegativeButton("Batal", null)
                        .setPositiveButton("Simpan") { _, _ ->
                            val allowed = appEntries.filterIndexed { index, _ -> selected[index] }.map { it.key }
                            pairingRef.update("notificationAllowedPackages", allowed)
                                .addOnSuccessListener {
                                    Toast.makeText(this, "Filter tersimpan. Hanya aplikasi terpilih yang akan dikirim.", Toast.LENGTH_LONG).show()
                                }
                                .addOnFailureListener { error ->
                                    val reason = error.localizedMessage?.take(150).orEmpty()
                                    Toast.makeText(
                                        this,
                                        "Gagal menyimpan filter notifikasi: ${reason.ifBlank { "periksa koneksi dan izin" }}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                        }
                        .create()
                    filterDialog.show()
                    filterDialog.window?.setBackgroundDrawable(
                        GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            intArrayOf(Color.rgb(239, 249, 243), Color.rgb(222, 240, 229))
                        ).apply {
                            cornerRadius = dp(22).toFloat()
                            setStroke(dp(1), Color.rgb(133, 184, 151))
                        }
                    )
                    filterDialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
                        setTextColor(Color.rgb(25, 91, 67))
                    }
                    filterDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                        ?.setTextColor(Color.rgb(25, 91, 67))
                    filterDialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)
                        ?.setTextColor(Color.rgb(91, 111, 126))
                    filterDialog.listView?.let { appList ->
                        // Give the complete application list its own visible emerald container.
                        appList.background = GradientDrawable(
                            GradientDrawable.Orientation.TL_BR,
                            intArrayOf(Color.rgb(248, 253, 249), Color.rgb(232, 246, 237))
                        ).apply {
                            cornerRadius = dp(16).toFloat()
                            setStroke(dp(1), Color.rgb(164, 205, 177))
                        }
                        appList.clipToOutline = true
                        appList.setPadding(dp(8), dp(6), dp(8), dp(6))
                        appList.divider = android.graphics.drawable.ColorDrawable(Color.rgb(205, 228, 212))
                        appList.dividerHeight = dp(1)
                        for (index in 0 until appList.childCount) {
                            (appList.getChildAt(index) as? android.widget.CheckedTextView)?.apply {
                                setTextColor(Color.rgb(36, 70, 56))
                                checkMarkTintList = android.content.res.ColorStateList.valueOf(Color.rgb(32, 119, 84))
                                setPadding(dp(14), dp(12), dp(14), dp(12))
                            }
                        }
                    }
                    filterDialog.findViewById<android.widget.LinearLayout>(androidx.appcompat.R.id.buttonPanel)?.let { panel ->
                        panel.orientation = android.widget.LinearLayout.HORIZONTAL
                        panel.gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                    }
                }.addOnFailureListener {
                    Toast.makeText(this, "Gagal membaca pengaturan filter.", Toast.LENGTH_LONG).show()
                }
            }
            .addOnFailureListener {
                Toast.makeText(this, "Gagal memuat daftar aplikasi dari riwayat notifikasi.", Toast.LENGTH_LONG).show()
            }
    }

    private fun clearChildNotificationHistory(code: String) {
        val collection = db.collection("pairings").document(code).collection("notifications")
        collection.limit(400).get().addOnSuccessListener { snapshot ->
            if (snapshot.isEmpty) {
                Toast.makeText(this, "Riwayat notifikasi sudah kosong.", Toast.LENGTH_SHORT).show()
                return@addOnSuccessListener
            }
            val batch = db.batch()
            snapshot.documents.forEach { batch.delete(it.reference) }
            batch.commit().addOnSuccessListener {
                if (snapshot.size() >= 400) clearChildNotificationHistory(code)
                else Toast.makeText(this, "Riwayat notifikasi berhasil dihapus.", Toast.LENGTH_LONG).show()
            }.addOnFailureListener {
                Toast.makeText(this, "Gagal menghapus riwayat notifikasi.", Toast.LENGTH_LONG).show()
            }
        }.addOnFailureListener {
            Toast.makeText(this, "Gagal membaca riwayat notifikasi.", Toast.LENGTH_LONG).show()
        }
    }

    private fun createChildActivityCard(icon: String, title: String, content: LinearLayout): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), dp(10), dp(11), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.rgb(211, 230, 221))
            }
            elevation = dp(1).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(6)) }
            val headingRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(7), dp(6), dp(7), dp(6))
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.rgb(239, 248, 243), Color.rgb(246, 250, 255))
                ).apply {
                    cornerRadius = dp(11).toFloat()
                    setStroke(dp(1), Color.rgb(207, 226, 218))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(8)) }
            }
            headingRow.addView(TextView(this@MainActivity).apply {
                text = icon
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(25, 91, 67))
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.rgb(232, 243, 255), Color.rgb(239, 248, 243))
                ).apply {
                    cornerRadius = dp(9).toFloat()
                    setStroke(dp(1), Color.rgb(215, 229, 241))
                }
                layoutParams = LinearLayout.LayoutParams(dp(29), dp(29)).apply {
                    marginEnd = dp(8)
                }
            })
            headingRow.addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                letterSpacing = 0.035f
                setTextColor(Color.rgb(36, 86, 62))
                gravity = Gravity.CENTER_VERTICAL
            })
            addView(headingRow)
            addView(content)
        }
    }

    private fun addChildActivityRow(container: LinearLayout, value: String, muted: Boolean = false) {
        val row = TextView(this).apply {
            text = value
            textSize = 11.8f
            setTextColor(if (muted) Color.rgb(112, 128, 119) else Color.rgb(43, 67, 51))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                if (muted)
                    intArrayOf(Color.rgb(249, 251, 253), Color.rgb(245, 248, 251))
                else
                    intArrayOf(Color.rgb(242, 249, 245), Color.rgb(247, 250, 255))
            ).apply {
                cornerRadius = dp(10).toFloat()
                setStroke(
                    dp(1),
                    if (muted) Color.rgb(222, 230, 238) else Color.rgb(211, 229, 220)
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(1), 0, dp(1)) }
        }
        container.addView(row)
    }

    private fun addChildActivityDataRow(container: LinearLayout, label: String, value: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(239, 248, 243), Color.rgb(247, 250, 255))
            ).apply {
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(211, 228, 220))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(1), 0, dp(1)) }
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 11.5f
            setTextColor(Color.rgb(43, 67, 51))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply {
            text = value
            textSize = 10.8f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.rgb(27, 105, 68))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(228, 245, 236), Color.rgb(235, 244, 255))
            ).apply {
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(197, 222, 216))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        })
        container.addView(row)
    }

    private fun renderChildDeviceStatus(snapshot: DocumentSnapshot) {
        childUsageRowsContainer.removeAllViews()
        val permissionGranted = snapshot.getBoolean("appUsagePermissionGranted") == true
        val usageAt = snapshot.getTimestamp("appUsageAt")
        val usageAge = usageAt?.toDate()?.time?.let { System.currentTimeMillis() - it }
        val usageFresh = usageAge != null && usageAge in -60_000L..30 * 60 * 1000L
        val usageEnabled = snapshot.getBoolean("appUsageEnabled") == true
        if (!usageEnabled) {
            addChildActivityRow(childUsageRowsContainer, "Riwayat penggunaan belum diaktifkan dari HP anak", true)
        } else if (!permissionGranted) {
            addChildActivityRow(childUsageRowsContainer, "Menunggu izin Usage Access dari HP anak", true)
        } else {
            val apps = snapshot.get("appUsageSummary") as? List<*>
            if (apps.isNullOrEmpty()) {
                addChildActivityRow(childUsageRowsContainer, "Belum ada data penggunaan yang tercatat", true)
            } else {
                apps.take(8).forEach { item ->
                    val app = item as? Map<*, *> ?: return@forEach
                    val name = app["appName"] as? String ?: "Aplikasi"
                    val minutes = (app["foregroundMinutes"] as? Number)?.toInt() ?: 0
                    val duration = if (minutes >= 60) {
                        "${minutes / 60} jam ${minutes % 60} mnt"
                    } else {
                        "$minutes menit"
                    }
                    addChildActivityDataRow(childUsageRowsContainer, name, duration)
                }
            }
            addChildActivityRow(childUsageRowsContainer, if (usageFresh) "✓ Data penggunaan diperbarui" else "ⓘ Data penggunaan mungkin sudah lama", true)
        }

        childActivityRowsContainer.removeAllViews()
        if (snapshot.getBoolean("appActivityConsent") != true) {
            addChildActivityRow(childActivityRowsContainer, "Pemantauan belum diaktifkan dari HP anak", true)
        } else {
            val history = (snapshot.get("appActivityHistory") as? List<*>)
                .orEmpty()
                .mapNotNull { raw ->
                    val item = raw as? Map<*, *> ?: return@mapNotNull null
                    val name = item["appName"] as? String ?: return@mapNotNull null
                    val openedAt = item["lastOpenedAt"] as? com.google.firebase.Timestamp
                    name to openedAt
                }
                .take(10)

            if (history.isEmpty()) {
                val activeName = snapshot.getString("appActivityName")
                val activityAt = snapshot.getTimestamp("appActivityAt")
                if (activeName.isNullOrBlank()) {
                    addChildActivityRow(childActivityRowsContainer, "Menunggu pergantian aplikasi pertama", true)
                } else {
                    val activityTime = activityAt?.let {
                        android.text.format.DateFormat.getTimeFormat(this@MainActivity).format(it.toDate())
                    }
                    addChildActivityRow(childActivityRowsContainer, "Terakhir terdeteksi: $activeName${if (activityTime != null) " • $activityTime" else ""}")
                }
            } else {
                addChildActivityRow(childActivityRowsContainer, "${history.size} aplikasi terakhir dibuka", true)
                history.forEachIndexed { index, entry ->
                    val time = entry.second?.let {
                        android.text.format.DateFormat.getTimeFormat(this@MainActivity).format(it.toDate())
                    } ?: "waktu tidak tersedia"
                    addChildActivityDataRow(childActivityRowsContainer, "${index + 1}. ${entry.first}", time)
                }
                addChildActivityRow(childActivityRowsContainer, "Diurutkan dari yang paling baru", true)
            }
        }

        val blockConsent = snapshot.getBoolean("appBlockConsent") == true
        val nowForBlocks = System.currentTimeMillis()
        val activeBlockCount = (snapshot.get("blockedApps") as? List<*>)
            .orEmpty().count { raw ->
                val item = raw as? Map<*, *> ?: return@count false
                ((item["blockedUntilMillis"] as? Number)?.toLong() ?: 0L) > nowForBlocks
            }
        val installedApps = (snapshot.get("appBlockInstalledApps") as? List<*>)?.size ?: 0
        parentAppBlockSubtitle.text = if (!blockConsent) {
            "Menunggu persetujuan HP anak"
        } else {
            "$activeBlockCount aplikasi diblokir • $installedApps tersedia"
        }

        val latitude = snapshot.getDouble("childLatitude")
        val longitude = snapshot.getDouble("childLongitude")
        val accuracy = snapshot.getDouble("childLocationAccuracyM")
        val locationAt = snapshot.getTimestamp("childLocationAt")
        val sharingEnabled = snapshot.getBoolean("childLocationSharingEnabled") == true
        val locationAge = locationAt?.toDate()?.time?.let { System.currentTimeMillis() - it }
        val locationFresh = locationAge != null && locationAge in -60_000L..45 * 60 * 1000L
        if (latitude != null && longitude != null) {
            childLocationMapView.showLocation(
                latitude, longitude, accuracy, locationAt, sharingEnabled, locationFresh,
                safeZonesJson(snapshot)
            )
            renderSafeZoneList(snapshot)
        } else {
            childLocationMapView.showUnavailable(sharingEnabled)
            renderSafeZoneList(snapshot)
        }
    }

    private fun maybeStartParentDriveBackupForChild(code: String, snapshot: DocumentSnapshot) {
        if (currentRole != "parent" || googleDriveAccessToken.isNullOrBlank() ||
            parentSendProtocol != null
        ) return

        // Build a stable queue from every paired child whose own backup consent is active.
        val queue = org.json.JSONArray()
        childNames.keys.forEach { childCode ->
            val childSnapshot = childSnapshots[childCode] ?: return@forEach
            if (childSnapshot.getBoolean("driveBackupEnabled") == true) {
                queue.put(org.json.JSONObject()
                    .put("code", childCode)
                    .put("name", childNames[childCode] ?: "HP Anak"))
            }
        }
        if (queue.length() == 0) return

        val queueJson = queue.toString()
        val first = queue.optJSONObject(0) ?: return
        val firstCode = first.optString("code")
        val firstName = first.optString("name", "HP Anak")
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (prefs.getBoolean("parent_drive_backup_service_active", false) &&
            prefs.getString("parent_drive_backup_child_queue_json", null) == queueJson
        ) return

        if (isParentGalleryPageVisible()) {
            closeParentGalleryPage()
            stopParentGalleryP2p()
        }
        prefs.edit()
            .putLong("parent_drive_backup_authorized_at", System.currentTimeMillis())
            .putString("parent_drive_backup_pair_code", firstCode)
            .putString("parent_drive_backup_child_name", firstName)
            .putString("parent_drive_backup_child_queue_json", queueJson)
            .apply()

        val intent = Intent(this, ParentDriveBackupService::class.java).apply {
            action = ParentDriveBackupService.ACTION_START
            putExtra(ParentDriveBackupService.EXTRA_PAIR_CODE, firstCode)
            putExtra(ParentDriveBackupService.EXTRA_ACCESS_TOKEN, googleDriveAccessToken)
            putExtra(ParentDriveBackupService.EXTRA_CHILD_NAME, firstName)
            putExtra(ParentDriveBackupService.EXTRA_CHILD_QUEUE_JSON, queueJson)
        }
        try {
            ContextCompat.startForegroundService(this, intent)
            statusText.text = "Backup otomatis bergantian untuk ${queue.length()} perangkat anak dimulai"
        } catch (error: Exception) {
            statusText.text = "Persetujuan backup aktif, tetapi layanan belum dapat dimulai: ${error.localizedMessage ?: "coba lagi"}"
        }
    }

    private fun listenForChild(code: String) {
        childListeners[code]?.remove()

        childListeners[code] = db.collection("pairings")
            .document(code)
            .addSnapshotListener { snapshot, error ->

                if (error != null) {
                    if (statusText.text != "Gagal memeriksa pasangan") {
                        statusText.text = "Gagal memeriksa pasangan"
                    }
                    return@addSnapshotListener
                }

                if (snapshot != null && !snapshot.exists()) {
                    childListeners.remove(code)?.remove()
                    childNames.remove(code)
                    childConnected.remove(code)
                    childSnapshots.remove(code)
                    syncParentDriveBackupChildAudioGate()
                    renamePromptedCodes.remove(code)
                    persistChildren()
                    if (selectedChildCode == code) {
                        selectedChildCode = childNames.keys.firstOrNull()
                        getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                            .putString("selected_child_code", selectedChildCode).apply()
                    }
                    if (childNames.isEmpty() && !isFamilyMember()) {
                        returnParentToRoleSelection()
                    } else if (childNames.isEmpty()) {
                        showParentDashboard()
                        statusText.text = "Belum ada perangkat anak. Anda tetap menjadi anggota keluarga."
                    } else {
                        renderChildrenList()
                        updateSelectedChildButton()
                        selectedChildCode?.let { nextCode ->
                            if (childConnected[nextCode] == true) selectChild(nextCode)
                        }
                    }
                    return@addSnapshotListener
                }

                if (snapshot != null && snapshot.exists()) {
                    val previousStatusAt = childSnapshots[code]?.getTimestamp("deviceStatusAt")
                    childSnapshots[code] = snapshot
                    syncParentDriveBackupChildAudioGate()
                    maybeStartParentDriveBackupForChild(code, snapshot)
                    val childUid = snapshot.getString("childUid")
                    val connected = !childUid.isNullOrEmpty()
                    val connectionStateChanged = childConnected[code] != connected
                    val currentStatusAt = snapshot.getTimestamp("deviceStatusAt")
                    val deviceStatusChanged = previousStatusAt?.seconds != currentStatusAt?.seconds ||
                        previousStatusAt?.nanoseconds != currentStatusAt?.nanoseconds
                    childConnected[code] = connected
                    // Refresh presence labels only when pairing or the device heartbeat changes.
                    // This avoids rebuilding the list for unrelated Firestore updates.
                    if (connectionStateChanged || deviceStatusChanged) renderChildrenList()
                    if (selectedChildCode == code) updateSelectedChildButton()
                    if (selectedChildCode == code) {
                        latestPairingSnapshot = snapshot
                        renderChildAudioActivity(snapshot)
                        renderChildDeviceStatus(snapshot)
                        childAudioActivityText.removeCallbacks(staleStatusRunnable)
                        childAudioActivityText.postDelayed(staleStatusRunnable, 36_000L)
                    }
                    if (connected) {
                        if (selectedChildCode == null) selectedChildCode = code
                        if (selectedChildCode == code && activeRoomCode != code && !isConnecting) {
                            if (selectedChildCode == null) selectChild(code)
                            else {
                                codeText.text = code
                                showShodiqAttributionTicker()
                            }
                        }
                        if (currentRole == "parent" &&
                            pendingPairingCode == null &&
                            rootLayout.findViewWithTag<View>("santethp_maps_page")?.visibility != View.VISIBLE &&
                            rootLayout.findViewWithTag<View>("santethp_brand_header")?.visibility != View.VISIBLE
                        ) {
                            showParentDashboard()
                        }
                    }
                }
            }
    }

    private fun showCodeDialog() {
        val parentCodeInput = EditText(this).apply {
            hint = "Kode Parent • 8 angka"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.LengthFilter(8))
        }
        val pairingFeedback = TextView(this).apply {
            text = "Masukkan kode Parent 8 angka."
            textSize = 13f
            setTextColor(Color.rgb(35, 91, 62))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            visibility = View.GONE
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(parentCodeInput)
            addView(pairingFeedback)
        }
        val dialog = SantetHpDialogBuilder()
            .setTitle("Hubungkan dengan Orang Tua")
            .setMessage("Masukkan satu kode Parent permanen. Perangkat yang pernah terhubung akan dikenali kembali secara otomatis setelah data aplikasi dihapus.")
            .setView(popupContentCard(fields))
            .setNegativeButton("Batal", null)
            .setPositiveButton("Hubungkan", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                pairingFeedback.visibility = View.VISIBLE
                val parentCode = parentCodeInput.text.toString().trim()
                if (!parentCode.matches(Regex("^[0-9]{8}$"))) {
                    pairingFeedback.text = "GAGAL: Kode Parent harus tepat 8 angka."
                } else {
                    pairingFeedback.text = "Memeriksa kode Parent dan identitas perangkat..."
                    joinPairing(parentCode, pairingFeedback) {
                        if (!isFinishing && !isDestroyed) dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun completeChildPairing(pairingId: String, parentUid: String) {
        savePairing(pairingId, "child")
        currentRole = "child"
        prepareChildConsentsForPairing(parentUid)
        codeText.text = pairingId
        showChildConnectedScreen()
        watchChildPairingRemoval(pairingId)
        statusText.text = "Berhasil terhubung • menunggu perintah audio dari orang tua"
        refreshFcmToken()
        ensureChildConversationServiceReady()
    }

    private fun hashDeviceFingerprint(parentUid: String): String {
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Android ID perangkat tidak tersedia.")
        val input = "com.santethp|$parentUid|$androidId"
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    private fun joinPairing(parentCode: String, feedback: TextView, onComplete: () -> Unit) {
        val childUid = auth.currentUser?.uid
        if (childUid == null) {
            feedback.text = "GAGAL: Akun Anak belum terhubung ke Firebase. Masuk kembali sebagai Anak."
            return
        }
        feedback.text = "Memeriksa kode Parent..."
        db.collection("parentPairingCodes").document(parentCode).get()
            .addOnSuccessListener { parentSnapshot ->
                if (!parentSnapshot.exists()) {
                    feedback.text = "GAGAL: Kode Parent tidak ditemukan. Periksa 8 angka dari HP Orang Tua."
                    return@addOnSuccessListener
                }
                val parentUid = parentSnapshot.getString("parentUid")
                if (parentUid.isNullOrBlank() || parentUid == childUid) {
                    feedback.text = "GAGAL: Data Parent tidak valid."
                    return@addOnSuccessListener
                }
                val fingerprint = try {
                    hashDeviceFingerprint(parentUid)
                } catch (error: Exception) {
                    feedback.text = "GAGAL membaca identitas Android: ${error.localizedMessage ?: "tidak tersedia"}"
                    return@addOnSuccessListener
                }
                registerOrRestoreChildDevice(parentCode, parentUid, childUid, fingerprint, feedback, onComplete)
            }
            .addOnFailureListener { error ->
                feedback.text = "GAGAL MEMERIKSA FIREBASE: " + (error.localizedMessage ?: error.javaClass.simpleName)
                android.util.Log.e("SantetHP-Pairing", "Parent code lookup failed", error)
            }
    }

    private fun registerOrRestoreChildDevice(
        parentCode: String,
        parentUid: String,
        childUid: String,
        fingerprint: String,
        feedback: TextView,
        onComplete: () -> Unit,
        attempt: Int = 0
    ) {
        if (attempt >= 5) {
            feedback.text = "GAGAL: Identitas perangkat belum dapat didaftarkan. Silakan coba lagi."
            return
        }
        feedback.text = "Kode Parent cocok. Memeriksa perangkat yang pernah terhubung..."
        val identityRef = db.collection("deviceIdentities").document(fingerprint)
        val pairingId = generateCode()
        val newPairingRef = db.collection("pairings").document(pairingId)
        db.runTransaction { transaction ->
            val identity = transaction.get(identityRef)
            if (identity.exists()) {
                val savedParent = identity.getString("parentUid")
                val savedCode = identity.getString("parentCode")
                val savedPairingId = identity.getString("pairingId")
                val savedUuid = identity.getString("deviceUuid")
                if (savedParent != parentUid || savedCode != parentCode ||
                    savedPairingId.isNullOrBlank() || savedUuid.isNullOrBlank()
                ) {
                    mapOf("status" to "conflict")
                } else {
                    transaction.update(
                        db.collection("pairings").document(savedPairingId),
                        "childUid", childUid
                    )
                    mapOf("status" to "restored", "pairingId" to savedPairingId, "deviceUuid" to savedUuid)
                }
            } else {
                val deviceUuid = generateDeviceUuid()
                transaction.set(newPairingRef, mapOf(
                    "parentUid" to parentUid,
                    "childUid" to childUid,
                    "deviceUuid" to deviceUuid,
                    "parentCode" to parentCode,
                    "deviceFingerprint" to fingerprint,
                    "createdAt" to Timestamp.now()
                ))
                transaction.set(identityRef, mapOf(
                    "parentUid" to parentUid,
                    "parentCode" to parentCode,
                    "pairingId" to pairingId,
                    "deviceUuid" to deviceUuid,
                    "createdAt" to Timestamp.now()
                ))
                mapOf("status" to "created", "pairingId" to pairingId, "deviceUuid" to deviceUuid)
            }
        }.addOnSuccessListener { result ->
            val state = result["status"] as? String
            if (state == "conflict") {
                feedback.text = "GAGAL: Identitas perangkat tercatat untuk Parent lain. Tidak ada data yang diubah."
                return@addOnSuccessListener
            }
            val savedPairingId = result["pairingId"] as? String
            val savedUuid = result["deviceUuid"] as? String
            if (savedPairingId.isNullOrBlank() || savedUuid.isNullOrBlank()) {
                feedback.text = "GAGAL: Firebase tidak mengembalikan identitas perangkat."
                return@addOnSuccessListener
            }
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putString("child_device_uuid", savedUuid)
                .remove("child_recovery_code")
                .apply()
            completeChildPairing(savedPairingId, parentUid)
            if (state == "restored") {
                Toast.makeText(this, "Identitas perangkat lama berhasil ditemukan kembali.", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Perangkat baru berhasil dihubungkan.", Toast.LENGTH_LONG).show()
            }
            onComplete()
        }.addOnFailureListener { error ->
            val message = error.localizedMessage ?: error.javaClass.simpleName
            if (message.contains("already exists", ignoreCase = true)) {
                registerOrRestoreChildDevice(parentCode, parentUid, childUid, fingerprint, feedback, onComplete, attempt + 1)
            } else {
                feedback.text = "PENDAFTARAN DITOLAK FIREBASE: $message"
                android.util.Log.e("SantetHP-Pairing", "Device registration/rejoin failed", error)
            }
        }
    }

    private fun invalidatePendingRoomConnection() {
        roomConnectionGeneration++
        isConnecting = false
        connectingRoomCode = null
        pendingRoomConnectedCallbacks.clear()
        pendingRoomFailureCallbacks.clear()
    }

    private fun notifyRoomConnectionSucceeded() {
        val callbacks = pendingRoomConnectedCallbacks.toList()
        pendingRoomConnectedCallbacks.clear()
        pendingRoomFailureCallbacks.clear()
        callbacks.forEach { callback ->
            try {
                callback()
            } catch (error: Exception) {
                android.util.Log.w("ParentAudio", "Room success callback failed", error)
            }
        }
    }

    private fun notifyRoomConnectionFailed(message: String) {
        val callbacks = pendingRoomFailureCallbacks.toList()
        pendingRoomConnectedCallbacks.clear()
        pendingRoomFailureCallbacks.clear()
        callbacks.forEach { callback ->
            try {
                callback(message)
            } catch (error: Exception) {
                android.util.Log.w("ParentAudio", "Room failure callback failed", error)
            }
        }
    }

    private fun connectToLiveKit(
        code: String,
        onConnected: (() -> Unit)? = null,
        onFailure: ((String) -> Unit)? = null
    ) {
        if (room != null) {
            if (activeRoomCode == code) onConnected?.invoke()
            else onFailure?.invoke("Ruang audio perangkat lain masih aktif")
            return
        }

        if (isConnecting) {
            if (connectingRoomCode == code) {
                onConnected?.let { pendingRoomConnectedCallbacks.add(it) }
                onFailure?.let { pendingRoomFailureCallbacks.add(it) }
            } else {
                onFailure?.invoke("Sedang menyiapkan koneksi audio perangkat lain")
            }
            return
        }

        isConnecting = true
        connectingRoomCode = code
        val attemptGeneration = ++roomConnectionGeneration
        pendingRoomConnectedCallbacks.clear()
        pendingRoomFailureCallbacks.clear()
        onConnected?.let { pendingRoomConnectedCallbacks.add(it) }
        onFailure?.let { pendingRoomFailureCallbacks.add(it) }
        statusText.text = "Meminta akses audio..."

        val user = auth.currentUser
        if (user == null) {
            isConnecting = false
            connectingRoomCode = null
            statusText.text = "Firebase belum terhubung!"
            notifyRoomConnectionFailed("Firebase belum terhubung")
            return
        }

        user.getIdToken(false)
            .addOnSuccessListener { result ->
                if (attemptGeneration != roomConnectionGeneration) return@addOnSuccessListener
                val idToken = result.token
                if (idToken.isNullOrEmpty()) {
                    isConnecting = false
                    connectingRoomCode = null
                    statusText.text = "Gagal mendapatkan token Firebase"
                    notifyRoomConnectionFailed("Token Firebase tidak tersedia")
                    return@addOnSuccessListener
                }

                activityScope.launch {
                    var createdRoom: Room? = null
                    try {
                        val response = withContext(Dispatchers.IO) {
                            requestLiveKitToken(idToken, code)
                        }
                        if (attemptGeneration != roomConnectionGeneration || selectedChildCode != code) {
                            throw kotlinx.coroutines.CancellationException("Pilihan perangkat berubah")
                        }

                        val role = response.getString("role")
                        if (role != currentRole) {
                            throw Exception("Peran perangkat tidak sesuai")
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
                            }
                        )
                        val newRoom = liveKitConnection.room
                        activeLiveKitServerId = liveKitConnection.serverId
                        createdRoom = newRoom
                        if (attemptGeneration != roomConnectionGeneration || selectedChildCode != code) {
                            throw kotlinx.coroutines.CancellationException("Pilihan perangkat berubah")
                        }
                        newRoom.localParticipant.setMicrophoneEnabled(false)

                        val newTransferManager = Mp3TransferManager(
                            context = this@MainActivity,
                            room = newRoom,
                            scope = activityScope,
                            onStatus = { message ->
                                showMediaTransferStatus(message, active = !isMediaTransferFinished(message))
                            },
                            onReceived = { file ->
                                receivedMp3File = file
                                playMp3Button.visibility = View.VISIBLE
                                playReceivedMp3()
                            },
                            onTransferState = { active ->
                                runOnUiThread {
                                    if (active) {
                                        if (!parentDriveBackupPausedForMp3Transfer) {
                                            parentDriveBackupPausedForMp3Transfer =
                                                ParentDriveBackupMediaGate.pause(
                                                    this@MainActivity,
                                                    ParentDriveBackupMediaGate.REASON_MP3_TRANSFER
                                                )
                                        }
                                    } else {
                                        stopMediaStatusAnimation()
                                        ParentDriveBackupMediaGate.resume(
                                            this@MainActivity,
                                            ParentDriveBackupMediaGate.REASON_MP3_TRANSFER
                                        )
                                        parentDriveBackupPausedForMp3Transfer = false
                                    }
                                }
                            }
                        )

                        if (attemptGeneration != roomConnectionGeneration || selectedChildCode != code) {
                            throw kotlinx.coroutines.CancellationException("Pilihan perangkat berubah")
                        }
                        room = newRoom
                        if (role == "parent") {
                            activeRoomCode = code
                            conversationRoomEventsJob?.cancel()
                            conversationRoomEventsJob = activityScope.launch {
                                newRoom.events.collect { event ->
                                    when (event) {
                                        is RoomEvent.TrackSubscribed -> {
                                            val remoteTrack = event.track as? RemoteAudioTrack
                                            if (remoteTrack != null) {
                                                maximizeLiveConversationMediaVolume()
                                                try { remoteTrack.setVolume(2.0) } catch (_: Exception) { }
                                                conversationChildAudioTrackActive = true
                                                renderLiveConversationPage()
                                            }
                                        }
                                        is RoomEvent.TrackUnsubscribed -> {
                                            if (event.track is RemoteAudioTrack) {
                                                conversationChildAudioTrackActive = false
                                                renderLiveConversationPage()
                                            }
                                        }
                                        is RoomEvent.ParticipantDisconnected -> {
                                            conversationChildAudioTrackActive = false
                                            renderLiveConversationPage(
                                                if (isConversationActive) "HP anak terputus • menunggu tersambung kembali"
                                                else "HP anak terputus"
                                            )
                                        }
                                        is RoomEvent.TrackMuted -> {
                                            if (event.publication.kind == Track.Kind.AUDIO &&
                                                event.publication.track is RemoteAudioTrack
                                            ) {
                                                conversationChildAudioTrackActive = false
                                                renderLiveConversationPage()
                                            }
                                        }
                                        is RoomEvent.TrackUnmuted -> {
                                            if (event.publication.kind == Track.Kind.AUDIO &&
                                                event.publication.track is RemoteAudioTrack
                                            ) {
                                                conversationChildAudioTrackActive = true
                                                renderLiveConversationPage()
                                            }
                                        }
                                        is RoomEvent.Disconnected -> {
                                            conversationChildAudioTrackActive = false
                                            renderLiveConversationPage(
                                                if (isConversationActive) "Koneksi terputus • mencoba menyambungkan kembali"
                                                else "Koneksi audio terputus"
                                            )
                                        }
                                        else -> Unit
                                    }
                                }
                            }
                        }
                        mp3TransferManager = newTransferManager

                        if (role == "parent") {
                            isMicrophoneActive = false
                            statusText.text = "Ruang audio siap"
                            showParentDashboard()
                            notifyRoomConnectionSucceeded()
                        } else {
                            statusText.text = "TERHUBUNG • MENUNGGU AUDIO ORANG TUA"
                            showChildConnectedScreen()
                        }
                    } catch (error: Exception) {
                        val failedRoom = createdRoom
                        if (failedRoom != null && room !== failedRoom) {
                            try {
                                failedRoom.disconnect()
                            } catch (_: Exception) { }
                            try {
                                failedRoom.release()
                            } catch (_: Exception) { }
                        }
                        if (attemptGeneration == roomConnectionGeneration) {
                            statusText.text = "Gagal menghubungkan audio: ${error.message}"
                            notifyRoomConnectionFailed(
                                error.localizedMessage ?: "Koneksi audio gagal"
                            )
                            Toast.makeText(
                                this@MainActivity,
                                error.localizedMessage ?: "Koneksi gagal",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } finally {
                        if (attemptGeneration == roomConnectionGeneration) {
                            isConnecting = false
                            connectingRoomCode = null
                        }
                    }
                }
            }
            .addOnFailureListener { error ->
                if (attemptGeneration != roomConnectionGeneration) return@addOnFailureListener
                isConnecting = false
                connectingRoomCode = null
                statusText.text = "Gagal mendapatkan identitas Firebase"
                notifyRoomConnectionFailed(
                    error.localizedMessage ?: "Gagal mendapatkan identitas Firebase"
                )
                Toast.makeText(
                    this,
                    error.localizedMessage ?: "Koneksi gagal",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun requestRemoteAudio(
        code: String,
        action: String,
        onComplete: (Boolean, String?) -> Unit
    ) {
        val user = auth.currentUser
        if (user == null) {
            onComplete(false, "Firebase belum terhubung")
            return
        }
        user.getIdToken(false)
            .addOnSuccessListener { result ->
                val idToken = result.token
                if (idToken.isNullOrBlank()) {
                    onComplete(false, "Token Firebase tidak tersedia")
                    return@addOnSuccessListener
                }
                activityScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val connection = URL(workerUrl.replace("/token", "/request-audio"))
                                .openConnection() as HttpURLConnection
                            try {
                                connection.requestMethod = "POST"
                                connection.connectTimeout = 15000
                                connection.readTimeout = 15000
                                connection.doOutput = true
                                connection.setRequestProperty("Content-Type", "application/json")
                                val body = JSONObject().apply {
                                    put("idToken", idToken)
                                    put("code", code)
                                    put("action", action)
                                }
                                connection.outputStream.use {
                                    it.write(body.toString().toByteArray(Charsets.UTF_8))
                                }
                                val status = connection.responseCode
                                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                                val responseText = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
                                val response = JSONObject(responseText)
                                if (status !in 200..299 || !response.optBoolean("sent", false)) {
                                    throw IllegalStateException(
                                        response.optString("error", "Server menolak perintah audio")
                                    )
                                }
                            } finally {
                                connection.disconnect()
                            }
                        }
                        onComplete(true, null)
                    } catch (error: Exception) {
                        onComplete(false, error.localizedMessage ?: "Gagal mengirim perintah")
                    }
                }
            }
            .addOnFailureListener { error ->
                onComplete(false, error.localizedMessage ?: "Gagal mendapatkan token Firebase")
            }
    }

    private fun selectLiveKitServer(
        code: String,
        kind: String,
        serverId: String,
        onComplete: (Boolean, String?) -> Unit
    ) {
        if (currentRole != "parent") {
            onComplete(false, "Hanya perangkat orang tua yang dapat memilih server")
            return
        }
        if (auth.currentUser == null) {
            onComplete(false, "Firebase belum terhubung")
            return
        }
        val field = when (kind) {
            "audio" -> "audioLiveKitServerId"
            "camera" -> "cameraLiveKitServerId"
            else -> {
                onComplete(false, "Jenis koneksi LiveKit tidak valid")
                return
            }
        }
        val allowedServers = setOf("main", "backup-2", "backup-3", "backup-4", "backup-5")
        if (serverId !in allowedServers) {
            onComplete(false, "Pilihan server LiveKit tidak valid")
            return
        }

        // Save through the authenticated Firestore SDK. The pairing security rules
        // verify that this signed-in account is the parent and that only this
        // approved server-selection field is changed.
        db.collection("pairings").document(code)
            .update(field, serverId)
            .addOnSuccessListener {
                onComplete(true, null)
            }
            .addOnFailureListener { error ->
                onComplete(
                    false,
                    error.localizedMessage ?: "Firestore menolak penyimpanan pilihan server"
                )
            }
    }

    private fun requestLiveKitToken(
        idToken: String,
        code: String
    ): JSONObject {

        val connection = URL(workerUrl).openConnection()
            as HttpURLConnection

        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.doOutput = true

            connection.setRequestProperty(
                "Content-Type",
                "application/json"
            )

            val body = JSONObject().apply {
                put("idToken", idToken)
                put("code", code)
            }

            connection.outputStream.use {
                it.write(body.toString().toByteArray(Charsets.UTF_8))
            }

            val status = connection.responseCode

            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val responseText = stream.bufferedReader().use {
                it.readText()
            }

            val response = JSONObject(responseText)

            if (status !in 200..299) {
                throw Exception(
                    response.optString("error", "Server menolak permintaan")
                )
            }

            return response

        } finally {
            connection.disconnect()
        }
    }

    private fun stopRemoteAudioAfterSetupFailure(code: String, message: String) {
        ParentDriveBackupMediaGate.resume(this, ParentDriveBackupMediaGate.REASON_AUDIO_LIVE)
        parentDriveBackupPausedForAudioLive = false
        statusText.text = message
        requestRemoteAudio(code, "talk_stop") { sent, error ->
            if (!sent) {
                statusText.text = "$message • perintah mematikan mikrofon anak belum terkirim: ${error ?: "koneksi"}"
            }
        }
    }

    private fun showLiveKitServerTestDialog() {
        if (currentRole != "parent") return
        val code = selectedChildCode
        if (code.isNullOrBlank() || childConnected[code] != true) {
            statusText.text = "Pilih HP anak yang sudah terhubung terlebih dahulu"
            return
        }
        if (isMicrophoneActive) {
            statusText.text = "Hentikan Audio Live sebelum mengganti server"
            return
        }

        val serverIds = arrayOf("main", "backup-2", "backup-3", "backup-4", "backup-5")
        val labels = arrayOf(
            "Server utama",
            "Server cadangan 2",
            "Server cadangan 3",
            "Server cadangan 4",
            "Server cadangan 5"
        )
        val selectedIndex = serverIds.indexOf(activeLiveKitServerId).coerceAtLeast(0)
        val serverOptions = labels.mapIndexed { index, label ->
            label to if (index == selectedIndex) "Sedang dipilih" else "Pilih untuk koneksi audio"
        }
        lateinit var serverDialog: AlertDialog
        serverDialog = SantetHpDialogBuilder()
            .setTitle("Pilih Server LiveKit")
            .setView(popupChoiceCards(serverOptions, selectedIndex) { which ->
                serverDialog.dismiss()
                applyLiveKitTestServer(code, serverIds[which], labels[which])
            })
            .setNegativeButton("Batal", null)
            .create()
        serverDialog.show()
    }

    private fun applyLiveKitTestServer(code: String, serverId: String, serverLabel: String) {
        if (isMicrophoneActive) {
            statusText.text = "Hentikan Audio Live sebelum mengganti server"
            return
        }
        statusText.text = "Menyiapkan $serverLabel..."
        requestRemoteAudio(code, "talk_stop") { stopped, stopError ->
            if (!stopped) {
                statusText.text = "Belum bisa menghentikan koneksi HP anak: ${stopError ?: "coba lagi"}"
                return@requestRemoteAudio
            }
            activityScope.launch {
                try {
                    invalidatePendingRoomConnection()
                    room?.localParticipant?.setMicrophoneEnabled(false)
                    room?.disconnect()
                    room?.release()
                    room = null
                    activeRoomCode = null
                    activeLiveKitServerId = null
                    mp3TransferManager = null
                    isMicrophoneActive = false

                    selectLiveKitServer(code, "audio", serverId) { saved, saveError ->
                        if (!saved) {
                            statusText.text = "Gagal menyimpan server: ${saveError ?: "coba lagi"}"
                            return@selectLiveKitServer
                        }
                        statusText.text = "$serverLabel tersimpan • menyamakan server HP anak..."
                        requestRemoteAudio(code, "talk_stop") { childUpdated, childError ->
                            if (!childUpdated) {
                                statusText.text = "Server tersimpan, tetapi HP anak belum menerima pilihan server: ${childError ?: "koneksi"}"
                                return@requestRemoteAudio
                            }
                            statusText.text = "$serverLabel tersimpan • menghubungkan HP orang tua..."
                            connectToLiveKit(
                                code,
                                onConnected = {
                                statusText.text = "$serverLabel siap • tekan BICARA LIVE untuk menguji"
                                Toast.makeText(
                                    this@MainActivity,
                                    "$serverLabel siap diuji",
                                    Toast.LENGTH_LONG
                                ).show()
                            },
                                onFailure = { error ->
                                    statusText.text = "Gagal terhubung ke $serverLabel: $error"
                                }
                            )
                        }
                    }
                } catch (error: Exception) {
                    statusText.text = "Gagal menyiapkan server: ${error.localizedMessage ?: "kesalahan koneksi"}"
                }
            }
        }
    }

    private fun showLiveConversationPage() {
        if (currentRole != "parent") return
        dismissSantetDialogsForFullPage()
        if (mapsPageOverlay?.parent != null) restoreMapsPageToDashboard()
        val page = liveConversationPage ?: LiveConversationPage(
            context = this,
            onBack = { closeLiveConversationPage() },
            onStart = { startLiveConversation() },
            onToggleParentMute = { toggleParentConversationMute() },
            onEnd = { endLiveConversation() }
        ).also { liveConversationPage = it }
        renderLiveConversationPage(
            if (isConversationActive) "Percakapan berlangsung" else "Siap memulai percakapan"
        )
        val host = findViewById<ViewGroup>(android.R.id.content)
        if (page.parent == null) {
            page.elevation = dp(28).toFloat()
            host.addView(page, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
    }

    private fun closeLiveConversationPage() {
        val page = liveConversationPage ?: return
        (page.parent as? ViewGroup)?.removeView(page)
        showParentDashboard()
    }

    /** Apply the live conversation receive level to Android's media stream. */
    private fun maximizeLiveConversationMediaVolume() {
        try {
            val audioManager = getSystemService(android.media.AudioManager::class.java) ?: return
            val maximum = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, maximum, 0)
        } catch (error: Exception) {
            android.util.Log.w("SantetHP-Audio", "Could not maximize live conversation media volume", error)
        }
    }

    private fun renderLiveConversationPage(statusOverride: String? = null) {
        val page = liveConversationPage ?: return
        val status = statusOverride ?: when {
            !isConversationActive -> "Siap memulai percakapan"
            !conversationChildAudioTrackActive -> "Menghubungkan suara HP anak…"
            parentConversationMuted -> "Mikrofon ortu mute • suara anak tetap diterima"
            else -> "Percakapan dua arah aktif"
        }
        page.render(
            sessionActive = isConversationActive,
            audioActive = isConversationActive && conversationChildAudioTrackActive,
            parentMuted = parentConversationMuted,
            status = status
        )
    }

    private fun startLiveConversation() {
        if (currentRole != "parent") return
        if (isConversationActive || conversationStartInFlight) return
        val code = selectedChildCode
        if (code.isNullOrBlank() || childConnected[code] != true) {
            renderLiveConversationPage("Pilih HP anak yang sudah terhubung terlebih dahulu")
            statusText.text = "Pilih HP anak yang sudah terhubung terlebih dahulu"
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingConversationMicPermission = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERMISSION)
            renderLiveConversationPage("Menunggu izin mikrofon HP orang tua…")
            return
        }

        conversationStartInFlight = true
        val generation = ++conversationStartGeneration
        activeConversationCode = code
        conversationChildAudioTrackActive = false
        renderLiveConversationPage("Menghubungkan ruang percakapan…")

        val continueOnRoom: () -> Unit = continueOnRoom@{
            if (generation != conversationStartGeneration) return@continueOnRoom
            val serverId = activeLiveKitServerId
            if (serverId.isNullOrBlank()) {
                conversationStartInFlight = false
                renderLiveConversationPage("Server audio belum siap • coba lagi")
            } else {
                selectLiveKitServer(code, "audio", serverId) { saved, saveError ->
                    if (generation != conversationStartGeneration) return@selectLiveKitServer
                    if (!saved) {
                        conversationStartInFlight = false
                        renderLiveConversationPage("Gagal menyamakan server: ${saveError ?: "coba lagi"}")
                    } else {
                        renderLiveConversationPage("Memanggil HP anak…")
                        requestRemoteAudio(code, "talk_start") { sent, error ->
                            if (generation != conversationStartGeneration) {
                                if (sent) requestRemoteAudio(code, "talk_stop") { _, _ -> }
                                return@requestRemoteAudio
                            }
                            if (!sent) {
                                conversationStartInFlight = false
                                renderLiveConversationPage("Gagal memanggil HP anak: ${error ?: "periksa koneksi"}")
                                return@requestRemoteAudio
                            }
                            activityScope.launch {
                                if (generation != conversationStartGeneration) return@launch
                                try {
                                    // The parent microphone must remain muted when a live
                                    // conversation starts. Child audio reception is independent.
                                    val muted = room?.localParticipant?.setMicrophoneEnabled(false) ?: false
                                    if (!muted) {
                                        conversationStartInFlight = false
                                        requestRemoteAudio(code, "talk_stop") { _, _ -> }
                                        renderLiveConversationPage("Mikrofon ortu gagal dimute")
                                        return@launch
                                    }
                                    conversationStartInFlight = false
                                    isConversationActive = true
                                    isMicrophoneActive = false
                                    parentConversationMuted = true
                                    if (!parentDriveBackupPausedForAudioLive) {
                                        parentDriveBackupPausedForAudioLive = ParentDriveBackupMediaGate.pause(
                                            this@MainActivity,
                                            ParentDriveBackupMediaGate.REASON_AUDIO_LIVE
                                        )
                                    }
                                    startButton.visibility = View.GONE
                                    stopButton.visibility = View.VISIBLE
                                    statusText.text = "Percakapan langsung sedang disiapkan"
                                    renderLiveConversationPage("Perintah terkirim • menunggu suara HP anak…")
                                } catch (error: Exception) {
                                    conversationStartInFlight = false
                                    requestRemoteAudio(code, "talk_stop") { _, _ -> }
                                    renderLiveConversationPage("Gagal mengaktifkan mikrofon ortu")
                                }
                            }
                        }
                    }
                }
            }
        }

        if (room != null && activeRoomCode == code) {
            continueOnRoom()
        } else {
            connectToLiveKit(
                code,
                onConnected = { continueOnRoom() },
                onFailure = { error ->
                    if (generation == conversationStartGeneration) {
                        conversationStartInFlight = false
                        renderLiveConversationPage("Koneksi audio gagal: $error")
                    }
                }
            )
        }
    }

    private fun toggleParentConversationMute() {
        if (!isConversationActive) return
        val shouldMute = !parentConversationMuted
        activityScope.launch {
            try {
                val changed = room?.localParticipant?.setMicrophoneEnabled(!shouldMute) ?: false
                if (changed) {
                    parentConversationMuted = shouldMute
                    renderLiveConversationPage()
                    statusText.text = if (shouldMute) {
                        "Mikrofon ortu dimute • suara anak tetap diterima"
                    } else {
                        "Mikrofon ortu aktif • percakapan berlangsung"
                    }
                } else {
                    renderLiveConversationPage("Gagal mengubah mikrofon ortu")
                }
            } catch (_: Exception) {
                renderLiveConversationPage("Gagal mengubah mikrofon ortu")
            }
        }
    }

    private fun endLiveConversation() {
        conversationStartGeneration++
        conversationStartInFlight = false
        val code = activeConversationCode ?: selectedChildCode
        activityScope.launch {
            try {
                room?.localParticipant?.setMicrophoneEnabled(false)
            } catch (_: Exception) { }
            isConversationActive = false
            isMicrophoneActive = false
            parentConversationMuted = false
            conversationChildAudioTrackActive = false
            ParentDriveBackupMediaGate.resume(
                this@MainActivity,
                ParentDriveBackupMediaGate.REASON_AUDIO_LIVE
            )
            parentDriveBackupPausedForAudioLive = false
            startButton.visibility = View.VISIBLE
            stopButton.visibility = View.GONE
            if (!code.isNullOrBlank()) {
                requestRemoteAudio(code, "talk_stop") { sent, error ->
                    statusText.text = if (sent) {
                        "Percakapan berakhir • koneksi MP3 tetap tersedia"
                    } else {
                        "Mikrofon ortu mati • perintah mematikan mikrofon anak belum terkirim: ${error ?: "koneksi"}"
                    }
                }
            } else {
                statusText.text = "Percakapan berakhir"
            }
            activeConversationCode = null
            renderLiveConversationPage("Percakapan berakhir • mikrofon anak dimatikan")
        }
    }

    private fun ensureChildConversationServiceReady(forcePrompt: Boolean = false) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        if (prefs.getString("pair_role", null) != "child" ||
            prefs.getString("pair_code", null).isNullOrBlank()
        ) return

        val permissionGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val explicitConsent = prefs.getBoolean("child_talk_mic_consent", false)

        // A previously granted microphone permission (for example, Live Camera)
        // is not treated as consent to prepare the separate conversation feature.
        if (!explicitConsent) {
            if (forcePrompt || !prefs.getBoolean("child_talk_mic_prompted", false)) {
                prefs.edit().putBoolean("child_talk_mic_prompted", true).apply()
                if (childTalkPermissionRequestInFlight) return
                SantetHpDialogBuilder()
                    .setTitle("Siapkan Percakapan Langsung")
                    .setMessage(
                        "SantetHP memerlukan persetujuan untuk menyiapkan mikrofon agar anak dapat membalas percakapan dari HP orang tua. Mikrofon hanya aktif saat orang tua memulai percakapan dan akan dimatikan saat percakapan diakhiri. Notifikasi akan terlihat selama layanan siap menerima panggilan."
                    )
                    .setNegativeButton("NANTI", null)
                    .setPositiveButton("SETUJU & LANJUTKAN") { _, _ ->
                        if (permissionGranted) {
                            prefs.edit().putBoolean("child_talk_mic_consent", true).apply()
                            ensureChildConversationServiceReady()
                        } else {
                            childTalkPermissionRequestInFlight = true
                            requestPermissions(
                                arrayOf(Manifest.permission.RECORD_AUDIO),
                                CHILD_TALK_MIC_PERMISSION
                            )
                        }
                    }
                    .show()
            } else {
                statusText.text = "Percakapan belum disiapkan • ketuk kartu HP ANAK SIAP untuk memberi persetujuan"
            }
            return
        }

        if (!permissionGranted) {
            if (forcePrompt && !childTalkPermissionRequestInFlight) {
                childTalkPermissionRequestInFlight = true
                requestPermissions(
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    CHILD_TALK_MIC_PERMISSION
                )
            } else {
                statusText.text = "Percakapan belum siap • izin mikrofon perlu diaktifkan kembali"
            }
            return
        }

        try {
            val intent = Intent(this, ChildAudioConnectionService::class.java).apply {
                action = ChildAudioConnectionService.ACTION_PREPARE
            }
            ContextCompat.startForegroundService(this, intent)
            statusText.text = "Layanan percakapan siap • mikrofon anak masih mati"
        } catch (error: Exception) {
            android.util.Log.w("SantetHP-Audio", "Could not prepare child conversation service", error)
            statusText.text = "Layanan percakapan belum siap • buka SantetHP kembali"
        }
    }

    private fun startMicrophone() {
        if (currentRole != "parent") return
        val code = selectedChildCode
        if (code.isNullOrBlank() || childConnected[code] != true) {
            statusText.text = "Pilih HP anak yang sudah terhubung terlebih dahulu"
            return
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERMISSION)
            return
        }

        statusText.text = "Menyiapkan server audio bersama..."
        val startOnSelectedServer = {
            val serverId = activeLiveKitServerId
            if (serverId.isNullOrBlank()) {
                stopRemoteAudioAfterSetupFailure(code, "Server LiveKit belum terpilih")
            } else {
                selectLiveKitServer(code, "audio", serverId) { saved, saveError ->
                    if (!saved) {
                        statusText.text = "Gagal menyamakan server: ${saveError ?: "coba lagi"}"
                    } else {
                        requestRemoteAudio(code, "start") { sent, error ->
                            if (sent) enableMicrophoneOnConnectedRoom(code)
                            else statusText.text = "Perintah audio gagal: ${error ?: "periksa koneksi HP anak"}"
                        }
                    }
                }
            }
        }
        if (room != null && activeRoomCode == code) {
            startOnSelectedServer()
        } else {
            connectToLiveKit(
                code,
                onConnected = { startOnSelectedServer() },
                onFailure = { error ->
                    stopRemoteAudioAfterSetupFailure(code, "Audio Live gagal disiapkan: $error")
                }
            )
        }
    }

    private fun enableMicrophoneOnConnectedRoom(code: String) {
        activityScope.launch {
            if (selectedChildCode != code || activeRoomCode != code) {
                stopRemoteAudioAfterSetupFailure(code, "Pilihan perangkat berubah sebelum audio aktif")
                return@launch
            }
            try {
                val success = room?.localParticipant?.setMicrophoneEnabled(true) ?: false
                if (success) {
                    isMicrophoneActive = true
                    if (!parentDriveBackupPausedForAudioLive) {
                        parentDriveBackupPausedForAudioLive = ParentDriveBackupMediaGate.pause(
                            this@MainActivity,
                            ParentDriveBackupMediaGate.REASON_AUDIO_LIVE
                        )
                    }
                    statusText.text = "AUDIO LIVE AKTIF • SUARA SEDANG DIKIRIM"
                    startButton.visibility = View.GONE
                    stopButton.visibility = View.VISIBLE
                } else {
                    stopRemoteAudioAfterSetupFailure(code, "Ruang audio belum siap. Coba mulai Audio Live lagi.")
                }
            } catch (_: Exception) {
                stopRemoteAudioAfterSetupFailure(code, "Gagal mengaktifkan mikrofon")
            }
        }
    }

    private fun stopMicrophone() {
        invalidatePendingRoomConnection()
        val code = selectedChildCode
        activityScope.launch {
            try {
                room?.localParticipant?.setMicrophoneEnabled(false)
                room?.disconnect()
                room?.release()
                room = null
                activeRoomCode = null
                mp3TransferManager = null
                isConnecting = false
                isMicrophoneActive = false
                ParentDriveBackupMediaGate.resume(
                    this@MainActivity,
                    ParentDriveBackupMediaGate.REASON_AUDIO_LIVE
                )
                parentDriveBackupPausedForAudioLive = false
                startButton.visibility = View.VISIBLE
                stopButton.visibility = View.GONE
                statusText.text = "Menghentikan Audio Live..."
                if (!code.isNullOrBlank()) {
                    requestRemoteAudio(code, "stop") { sent, error ->
                        statusText.text = if (sent) {
                            "Audio Live berhenti"
                        } else {
                            "Audio orang tua berhenti • perintah penutup belum terkirim: ${error ?: "koneksi"}"
                        }
                    }
                } else {
                    statusText.text = "Audio Live berhenti"
                }
            } catch (_: Exception) {
                ParentDriveBackupMediaGate.resume(
                    this@MainActivity,
                    ParentDriveBackupMediaGate.REASON_AUDIO_LIVE
                )
                parentDriveBackupPausedForAudioLive = false
                statusText.text = "Gagal menghentikan audio"
            }
        }
    }
    

private fun openMp3Picker() {
    if (currentRole != "parent") {
        statusText.text = "Hanya HP orang tua yang dapat mengirim MP3"
        return
    }

    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "audio/mpeg"
    }

    startActivityForResult(intent, MP3_PICKER)
}

override fun onActivityResult(
    requestCode: Int,
    resultCode: Int,
    data: Intent?
) {
    super.onActivityResult(requestCode, resultCode, data)

    if (googleDriveAuthorization?.onActivityResult(requestCode, resultCode, data) == true) return

    if (requestCode == CAMERA_AUDIO_PROJECTION) {
        if (resultCode == RESULT_OK && data != null) {
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("remote_camera_audio_consent", true).apply()
            armRemoteCameraStandby(resultCode, data)
        } else {
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putBoolean("remote_camera_audio_consent", false).apply()
            Toast.makeText(this, "Izin audio internal tidak diberikan. Kamera tetap dapat digunakan tanpa suara.", Toast.LENGTH_LONG).show()
            armRemoteCameraStandby()
        }
        return
    }

    if (requestCode == GOOGLE_PARENT_LOGIN) {
        if (resultCode == RESULT_OK) finishParentGoogleSignIn(data)
        else pendingFamilyMemberLogin = false
        return
    }

    if (requestCode == GOOGLE_PARENT_SIGN_IN) {
        if (resultCode == RESULT_OK) finishParentGoogleLink(data)
        return
    }

    if (requestCode == HEADER_BACKGROUND_PICKER && resultCode == RESULT_OK) {
        val uri = data?.data
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit().putString("header_custom_photo_uri", uri.toString()).apply()
            applyHeaderCustomization()
        }
        return
    }

    if (requestCode == PARENT_ACCOUNT_AVATAR_PICKER && resultCode == RESULT_OK) {
        val uri = data?.data
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) { }
            getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                .putString("parent_account_avatar_uri", uri.toString()).apply()
            if (accountSettingsOverlay != null) renderAccountSettingsHome()
        }
        return
    }

    if (requestCode == PARENT_MEDIA_PICKER && resultCode == RESULT_OK) {
        val uri = data?.data
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) { }
            startParentMediaTransfer(uri)
        }
        return
    }

    if (requestCode == MP3_PICKER &&
        resultCode == RESULT_OK
    ) {
        val uri = data?.data ?: return

        val code = selectedChildCode
        if (code.isNullOrBlank() || childConnected[code] != true) {
            statusText.text = "Pilih HP anak yang sudah terhubung terlebih dahulu"
            return
        }

        showMediaTransferStatus("Menyiapkan koneksi untuk mengirim MP3", active = true)
        requestRemoteAudio(code, "start") { sent, error ->
            if (!sent) {
                showMediaTransferStatus("Gagal meminta koneksi audio: ${error ?: "koneksi"}", active = false)
                return@requestRemoteAudio
            }
            val sendFile = {
                val manager = mp3TransferManager
                if (manager == null) {
                    stopRemoteAudioAfterSetupFailure(code, "Ruang audio belum siap. Silakan pilih MP3 lagi.")
                } else {
                    manager.send(uri)
                }
            }
            if (room != null && activeRoomCode == code) {
                sendFile()
            } else {
                connectToLiveKit(
                    code,
                    onConnected = sendFile,
                    onFailure = { error ->
                        showMediaTransferStatus("Gagal menyiapkan ruang MP3: $error", active = false)
                        stopRemoteAudioAfterSetupFailure(code, "Gagal menyiapkan ruang MP3: $error")
                    }
                )
            }
        }
    }
}

private fun openAdminWhatsApp() {
    val message = "Halo Admin, saya membutuhkan bantuan terkait aplikasimu"
    val url = "https://wa.me/6282233886876?text=${Uri.encode(message)}"
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (error: Exception) {
        Toast.makeText(this, "WhatsApp atau browser tidak tersedia", Toast.LENGTH_LONG).show()
    }
}

private fun playReceivedMp3() {
    val file = receivedMp3File

    if (file == null || !file.exists()) {
        statusText.text = "Belum ada MP3 yang diterima"
        return
    }

    try {
        val intent = Intent(this, AudioPlaybackService::class.java).apply {
            action = AudioPlaybackService.ACTION_PLAY
            putExtra(AudioPlaybackService.EXTRA_FILE_PATH, file.absolutePath)
        }
        ContextCompat.startForegroundService(this, intent)
        statusText.text = "Menyiapkan pemutaran audio..."
    } catch (error: Exception) {
        statusText.text = "Gagal memulai pemutaran: ${error.message}"
    }
}

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (requestCode == PARENT_MEDIA_WRITE_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                showChildParentMediaReceiveConsent()
            } else {
                Toast.makeText(this, "Izin penyimpanan diperlukan agar file dapat masuk ke galeri pada Android lama.", Toast.LENGTH_LONG).show()
            }
        }

        if (requestCode == BACKUP_MEDIA_PERMISSION) {
            if (hasFullGalleryMediaAccessForBackup()) {
                enableChildDriveBackupAfterPermission()
            } else {
                Toast.makeText(this, "Izin penuh foto dan video belum diberikan. Backup tetap nonaktif; Anda dapat mengubah akses media melalui Pengaturan Android.", Toast.LENGTH_LONG).show()
                updateChildGalleryPanel()
            }
        }

        if (requestCode == GALLERY_MEDIA_PERMISSION) {
            val granted = hasGalleryMediaAccess()
            if (granted) {
                updateGalleryConsentOnServer(true) { startChildGalleryP2pIfAllowed() }
                Toast.makeText(this, "Izin media galeri aktif.", Toast.LENGTH_LONG).show()
            } else {
                stopChildGalleryP2p()
                getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                    .putBoolean("child_gallery_sharing_enabled", false)
                    .putBoolean("child_gallery_server_consent_confirmed", false).apply()
                updateGalleryConsentOnServer(false)
                Toast.makeText(this, "Izin foto/video tidak diberikan. Berbagi galeri tetap nonaktif.", Toast.LENGTH_LONG).show()
            }
            updateChildGalleryPanel()
        }

        if (requestCode == CAMERA_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                requestCameraAudioConsent()
            } else {
                statusText.text = "Izin kamera tidak diberikan. Fitur kamera jarak jauh tetap nonaktif."
            }
        }

        if (requestCode == CAMERA_AUDIO_PERMISSION) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                requestCameraPlaybackCaptureConsent()
            } else {
                getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                    .putBoolean("remote_camera_audio_consent", false).apply()
                Toast.makeText(this, "Izin mikrofon tidak diberikan. Kamera tetap dapat digunakan tanpa suara.", Toast.LENGTH_LONG).show()
                armRemoteCameraStandby()
            }
        }

        if (requestCode == MIC_PERMISSION) {
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            ) {
                if (pendingConversationMicPermission) {
                    pendingConversationMicPermission = false
                    startLiveConversation()
                } else {
                    startMicrophone()
                }
            } else {
                pendingConversationMicPermission = false
                statusText.text = "Izin mikrofon tidak diberikan"
            }
        }

        if (requestCode == CHILD_TALK_MIC_PERMISSION) {
            childTalkPermissionRequestInFlight = false
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                getSharedPreferences("parent_audio", MODE_PRIVATE).edit()
                    .putBoolean("child_talk_mic_consent", true)
                    .apply()
                ensureChildConversationServiceReady()
            } else {
                statusText.text = "Percakapan langsung belum siap • izin mikrofon belum diberikan"
                Toast.makeText(
                    this,
                    "Izin mikrofon diperlukan satu kali agar anak dapat membalas percakapan.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        if (requestCode == LOCATION_PERMISSION) {
            val locationGranted =
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (locationGranted) {
                continueStartingChildLocationSharing()
            } else {
                pendingLocationStart = false
                Toast.makeText(this, "Izin lokasi tidak diberikan. Berbagi lokasi tetap nonaktif.", Toast.LENGTH_LONG).show()
            }
        }

        if (requestCode == LOCATION_NOTIFICATION_PERMISSION) {
            val notificationsGranted = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (notificationsGranted) {
                // Location sharing remains user-visible through its foreground-service notification.
                continueStartingChildLocationSharing()
            } else {
                // Do not immediately request the same denied permission again.
                pendingLocationStart = false
                Toast.makeText(
                    this,
                    "Izin notifikasi tidak diberikan. Berbagi lokasi belum dimulai; Anda dapat mengaktifkannya nanti melalui menu lokasi.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        if (requestCode == OPERATOR_PERMISSION) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (granted) {
                    "Izin nama operator diberikan. Informasi operator akan diperbarui."
                } else {
                    "Izin nama operator tidak diberikan. Fitur baterai dan jaringan tetap berjalan."
                },
                Toast.LENGTH_LONG
            ).show()
            if (granted) ChildDeviceStatusWorker.schedule(this)
        }

        if (requestCode == SCHEDULE_NOTIFICATION_PERMISSION) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (granted) {
                    "Notifikasi pengingat jadwal diaktifkan"
                } else {
                    "Notifikasi jadwal belum diizinkan. Pengingat mungkin tidak muncul."
                },
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        stopMediaStatusAnimation()
        stopChildPresenceRefresh()
        stopParentMediaTransfer()
        ParentDriveBackupMediaGate.resume(this, ParentDriveBackupMediaGate.REASON_AUDIO_LIVE)
        parentDriveBackupPausedForAudioLive = false
        ParentDriveBackupMediaGate.resume(this, ParentDriveBackupMediaGate.REASON_MP3_TRANSFER)
        parentDriveBackupPausedForMp3Transfer = false
        pairingListener?.remove()
        childListeners.values.forEach { it.remove() }
        childListeners.clear()
        childAudioActivityText.removeCallbacks(staleStatusRunnable)
        notificationHistoryListener?.remove()
        notificationHistoryListener = null
        notificationPairingStatusListener?.remove()
        notificationPairingStatusListener = null
        notificationUnreadListener?.remove()
        notificationUnreadListener = null
        notificationUnreadChildCode = null

        conversationRoomEventsJob?.cancel()
        conversationRoomEventsJob = null
        activityScope.launch {
            room?.localParticipant?.setMicrophoneEnabled(false)
            room?.disconnect()
            room?.release()
            room = null
            activeRoomCode = null
        }

        activityScope.cancel()

        if (parentDriveBackupBound) {
            try { unbindService(parentDriveBackupConnection) } catch (_: Exception) { }
            parentDriveBackupBound = false
        }
        parentDriveBackupBinder = null
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED

        super.onDestroy()
    }
}
