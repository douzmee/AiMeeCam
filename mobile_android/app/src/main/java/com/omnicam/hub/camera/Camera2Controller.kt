package com.omnicam.hub.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.omnicam.hub.protocol.CameraControlPayload
import com.omnicam.hub.protocol.ErrorCodes
import com.omnicam.hub.protocol.StreamConfigPayload
import com.omnicam.hub.protocol.TapToFocusPayload
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Snapshot of active Camera2 focus & high-speed state reported in 1 Hz telemetry and UI HUD.
 */
data class CameraFocusStatus(
    val focusMode: String = "continuous_video", // "continuous_video" | "manual" | "locked" | "high_speed_fixed"
    val afState: String = "inactive",
    val highSpeedAfLocked: Boolean = false,
    val focusDistanceNormalized: Double = 0.5,
    val isHighSpeedSession: Boolean = false,
    val negotiatedFps: Int = 60,
    val negotiatedWidth: Int = 1920,
    val negotiatedHeight: Int = 1080
)

/**
 * Senior-grade Camera2 streaming controller for OmniCam Hub Phase 2.
 *
 * Key capabilities:
 * - Prioritizes 1080p @ 120fps via CameraConstrainedHighSpeedCaptureSession with graceful 60fps -> 30fps fallback.
 * - Supports up to 4K (3840x2160) when requested by PC Hub.
 * - Pro Focus System:
 *   - Enforces CONTROL_AF_MODE_CONTINUOUS_VIDEO by default (solves blurry/hunting webcam AF).
 *   - AF Lock freezes focus diopters cleanly; Manual Focus Slider maps 0.0 (macro) .. 1.0 (infinity).
 *   - Tap-to-Focus maps local/remote normalized coordinates into sensor CONTROL_AF_REGIONS / CONTROL_AE_REGIONS.
 *   - Explicitly monitors CaptureResult in 120fps high-speed mode and reports a status flag if the HAL locks AF.
 * - Multi-lens switching (0.5x / 1x / 2x / 3x / 5x), Manual ISO, Shutter, EV, Kelvin WB, AE/AWB/AF Locks, EIS.
 * - Remote Standby / Sleep cleanly closes camera hardware and resumes in < 1.5s.
 */
