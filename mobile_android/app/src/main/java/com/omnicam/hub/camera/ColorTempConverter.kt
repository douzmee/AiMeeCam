package com.omnicam.hub.camera

import android.hardware.camera2.params.RggbChannelVector
import kotlin.math.ln
import kotlin.math.pow

/**
 * Pure-Kotlin Kelvin (2500K-8500K) + Tint (-50..+50) to Camera2 RGGB channel gains converter.
 * Separated into [RggbGains] so it can be verified directly by JVM unit tests without Robolectric.
 */
data class RggbGains(
    val red: Float,
    val greenEven: Float,
    val greenOdd: Float,
    val blue: Float
) {
    fun toCamera2Vector(): RggbChannelVector {
        return RggbChannelVector(red, greenEven, greenOdd, blue)
    }
}

object ColorTempConverter {

    /**
     * Converts white balance [kelvin] (2500..8500 K) and [tint] (-50..+50 green<->magenta)
     * into normalized Camera2 RGGB channel gains suitable for COLOR_CORRECTION_GAINS.
     */
    fun kelvinTintToGains(kelvin: Int, tint: Int = 0): RggbGains {
        val k = kelvin.coerceIn(2500, 8500)
        val temp = k / 100.0

        // Tanner Helland blackbody approximation (0..255)
        val r: Double
        val g: Double
        val b: Double

        if (temp <= 66.0) {
            r = 255.0
            g = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(1.0, 255.0)
            b = if (temp <= 19.0) {
                1.0
            } else {
                (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(1.0, 255.0)
            }
        } else {
            r = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(1.0, 255.0)
            g = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(1.0, 255.0)
            b = 255.0
        }

        // Convert illuminant color into inverse white-balance compensation gains normalized around green=1.0.
        // Warmer target Kelvin (>5600K) boosts red / cuts blue; cooler target Kelvin (<5600K) boosts blue / cuts red.
        // Reference daylight ~5600K produces near-unity gains.
        val refRedGain = 1.0
        val refBlueGain = 1.0
        val rawRedGain = (r / g).coerceIn(0.4, 3.2) * refRedGain
        val rawBlueGain = (b / g).coerceIn(0.4, 3.2) * refBlueGain

        // Apply green <-> magenta tint (-50 boosts green, +50 reduces green / boosts magenta)
        val tintFactor = 1.0 - (tint.coerceIn(-50, 50) * 0.006)
        val greenGain = tintFactor.coerceIn(0.65, 1.35).toFloat()

        // Scale gains into Camera2 safe operating range (~0.8 .. 3.5)
        val redGain = (rawRedGain * 1.6).coerceIn(0.6, 3.8).toFloat()
        val blueGain = (rawBlueGain * 1.6).coerceIn(0.6, 3.8).toFloat()

        return RggbGains(
            red = redGain,
            greenEven = greenGain,
            greenOdd = greenGain,
            blue = blueGain
        )
    }

    /**
     * Maps normalized OmniCam focus distance [0.0 = closest macro, 1.0 = infinity]
     * to Camera2 LENS_FOCUS_DISTANCE in diopters [minimumFocusDistance .. 0.0].
     */
    fun normalizedFocusToDiopters(normalizedDistance: Double, minimumFocusDistance: Float): Float {
        if (minimumFocusDistance <= 0f) return 0f
        val clamped = normalizedDistance.coerceIn(0.0, 1.0)
        return ((1.0 - clamped) * minimumFocusDistance).toFloat().coerceIn(0f, minimumFocusDistance)
    }

    /**
     * Maps Camera2 LENS_FOCUS_DISTANCE in diopters back to normalized [0.0 = macro, 1.0 = infinity].
     */
    fun dioptersToNormalizedFocus(diopters: Float, minimumFocusDistance: Float): Double {
        if (minimumFocusDistance <= 0f) return 1.0
        val ratio = (diopters / minimumFocusDistance).coerceIn(0f, 1f)
        return (1.0 - ratio.toDouble()).coerceIn(0.0, 1.0)
    }
}
