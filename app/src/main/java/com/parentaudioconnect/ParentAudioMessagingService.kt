package com.santethp

import android.util.Log
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class ParentAudioMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)

        getSharedPreferences("parent_audio", MODE_PRIVATE)
            .edit()
            .putString("fcm_token", token)
            .apply()

        Log.i(TAG, "FCM registration token refreshed")
        registerRefreshedToken(token)
    }

    private fun registerRefreshedToken(token: String) {
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val role = prefs.getString("pair_role", null) ?: return
        val codes = when (role) {
            "child" -> listOfNotNull(prefs.getString("pair_code", null))
            "parent" -> {
                val result = mutableListOf<String>()
                val saved = prefs.getString("parent_children", null)
                if (!saved.isNullOrBlank()) {
                    try {
                        val json = JSONObject(saved)
                        json.keys().forEach { result.add(it) }
                    } catch (error: Exception) {
                        Log.w(TAG, "Could not read saved child list", error)
                    }
                }
                if (result.isEmpty()) prefs.getString("pair_code", null)?.let { result.add(it) }
                result
            }
            else -> emptyList()
        }.filter { it.isNotBlank() }.distinct()

        if (codes.isEmpty()) return
        val user = FirebaseAuth.getInstance().currentUser ?: return
        user.getIdToken(false).addOnSuccessListener { result ->
            val idToken = result.token ?: return@addOnSuccessListener
            codes.forEach { code ->
                networkExecutor.execute {
                    registerToken(code, idToken, token)
                }
            }
        }.addOnFailureListener { error ->
            Log.w(TAG, "Could not obtain Firebase token for FCM registration", error)
        }
    }

    private fun registerToken(code: String, idToken: String, fcmToken: String) {
        val connection = URL(REGISTER_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject()
                .put("idToken", idToken)
                .put("code", code)
                .put("fcmToken", fcmToken)
            connection.outputStream.use {
                it.write(body.toString().toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }
                Log.w(TAG, "FCM token registration failed for pairing $code: HTTP $status $detail")
            } else {
                Log.i(TAG, "FCM token registered for pairing $code")
            }
        } catch (error: Exception) {
            Log.w(TAG, "FCM token registration request failed", error)
        } finally {
            connection.disconnect()
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)

        val command = message.data["command"]
        val code = message.data["code"]
        if (command == "SAFE_ZONE_EVENT") {
            val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
            val allowedCodes = mutableSetOf<String>()
            prefs.getString("pair_code", null)?.let { allowedCodes.add(it) }
            val savedChildren = prefs.getString("parent_children", null)
            if (!savedChildren.isNullOrBlank()) {
                try {
                    val json = JSONObject(savedChildren)
                    json.keys().forEach { allowedCodes.add(it) }
                } catch (error: Exception) {
                    Log.w(TAG, "Could not validate safe-zone pairing", error)
                }
            }
            if (prefs.getString("pair_role", null) == "parent" &&
                !code.isNullOrBlank() && code in allowedCodes
            ) {
                showSafeZoneNotification(
                    message.data["eventId"] ?: System.currentTimeMillis().toString(),
                    message.data["zoneName"] ?: "zona aman",
                    message.data["transition"] ?: "EXIT"
                )
            }
            return
        }
        val prefs = getSharedPreferences("parent_audio", MODE_PRIVATE)
        val savedCode = prefs.getString("pair_code", null)
        val isChild = prefs.getString("pair_role", null) == "child"
        val isArmed = prefs.getBoolean("remote_camera_armed", false)

        if (command in setOf("TALK_START", "TALK_STOP") &&
            isChild && !code.isNullOrBlank() && code == savedCode
        ) {
            val enableMicrophone = command == "TALK_START"
            val delivered = ChildAudioConnectionService.deliverTalkCommand(
                enableMicrophone, message.data["serverId"]
            )
            if (!delivered && enableMicrophone) {
                showTalkPreparationNotification()
            }
            Log.i(TAG, "Remote conversation command: $command, prepared=$delivered")
            return
        }

        if (command in setOf("AUDIO_START", "AUDIO_STOP") &&
            isChild && !code.isNullOrBlank() && code == savedCode
        ) {
            try {
                val audioIntent = android.content.Intent(
                    this, ChildAudioConnectionService::class.java
                ).apply {
                    action = if (command == "AUDIO_START") {
                        ChildAudioConnectionService.ACTION_CONNECT
                    } else {
                        ChildAudioConnectionService.ACTION_DISCONNECT
                    }
                    putExtra(ChildAudioConnectionService.EXTRA_SERVER_ID, message.data["serverId"])
                }
                if (command == "AUDIO_START") {
                    ContextCompat.startForegroundService(this, audioIntent)
                } else {
                    // Stop an existing service without creating a new background service instance.
                    stopService(audioIntent)
                }
                Log.i(TAG, "Remote audio command delivered: $command")
            } catch (error: Exception) {
                Log.w(TAG, "Could not deliver remote audio command: $command", error)
            }
            return
        }

        if (command in setOf("CAMERA_START", "CAMERA_STOP") &&
            isChild && isArmed && !code.isNullOrBlank() && code == savedCode
        ) {
            try {
                val stop = command == "CAMERA_STOP"
                if (stop) {
                    // A stop command is valid only for the most recently accepted
                    // session. A delayed stop from an older session must not end a
                    // newer camera stream.
                    val stopSession = message.data["sessionId"].orEmpty()
                    val stopOrder = stopSession.substringBefore('_').toLongOrNull(36) ?: 0L
                    val latestCode = prefs.getString("camera_latest_session_code", null)
                    val latestSession = if (latestCode == code) {
                        prefs.getString("camera_latest_session", null)
                    } else null
                    val latestOrder = latestSession?.substringBefore('_')?.toLongOrNull(36) ?: 0L
                    if (stopSession.isBlank() || stopOrder <= 0L ||
                        (latestSession != null && latestSession != stopSession &&
                            (latestOrder <= 0L || stopOrder <= latestOrder))
                    ) {
                        Log.i(TAG, "Ignoring stale or sessionless Camera Live stop request")
                        return
                    }
                    // Record a stop even when its START FCM has not arrived yet.
                    // This tombstone prevents a delayed START for the same session
                    // from turning the camera on after the Owner has already closed it.
                    prefs.edit()
                        .putString("camera_latest_session_code", code)
                        .putString("camera_latest_session", stopSession)
                        .remove("camera_pending_start")
                        .remove("camera_pending_code")
                        .remove("camera_pending_session")
                        .remove("camera_pending_server")
                        .remove("camera_pending_facing")
                        .remove("camera_pending_resolution")
                        .commit()
                } else {
                    val incomingSession = message.data["sessionId"] ?: message.data["requestId"].orEmpty()
                    val incomingOrder = incomingSession.substringBefore('_').toLongOrNull(36) ?: 0L
                    val latestCode = prefs.getString("camera_latest_session_code", null)
                    val latestSession = if (latestCode == code) {
                        prefs.getString("camera_latest_session", null)
                    } else null
                    val latestOrder = latestSession?.substringBefore('_')?.toLongOrNull(36) ?: 0L

                    // Session IDs are generated by the Owner as <base36 timestamp>_<uuid>.
                    // Keep the latest accepted ID even after a stop/task swipe so a
                    // duplicate or delayed FCM can never revive an ended room.
                    val isDuplicatePendingDelivery = incomingSession == latestSession &&
                        prefs.getBoolean("camera_pending_start", false)
                    if (incomingSession.isBlank() || incomingOrder <= 0L ||
                        (latestSession != null && !isDuplicatePendingDelivery &&
                            (latestOrder <= 0L || incomingOrder <= latestOrder))
                    ) {
                        Log.i(TAG, "Ignoring duplicate ended or stale Camera Live start request")
                        return
                    }
                    // A duplicate FCM may retry delivery only while this session is
                    // still pending/active. Once stopped or removed from Recents,
                    // camera_pending_start is cleared and the same ID is rejected.
                    prefs.edit()
                        .putString("camera_latest_session_code", code)
                        .putString("camera_latest_session", incomingSession)
                        .putBoolean("camera_pending_start", true)
                        .putString("camera_pending_code", code)
                        .putString("camera_pending_session", incomingSession)
                        .putString("camera_pending_server", message.data["serverId"])
                        .putString("camera_pending_facing", message.data["facing"] ?: "front")
                        .putString("camera_pending_resolution", message.data["resolution"] ?: "360")
                        .commit()
                }
                val cameraIntent = android.content.Intent(this, CameraLiveChildService::class.java).apply {
                    action = if (stop) CameraLiveChildService.ACTION_STOP else CameraLiveChildService.ACTION_START
                    putExtra(CameraLiveChildService.EXTRA_CODE, code)
                    putExtra(
                        CameraLiveChildService.EXTRA_REQUEST_ID,
                        if (stop) message.data["sessionId"] else message.data["sessionId"] ?: message.data["requestId"]
                    )
                    putExtra(CameraLiveChildService.EXTRA_SERVER_ID, message.data["serverId"])
                    putExtra(CameraLiveChildService.EXTRA_FACING, message.data["facing"] ?: "front")
                    putExtra(CameraLiveChildService.EXTRA_RESOLUTION, message.data["resolution"] ?: "360")
                }
                ContextCompat.startForegroundService(this, cameraIntent)
                Log.i(TAG, "Camera Live command delivered: $command")
            } catch (error: Exception) {
                Log.w(TAG, "Could not deliver Camera Live command: $command", error)
                if (command == "CAMERA_START") showCameraStandbyRecoveryNotification(
                    error.localizedMessage ?: "Android membatasi aktivasi kamera dari latar belakang"
                )
            }
        } else if (command?.startsWith("CAMERA_") == true) {
            Log.i(TAG, "Camera command ignored: pairing mismatch, standby disabled, or unsupported command")
        }
    }

    private fun showCameraStandbyRecoveryNotification(reason: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CAMERA_RECOVERY_CHANNEL,
                    "Pemulihan siaga kamera",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Petunjuk saat Android membatasi aktivasi kamera jarak jauh"
                }
            )
        }
        val openApp = PendingIntent.getActivity(
            this, CAMERA_RECOVERY_NOTIFICATION_ID,
            android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val detail = "Android belum mengizinkan layanan kamera berjalan di latar belakang. Buka SantetHP pada HP anggota, aktifkan kembali Siaga Kamera, lalu coba mulai Live Cam lagi. Detail: $reason"
        val notification = NotificationCompat.Builder(this, CAMERA_RECOVERY_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("SantetHP • Siaga kamera perlu dibuka ulang")
            .setContentText("Buka SantetHP di HP anggota untuk mengaktifkan kembali siaga kamera.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        manager.notify(CAMERA_RECOVERY_NOTIFICATION_ID, notification)
    }

    private fun showTalkPreparationNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    TALK_CHANNEL,
                    "Persiapan percakapan langsung",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Petunjuk untuk menyiapkan mikrofon percakapan di perangkat anak"
                }
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 4202, android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, TALK_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle("SantetHP • Percakapan belum siap")
            .setContentText("Buka SantetHP untuk menyiapkan layanan percakapan dan izin mikrofon.")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Buka SantetHP di perangkat anak untuk menyiapkan percakapan. Mikrofon hanya aktif ketika orang tua memulai percakapan dan akan mati saat percakapan diakhiri."
                )
            )
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        manager.notify(TALK_NOTIFICATION_ID, notification)
    }

    private fun showSafeZoneNotification(eventId: String, zoneName: String, transition: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    SAFE_ZONE_CHANNEL,
                    "Notifikasi zona aman",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Pemberitahuan saat perangkat anak masuk atau keluar zona aman" }
            )
        }
        val entering = transition == "ENTER"
        val title = if (entering) "Masuk zona aman" else "Keluar dari zona aman"
        val body = if (entering) "Perangkat anak tiba di $zoneName." else "Perangkat anak keluar dari $zoneName."
        val openApp = PendingIntent.getActivity(
            this, 2501, android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, SAFE_ZONE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle("SantetHP • $title")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        manager.notify(eventId.hashCode(), notification)
    }

    companion object {
        private const val TAG = "ParentAudioFCM"
        private const val SAFE_ZONE_CHANNEL = "santethp_safe_zone_events"
        private const val TALK_CHANNEL = "santethp_talk_setup"
        private const val TALK_NOTIFICATION_ID = 4202
        private const val CAMERA_RECOVERY_CHANNEL = "santethp_camera_recovery"
        private const val CAMERA_RECOVERY_NOTIFICATION_ID = 4313
        private const val REGISTER_URL =
            "https://parent-audio-token.yudhis-r15.workers.dev/register-device"
        private val networkExecutor = Executors.newSingleThreadExecutor()
    }
}
