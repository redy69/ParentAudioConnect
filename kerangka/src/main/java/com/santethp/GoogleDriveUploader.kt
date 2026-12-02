package com.santethp

import java.io.File

/**
 * Kerangka build stub: Drive uploads are parent-only and are not available in this APK.
 * The full uploader remains in the SantetHP app source set.
 */
class GoogleDriveUploader(private val accessToken: String) {
    data class UploadedFile(
        val id: String,
        val name: String,
        val mimeType: String,
        val sizeBytes: Long
    )

    fun interface ProgressListener {
        fun onProgress(sentBytes: Long, totalBytes: Long)
    }

    fun ensureBackupFolder(): String {
        throw UnsupportedOperationException("Google Drive hanya tersedia di aplikasi orang tua.")
    }

    fun ensureChildFolder(childKey: String, displayName: String, rootFolderId: String): String {
        throw UnsupportedOperationException("Google Drive hanya tersedia di aplikasi orang tua.")
    }

    fun ensureMediaFolder(childKey: String, mediaType: String, childFolderId: String): String {
        throw UnsupportedOperationException("Google Drive hanya tersedia di aplikasi orang tua.")
    }

    fun renameFolder(folderId: String, newName: String): String {
        throw UnsupportedOperationException("Google Drive hanya tersedia di aplikasi orang tua.")
    }

    fun uploadFile(
        file: File,
        displayName: String,
        mimeType: String,
        parentFolderId: String,
        stableKey: String? = null,
        progress: ProgressListener = ProgressListener { _, _ -> },
        canContinue: () -> Boolean = { true }
    ): UploadedFile {
        throw UnsupportedOperationException("Google Drive hanya tersedia di aplikasi orang tua.")
    }
}
