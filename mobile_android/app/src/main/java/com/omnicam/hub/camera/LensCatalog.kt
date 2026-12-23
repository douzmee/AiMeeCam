package com.omnicam.hub.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaCodec
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import com.omnicam.hub.protocol.DeviceCapabilities

/**
 * Describes a selectable camera lens (physical camera ID OR logical camera with hardware zoom ratio).
 */
data class LensDescriptor(
    val label: String, // "0.5x", "1x", "2x", "3x", "5x"
    val facing: String, // "back" | "front"
    val cameraId: String,
    val zoomRatio: Float = 1.0f, // Used when lens maps onto a logical multi-camera zoom step
    val focalLengthMm: Float = 4.5f,
    val equiv35mm: Float = 26f,
    val sensorOrientation: Int = 90,
    val minFocusDistance: Float = 0f,
    val supportsManualFocus: Boolean = false,
    val supportsManualExposure: Boolean = false,
    val supportsManualWb: Boolean = false,
    val supportsEis: Boolean = false,
    val supportsPreviewStabilization: Boolean = false,
    val supportsContinuousVideoAf: Boolean = true,
    val isoRange: Range<Int>? = null,
    val exposureTimeRangeNs: Range<Long>? = null,
    val aeCompensationRange: Range<Int>? = null,
    val aeCompensationStep: Float = 0.333f,
    val highSpeedSizes: Map<Size, List<Range<Int>>> = emptyMap(),
    val standardSizes: List<Size> = emptyList(),
    val standardFpsRanges: List<Range<Int>> = emptyList(),
    val mtkHfpsResolutions: List<Triple<Int, Int, Int>> = emptyList(),
    val zoomRatioRange: Range<Float>? = null,
    val maxDigitalZoom: Float = 1.0f,
    val supportsFlash: Boolean = false
) {
    fun supports1080p120(): Boolean {
        return findHighSpeedConfig(1920, 1080, 120) != null
    }

    fun supports4k(): Boolean {
        return standardSizes.any { it.width >= 3840 && it.height >= 2160 }
    }

    fun supportsMtkHfps(targetW: Int, targetH: Int, targetFps: Int): Boolean {
        if (targetFps <= 30 || mtkHfpsResolutions.isEmpty()) return false
        return mtkHfpsResolutions.any { (w, h, fps) ->
            w >= targetW && h >= targetH && fps >= targetFps
        }
    }

    fun findHighSpeedConfig(targetW: Int, targetH: Int, targetFps: Int): Pair<Size, Range<Int>>? {
        if (targetFps <= 60 || highSpeedSizes.isEmpty()) return null
        val exactSize = highSpeedSizes.keys.firstOrNull { it.width == targetW && it.height == targetH }
            ?: return null
        val ranges = highSpeedSizes[exactSize].orEmpty()
        // Prefer fixed [targetFps, targetFps] (e.g., [120, 120]), then variable [30, 120]
        val fixed = ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }
        if (fixed != null) return exactSize to fixed
        val variable = ranges.firstOrNull { it.upper >= targetFps }
        if (variable != null) return exactSize to variable
        return null
    }

    fun maxSupportedFps(): Int {
        val hsMax = highSpeedSizes.values.flatten().maxOfOrNull { it.upper } ?: 0
        val hfpsMax = mtkHfpsResolutions.maxOfOrNull { it.third } ?: 0
        val stdMax = standardFpsRanges.maxOfOrNull { it.upper } ?: 30
        return maxOf(hsMax, hfpsMax, stdMax)
    }
}

/**
 * Enumerates physical and logical Camera2 IDs and maps them to OmniCam lens labels
 * ("0.5x", "1x", "2x", "3x", "5x") for both back and front facing cameras.
 */
class LensCatalog(private val cameraManager: CameraManager) {

    companion object {
        private const val TAG = "OmniCam.LensCatalog"

        /**
         * Pure-Kotlin focal-ratio classifier (unit-testable).
         * Compares candidate lens 35mm-equiv focal length against the primary 1x wide lens.
         */
        fun classifyFocalRatio(ratioToMain: Float): String {
            return when {
                ratioToMain < 0.75f -> "0.5x"
                ratioToMain < 1.45f -> "1x"
                ratioToMain < 2.45f -> "2x"
                ratioToMain < 4.0f -> "3x"
                else -> "5x"
            }
        }
    }

    private val backLenses = LinkedHashMap<String, LensDescriptor>()
    private val frontLenses = LinkedHashMap<String, LensDescriptor>()

    init {
        discover()
    }

