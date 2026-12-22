package com.omnicam.hub.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Pure #000000 OLED-off Stealth Black Screen overlay (Heat & Burn-in Saver).
 *
 * - Consumes accidental single taps while streaming continues uninterrupted at 1080p 120fps.
 * - Requires a deliberate DOUBLE-TAP or SWIPE-UP gesture to wake the display.
 * - Shows a faint wake hint for 2.5 seconds on activation, then drops to pure black
 *   (with a subtle 3px dim red corner indicator if this camera is LIVE on Program).
 */
class StealthOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onWakeRequested: (() -> Unit)? = null

    private var tallyProgramActive = false
    private var showHint = false
    private val density = resources.displayMetrics.density

    private val hideHintRunnable = Runnable {
        showHint = false
        invalidate()
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 148, 163, 184)
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
    }

    private val tallyDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 239, 68, 68) // Dim red corner dot for On-Air awareness
        style = Paint.Style.FILL
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                onWakeRequested?.invoke()
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null) return false
                val dy = e1.y - e2.y
                val dx = abs(e1.x - e2.x)
                // Deliberate swipe-up unlock alternative
                if (dy > 140f * density && dy > dx * 1.5f && velocityY < -400f) {
                    onWakeRequested?.invoke()
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // Briefly flash subtle wake hint so user knows double-tap unlocks
                flashWakeHint()
                return true
            }
        }
    )

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        isFocusable = true
    }

    fun setTallyProgram(isProgram: Boolean) {
        if (tallyProgramActive != isProgram) {
            tallyProgramActive = isProgram
            invalidate()
        }
    }

    fun flashWakeHint() {
        showHint = true
        removeCallbacks(hideHintRunnable)
        postDelayed(hideHintRunnable, 2200L)
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        return true // Always consume touches while Stealth Black Screen is active
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)

        if (tallyProgramActive) {
            // Subtle dim red dot in top-right corner to minimize burn-in while showing On-Air status
            val r = 2.5f * density
            canvas.drawCircle(width - 14f * density, 14f * density, r, tallyDotPaint)
        }

        if (showHint) {
            canvas.drawText(
                "STEALTH MODE • DOUBLE-TAP OR SWIPE UP TO WAKE",
                width / 2f,
                height / 2f,
                hintPaint
            )
        }
    }
}
