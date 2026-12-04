package com.santethp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

internal class CameraTrackingOverlay(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2f
    }
    @Volatile private var objects: List<TrackedCameraObject> = emptyList()
    @Volatile var selectedTrackingId: Int? = null
        private set

    fun updateObjects(value: List<TrackedCameraObject>) {
        objects = value
        postInvalidate()
    }

    fun selectAt(x: Float, y: Float): TrackedCameraObject? {
        val nx = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
        val ny = (y / height.coerceAtLeast(1)).coerceIn(0f, 1f)
        val snapshot = objects
        val selected = snapshot.firstOrNull {
            nx >= it.left && nx <= it.right && ny >= it.top && ny <= it.bottom
        } ?: snapshot.minByOrNull {
            val dx = it.centerX - nx
            val dy = it.centerY - ny
            dx * dx + dy * dy
        }?.takeIf {
            val dx = it.centerX - nx
            val dy = it.centerY - ny
            dx * dx + dy * dy < 0.09f
        }
        selectedTrackingId = selected?.trackingId
        invalidate()
        return selected
    }

    fun clearSelection() {
        selectedTrackingId = null
        objects = emptyList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        objects.forEach { item ->
            val selected = item.trackingId == selectedTrackingId
            paint.color = if (selected) 0xFFFFC107.toInt() else 0xFF35D07F.toInt()
            paint.strokeWidth = resources.displayMetrics.density * if (selected) 3f else 2f
            canvas.drawRoundRect(
                RectF(item.left * w, item.top * h, item.right * w, item.bottom * h),
                8f, 8f, paint
            )
        }
    }
}
