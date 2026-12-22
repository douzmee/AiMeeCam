package com.omnicam.hub.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Full-perimeter Broadcast Tally Light border:
 * - "program" -> crisp solid Red (#EF4444) border around the phone screen
 * - "preview" -> crisp solid Green (#22C55E) border
 * - "idle"    -> hidden
 */
class TallyBorderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var tallyState: String = "idle"
    private val borderStrokePx = 8f * resources.displayMetrics.density

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderStrokePx
        color = Color.TRANSPARENT
    }

    fun setTallyState(state: String, borderHex: String? = null) {
        tallyState = state.lowercase()
        borderPaint.color = when (tallyState) {
            "program" -> parseColorOrDefault(borderHex, Color.parseColor("#EF4444"))
            "preview" -> parseColorOrDefault(borderHex, Color.parseColor("#22C55E"))
            else -> Color.TRANSPARENT
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (tallyState == "idle" || borderPaint.color == Color.TRANSPARENT) return
        val half = borderStrokePx / 2f
        canvas.drawRect(half, half, width - half, height - half, borderPaint)
    }

    private fun parseColorOrDefault(hex: String?, fallback: Int): Int {
        if (hex.isNullOrBlank()) return fallback
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }
}