class Camera2Controller(
    context: Context,
    private val onStatusWarning: (code: String, message: String) -> Unit = { _, _ -> },
    private val onFocusStatusChanged: (CameraFocusStatus) -> Unit = {},
    private val onLensFallback: (fallbackLens: String, reason: String) -> Unit = { _, _ -> },
    private val onHighSpeedFallbackToGl: () -> Unit = {},
    private val onCameraConfigured: () -> Unit = {}
) {
    companion object {
        private const val TAG = "OmniCam.Camera2"
        private const val TAP_FOCUS_HOLD_MS = 3000L
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val lensCatalog = LensCatalog(cameraManager)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeLens: LensDescriptor? = null
    private var activeArraySize: Rect = Rect(0, 0, 4000, 3000)

    private var outputSurfaceProvider: ((captureWidth: Int, captureHeight: Int, sensorOrientation: Int, isFront: Boolean) -> Surface?)? = null
    private var directEncoderSurfaceProvider: (() -> Surface?)? = null
    private var activeTargetSurface: Surface? = null
    private var activeDirectEncoderSurface: Surface? = null
    private var activeHfpsRequestKey: CaptureRequest.Key<*>? = null

    @Volatile
    private var streamConfig: StreamConfigPayload = StreamConfigPayload()

    @Volatile
    private var cameraControl: CameraControlPayload = CameraControlPayload()

    @Volatile
    private var isStandby: Boolean = false

    @Volatile
    private var isHighSpeedActive: Boolean = false

    @Volatile
    private var isMtkHfpsActive: Boolean = false

    @Volatile
    private var allowDirectHighSpeedForConfig: Boolean = false

    @Volatile
    private var negotiatedFpsRange: Range<Int> = Range(30, 60)

    @Volatile
    private var negotiatedCaptureSize: Size = Size(1920, 1080)

    @Volatile
    private var displayRotationDegrees: Int = 0

    @Volatile
    private var smoothZoomRatio: Float = 1.0f

    @Volatile
    private var torchEnabled: Boolean = false

    @Volatile
    private var lastObservedFocusDistanceDiopters: Float = 0f

    @Volatile
    private var lockedFocusDistanceDiopters: Float? = null

    @Volatile
    private var focusStatus: CameraFocusStatus = CameraFocusStatus()

    private val highSpeedAfLockReported = AtomicBoolean(false)
    private val openGeneration = AtomicInteger(0)
    private var activeTapFocusRegion: MeteringRectangle? = null
    private var tapFocusMeterExposure: Boolean = true
    private var tapFocusLockAfter: Boolean = false
    private var tapFocusResetRunnable: Runnable? = null

    private val stateLock = Any()

    fun startThread() {
        synchronized(stateLock) {
            if (cameraThread == null) {
                cameraThread = HandlerThread("OmniCam-Camera2").also {
                    it.start()
                    cameraHandler = Handler(it.looper)
                }
            }
        }
    }

    fun stopAndRelease() {
        isStandby = true
        closeCameraInternal()
        synchronized(stateLock) {
            cameraThread?.quitSafely()
            cameraThread = null
            cameraHandler = null
        }
    }

    fun setSurfaceProviders(
        glSurfaceProvider: (captureWidth: Int, captureHeight: Int, sensorOrientation: Int, isFront: Boolean) -> Surface?,
        directEncoderFallbackProvider: () -> Surface?
    ) {
        outputSurfaceProvider = glSurfaceProvider
        directEncoderSurfaceProvider = directEncoderFallbackProvider
    }

    fun getCurrentFocusStatus(): CameraFocusStatus = focusStatus
    fun getActiveLens(): LensDescriptor? = activeLens
    fun updateDisplayRotation(degrees: Int) {
        displayRotationDegrees = ((degrees % 360) + 360) % 360
    }

    /** Returns the hardware zoom ratio bounds (min, max) for the active camera (supports <1.0x ultrawide on API 30+). */
    fun getZoomRange(): Pair<Float, Float> {
        val lens = activeLens ?: lensCatalog.getBestLens(cameraControl.facing, cameraControl.lens)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lens?.zoomRatioRange != null) {
            return lens.zoomRatioRange.lower to lens.zoomRatioRange.upper
        }
        val maxDig = (lens?.maxDigitalZoom ?: 4.0f).coerceAtLeast(1.0f)
        return 1.0f to maxDig
    }

    fun getCurrentZoomRatio(): Float = smoothZoomRatio

    /**
     * Smoothly updates live camera zoom via CaptureRequest.CONTROL_ZOOM_RATIO (API 30+) or
     * SCALER_CROP_REGION (API 26-29) without restarting the capture session or dropping frames.
     */
    fun setSmoothZoom(requestedRatio: Float): Float {
        val (minZ, maxZ) = getZoomRange()
        val clamped = requestedRatio.coerceIn(minZ, maxZ)
        val changed = kotlin.math.abs(clamped - smoothZoomRatio) >= 0.005f
        smoothZoomRatio = clamped
        cameraControl = cameraControl.copy(zoomRatio = clamped.toDouble())
        if (changed && !isStandby) {
            cameraHandler?.post {
                applyRepeatingRequestOnHandler()
            }
        }
        return clamped
    }

    /** Returns hardware exposure compensation bounds: (minSteps, maxSteps, evPerStep). */
    fun getExposureCompensationBounds(): Triple<Int, Int, Float> {
        val lens = activeLens ?: lensCatalog.getBestLens(cameraControl.facing, cameraControl.lens)
        val range = lens?.aeCompensationRange
        val step = (lens?.aeCompensationStep ?: 0.333f).takeIf { it > 0f } ?: 0.333f
        return if (range != null && range.upper > range.lower) {
            Triple(range.lower, range.upper, step)
        } else {
            Triple(-12, 12, step)
        }
    }

    /** Updates Exposure Compensation (EV) live without restarting the camera session. */
    fun setExposureCompensationEv(requestedEv: Double): Double {
        val (minSteps, maxSteps, step) = getExposureCompensationBounds()
        val minEv = minSteps * step.toDouble()
        val maxEv = maxSteps * step.toDouble()
        val clamped = requestedEv.coerceIn(minEv, maxEv)
        cameraControl = cameraControl.copy(
            exposure = cameraControl.exposure.copy(mode = "auto", ev = clamped)
        )
        if (!isStandby) {
            cameraHandler?.post {
                applyRepeatingRequestOnHandler()
            }
        }
        return clamped
    }

    /** Toggles hardware AE Lock (CONTROL_AE_LOCK) live without restarting the camera session. */
    fun setAeLock(locked: Boolean) {
        cameraControl = cameraControl.copy(
            locks = cameraControl.locks.copy(aeLock = locked)
        )
        if (!isStandby) {
            cameraHandler?.post {
                applyRepeatingRequestOnHandler()
            }
        }
    }

    /** Toggles hardware AWB Lock (CONTROL_AWB_LOCK) live to prevent auto color-temperature drift. */
    fun setAwbLock(locked: Boolean) {
        cameraControl = cameraControl.copy(
            locks = cameraControl.locks.copy(awbLock = locked)
        )
        if (!isStandby) {
            cameraHandler?.post {
                applyRepeatingRequestOnHandler()
            }
        }
    }

    /** Returns true when the active camera lens has a hardware LED flash / torch unit. */
    fun isFlashAvailable(): Boolean {
        val lens = activeLens ?: lensCatalog.getBestLens(cameraControl.facing, cameraControl.lens)
        return lens?.supportsFlash == true
    }

    fun isTorchEnabled(): Boolean = torchEnabled && isFlashAvailable()

    /** Toggles hardware LED Torch (FLASH_MODE_TORCH) live without interrupting the video stream. */
    fun setTorch(enabled: Boolean): Boolean {
        val next = enabled && isFlashAvailable()
        torchEnabled = next
        if (!isStandby) {
            cameraHandler?.post {
                applyRepeatingRequestOnHandler()
            }
        }
        return next
    }

    /**
     * Returns true when this configuration should feed Camera2 Constrained High-Speed directly
     * into MediaCodec's HW_VIDEO_ENCODER surface (plus GL SurfaceTexture for local preview).
     * Required on Xiaomi/MediaTek & Android HAL3 because Constrained High-Speed throttles
     * SurfaceTexture-only sessions to 30fps (120 / batch_size).
     */
    fun willUseDirectHighSpeedEncoder(
        streamCfg: StreamConfigPayload,
        camCtrl: CameraControlPayload,
        effectiveOrientation: String
    ): Boolean {
        val lens = lensCatalog.getBestLens(camCtrl.facing, camCtrl.lens) ?: return false
        if (lens.facing != "back" || lens.zoomRatio != 1.0f) return false
        if (effectiveOrientation != "landscape_16_9") return false
        if (camCtrl.rotate != 0 || camCtrl.flipH || camCtrl.flipV) return false
        val (reqW, reqH) = streamCfg.parsedSize()
        val reqFps = streamCfg.fps.coerceIn(24, 120)
        if (reqFps <= 30) return false
        val needsHighSpeed = reqFps > 60 ||
            (lens.standardFpsRanges.none { it.upper >= reqFps } && !lens.supportsMtkHfps(reqW, reqH, reqFps))
        if (!needsHighSpeed) return false
        return lens.findHighSpeedConfig(reqW, reqH, 120) != null
    }

    /**
     * Synchronously closes any active capture session before MediaCodec recreates its input Surface,
     * guaranteeing no dangling Camera2 producer holds the previous encoder BufferQueue.
     */
    fun pauseForEncoderReconfigSync() {
        val handler = cameraHandler ?: return
        if (Thread.currentThread() == cameraThread) {
            closeCameraInternal()
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try {
                closeCameraInternal()
            } finally {
                latch.countDown()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    /**
     * Opens or reconfigures Camera2 for the given [streamCfg] and [camCtrl].
     */
    fun configureAndStart(
        streamCfg: StreamConfigPayload,
        camCtrl: CameraControlPayload,
        allowDirectHighSpeed: Boolean = false
    ) {
        startThread()
        val prevStream = streamConfig
        val prevCam = cameraControl
        val prevDirectHs = allowDirectHighSpeedForConfig
        streamConfig = streamCfg
        cameraControl = camCtrl
        allowDirectHighSpeedForConfig = allowDirectHighSpeed

        if (isStandby) {
            Log.i(TAG, "Camera is in standby; configuration stored for next wake.")
            return
        }

        val targetLens = lensCatalog.getBestLens(camCtrl.facing, camCtrl.lens)
        if (targetLens == null) {
            onStatusWarning(ErrorCodes.UNSUPPORTED_LENS, "No camera hardware available for facing=${camCtrl.facing}")
            return
        }
        if (targetLens.label != camCtrl.lens) {
            onStatusWarning(
                ErrorCodes.UNSUPPORTED_LENS,
                "Lens ${camCtrl.lens} not available on this device; using ${targetLens.label}."
            )
        }

        val needsReopen = cameraDevice == null ||
            captureSession == null ||
            activeLens?.cameraId != targetLens.cameraId ||
            prevStream.resolution != streamCfg.resolution ||
            prevStream.fps != streamCfg.fps ||
            prevDirectHs != allowDirectHighSpeed ||
            prevCam.orientation != camCtrl.orientation

        activeLens = targetLens
        val (minZ, maxZ) = getZoomRange()
        smoothZoomRatio = camCtrl.zoomRatio.toFloat().coerceIn(minZ, maxZ)
        cameraControl = camCtrl.copy(zoomRatio = smoothZoomRatio.toDouble())

        cameraHandler?.post {
            if (needsReopen) {
                reopenCameraOnHandler(targetLens, allowHighSpeed = true)
            } else {
                applyRepeatingRequestOnHandler()
            }
        }
    }

    /**
     * Applies optical/exposure/focus/WB/lock/EIS updates live without restarting capture session
     * unless lens cameraId or facing changed.
     */
    fun applyCameraControl(newControl: CameraControlPayload) {
        val oldControl = cameraControl
        cameraControl = newControl

        // Handle AF Lock state transitions cleanly by latching last settled diopter distance
        if (newControl.locks.afLock && !oldControl.locks.afLock && newControl.focus.mode == "auto") {
            lockedFocusDistanceDiopters = lastObservedFocusDistanceDiopters
        } else if (!newControl.locks.afLock && oldControl.locks.afLock) {
            lockedFocusDistanceDiopters = null
            activeTapFocusRegion = null
        }

        val targetLens = lensCatalog.getBestLens(newControl.facing, newControl.lens)
        if (targetLens == null) {
            onStatusWarning(ErrorCodes.UNSUPPORTED_LENS, "No camera available for ${newControl.facing}/${newControl.lens}")
            return
        }
        if (targetLens.label != newControl.lens) {
            onStatusWarning(
                ErrorCodes.UNSUPPORTED_LENS,
                "Lens ${newControl.lens} unavailable; staying on ${targetLens.label}."
            )
        }

        val cameraChanged = activeLens?.cameraId != targetLens.cameraId
        activeLens = targetLens
        if (!targetLens.supportsFlash) {
            torchEnabled = false
        }

        // Sync smoothZoomRatio when either zoom_ratio changed explicitly (Dashboard slider)
        // or the user switched lens presets (e.g., 0.5x / 1x / 2x / 3x / 5x).
        val (minZ, maxZ) = getZoomRange()
        val zoomChanged = kotlin.math.abs(newControl.zoomRatio - oldControl.zoomRatio) >= 0.01
        val lensPresetChanged = newControl.lens != oldControl.lens
        smoothZoomRatio = when {
            zoomChanged -> newControl.zoomRatio.toFloat().coerceIn(minZ, maxZ)
            lensPresetChanged -> targetLens.zoomRatio.coerceIn(minZ, maxZ)
            else -> smoothZoomRatio.coerceIn(minZ, maxZ)
        }
        cameraControl = newControl.copy(zoomRatio = smoothZoomRatio.toDouble())

        if (isStandby) return

        cameraHandler?.post {
            if (cameraChanged || cameraDevice == null || captureSession == null) {
                reopenCameraOnHandler(targetLens, allowHighSpeed = true)
            } else {
                // Same logical camera ID (e.g., 0.5x / 1x / 2x / 3x / 5x via CONTROL_ZOOM_RATIO):
                // If currently in 120fps HighSpeed and zooming to <1x or >1x, some HALs restrict zoom in HighSpeed;
                // standard applyRepeatingRequestOnHandler handles it seamlessly, or reopen at 60fps if needed.
                applyRepeatingRequestOnHandler()
            }
        }
    }

    /**
     * Remote Standby / Sleep: closes camera capture session & hardware to eliminate heat/battery draw,
     * and wakes back into streaming on [standby] = false within < 1.5s.
     */
    fun setStandby(standby: Boolean) {
        if (isStandby == standby) return
        isStandby = standby
        cameraHandler?.post {
            if (standby) {
                Log.i(TAG, "Entering Remote Standby: closing Camera2 session.")
                closeCameraInternal()
            } else {
                Log.i(TAG, "Waking from Remote Standby: reopening Camera2.")
                val lens = activeLens ?: lensCatalog.getBestLens(cameraControl.facing, cameraControl.lens)
                if (lens != null) {
                    activeLens = lens
                    reopenCameraOnHandler(lens, allowHighSpeed = true)
                }
            }
        }
    }

    /**
     * Triggers Tap-to-Focus using normalized coordinates (0.0..1.0) from either phone touch or PC Hub.
     */
    fun triggerTapToFocus(cmd: TapToFocusPayload) {
        if (isStandby) return
        val lens = activeLens ?: return

        cameraHandler?.post {
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post

            // Convert normalized display frame coordinates into sensor active array MeteringRectangle
            val sensorRect = mapNormalizedPointToMeteringRect(
                nx = cmd.x.coerceIn(0.0, 1.0).toFloat(),
                ny = cmd.y.coerceIn(0.0, 1.0).toFloat(),
                sensorOrientation = lens.sensorOrientation,
                isFront = lens.facing == "front"
            )
            activeTapFocusRegion = sensorRect
            tapFocusMeterExposure = cmd.meterExposure
            tapFocusLockAfter = cmd.lockAfterFocus

            if (isHighSpeedActive && focusStatus.highSpeedAfLocked) {
                onStatusWarning(
                    ErrorCodes.HIGH_SPEED_AF_LOCKED,
                    "Sensor locks autofocus in 120fps high-speed mode; tap-to-focus region applied best-effort."
                )
            }

            try {
                // Cancel any pending return to continuous AF
                tapFocusResetRunnable?.let { cameraHandler?.removeCallbacks(it) }

                // Step 1: Fire one-shot AF trigger with CONTROL_AF_MODE_AUTO + CONTROL_AF_REGIONS
                val triggerBuilder = buildBaseRequest(device, lens) ?: return@post
                triggerBuilder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                triggerBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(sensorRect))
                if (cmd.meterExposure) {
                    triggerBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(sensorRect))
                }
                triggerBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)

                submitSingleOrBurst(session, triggerBuilder.build(), isRepeating = false)

                // Step 2: Set repeating request holding the metering region
                val holdBuilder = buildBaseRequest(device, lens) ?: return@post
                holdBuilder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                holdBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(sensorRect))
                if (cmd.meterExposure) {
                    holdBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(sensorRect))
                }
                holdBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                submitSingleOrBurst(session, holdBuilder.build(), isRepeating = true)

                if (cmd.lockAfterFocus || cameraControl.locks.afLock) {
                    updateFocusStatus(focusMode = "locked")
                } else {
                    // Return smoothly to CONTROL_AF_MODE_CONTINUOUS_VIDEO after settling
                    val reset = Runnable {
                        if (!cameraControl.locks.afLock && cameraControl.focus.mode == "auto") {
                            activeTapFocusRegion = null
                            applyRepeatingRequestOnHandler()
                        }
                    }
                    tapFocusResetRunnable = reset
                    cameraHandler?.postDelayed(reset, TAP_FOCUS_HOLD_MS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Tap-to-Focus failed: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun reopenCameraOnHandler(lens: LensDescriptor, allowHighSpeed: Boolean) {
        val gen = openGeneration.incrementAndGet()
        closeCameraInternal(bumpGeneration = false)
        highSpeedAfLockReported.set(false)

        val chars = try {
            cameraManager.getCameraCharacteristics(lens.cameraId)
        } catch (e: Exception) {
            Log.e(TAG, "Failed reading characteristics for camera ${lens.cameraId}", e)
            fallbackToMainLensIfPossible(lens, "Camera ${lens.label} characteristics unavailable")
            return
        }
        activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: Rect(0, 0, 4000, 3000)

        val (reqW, reqH) = streamConfig.parsedSize()
        val reqFps = streamConfig.fps.coerceIn(24, 120)

        val hfpsKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            chars.availableSessionKeys?.firstOrNull { it.name == "com.mediatek.streamingfeature.hfpsMode" }
                ?: chars.availableCaptureRequestKeys.firstOrNull { it.name == "com.mediatek.streamingfeature.hfpsMode" }
        } else {
            null
        }

        // Priority 1: Constrained High-Speed 120fps with direct MediaCodec HW_VIDEO_ENCODER surface + GL preview surface
        val directEncCandidate = if (allowHighSpeed && allowDirectHighSpeedForConfig && lens.zoomRatio == 1.0f) {
            directEncoderSurfaceProvider?.invoke()?.takeIf { it.isValid }
        } else {
            null
        }
        val highSpeedChoice = if (directEncCandidate != null) {
            lens.findHighSpeedConfig(reqW, reqH, 120)
                ?: if (reqW == 1920 && reqH == 1080) lens.findHighSpeedConfig(1920, 1080, 120) else null
        } else {
            null
        }

        val hasNativeStandardFps = lens.standardFpsRanges.any { it.upper >= minOf(reqFps, 60) }
        val useMtkHfps60 = highSpeedChoice == null &&
            allowHighSpeed &&
            reqFps > 30 &&
            !hasNativeStandardFps &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            hfpsKey != null &&
            lens.supportsMtkHfps(reqW, reqH, minOf(reqFps, 60))

        if (highSpeedChoice != null && directEncCandidate != null) {
            isHighSpeedActive = true
            isMtkHfpsActive = false
            activeHfpsRequestKey = null
            activeDirectEncoderSurface = directEncCandidate
            negotiatedCaptureSize = highSpeedChoice.first
            negotiatedFpsRange = highSpeedChoice.second
        } else if (useMtkHfps60) {
            isHighSpeedActive = false
            isMtkHfpsActive = true
            activeHfpsRequestKey = hfpsKey
            activeDirectEncoderSurface = null
            negotiatedCaptureSize = chooseBestStandardSize(lens.standardSizes, reqW, reqH)
            negotiatedFpsRange = Range(60, 60)
            Log.i(TAG, "Enabling MediaTek HFPS 60fps mode for ${negotiatedCaptureSize.width}x${negotiatedCaptureSize.height}@60fps")
        } else {
            isHighSpeedActive = false
            isMtkHfpsActive = false
            activeHfpsRequestKey = null
            activeDirectEncoderSurface = null
            negotiatedCaptureSize = chooseBestStandardSize(lens.standardSizes, reqW, reqH)
            negotiatedFpsRange = chooseBestStandardFpsRange(lens.standardFpsRanges, minOf(reqFps, 60))
            if (reqFps > 60 && allowHighSpeed) {
                Log.i(TAG, "Lens ${lens.label} using standard ${negotiatedCaptureSize.width}x${negotiatedCaptureSize.height}@${negotiatedFpsRange.upper}fps.")
                onStatusWarning(
                    ErrorCodes.UNSUPPORTED_RESOLUTION,
                    "Lens ${lens.label} does not support ${reqFps}fps high-speed; using ${negotiatedCaptureSize.width}x${negotiatedCaptureSize.height}@${negotiatedFpsRange.upper}fps."
                )
            }
        }

        updateFocusStatus(
            isHighSpeedSession = isHighSpeedActive || isMtkHfpsActive,
            negotiatedFps = negotiatedFpsRange.upper,
            negotiatedWidth = negotiatedCaptureSize.width,
            negotiatedHeight = negotiatedCaptureSize.height
        )

        // Prepare GL SurfaceTexture preview surface (used as sole target in standard/HFPS mode,
        // or paired with direct MediaCodec surface in 2-surface High-Speed 120fps mode).
        val surface = outputSurfaceProvider?.invoke(
            negotiatedCaptureSize.width,
            negotiatedCaptureSize.height,
            lens.sensorOrientation,
            lens.facing == "front"
        )

        if (surface == null || !surface.isValid) {
            Log.e(TAG, "Target GL output surface is null/invalid; aborting camera open.")
            return
        }
        activeTargetSurface = surface
        val directSurfaceForOpen = activeDirectEncoderSurface

        try {
            cameraManager.openCamera(
                lens.cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (gen != openGeneration.get() || isStandby) {
                            Log.d(TAG, "Closing stale camera ${camera.id} (gen=$gen != ${openGeneration.get()})")
                            try {
                                camera.close()
                            } catch (_: Exception) {
                            }
                            return
                        }
                        cameraDevice = camera
                        createCaptureSessionOnHandler(camera, lens, surface, directSurfaceForOpen, gen)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera ${camera.id} disconnected.")
                        try {
                            camera.close()
                        } catch (_: Exception) {
                        }
                        if (cameraDevice == camera) cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera ${camera.id} error code=$error (lens=${lens.label})")
                        try {
                            camera.close()
                        } catch (_: Exception) {
                        }
                        if (cameraDevice == camera) cameraDevice = null
                        if (gen == openGeneration.get() && !isStandby) {
                            fallbackToMainLensIfPossible(lens, "Camera ${lens.label} error ($error)")
                        }
                    }
                },
                cameraHandler
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "CAMERA permission missing", e)
        } catch (e: Exception) {
            Log.e(TAG, "openCamera failed for ${lens.cameraId}: ${e.message}", e)
            fallbackToMainLensIfPossible(lens, "Failed to open lens ${lens.label}")
        }
    }

    private fun fallbackToMainLensIfPossible(failedLens: LensDescriptor, reason: String) {
        if (failedLens.label == "1x" && failedLens.facing == "back") {
            // Already on main 1x back camera; retry once at safe 1080p/30 standard session if high-speed failed
            if (isHighSpeedActive) {
                isHighSpeedActive = false
                reopenCameraOnHandler(failedLens, allowHighSpeed = false)
            }
            return
        }
        val main1x = lensCatalog.getLens("back", "1x") ?: lensCatalog.getBestLens("back", "1x") ?: return
        Log.w(TAG, "$reason — falling back cleanly to 1x main camera (id=${main1x.cameraId}) so preview never stays black.")
        activeLens = main1x
        cameraControl = cameraControl.copy(lens = "1x", facing = "back")
        onLensFallback("1x", "$reason; switched back to 1x.")
        reopenCameraOnHandler(main1x, allowHighSpeed = false)
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSessionOnHandler(
        camera: CameraDevice,
        lens: LensDescriptor,
        targetSurface: Surface,
        directEncoderSurface: Surface?,
        gen: Int
    ) {
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (gen != openGeneration.get() || isStandby) {
                    try {
                        session.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                captureSession = session
                Log.i(
                    TAG,
                    "Session configured: ${negotiatedCaptureSize.width}x${negotiatedCaptureSize.height} " +
                        "@ ${negotiatedFpsRange} (highSpeed=$isHighSpeedActive, mtkHfps=$isMtkHfpsActive, " +
                        "directEnc=${directEncoderSurface != null}, lens=${lens.label}, zoom=${lens.zoomRatio})"
                )
                applyRepeatingRequestOnHandler()
                onCameraConfigured()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (gen != openGeneration.get() || isStandby) return
                Log.w(TAG, "CaptureSession configure failed (highSpeed=$isHighSpeedActive, mtkHfps=$isMtkHfpsActive, lens=${lens.label})")
                if (isHighSpeedActive) {
                    Log.i(TAG, "120fps direct High-Speed session rejected; falling back cleanly to GL pipeline.")
                    isHighSpeedActive = false
                    allowDirectHighSpeedForConfig = false
                    activeDirectEncoderSurface = null
                    closeCameraInternal(bumpGeneration = false)
                    onHighSpeedFallbackToGl()
                } else if (isMtkHfpsActive) {
                    Log.i(TAG, "MediaTek HFPS 60fps session rejected; falling back cleanly to standard session.")
                    isMtkHfpsActive = false
                    activeHfpsRequestKey = null
                    reopenCameraOnHandler(lens, allowHighSpeed = false)
                } else {
                    fallbackToMainLensIfPossible(lens, "Capture session rejected for lens ${lens.label}")
                }
            }
        }

        try {
            if (isHighSpeedActive && directEncoderSurface != null && directEncoderSurface.isValid) {
                val surfaces = listOf(targetSurface, directEncoderSurface)
                Log.i(
                    TAG,
                    "Creating 2-surface Constrained High-Speed session (${negotiatedCaptureSize.width}x${negotiatedCaptureSize.height} " +
                        "@ $negotiatedFpsRange): GL preview + direct HW_VIDEO_ENCODER"
                )
                camera.createConstrainedHighSpeedCaptureSession(
                    surfaces,
                    stateCallback,
                    cameraHandler
                )
            } else if (isMtkHfpsActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputs = listOf(OutputConfiguration(targetSurface))
                val executor = java.util.concurrent.Executor { cmd -> cameraHandler?.post(cmd) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    executor,
                    stateCallback
                )
                val paramsBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                paramsBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, negotiatedFpsRange)
                applyMtkHfpsKey(paramsBuilder, activeHfpsRequestKey, enabled = true)
                applyEisToBuilder(paramsBuilder, lens, forceOff = false)
                sessionConfig.sessionParameters = paramsBuilder.build()
                camera.createCaptureSession(sessionConfig)
            } else {
                camera.createCaptureSession(
                    listOf(targetSurface),
                    stateCallback,
                    cameraHandler
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession threw: ${e.message}", e)
            if (isHighSpeedActive) {
                isHighSpeedActive = false
                allowDirectHighSpeedForConfig = false
                activeDirectEncoderSurface = null
                closeCameraInternal(bumpGeneration = false)
                onHighSpeedFallbackToGl()
            } else if (isMtkHfpsActive) {
                isMtkHfpsActive = false
                activeHfpsRequestKey = null
                reopenCameraOnHandler(lens, allowHighSpeed = false)
            } else {
                fallbackToMainLensIfPossible(lens, "Failed to create session for lens ${lens.label}")
            }
        }
    }

    private fun applyRepeatingRequestOnHandler() {
        val session = captureSession ?: return
        val device = cameraDevice ?: return
        val lens = activeLens ?: return

        val builder = buildBaseRequest(device, lens) ?: return
        submitSingleOrBurst(session, builder.build(), isRepeating = true)
    }

    private fun buildBaseRequest(device: CameraDevice, lens: LensDescriptor): CaptureRequest.Builder? {
        val surface = activeTargetSurface ?: return null
        if (!surface.isValid) return null

        val ctrl = cameraControl
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        builder.addTarget(surface)
        if (isHighSpeedActive) {
            val directEnc = activeDirectEncoderSurface
            if (directEnc != null && directEnc.isValid) {
                builder.addTarget(directEnc)
            }
        }

        // 1. Frame rate range (+ MediaTek HFPS 60fps vendor tag when active)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, negotiatedFpsRange)
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (isMtkHfpsActive) {
            applyMtkHfpsKey(builder, activeHfpsRequestKey, enabled = true)
        }

        // 2. Smooth Continuous Zoom & Multi-Lens Logical Zoom Ratio (API 30+ CONTROL_ZOOM_RATIO / legacy SCALER_CROP_REGION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lens.zoomRatioRange != null) {
            val z = smoothZoomRatio.coerceIn(lens.zoomRatioRange.lower, lens.zoomRatioRange.upper)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
        } else {
            val z = smoothZoomRatio.coerceIn(1.0f, lens.maxDigitalZoom.coerceAtLeast(1.0f))
            if (z > 1.01f) {
                builder.set(CaptureRequest.SCALER_CROP_REGION, computeZoomCropRect(activeArraySize, z))
            } else {
                builder.set(CaptureRequest.SCALER_CROP_REGION, activeArraySize)
            }
        }

        // 3. Pro Focus System (Default: CONTROL_AF_MODE_CONTINUOUS_VIDEO — never leave uncontrolled AF!)
        val effectiveFocusModeLabel: String
        if (ctrl.focus.mode == "manual") {
            if (lens.supportsManualFocus) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                val diopters = ColorTempConverter.normalizedFocusToDiopters(
                    ctrl.focus.distance,
                    lens.minFocusDistance
                )
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
                effectiveFocusModeLabel = "manual"
            } else {
                builder.set(CaptureRequest.CONTROL_AF_MODE, defaultContinuousAfMode(lens))
                effectiveFocusModeLabel = "continuous_video"
                onStatusWarning(
                    ErrorCodes.MANUAL_CONTROL_UNSUPPORTED,
                    "Lens ${lens.label} has fixed focus; manual focus distance is unsupported."
                )
            }
        } else if (ctrl.locks.afLock) {
            if (lens.supportsManualFocus && lockedFocusDistanceDiopters != null) {
                // Freeze exact diopters so focus never breathes or hunts while locked
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDistanceDiopters)
            } else {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
            effectiveFocusModeLabel = "locked"
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, defaultContinuousAfMode(lens))
            activeTapFocusRegion?.let { region ->
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            }
            effectiveFocusModeLabel = "continuous_video"
        }

        // 4. Exposure (Auto + EV or Manual ISO + Shutter)
        if (ctrl.exposure.mode == "manual" && lens.supportsManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val isoRange = lens.isoRange
            val clampedIso = if (isoRange != null) {
                ctrl.exposure.iso.coerceIn(isoRange.lower, isoRange.upper)
            } else {
                ctrl.exposure.iso.coerceIn(50, 6400)
            }
            val requestedShutterNs = ctrl.exposure.shutterUs.toLong() * 1000L
            // Respect frame period budget in high-speed 120fps so shutter doesn't stall frame rate
            val maxPeriodNs = 1_000_000_000L / negotiatedFpsRange.upper.coerceAtLeast(24)
            val expRange = lens.exposureTimeRangeNs
            val clampedShutterNs = if (expRange != null) {
                requestedShutterNs.coerceIn(expRange.lower, minOf(expRange.upper, maxPeriodNs))
            } else {
                requestedShutterNs.coerceIn(100_000L, maxPeriodNs)
            }
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedShutterNs)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, maxPeriodNs)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, ctrl.locks.aeLock)
            val evRange = lens.aeCompensationRange
            if (evRange != null && lens.aeCompensationStep > 0f) {
                val steps = (ctrl.exposure.ev / lens.aeCompensationStep).roundToInt()
                    .coerceIn(evRange.lower, evRange.upper)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
            }
            activeTapFocusRegion?.let { region ->
                if (tapFocusMeterExposure) {
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                }
            }
        }

        // 5. White Balance (Auto or Manual Kelvin + Tint via RGGB gains)
        if (ctrl.whiteBalance.mode == "manual" && lens.supportsManualWb) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
            )
            val gains = ColorTempConverter.kelvinTintToGains(
                kelvin = ctrl.whiteBalance.kelvin,
                tint = ctrl.whiteBalance.tint
            )
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains.toCamera2Vector())
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, ctrl.locks.awbLock)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_FAST)
        }

        // 6. EIS (Video Stabilization — disabled automatically in 120fps High-Speed to prevent HAL FPS capping)
        applyEisToBuilder(builder, lens, forceOff = isHighSpeedActive)

        // 7. LED Torch / Flash (applied seamlessly on lenses with hardware flash)
        if (lens.supportsFlash) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchEnabled) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
            )
        } else {
            torchEnabled = false
        }

        updateFocusStatus(focusMode = effectiveFocusModeLabel)
        return builder
    }

    private fun applyEisToBuilder(builder: CaptureRequest.Builder, lens: LensDescriptor, forceOff: Boolean) {
        if (forceOff) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            return
        }
        when (cameraControl.eis) {
            "off" -> builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            "cinematic" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lens.supportsPreviewStabilization) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    )
                } else if (lens.supportsEis) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    )
                }
            }
            else -> {
                if (lens.supportsEis) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    )
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun applyMtkHfpsKey(builder: CaptureRequest.Builder, key: CaptureRequest.Key<*>?, enabled: Boolean) {
        if (key == null) return
        val v = if (enabled) 1 else 0
        try {
            builder.set(key as CaptureRequest.Key<IntArray>, intArrayOf(v))
        } catch (_: Exception) {
            try {
                builder.set(key as CaptureRequest.Key<Int>, v)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to set MTK hfpsMode key: ${e.message}")
            }
        }
    }

    private fun submitSingleOrBurst(
        session: CameraCaptureSession,
        request: CaptureRequest,
        isRepeating: Boolean
    ) {
        try {
            if (isHighSpeedActive && session is CameraConstrainedHighSpeedCaptureSession) {
                val burst = session.createHighSpeedRequestList(request)
                if (isRepeating) {
                    session.setRepeatingBurst(burst, captureCallback, cameraHandler)
                } else {
                    session.captureBurst(burst, captureCallback, cameraHandler)
                }
            } else {
                if (isRepeating) {
                    session.setRepeatingRequest(request, captureCallback, cameraHandler)
                } else {
                    session.capture(request, captureCallback, cameraHandler)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed submitting CaptureRequest (highSpeed=$isHighSpeedActive): ${e.message}")
        }
    }

    private var halFrameCount = 0
    private var halWindowStartNs = System.nanoTime()

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val lens = activeLens ?: return
            halFrameCount++
            val nowNs = System.nanoTime()
            val elapsedSec = (nowNs - halWindowStartNs) / 1_000_000_000.0
            if (elapsedSec >= 5.0) {
                val halFps = halFrameCount / elapsedSec
                halFrameCount = 0
                halWindowStartNs = nowNs
                Log.i(
                    TAG,
                    String.format(
                        java.util.Locale.US,
                        "Camera2 HAL delivery: %.1f fps (negotiated=%dx%d@%s, hs=%b, mtkHfps=%b)",
                        halFps,
                        negotiatedCaptureSize.width,
                        negotiatedCaptureSize.height,
                        negotiatedFpsRange,
                        isHighSpeedActive,
                        isMtkHfpsActive
                    )
                )
            }

            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { diopters ->
                lastObservedFocusDistanceDiopters = diopters
            }

            val afStateInt = result.get(CaptureResult.CONTROL_AF_STATE)
            val afModeInt = result.get(CaptureResult.CONTROL_AF_MODE)
            val afStateStr = afStateToString(afStateInt)

            // Explicitly monitor 120fps high-speed AF behavior:
            // If we asked for continuous AF in 120fps mode, but the HAL forced CONTROL_AF_MODE_OFF
            // or left AF inactive without manual mode requested, report highSpeedAfLocked = true to PC Hub!
            val requestedAutoAf = cameraControl.focus.mode == "auto" && !cameraControl.locks.afLock
            val halLockedAfInHighSpeed = isHighSpeedActive &&
                requestedAutoAf &&
                (afModeInt == CameraMetadata.CONTROL_AF_MODE_OFF || !lens.supportsContinuousVideoAf)

            if (halLockedAfInHighSpeed && highSpeedAfLockReported.compareAndSet(false, true)) {
                onStatusWarning(
                    ErrorCodes.HIGH_SPEED_AF_LOCKED,
                    "Sensor HAL locked autofocus during 120fps High-Speed capture; use Manual Focus or switch to 60fps for continuous AF."
                )
            }

            val normalizedDist = if (lens.minFocusDistance > 0f) {
                ColorTempConverter.dioptersToNormalizedFocus(
                    lastObservedFocusDistanceDiopters,
                    lens.minFocusDistance
                )
            } else {
                1.0
            }

            val modeLabel = when {
                halLockedAfInHighSpeed -> "high_speed_fixed"
                cameraControl.focus.mode == "manual" -> "manual"
                cameraControl.locks.afLock -> "locked"
                else -> "continuous_video"
            }

            updateFocusStatus(
                focusMode = modeLabel,
                afState = afStateStr,
                highSpeedAfLocked = halLockedAfInHighSpeed,
                focusDistanceNormalized = normalizedDist
            )
        }
    }

    private fun defaultContinuousAfMode(lens: LensDescriptor): Int {
        return if (lens.supportsContinuousVideoAf) {
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        } else {
            CameraMetadata.CONTROL_AF_MODE_AUTO
        }
    }

    private fun afStateToString(state: Int?): String {
        return when (state) {
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "passive_scan"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "passive_focused"
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "active_scan"
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "focused_locked"
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "not_focused_locked"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "passive_unfocused"
            else -> "inactive"
        }
    }

    private fun updateFocusStatus(
        focusMode: String = focusStatus.focusMode,
        afState: String = focusStatus.afState,
        highSpeedAfLocked: Boolean = focusStatus.highSpeedAfLocked,
        focusDistanceNormalized: Double = focusStatus.focusDistanceNormalized,
        isHighSpeedSession: Boolean = focusStatus.isHighSpeedSession,
        negotiatedFps: Int = focusStatus.negotiatedFps,
        negotiatedWidth: Int = focusStatus.negotiatedWidth,
        negotiatedHeight: Int = focusStatus.negotiatedHeight
    ) {
        val next = CameraFocusStatus(
            focusMode = focusMode,
            afState = afState,
            highSpeedAfLocked = highSpeedAfLocked,
            focusDistanceNormalized = focusDistanceNormalized,
            isHighSpeedSession = isHighSpeedSession,
            negotiatedFps = negotiatedFps,
            negotiatedWidth = negotiatedWidth,
            negotiatedHeight = negotiatedHeight
        )
        if (next != focusStatus) {
            focusStatus = next
            onFocusStatusChanged(next)
        }
    }

    private fun chooseBestStandardSize(sizes: List<Size>, targetW: Int, targetH: Int): Size {
        if (sizes.isEmpty()) return Size(1920, 1080)
        sizes.firstOrNull { it.width == targetW && it.height == targetH }?.let { return it }
        return sizes
            .filter { it.width <= targetW && it.height <= targetH }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.minByOrNull { kotlin.math.abs(it.width - targetW) + kotlin.math.abs(it.height - targetH) }
            ?: Size(1920, 1080)
    }

    private fun chooseBestStandardFpsRange(ranges: List<Range<Int>>, targetFps: Int): Range<Int> {
        if (ranges.isEmpty()) return Range(targetFps.coerceAtMost(60), targetFps.coerceAtMost(60))
        // Strictly prioritize FIXED [fps, fps] ranges (disables Auto/Dynamic FPS drop in low light!)
        ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }?.let { return it }
        val fixedRanges = ranges.filter { it.lower == it.upper && it.upper <= targetFps }
        if (fixedRanges.isNotEmpty()) {
            return fixedRanges.maxBy { it.upper }
        }
        ranges.filter { it.upper == targetFps }.maxByOrNull { it.lower }?.let { return it }
        val lowerOrEq = ranges.filter { it.upper <= targetFps }
        if (lowerOrEq.isNotEmpty()) {
            return lowerOrEq.maxWith(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
        }
        return ranges.minByOrNull { it.upper } ?: Range(30, 30)
    }

    private fun computeZoomCropRect(activeArray: Rect, zoomRatio: Float): Rect {
        val z = zoomRatio.coerceAtLeast(1.0f)
        val cropW = (activeArray.width() / z).roundToInt().coerceAtLeast(1)
        val cropH = (activeArray.height() / z).roundToInt().coerceAtLeast(1)
        val left = (activeArray.width() - cropW) / 2
        val top = (activeArray.height() - cropH) / 2
        return Rect(left, top, left + cropW, top + cropH)
    }

    private fun mapNormalizedPointToMeteringRect(
        nx: Float,
        ny: Float,
        sensorOrientation: Int,
        isFront: Boolean
    ): MeteringRectangle {
        val x = if (cameraControl.flipH xor isFront) 1f - nx else nx
        val y = if (cameraControl.flipV) 1f - ny else ny

        // Match GlVideoPipeline.computePreviewRotation so taps in both Portrait and Landscape
        // map accurately into raw sensor coordinates.
        val totalRotation = if (isFront) {
            (sensorOrientation + displayRotationDegrees) % 360
        } else {
            (sensorOrientation - displayRotationDegrees + 360) % 360
        }
        val (sx, sy) = when (totalRotation) {
            90 -> y to (1f - x)
            180 -> (1f - x) to (1f - y)
            270 -> (1f - y) to x
            else -> x to y
        }

        val cx = (activeArraySize.left + sx * activeArraySize.width()).roundToInt()
        val cy = (activeArraySize.top + sy * activeArraySize.height()).roundToInt()
        val halfW = (activeArraySize.width() * 0.06f).roundToInt().coerceAtLeast(32)
        val halfH = (activeArraySize.height() * 0.06f).roundToInt().coerceAtLeast(32)

        val rect = Rect(
            (cx - halfW).coerceIn(activeArraySize.left, activeArraySize.right - 2),
            (cy - halfH).coerceIn(activeArraySize.top, activeArraySize.bottom - 2),
            (cx + halfW).coerceIn(activeArraySize.left + 2, activeArraySize.right),
            (cy + halfH).coerceIn(activeArraySize.top + 2, activeArraySize.bottom)
        )
        return MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    private fun closeCameraInternal(bumpGeneration: Boolean = true) {
        if (bumpGeneration) {
            openGeneration.incrementAndGet()
        }
        tapFocusResetRunnable?.let { cameraHandler?.removeCallbacks(it) }
        tapFocusResetRunnable = null
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        activeDirectEncoderSurface = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
    }
}