    fun discover() {
        backLenses.clear()
        frontLenses.clear()

        val rawBack = mutableListOf<LensDescriptor>()
        val rawFront = mutableListOf<LensDescriptor>()

        val ids = try {
            cameraManager.cameraIdList.toList()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enumerate cameraIdList", e)
            emptyList()
        }

        for (id in ids) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facingInt = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                val facing = when (facingInt) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    else -> continue
                }
                val desc = inspectCamera(id, facing, chars) ?: continue
                if (facing == "back") rawBack.add(desc) else rawFront.add(desc)
            } catch (e: Exception) {
                Log.w(TAG, "Skipping camera $id: ${e.message}")
            }
        }

        // Classify back lenses relative to the main wide camera (first back camera or closest to 26mm equiv)
        if (rawBack.isNotEmpty()) {
            val mainWide = rawBack.firstOrNull { it.equiv35mm in 22f..32f } ?: rawBack.first()
            backLenses["1x"] = mainWide.copy(label = "1x", zoomRatio = 1.0f)

            // Strategy 1 (Preferred on Android 11+ / API 30+ Logical Multi-Camera devices):
            // Use CONTROL_ZOOM_RATIO on the primary logical camera whenever its hardware zoom range
            // covers 0.5x / 2x / 3x / 5x. The vendor HAL switches physical ultrawide/tele sensors
            // seamlessly with 0ms black-frame delay and avoids OEM-restricted physical sub-camera IDs.
            val zoomRange = mainWide.zoomRatioRange
            if (zoomRange != null) {
                if (zoomRange.lower <= 0.7f) {
                    backLenses["0.5x"] = mainWide.copy(
                        label = "0.5x",
                        zoomRatio = maxOf(0.5f, zoomRange.lower)
                    )
                }
                if (zoomRange.upper >= 2.0f) {
                    backLenses["2x"] = mainWide.copy(label = "2x", zoomRatio = 2.0f)
                }
                if (zoomRange.upper >= 3.0f) {
                    backLenses["3x"] = mainWide.copy(label = "3x", zoomRatio = 3.0f)
                }
                if (zoomRange.upper >= 5.0f) {
                    backLenses["5x"] = mainWide.copy(label = "5x", zoomRatio = 5.0f)
                }
            }

            // Strategy 2: Map any remaining lens buckets onto standalone physical camera IDs exposed in cameraIdList
            for (cam in rawBack) {
                if (cam.cameraId == mainWide.cameraId) continue
                val ratio = if (mainWide.equiv35mm > 0f) cam.equiv35mm / mainWide.equiv35mm else 1f
                val bucket = classifyFocalRatio(ratio)
                if (!backLenses.containsKey(bucket)) {
                    backLenses[bucket] = cam.copy(label = bucket, zoomRatio = 1.0f)
                }
            }

            // Strategy 3: API 26-29 digital zoom fallback when CONTROL_ZOOM_RATIO_RANGE is unavailable
            if (zoomRange == null && mainWide.maxDigitalZoom >= 2.0f) {
                if (!backLenses.containsKey("2x")) {
                    backLenses["2x"] = mainWide.copy(label = "2x", zoomRatio = 2.0f)
                }
                if (!backLenses.containsKey("3x") && mainWide.maxDigitalZoom >= 3.0f) {
                    backLenses["3x"] = mainWide.copy(label = "3x", zoomRatio = 3.0f)
                }
            }
        }

        // Classify front lenses
        if (rawFront.isNotEmpty()) {
            val mainFront = rawFront.first()
            frontLenses["1x"] = mainFront.copy(label = "1x", zoomRatio = 1.0f)
            val zoomRange = mainFront.zoomRatioRange
            if (zoomRange != null && zoomRange.lower <= 0.75f) {
                frontLenses["0.5x"] = mainFront.copy(label = "0.5x", zoomRatio = maxOf(0.5f, zoomRange.lower))
            }
        }

        Log.i(TAG, "Discovered back lenses: ${backLenses.keys}, front lenses: ${frontLenses.keys}")
    }

    private fun inspectCamera(
        cameraId: String,
        facing: String,
        chars: CameraCharacteristics
    ): LensDescriptor? {
        val map: StreamConfigurationMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return null

        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalMm = focalLengths?.firstOrNull() ?: 4.5f
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val equiv35 = if (physSize != null && physSize.width > 0.5f) {
            focalMm * (36.0f / physSize.width)
        } else {
            focalMm * 5.8f
        }

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        // Skip non-standard auxiliary sensors (depth-only / monochrome / IR) that fail standard RGB video streaming
        if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) {
            return null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME)
        ) {
            return null
        }
        val supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val supportsManualPost = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty()
        val supportsContinuousVideoAf = afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        val supportsManualFocus = minFocus > 0f && afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)

        val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toSet().orEmpty()
        val supportsEis = stabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        val supportsPreviewStab = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            stabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
        } else {
            false
        }

        val hsMap = LinkedHashMap<Size, List<Range<Int>>>()
        try {
            val hsSizes = map.highSpeedVideoSizes.orEmpty()
            for (sz in hsSizes) {
                val fpsRanges = map.getHighSpeedVideoFpsRangesFor(sz)?.toList().orEmpty()
                if (fpsRanges.isNotEmpty()) {
                    hsMap[sz] = fpsRanges
                }
            }
        } catch (_: Exception) {
            // Device does not advertise constrained high-speed video
        }

        val stdSizes = try {
            val stSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
            val mcSizes = map.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()
            // Intersect SurfaceTexture & MediaCodec supported sizes so both GL preview and encoding always succeed
            val common = stSizes.filter { st -> mcSizes.any { it.width == st.width && it.height == st.height } }
            common.ifEmpty { stSizes.ifEmpty { mcSizes } }
        } catch (_: Exception) {
            emptyList()
        }
        if (stdSizes.none { it.width >= 640 && it.height >= 480 }) {
            return null
        }

        val stdFps = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val mtkHfps = parseMtkHfpsResolutions(chars)
        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } else {
            null
        }
        val maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
        val compStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.333f
        val supportsFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

        return LensDescriptor(
            label = "1x",
            facing = facing,
            cameraId = cameraId,
            focalLengthMm = focalMm,
            equiv35mm = equiv35,
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            minFocusDistance = minFocus,
            supportsManualFocus = supportsManualFocus,
            supportsManualExposure = supportsManualSensor,
            supportsManualWb = supportsManualPost,
            supportsEis = supportsEis || supportsPreviewStab,
            supportsPreviewStabilization = supportsPreviewStab,
            supportsContinuousVideoAf = supportsContinuousVideoAf,
            isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
            exposureTimeRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
            aeCompensationRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE),
            aeCompensationStep = compStep,
            highSpeedSizes = hsMap,
            standardSizes = stdSizes,
            standardFpsRanges = stdFps,
            mtkHfpsResolutions = mtkHfps,
            zoomRatioRange = zoomRange,
            maxDigitalZoom = maxDigitalZoom,
            supportsFlash = supportsFlash
        )
    }

    private fun parseMtkHfpsResolutions(chars: CameraCharacteristics): List<Triple<Int, Int, Int>> {
        return try {
            val keys = chars.keys
            val modesKey = keys.firstOrNull { it.name == "com.mediatek.streamingfeature.availableHfpsModes" }
            val resKey = keys.firstOrNull { it.name == "com.mediatek.streamingfeature.availableHfpsMaxResolutions" }
            if (modesKey == null || resKey == null) return emptyList()

            @Suppress("UNCHECKED_CAST")
            val modes = chars.get(modesKey as CameraCharacteristics.Key<IntArray>) ?: return emptyList()
            if (!modes.contains(1)) return emptyList()

            @Suppress("UNCHECKED_CAST")
            val raw = chars.get(resKey as CameraCharacteristics.Key<IntArray>) ?: return emptyList()
            val out = mutableListOf<Triple<Int, Int, Int>>()
            var i = 0
            while (i + 2 < raw.size) {
                val w = raw[i]
                val h = raw[i + 1]
                val fps = raw[i + 2]
                if (w > 0 && h > 0 && fps > 30) {
                    out.add(Triple(w, h, fps))
                }
                i += 3
            }
            if (out.isNotEmpty()) {
                Log.i(TAG, "Detected MediaTek HFPS 60fps support: $out")
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getLens(facing: String, label: String): LensDescriptor? {
        val map = if (facing == "front") frontLenses else backLenses
        return map[label]
    }

    fun getBestLens(facing: String, requestedLabel: String): LensDescriptor? {
        val map = if (facing == "front") frontLenses else backLenses
        return map[requestedLabel] ?: map["1x"] ?: map.values.firstOrNull() ?: backLenses.values.firstOrNull()
    }

    fun availableLensLabels(facing: String = "back"): List<String> {
        val order = listOf("0.5x", "1x", "2x", "3x", "5x")
        val map = if (facing == "front") frontLenses else backLenses
        return order.filter { map.containsKey(it) }.ifEmpty { listOf("1x") }
    }

    fun buildDeviceCapabilities(
        supportsBtHfp: Boolean,
        supportsBtBleAudio: Boolean,
        connectedBtDevice: String?
    ): DeviceCapabilities {
        val primary = backLenses["1x"] ?: backLenses.values.firstOrNull()
        val hasHevc = hasHardwareEncoder("video/hevc")
        val codecs = buildList {
            add("h264")
            if (hasHevc) add("hevc")
        }
        val maxRes = if (backLenses.values.any { it.supports4k() }) "3840x2160" else "1920x1080"
        val maxFps = backLenses.values.maxOfOrNull { it.maxSupportedFps() }?.coerceAtMost(120) ?: 60

        val minZoom = primary?.zoomRatioRange?.lower?.toDouble() ?: 1.0
        val maxZoom = primary?.zoomRatioRange?.upper?.toDouble()
            ?: primary?.maxDigitalZoom?.toDouble()?.coerceAtLeast(1.0)
            ?: 5.0

        return DeviceCapabilities(
            lenses = availableLensLabels("back"),
            codecs = codecs,
            maxResolution = maxRes,
            maxFps = maxFps,
            supportsManualExposure = primary?.supportsManualExposure ?: false,
            supportsManualFocus = primary?.supportsManualFocus ?: false,
            supportsManualWb = primary?.supportsManualWb ?: false,
            supportsEis = primary?.supportsEis ?: false,
            supportsBtHfpMic = supportsBtHfp,
            supportsBtBleAudio = supportsBtBleAudio,
            connectedBtDevice = connectedBtDevice,
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom
        )
    }

    private fun hasHardwareEncoder(mime: String): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                    !info.name.startsWith("c2.android.", ignoreCase = true)
            }
        } catch (_: Exception) {
            false
        }
    }
}
