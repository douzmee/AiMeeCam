package com.omnicam.hub.camera

import com.omnicam.hub.video.GlVideoPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMathTest {

    @Test
    fun focusDistanceNormalization_mapsMacroAndInfinityCorrectly() {
        val minFocusDiopters = 10.0f // 10cm macro lens

        // Protocol: 0.0 = closest macro -> Camera2 LENS_FOCUS_DISTANCE = minimumFocusDistance
        assertEquals(10.0f, ColorTempConverter.normalizedFocusToDiopters(0.0, minFocusDiopters), 0.001f)
        // Protocol: 1.0 = infinity -> Camera2 LENS_FOCUS_DISTANCE = 0.0f
        assertEquals(0.0f, ColorTempConverter.normalizedFocusToDiopters(1.0, minFocusDiopters), 0.001f)
        // Midpoint round-trip
        val midDiopters = ColorTempConverter.normalizedFocusToDiopters(0.35, minFocusDiopters)
        assertEquals(6.5f, midDiopters, 0.01f)
        assertEquals(0.35, ColorTempConverter.dioptersToNormalizedFocus(midDiopters, minFocusDiopters), 0.001)
    }

    @Test
    fun kelvinTintToGains_shiftsRedBlueBalanceAcrossTemperatureRange() {
        val warm = ColorTempConverter.kelvinTintToGains(3200, tint = 0)
        val daylight = ColorTempConverter.kelvinTintToGains(5600, tint = 0)
        val cool = ColorTempConverter.kelvinTintToGains(8000, tint = 0)

        assertTrue("3200K should have higher red-to-blue ratio than 5600K", (warm.red / warm.blue) > (daylight.red / daylight.blue))
        assertTrue("8000K should have higher blue-to-red ratio than 5600K", (cool.blue / cool.red) > (daylight.blue / daylight.red))

        val greenTint = ColorTempConverter.kelvinTintToGains(5600, tint = -40)
        val magentaTint = ColorTempConverter.kelvinTintToGains(5600, tint = 40)
        assertTrue("Negative tint should boost green gain relative to positive tint", greenTint.greenEven > magentaTint.greenEven)
    }

    @Test
    fun lensCatalog_classifyFocalRatio_mapsStandardMobileFocalLengths() {
        assertEquals("0.5x", LensCatalog.classifyFocalRatio(0.54f))
        assertEquals("1x", LensCatalog.classifyFocalRatio(1.0f))
        assertEquals("2x", LensCatalog.classifyFocalRatio(2.0f))
        assertEquals("3x", LensCatalog.classifyFocalRatio(3.1f))
        assertEquals("5x", LensCatalog.classifyFocalRatio(4.9f))
    }

    @Test
    fun glVideoPipeline_previewRotationAndAspectCrop_preventStretchAndClipping() {
        // Back camera (sensor=90°): Portrait (display=0°) -> 90°, Landscape-left (display=90°) -> 0°, Landscape-right (display=270°) -> 180°
        assertEquals(90, GlVideoPipeline.computePreviewRotation(90, 0, isFrontCamera = false))
        assertEquals(0, GlVideoPipeline.computePreviewRotation(90, 90, isFrontCamera = false))
        assertEquals(180, GlVideoPipeline.computePreviewRotation(90, 270, isFrontCamera = false))

        // Portrait 1080x2400 screen with 1920x1080 sensor rotated 90° -> srcAspect=0.5625 > dstAspect=0.45 -> scaleX=1.25, scaleY=1.0
        val (pScaleX, pScaleY) = GlVideoPipeline.computeCenterCropScale(1920, 1080, 90, 1080, 2400)
        assertEquals(1.25f, pScaleX, 0.01f)
        assertEquals(1.0f, pScaleY, 0.001f)

        // Landscape 2400x1080 screen with 1920x1080 sensor rotated 0° -> srcAspect=1.777 < dstAspect=2.222 -> scaleX=1.0, scaleY=1.25
        val (lScaleX, lScaleY) = GlVideoPipeline.computeCenterCropScale(1920, 1080, 0, 2400, 1080)
        assertEquals(1.0f, lScaleX, 0.001f)
        assertEquals(1.25f, lScaleY, 0.01f)

        // SurfaceTexture baked rotation detection (AOSP GLConsumer FlipV * HAL_ROT matrices) + surface guard
        val yFlipOnly = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
        assertEquals(0, GlVideoPipeline.extractStMatrixCwRotation(yFlipOnly))
        val baked90Cw = floatArrayOf(0f, -1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        assertEquals(90, GlVideoPipeline.extractStMatrixCwRotation(baked90Cw))
        val baked270Cw = floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        assertEquals(270, GlVideoPipeline.extractStMatrixCwRotation(baked270Cw))
        assertEquals(0, GlVideoPipeline.resolveEffectivePreviewDisplayRotation(90, 1080, 2400))
        assertEquals(90, GlVideoPipeline.resolveEffectivePreviewDisplayRotation(0, 2400, 1080))
    }
}
