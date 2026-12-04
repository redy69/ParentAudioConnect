package com.santethp

import androidx.lifecycle.LifecycleOwner
import io.livekit.android.room.track.video.CameraCapturerUtils
import livekit.org.webrtc.CameraXHelper

/**
 * Registers the app LifecycleOwner with LiveKit's CameraX capturer.
 * Camera exposure, focus, zoom and white-balance overrides are intentionally absent:
 * CameraX keeps its normal automatic camera behavior.
 */
internal class CameraLiveCameraController(lifecycleOwner: LifecycleOwner) {
    private val provider = CameraXHelper.createCameraProvider(lifecycleOwner)

    fun register() = CameraCapturerUtils.registerCameraProvider(provider)
    fun unregister() = CameraCapturerUtils.unregisterCameraProvider(provider)
}
