package com.santethp

import android.app.Activity
import android.content.Intent

/**
 * Kerangka build stub: Google Drive authorization belongs to the parent application.
 * The real implementation remains in the SantetHP app source set.
 */
class GoogleDriveAuthorization(private val activity: Activity) {
    fun interface Callback {
        fun onResult(accessToken: String?, error: String?)
    }

    companion object {
        const val REQUEST_CODE = 7419
    }

    fun authorize(callback: Callback) {
        callback.onResult(null, "Otorisasi Google Drive hanya tersedia di aplikasi orang tua.")
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean = false
}
