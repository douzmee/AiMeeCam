package com.omnicam.hub.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * On-screen production framing aids:
 * - Toggleable Rule-of-Thirds 3x3 Grid
 * - Toggleable 9:16 Vertical Safe Zone (essential when shooting 16:9 landscape for vertical crops)
 * - Animated Tap-to-Focus reticle (for both local phone taps and remote PC Hub tap_to_focus)
 */
class FramingGuideOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class GuideMode {
        OFF,
        RULE_OF_THIRDS,
        THIRDS_AND_SAFE_9_16
    }

    private val density = resources.displayMetrics.density
    private var guideMode: GuideMode = GuideMode.OFF

    private var reticleX = -1f
    private var reticleY = -1f
    private var reticleLocked = false
    private var reticleVisible = false
    private val hideReticleRunnable = Runnable {
        reticleVisible = false
        invalidate()
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255)
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }

    private val safeMaskPaint = Paint().apply {
        color = Color.argb(95, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val safeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 56, 189, 248) // Accent sky blue
        strokeWidth = 1.5f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 6f * density), 0f)
    }

    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15") // Broadcast focus yellow
        strokeWidth = 2.2f * density
        style = Paint.Style.STROKE
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun cycleGuideMode(): GuideMode {
        guideMode = when (guideMode) {
            GuideMode.OFF -> GuideMode.RULE_OF_THIRDS
            GuideMode.RULE_OF_THIRDS -> GuideMode.THIRDS_AND_SAFE_9_16
            GuideMode.THIRDS_AND_SAFE_9_16 -> GuideMode.OFF
        }
        invalidate()
        return guideMode
    }

    fun getGuideMode(): GuideMode = guideMode

    fun showFocusReticle(normalizedX: Float, normalizedY: Float, locked: Boolean = false) {
        reticleX = normalizedX.coerceIn(0f, 1f)
        reticleY = normalizedY.coerceIn(0f, 1f)
        reticleLocked = locked
        reticleVisible = true
        removeCallbacks(hideReticleRunnable)
        postDelayed(hideReticleRunnable, 2200L)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. 9:16 Safe Zone (when landscape width > height)
        if (guideMode == GuideMode.THIRDS_AND_SAFE_9_16 && w > h) {
            val safeW = h * (9f / 16f)
            val left = (w - safeW) / 2f
            val right = left + safeW
            canvas.drawRect(0f, 0f, left, h, safeMaskPaint)
            canvas.drawRect(right, 0f, w, h, safeMaskPaint)
            canvas.drawRect(left, 1f, right, h - 1f, safeBorderPaint)
        }

        // 2. Rule-of-Thirds 3x3 Grid
        if (guideMode != GuideMode.OFF) {
            val x1 = w / 3f
            val x2 = (w * 2f) / 3f
            val y1 = h / 3f
            val y2 = (h * 2f) / 3f
            canvas.drawLine(x1, 0f, x1, h, gridPaint)
            canvas.drawLine(x2, 0f, x2, h, gridPaint)
            canvas.drawLine(0f, y1, w, y1, gridPaint)
            canvas.drawLine(0f, y2, w, y2, gridPaint)
        }

        // 3. Tap-to-Focus Reticle
        if (reticleVisible && reticleX >= 0f && reticleY >= 0f) {
            val cx = reticleX * w
            val cy = reticleY * h
            val half = 28f * density
            canvas.drawRect(cx - half, cy - half, cx + half, cy + half, reticlePaint)
            val tick = 7f * density
            canvas.drawLine(cx - half, cy, cx - half + tick, cy, reticlePaint)
            canvas.drawLine(cx + half - tick, cy, cx + half, cy, reticlePaint)
            canvas.drawLine(cx, cy - half, cx, cy - half + tick, reticlePaint)
            canvas.drawLine(cx, cy + half - tick, cx, cy + half, reticlePaint)
            val text = if (reticleLocked) "AF LOCK" else "AF"
            canvas.drawText(text, cx, cy - half - 8f * density, labelPaint)
        }
    }
}
