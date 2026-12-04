package com.santethp

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log

/** Independent watchdog for the explicitly armed Camera Live standby service. */
class CameraLiveRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences("parent_audio", Context.MODE_PRIVATE)
        val code = prefs.getString("pair_code", null)
        val armed = prefs.getBoolean("remote_camera_armed", false)
        val isChild = prefs.getString("pair_role", null) == "child"
        val hasCameraPermission =
            context.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

        if (!isChild || !armed || code.isNullOrBlank() || !hasCameraPermission) {
            cancel(context)
            Log.i(TAG, "Camera recovery skipped: standby is not armed or permission/pairing is unavailable.")
            return
        }

        // Keep retrying independently if Android/OEM terminates the service again.
        schedule(context, WATCHDOG_INTERVAL_MS)
        try {
            val serviceIntent = Intent(context, CameraLiveChildService::class.java)
                .setAction(CameraLiveChildService.ACTION_ARM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.i(TAG, "Camera standby recovery requested.")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to restart CameraLiveChildService.", error)
        }
    }

    companion object {
        private const val TAG = "CameraLiveRecovery"
        private const val ACTION_RECOVER = "com.santethp.camera_live.RECOVER"
        private const val REQUEST_CODE = 4314
        private const val WATCHDOG_INTERVAL_MS = 60_000L

        fun schedule(context: Context, delayMs: Long = WATCHDOG_INTERVAL_MS) {
            try {
                val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val intent = Intent(context, CameraLiveRecoveryReceiver::class.java).setAction(ACTION_RECOVER)
                val pending = PendingIntent.getBroadcast(
                    context, REQUEST_CODE, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
                )
                val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1_000L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !manager.canScheduleExactAlarms()) {
                    manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
                } else {
                    manager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
                }
            } catch (error: Exception) {
                Log.e(TAG, "Unable to schedule camera recovery.", error)
            }
        }

        fun cancel(context: Context) {
            try {
                val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val intent = Intent(context, CameraLiveRecoveryReceiver::class.java).setAction(ACTION_RECOVER)
                val pending = PendingIntent.getBroadcast(
                    context, REQUEST_CODE, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
                )
                manager.cancel(pending)
                pending.cancel()
            } catch (error: Exception) {
                Log.w(TAG, "Unable to cancel camera recovery alarm.", error)
            }
        }
    }
}
