package com.santethp

import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import livekit.org.webrtc.VideoFrame
import livekit.org.webrtc.VideoSink
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

internal data class TrackedCameraObject(
    val trackingId: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

internal class CameraObjectTracker(
    private val onObjects: (List<TrackedCameraObject>) -> Unit,
    private val onError: (String) -> Unit,
) : VideoSink, AutoCloseable {
    private val detector: ObjectDetector = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects()
            .enableClassification()
            .build()
    )
    private val enabled = AtomicBoolean(false)
    private val processing = AtomicBoolean(false)
    @Volatile private var lastFrameAt = 0L

    fun setEnabled(value: Boolean) {
        enabled.set(value)
        if (!value) onObjects(emptyList())
    }

    override fun onFrame(frame: VideoFrame) {
        if (!enabled.get() || processing.get()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameAt < 350L) return
        lastFrameAt = now
        if (!processing.compareAndSet(false, true)) return

        val i420 = runCatching { frame.buffer.toI420() }.getOrNull()
        if (i420 == null) {
            processing.set(false)
            return
        }
        try {
            val width = i420.width
            val height = i420.height
            if (width < 2 || height < 2) {
                processing.set(false)
                return
            }
            val nv21 = ByteArray(width * height * 3 / 2)
            copyPlane(i420.dataY, i420.strideY, width, height, nv21, 0)
            val chromaOffset = width * height
            val u = i420.dataU
            val v = i420.dataV
            var out = chromaOffset
            for (row in 0 until height / 2) {
                for (col in 0 until width / 2) {
                    nv21[out++] = v.get(row * i420.strideV + col)
                    nv21[out++] = u.get(row * i420.strideU + col)
                }
            }
            val rotation = ((frame.rotation % 360) + 360) % 360
            val input = InputImage.fromByteArray(
                nv21, width, height, rotation, InputImage.IMAGE_FORMAT_NV21
            )
            detector.process(input)
                .addOnSuccessListener { found ->
                    val displayWidth = if (rotation == 90 || rotation == 270) height else width
                    val displayHeight = if (rotation == 90 || rotation == 270) width else height
                    val result = found.mapIndexed { index, item ->
                        val box = item.boundingBox
                        TrackedCameraObject(
                            item.trackingId ?: -(index + 1),
                            (box.left / displayWidth.toFloat()).coerceIn(0f, 1f),
                            (box.top / displayHeight.toFloat()).coerceIn(0f, 1f),
                            (box.right / displayWidth.toFloat()).coerceIn(0f, 1f),
                            (box.bottom / displayHeight.toFloat()).coerceIn(0f, 1f),
                        )
                    }
                    onObjects(result)
                }
                .addOnFailureListener { error ->
                    onError(error.localizedMessage ?: "Deteksi objek gagal")
                }
                .addOnCompleteListener { processing.set(false) }
        } catch (error: Exception) {
            processing.set(false)
            onError(error.localizedMessage ?: "Frame kamera tidak dapat dianalisis")
        } finally {
            i420.release()
        }
    }

    private fun copyPlane(
        source: ByteBuffer, stride: Int, width: Int, height: Int,
        target: ByteArray, offset: Int,
    ) {
        for (row in 0 until height) {
            for (col in 0 until width) {
                target[offset + row * width + col] = source.get(row * stride + col)
            }
        }
    }

    override fun close() {
        enabled.set(false)
        detector.close()
    }
}
