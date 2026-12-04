package com.santethp

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCharacteristics
import android.util.Range
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.lifecycle.LifecycleOwner
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.video.CameraCapturerUtils
import livekit.org.webrtc.CameraXHelper
import livekit.org.webrtc.getCameraX
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** CameraX controls for the LiveKit 2.30 camera capturer. */
@OptIn(ExperimentalCamera2Interop::class)
internal class CameraLiveCameraController(private val lifecycleOwner: LifecycleOwner) {
    private val provider = CameraXHelper.createCameraProvider(lifecycleOwner)

    fun register() = CameraCapturerUtils.registerCameraProvider(provider)
    fun unregister() = CameraCapturerUtils.unregisterCameraProvider(provider)

    suspend fun exposureRange(track: LocalVideoTrack?): Pair<Int, Int>? {
        val flow = track?.capturer?.getCameraX() ?: return null
        val camera = withTimeoutOrNull(4_000L) { flow.first { it != null } } ?: flow.value ?: return null
        val range = camera.cameraInfo.exposureState.exposureCompensationRange
        return range.lower to range.upper
    }

    suspend fun apply(track: LocalVideoTrack?, control: String, value: Double?, x: Double?, y: Double?): String {
        val cameraFlow = track?.capturer?.getCameraX()
            ?: return "Kontrol kamera lanjutan tidak didukung oleh driver perangkat"
        val camera = withTimeoutOrNull(4_000L) { cameraFlow.first { it != null } }
            ?: cameraFlow.value
            ?: return "Kamera belum siap menerima kontrol"
        val cameraControl = camera.cameraControl
        val camera2 = runCatching { Camera2CameraControl.from(cameraControl) }.getOrNull()
        return when (control) {
            "zoom" -> {
                val zoom = camera.cameraInfo.zoomState.value ?: return "Zoom kamera belum tersedia"
                if (zoom.maxZoomRatio <= zoom.minZoomRatio) return "Zoom tidak didukung"
                val target = (value ?: 1.0).toFloat().coerceIn(zoom.minZoomRatio, zoom.maxZoomRatio)
                cameraControl.setZoomRatio(target)
                "Zoom " + String.format(java.util.Locale.US, "%.1f", target) + "x"
            }
            "exposure" -> {
                val range: Range<Int> = camera.cameraInfo.exposureState.exposureCompensationRange
                if (range.lower == 0 && range.upper == 0) return "Exposure compensation tidak didukung"
                val index = (value ?: 0.0).toInt().coerceIn(range.lower, range.upper)
                cameraControl.setExposureCompensationIndex(index)
                "Exposure disetel ke indeks $index"
            }
            "autofocus" -> {
                val mode = if ((value ?: 1.0) >= 0.5) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    else CaptureRequest.CONTROL_AF_MODE_OFF
                if (camera2 == null) return "Kontrol autofocus Camera2 tidak tersedia"
                val supported = Camera2CameraInfo.from(camera.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(mode) == true
                if (!supported) return "Mode autofocus ini tidak didukung kamera"
                val options = CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, mode).build()
                camera2.setCaptureRequestOptions(options).addListener({}, Executor { it.run() })
                if (mode == CaptureRequest.CONTROL_AF_MODE_OFF) "Autofocus dimatikan" else "Autofocus kontinu aktif"
            }
            "focus_lock" -> {
                if ((value ?: 1.0) < 0.5) {
                    cameraControl.cancelFocusAndMetering()
                    return "Penguncian fokus dilepas"
                }
                val px = (x ?: 0.5).toFloat().coerceIn(0f, 1f)
                val py = (y ?: 0.5).toFloat().coerceIn(0f, 1f)
                val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(px, py)
                val action = FocusMeteringAction.Builder(
                    point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                ).disableAutoCancel().build()
                if (!camera.cameraInfo.isFocusMeteringSupported(action)) return "Tap-to-focus tidak didukung kamera"
                cameraControl.startFocusAndMetering(action)
                "Fokus dan metering ditahan pada titik pilihan"
            }
            "adaptive_exposure" -> {
                if (camera2 == null) return "Adaptive exposure Camera2 tidak tersedia"
                val available = Camera2CameraInfo.from(camera.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
                if (available?.contains(CaptureRequest.CONTROL_AE_MODE_ON) != true) {
                    return "Auto exposure tidak didukung kamera"
                }
                val enabled = (value ?: 1.0) >= 0.5
                val options = CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, !enabled)
                    .build()
                camera2.setCaptureRequestOptions(options).addListener({}, Executor { it.run() })
                if (enabled) "Adaptive exposure aktif" else "Adaptive exposure dijeda"
            }
            "exposure_range" -> {
                val range = camera.cameraInfo.exposureState.exposureCompensationRange
                "Rentang exposure " + range.lower + " sampai " + range.upper
            }
            "ae_lock" -> {
                if (camera2 == null) return "AE lock Camera2 tidak tersedia"
                val lock = (value ?: 0.0) >= 0.5
                val aeLockAvailable = Camera2CameraInfo.from(camera.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
                if (!aeLockAvailable) return "AE lock tidak didukung kamera"
                val options = CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, lock).build()
                camera2.setCaptureRequestOptions(options).addListener({}, Executor { it.run() })
                if (lock) "Exposure dikunci" else "Auto exposure aktif"
            }
            "white_balance" -> {
                if (camera2 == null) return "White balance manual tidak tersedia"
                val mode = when ((value ?: 0.0).toInt()) {
                    1 -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                    2 -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                    3 -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                    4 -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                    else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
                }
                val supportedModes = Camera2CameraInfo.from(camera.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
                if (supportedModes?.contains(mode) != true) return "Mode white balance ini tidak didukung kamera"
                val options = CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, mode).build()
                camera2.setCaptureRequestOptions(options).addListener({}, Executor { it.run() })
                "White balance diperbarui"
            }
            else -> "Kontrol kamera tidak dikenal"
        }
    }
}
