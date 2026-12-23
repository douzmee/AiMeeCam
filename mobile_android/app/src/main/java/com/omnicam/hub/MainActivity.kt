package com.omnicam.hub

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.omnicam.hub.audio.AudioRouter
import com.omnicam.hub.camera.Camera2Controller
import com.omnicam.hub.camera.CameraFocusStatus
import com.omnicam.hub.databinding.ActivityMainBinding
import com.omnicam.hub.databinding.DialogSettingsBinding
import com.omnicam.hub.network.HubControlListener
import com.omnicam.hub.network.HubEndpointParser
import com.omnicam.hub.network.MdnsDiscoveryManager
import com.omnicam.hub.network.WebSocketControlClient
import com.omnicam.hub.protocol.AudioConfigPayload
import com.omnicam.hub.protocol.CameraControlPayload
import com.omnicam.hub.protocol.HubWelcomePayload
import com.omnicam.hub.protocol.IngestUrls
import com.omnicam.hub.protocol.PowerControlPayload
import com.omnicam.hub.protocol.StreamConfigPayload
import com.omnicam.hub.protocol.TallyStatePayload
import com.omnicam.hub.protocol.TapToFocusPayload
import com.omnicam.hub.protocol.TelemetryPayload
import com.omnicam.hub.protocol.TransportSwitchPayload
import com.omnicam.hub.service.StreamingForegroundService
import com.omnicam.hub.settings.LocalCameraSettings
import com.omnicam.hub.settings.LocalSettingsStore
import com.omnicam.hub.streaming.MpegTsMuxer
import com.omnicam.hub.streaming.StreamClient
import com.omnicam.hub.telemetry.TelemetryCollector
import com.omnicam.hub.ui.FramingGuideOverlayView
import com.omnicam.hub.update.AppUpdateManager
import com.omnicam.hub.update.AppVersionInfo
import com.omnicam.hub.video.GlVideoPipeline
import com.omnicam.hub.video.VideoEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Main OmniCam Android Companion Activity orchestrating:
 * - Camera2Controller (1080p@120fps HighSpeed / 4K60, Pro Focus, Multi-Lens)
 * - GlVideoPipeline (True display-rotation preview + Auto/16:9/9:16 encoder + Zero-Glitch Stealth)
 * - VideoEncoder (HW MediaCodec H.264/HEVC) + MpegTsMuxer + StreamClient (USB TCP / Wi-Fi SRT)
 * - AudioRouter (Built-in / BT SCO / BLE Audio with Non-Blocking Fallback)
 * - WebSocketControlClient + MdnsDiscoveryManager (USB <-> Wi-Fi Auto-Failover)
 * - Local Settings Panel synced bidirectionally with PC Hub
 * - Stealth Black Screen Mode, Remote Standby/Sleep, Tally Light, Framing Grid, and 1 Hz Telemetry
 */
class MainActivity : AppCompatActivity(), HubControlListener {

    companion object {
        private const val TAG = "OmniCam.MainActivity"
    }

    private lateinit var binding: ActivityMainBinding

    private lateinit var settingsStore: LocalSettingsStore
    private lateinit var localSettings: LocalCameraSettings
    private lateinit var displayManager: DisplayManager

    private lateinit var mdnsDiscovery: MdnsDiscoveryManager
    private lateinit var streamClient: StreamClient
    private lateinit var mpegTsMuxer: MpegTsMuxer
    private lateinit var glPipeline: GlVideoPipeline
    private lateinit var videoEncoder: VideoEncoder
    private lateinit var cameraController: Camera2Controller
    private lateinit var audioRouter: AudioRouter
    private lateinit var wsClient: WebSocketControlClient
    private lateinit var telemetryCollector: TelemetryCollector
    private lateinit var appUpdateManager: AppUpdateManager
    private lateinit var scaleGestureDetector: ScaleGestureDetector
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var currentStreamConfig = StreamConfigPayload()
    private var currentCameraControl = CameraControlPayload()
    private var currentAudioConfig = AudioConfigPayload()
    private var currentIngestUrls = IngestUrls()
    private var currentConnectionType = "usb"
    private var lastDisplayRotationDeg = 0

    private var isPinchZooming = false
    private var lastPinchEndMs = 0L
    private var lastZoomSyncMs = 0L
    private val hideZoomBadgeRunnable = Runnable {
        binding.tvZoomBadge.visibility = View.GONE
    }
    private var availableUpdateInfo: AppVersionInfo? = null
    private var lastPromptedUpdateCode: Int = 0

    private var stealthActive = false
    private var standbyActive = false
    private var savedBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var previewSurfaceReady = false
    private var previewSurfaceWidth = 0
    private var previewSurfaceHeight = 0
    private var previewOutputSurface: Surface? = null
    private var pipelineStarted = false
    private var lastDirectHighSpeedMode = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            runOnUiThread { syncDisplayRotation(reconfigureIfAuto = true) }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraGranted = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (cameraGranted) {
            startStreamingRuntime()
        } else {
            Toast.makeText(this, "Camera permission is required for OmniCam streaming.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersiveFullscreen()

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        settingsStore = LocalSettingsStore(this)
        localSettings = settingsStore.load()

        // Seed initial configs from persisted local settings (defaults to safe 720p @ 30fps, 8 Mbps CBR)
        currentStreamConfig = enforceBroadcastHardLock(
            currentStreamConfig.copy(
                resolution = localSettings.resolution,
                fps = localSettings.fps,
                codec = localSettings.codec,
                bitrateMbps = localSettings.bitrateMbps
            )
        )
        currentCameraControl = currentCameraControl.copy(
            orientation = resolveEffectiveOrientation(localSettings.orientationMode)
        )
        applyActivityOrientationLock(localSettings.orientationMode)

        initSubsystems()
        setupUiControls()
        syncDisplayRotation(reconfigureIfAuto = false)
        displayManager.registerDisplayListener(displayListener, null)
        requestPermissionsAndStart()
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveFullscreen()
        syncDisplayRotation(reconfigureIfAuto = true)
        appUpdateManager.consumePendingInstallIfPermitted(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enterImmersiveFullscreen()
        syncDisplayRotation(reconfigureIfAuto = true)
    }

    override fun onDestroy() {
        uiScope.cancel()
        binding.tvZoomBadge.removeCallbacks(hideZoomBadgeRunnable)
        try {
            displayManager.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        telemetryCollector.stop()
        wsClient.stop()
        cameraController.stopAndRelease()
        audioRouter.release()
        videoEncoder.stop()
        glPipeline.release()
        try {
            previewOutputSurface?.release()
        } catch (_: Exception) {
        }
        previewOutputSurface = null
        streamClient.stop()
        StreamingForegroundService.stop(this)
        super.onDestroy()
    }

    private fun initSubsystems() {
        mdnsDiscovery = MdnsDiscoveryManager(this).apply {
            if (localSettings.hubIp.isNotBlank()) {
                setManualHubIp(localSettings.hubIp)
            }
            setManualHubPort(localSettings.hubPort)
        }

        streamClient = StreamClient(
            onStreamConnected = {
                // Guarantee byte 0 of every new connection starts with SPS/PPS + fresh IDR keyframe
                mpegTsMuxer.resetForNewConnection()
                videoEncoder.requestKeyFrame()
            },
            onTransportError = { msg ->
                runOnUiThread {
                    binding.tvStatusBanner.text = msg
                }
            },
            onCongestionNeedKeyFrame = {
                videoEncoder.requestKeyFrame()
            }
        )

        mpegTsMuxer = MpegTsMuxer(
            onAccessUnit = { unit ->
                if (!videoEncoder.useRawDirectMode) {
                    streamClient.enqueueAccessUnit(unit)
                }
            }
        )

        glPipeline = GlVideoPipeline()

        videoEncoder = VideoEncoder(
            muxer = mpegTsMuxer,
            onWarning = { code, message ->
                wsClient.sendError(code, message)
                runOnUiThread { binding.tvStatusBanner.text = "[$code] $message" }
            },
            onRawAccessUnit = { bytes, ptsUs, isKeyFrame, isConfig, isHevc ->
                streamClient.enqueueRawFrame(
                    nalBytes = bytes,
                    ptsUs = ptsUs,
                    isKeyFrame = isKeyFrame,
                    isConfig = isConfig,
                    isHevc = isHevc
                )
            }
        ).apply {
            useRawDirectMode = true
        }

        cameraController = Camera2Controller(
            context = this,
            onStatusWarning = { code, message ->
                wsClient.sendError(code, message)
                runOnUiThread { binding.tvStatusBanner.text = message }
            },
            onFocusStatusChanged = { focusStatus ->
                runOnUiThread { updateFocusHud(focusStatus) }
            },
            onLensFallback = { fallbackLens, reason ->
                currentCameraControl = currentCameraControl.copy(lens = fallbackLens, facing = "back")
                runOnUiThread {
                    rebuildLensButtons()
                    binding.tvStatusBanner.text = reason
                }
            },
            onHighSpeedFallbackToGl = {
                runOnUiThread {
                    if (!standbyActive) {
                        reconfigureVideoAndCamera(
                            currentStreamConfig,
                            currentCameraControl,
                            forceRestartEncoder = true,
                            allowDirectHighSpeed = false
                        )
                    }
                }
            },
            onCameraConfigured = {
                // Immediately request a fresh IDR keyframe on the existing VideoEncoder & unbroken socket
                // so OBS picks up seamless Back <-> Ultrawide <-> Front camera switches instantaneously.
                videoEncoder.requestKeyFrame()
                runOnUiThread {
                    refreshExposureUiBounds()
                    updateProToggleButtons()
                }
            }
        )

        cameraController.setSurfaceProviders(
            glSurfaceProvider = { capW, capH, sensorOrient, isFront ->
                glPipeline.prepareCameraInputSurface(capW, capH, sensorOrient, isFront)
            },
            directEncoderFallbackProvider = {
                videoEncoder.getInputSurface()
            }
        )

        audioRouter = AudioRouter(
            context = this,
            muxer = mpegTsMuxer,
            onFallbackEvent = { fallbackEvent ->
                wsClient.sendAudioFallbackEvent(fallbackEvent)
                runOnUiThread {
                    binding.tvStatusBanner.text = "AUDIO FALLBACK -> ${fallbackEvent.activeInput.uppercase()}: ${fallbackEvent.reasonCode}"
                }
            }
        )

        wsClient = WebSocketControlClient(
            context = this,
            mdnsDiscovery = mdnsDiscovery,
            capabilitiesProvider = {
                cameraController.lensCatalog.buildDeviceCapabilities(
                    supportsBtHfp = audioRouter.hasBluetoothHfpSupport(),
                    supportsBtBleAudio = audioRouter.hasBluetoothBleAudioSupport(),
                    connectedBtDevice = audioRouter.getConnectedBluetoothMicName()
                )
            },
            listener = this
        ).apply {
            setPreferredConnectionMode(localSettings.connectionMode)
            setPreferredSlot(localSettings.preferredSlotId.takeIf { it in 1..4 })
        }

        telemetryCollector = TelemetryCollector(
            context = this,
            wsClient = wsClient,
            cameraController = cameraController,
            videoEncoder = videoEncoder,
            audioRouter = audioRouter,
            isStealthActive = { stealthActive },
            isStandbyActive = { standbyActive },
            onLocalTelemetryUpdate = { tele ->
                runOnUiThread { renderTelemetryHud(tele) }
            }
        )

        appUpdateManager = AppUpdateManager(this)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupUiControls() {
        binding.previewSurface.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                previewSurfaceReady = true
                previewSurfaceWidth = width
                previewSurfaceHeight = height
                binding.previewSurface.setTransform(android.graphics.Matrix())
                surfaceTexture.setDefaultBufferSize(width, height)
                recreateAndAttachPreviewSurface(surfaceTexture, width, height)
            }

            override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                previewSurfaceReady = true
                previewSurfaceWidth = width
                previewSurfaceHeight = height
                binding.previewSurface.setTransform(android.graphics.Matrix())
                surfaceTexture.setDefaultBufferSize(width, height)
                // Recreate preview EGLSurface at exact new (width, height) so GPU driver NEVER stretches
                // an old Portrait 1080x2400 buffer into a Landscape 2400x1080 TextureView!
                recreateAndAttachPreviewSurface(surfaceTexture, width, height)
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                previewSurfaceReady = false
                glPipeline.detachPreviewSurface()
                try {
                    previewOutputSurface?.release()
                } catch (_: Exception) {
                }
                previewOutputSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                // No-op: GL thread drives rendering
            }
        }

        // Smooth Two-Finger Pinch-to-Zoom (uses CONTROL_ZOOM_RATIO API 30+ / SCALER_CROP_REGION fallback)
        scaleGestureDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (stealthActive || standbyActive) return false
                    isPinchZooming = true
                    showZoomBadge(cameraController.getCurrentZoomRatio(), autoHide = false)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (stealthActive || standbyActive) return false
                    val nextZoom = cameraController.getCurrentZoomRatio() * detector.scaleFactor
                    val applied = cameraController.setSmoothZoom(nextZoom)
                    currentCameraControl = currentCameraControl.copy(zoomRatio = applied.toDouble())
                    showZoomBadge(applied, autoHide = false)

                    val now = System.currentTimeMillis()
                    if (now - lastZoomSyncMs >= 120L && wsClient.isConnected()) {
                        lastZoomSyncMs = now
                        wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isPinchZooming = false
                    lastPinchEndMs = System.currentTimeMillis()
                    val finalZoom = cameraController.getCurrentZoomRatio()
                    currentCameraControl = currentCameraControl.copy(zoomRatio = finalZoom.toDouble())
                    showZoomBadge(finalZoom, autoHide = true)
                    if (wsClient.isConnected()) {
                        wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
                    }
                }
            }
        )

        // Two-finger Pinch-to-Zoom + Single-finger Tap-to-Focus directly on the camera preview surface
        binding.previewSurface.setOnTouchListener { view, event ->
            scaleGestureDetector.onTouchEvent(event)
            val recentlyPinched = isPinchZooming || (System.currentTimeMillis() - lastPinchEndMs) < 250L
            if (event.actionMasked == MotionEvent.ACTION_UP &&
                event.pointerCount == 1 &&
                !recentlyPinched &&
                !stealthActive &&
                !standbyActive
            ) {
                val nx = (event.x / view.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                val ny = (event.y / view.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                binding.framingOverlay.showFocusReticle(nx, ny, locked = currentCameraControl.locks.afLock)
                cameraController.triggerTapToFocus(
                    TapToFocusPayload(
                        x = nx.toDouble(),
                        y = ny.toDouble(),
                        meterExposure = true,
                        lockAfterFocus = currentCameraControl.locks.afLock
                    )
                )
            }
            true
        }

        binding.btnUpdateBanner.setOnClickListener {
            availableUpdateInfo?.let { showUpdateDialog(it) } ?: checkForHubAppUpdate(manual = true)
        }

        rebuildLensButtons()
        updateCameraFacingButton()
        refreshExposureUiBounds()
        updateProToggleButtons()

        // Seamless Camera Switch (Back <-> Front) — unbinds old camera and binds new camera into
        // the SAME GlVideoPipeline -> VideoEncoder -> live UDP/TCP/SRT socket (zero stream drop!).
        binding.btnFlipCamera.setOnClickListener {
            val nextFacing = if (currentCameraControl.facing == "back") "front" else "back"
            val targetLens = cameraController.lensCatalog.getBestLens(nextFacing, "1x")
            if (targetLens == null) {
                Toast.makeText(this, "No $nextFacing camera available on this device.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            currentCameraControl = currentCameraControl.copy(
                facing = nextFacing,
                lens = targetLens.label,
                zoomRatio = targetLens.zoomRatio.toDouble()
            )
            // Keep VideoEncoder & StreamClient socket untouched — only swap Camera2 hardware source!
            cameraController.applyCameraControl(currentCameraControl)
            updateCameraFacingButton()
            rebuildLensButtons()
            showZoomBadge(cameraController.getCurrentZoomRatio(), autoHide = true)
            if (wsClient.isConnected()) {
                wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
            }
        }

        // Exposure Compensation (EV Panel toggle + Slider + -/+ buttons + tap value to reset)
        binding.btnEvPanel.setOnClickListener {
            val show = binding.exposurePanel.visibility != View.VISIBLE
            binding.exposurePanel.visibility = if (show) View.VISIBLE else View.GONE
            if (show) {
                binding.manualFocusPanel.visibility = View.GONE
                refreshExposureUiBounds()
            }
        }

        binding.btnEvMinus.setOnClickListener {
            val (_, _, step) = cameraController.getExposureCompensationBounds()
            applyLocalEv(currentCameraControl.exposure.ev - step.toDouble())
        }

        binding.btnEvPlus.setOnClickListener {
            val (_, _, step) = cameraController.getExposureCompensationBounds()
            applyLocalEv(currentCameraControl.exposure.ev + step.toDouble())
        }

        binding.tvEvValue.setOnClickListener {
            applyLocalEv(0.0)
        }

        binding.seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val (minSteps, _, step) = cameraController.getExposureCompensationBounds()
                val ev = (minSteps + progress) * step.toDouble()
                applyLocalEv(ev, updateSeekBar = false)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Hardware AE Lock toggle (prevents exposure pumping when subjects walk past the lens)
        binding.btnAeLock.setOnClickListener {
            val nextLock = !currentCameraControl.locks.aeLock
            currentCameraControl = currentCameraControl.copy(
                locks = currentCameraControl.locks.copy(aeLock = nextLock)
            )
            cameraController.setAeLock(nextLock)
            updateExposureButtons()
            if (wsClient.isConnected()) {
                wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
            }
        }

        // Hardware AWB Lock toggle (prevents auto color-temperature / skin-tone shifts)
        binding.btnAwbLock.setOnClickListener {
            val nextLock = !currentCameraControl.locks.awbLock
            currentCameraControl = currentCameraControl.copy(
                locks = currentCameraControl.locks.copy(awbLock = nextLock)
            )
            cameraController.setAwbLock(nextLock)
            updateProToggleButtons()
            if (wsClient.isConnected()) {
                wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
            }
        }

        // Hardware LED Flash / Torch toggle (live without dropping stream)
        binding.btnTorch.setOnClickListener {
            if (!cameraController.isFlashAvailable()) {
                Toast.makeText(this, "No flash/torch on this camera lens.", Toast.LENGTH_SHORT).show()
                updateProToggleButtons()
                return@setOnClickListener
            }
            val nextOn = !cameraController.isTorchEnabled()
            cameraController.setTorch(nextOn)
            updateProToggleButtons()
        }

        // Horizontal Mirror / Flip toggle (applied live in GPU shader & synced to Web Dashboard)
        binding.btnMirror.setOnClickListener {
            val nextFlip = !currentCameraControl.flipH
            currentCameraControl = currentCameraControl.copy(flipH = nextFlip)
            val effectiveOrient = if (currentCameraControl.orientation == "portrait_9_16") "portrait_9_16" else "landscape_16_9"
            glPipeline.updateTransform(
                orientation = effectiveOrient,
                rotateDegrees = currentCameraControl.rotate,
                flipH = nextFlip,
                flipV = currentCameraControl.flipV
            )
            updateProToggleButtons()
            if (wsClient.isConnected()) {
                wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
            }
        }

        binding.btnAfLock.setOnClickListener {
            val nextLock = !currentCameraControl.locks.afLock
            currentCameraControl = currentCameraControl.copy(
                focus = currentCameraControl.focus.copy(mode = "auto"),
                locks = currentCameraControl.locks.copy(afLock = nextLock)
            )
            binding.manualFocusPanel.visibility = View.GONE
            cameraController.applyCameraControl(currentCameraControl)
            updateFocusControlButtons()
        }

        binding.btnManualFocus.setOnClickListener {
            val enteringManual = currentCameraControl.focus.mode != "manual"
            currentCameraControl = currentCameraControl.copy(
                focus = currentCameraControl.focus.copy(mode = if (enteringManual) "manual" else "auto"),
                locks = currentCameraControl.locks.copy(afLock = false)
            )
            binding.manualFocusPanel.visibility = if (enteringManual) View.VISIBLE else View.GONE
            cameraController.applyCameraControl(currentCameraControl)
            updateFocusControlButtons()
        }

        binding.seekManualFocus.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dist = (progress / 100.0).coerceIn(0.0, 1.0)
                binding.tvManualFocusValue.text = String.format(Locale.US, "INF (%.2f)", dist)
                currentCameraControl = currentCameraControl.copy(
                    focus = currentCameraControl.focus.copy(mode = "manual", distance = dist)
                )
                cameraController.applyCameraControl(currentCameraControl)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnGrid.setOnClickListener {
            val mode = binding.framingOverlay.cycleGuideMode()
            binding.btnGrid.text = when (mode) {
                FramingGuideOverlayView.GuideMode.OFF -> "GRID"
                FramingGuideOverlayView.GuideMode.RULE_OF_THIRDS -> "3x3"
                FramingGuideOverlayView.GuideMode.THIRDS_AND_SAFE_9_16 -> "9:16"
            }
        }

        binding.btnStealth.setOnClickListener {
            setStealthBlackScreen(true)
        }

        binding.stealthOverlay.onWakeRequested = {
            setStealthBlackScreen(false)
        }

        binding.btnSettings.setOnClickListener {
            showLocalSettingsDialog()
        }
    }

    private fun recreateAndAttachPreviewSurface(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        val oldSurface = previewOutputSurface
        val newSurface = Surface(surfaceTexture)
        previewOutputSurface = newSurface
        syncDisplayRotation(reconfigureIfAuto = false)
        if (!stealthActive && !standbyActive) {
            glPipeline.attachPreviewSurface(newSurface, width, height)
            glPipeline.setPreviewEnabled(true)
        }
        // Release old Surface reference safely after handing newSurface to GL thread
        if (oldSurface != null && oldSurface !== newSurface) {
            binding.previewSurface.postDelayed({
                try {
                    oldSurface.release()
                } catch (_: Exception) {
                }
            }, 250L)
        }
    }

    private fun currentDisplayRotationDegrees(): Int {
        val rot = displayManager.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.rotation
            }
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    /**
     * Resolves active stream orientation from user preference ("auto" | "portrait_9_16" | "landscape_16_9").
     */
    private fun resolveEffectiveOrientation(mode: String): String {
        return when (mode) {
            "portrait_9_16" -> "portrait_9_16"
            "landscape_16_9" -> "landscape_16_9"
            else -> {
                val deg = currentDisplayRotationDegrees()
                if (deg == 0 || deg == 180) "portrait_9_16" else "landscape_16_9"
            }
        }
    }

    /**
     * Applies Android Activity screen orientation policy so:
     * - "landscape_16_9": supports BOTH Landscape Left & Landscape Right (180° tripod flip!)
     * - "portrait_9_16": locks to Portrait 9:16 (supports normal & upside-down portrait)
     * - "auto": rotates freely between Portrait 9:16 and Landscape 16:9
     */
    private fun applyActivityOrientationLock(mode: String) {
        val target = when (mode) {
            "portrait_9_16" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "auto" -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != target) {
            requestedOrientation = target
        }
    }

    private fun enforceBroadcastHardLock(cfg: StreamConfigPayload): StreamConfigPayload {
        if (!VideoEncoder.HARD_LOCK_BROADCAST_SPEC) {
            return cfg.copy(
                fps = cfg.fps.coerceIn(15, 120),
                bitrateMbps = cfg.bitrateMbps.coerceIn(5.0, 50.0),
                keyframeIntervalSec = cfg.keyframeIntervalSec.coerceIn(1, 5)
            )
        }
        return cfg.copy(
            resolution = "${VideoEncoder.LOCKED_WIDTH}x${VideoEncoder.LOCKED_HEIGHT}",
            fps = VideoEncoder.LOCKED_FPS,
            codec = VideoEncoder.LOCKED_CODEC,
            bitrateMbps = VideoEncoder.LOCKED_BITRATE_BPS / 1_000_000.0,
            keyframeIntervalSec = VideoEncoder.LOCKED_GOP_SEC
        )
    }

    private fun syncDisplayRotation(reconfigureIfAuto: Boolean) {
        val deg = currentDisplayRotationDegrees()
        lastDisplayRotationDeg = deg
        glPipeline.updateDisplayRotation(deg)
        cameraController.updateDisplayRotation(deg)

        if (reconfigureIfAuto && localSettings.orientationMode == "auto" && pipelineStarted && !standbyActive) {
            val nextOrient = resolveEffectiveOrientation("auto")
            if (nextOrient != currentCameraControl.orientation) {
                currentCameraControl = currentCameraControl.copy(orientation = nextOrient)
                reconfigureVideoAndCamera(currentStreamConfig, currentCameraControl, forceRestartEncoder = true)
                if (wsClient.isConnected()) {
                    wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
                }
            }
        }
    }

    private fun rebuildLensButtons() {
        val group = binding.lensButtonGroup
        group.removeAllViews()
        val lenses = cameraController.lensCatalog.availableLensLabels(currentCameraControl.facing)
        val density = resources.displayMetrics.density
        for (label in lenses) {
            val btn = MaterialButton(
                android.view.ContextThemeWrapper(
                    this,
                    com.google.android.material.R.style.Widget_Material3_Button_TonalButton
                ),
                null,
                0
            ).apply {
                text = label
                textSize = 11f
                minWidth = 0
                minimumWidth = 0
                setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (36 * density).toInt()
                ).apply {
                    marginEnd = (4 * density).toInt()
                }
                alpha = if (label == currentCameraControl.lens) 1.0f else 0.55f
                setOnClickListener {
                    val prevLens = currentCameraControl.lens
                    val targetDesc = cameraController.lensCatalog.getBestLens(currentCameraControl.facing, label)
                    val presetZoom = targetDesc?.zoomRatio?.toDouble() ?: 1.0
                    currentCameraControl = currentCameraControl.copy(lens = label, zoomRatio = presetZoom)
                    val nextDirectHs = cameraController.willUseDirectHighSpeedEncoder(
                        currentStreamConfig,
                        currentCameraControl,
                        resolveEffectiveOrientation(
                            if (localSettings.orientationMode == "auto") "auto" else currentCameraControl.orientation
                        )
                    )
                    if (nextDirectHs != lastDirectHighSpeedMode && prevLens != label) {
                        reconfigureVideoAndCamera(currentStreamConfig, currentCameraControl, forceRestartEncoder = true)
                    } else {
                        cameraController.applyCameraControl(currentCameraControl)
                    }
                    showZoomBadge(cameraController.getCurrentZoomRatio(), autoHide = true)
                    if (wsClient.isConnected()) {
                        wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
                    }
                    rebuildLensButtons()
                }
            }
            group.addView(btn)
        }
    }

    private fun updateFocusControlButtons() {
        binding.btnAfLock.text = if (currentCameraControl.locks.afLock) "AF LOCK" else "AF-C"
        binding.btnManualFocus.alpha = if (currentCameraControl.focus.mode == "manual") 1.0f else 0.65f
        updateExposureButtons()
        updateProToggleButtons()
    }

    private fun updateProToggleButtons() {
        val awbLocked = currentCameraControl.locks.awbLock
        binding.btnAwbLock.text = if (awbLocked) "AWB LOCK" else "AWB"
        binding.btnAwbLock.alpha = if (awbLocked) 1.0f else 0.65f

        val hasFlash = cameraController.isFlashAvailable()
        val torchOn = cameraController.isTorchEnabled()
        binding.btnTorch.isEnabled = hasFlash
        binding.btnTorch.text = if (torchOn) "FLASH ON" else "FLASH"
        binding.btnTorch.alpha = when {
            !hasFlash -> 0.35f
            torchOn -> 1.0f
            else -> 0.65f
        }

        val mirrored = currentCameraControl.flipH
        binding.btnMirror.text = if (mirrored) "FLIP ON" else "FLIP"
        binding.btnMirror.alpha = if (mirrored) 1.0f else 0.65f
    }

    private fun updateCameraFacingButton() {
        binding.btnFlipCamera.text = if (currentCameraControl.facing == "front") "↺ BACK" else "↺ FRONT"
    }

    private fun updateExposureButtons() {
        val ev = currentCameraControl.exposure.ev
        val evLabel = String.format(Locale.US, "%+.1f", ev)
        binding.btnEvPanel.text = "EV $evLabel"
        binding.tvEvValue.text = "$evLabel EV"
        val aeLocked = currentCameraControl.locks.aeLock
        binding.btnAeLock.text = if (aeLocked) "AE LOCK" else "AE"
        binding.btnAeLock.alpha = if (aeLocked) 1.0f else 0.65f
    }

    private fun refreshExposureUiBounds() {
        val (minSteps, maxSteps, step) = cameraController.getExposureCompensationBounds()
        val span = (maxSteps - minSteps).coerceAtLeast(1)
        binding.seekEv.max = span
        val currentSteps = kotlin.math.round(currentCameraControl.exposure.ev / step.toDouble()).toInt()
            .coerceIn(minSteps, maxSteps)
        binding.seekEv.progress = (currentSteps - minSteps).coerceIn(0, span)
        updateExposureButtons()
    }

    private fun applyLocalEv(requestedEv: Double, updateSeekBar: Boolean = true) {
        val applied = cameraController.setExposureCompensationEv(requestedEv)
        currentCameraControl = currentCameraControl.copy(
            exposure = currentCameraControl.exposure.copy(mode = "auto", ev = applied)
        )
        if (updateSeekBar) {
            refreshExposureUiBounds()
        } else {
            updateExposureButtons()
        }
        if (wsClient.isConnected()) {
            wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
        }
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            startStreamingRuntime()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startStreamingRuntime() {
        if (pipelineStarted) return
        pipelineStarted = true

        StreamingForegroundService.start(this, "OmniCam camera ready")
        glPipeline.start()
        syncDisplayRotation(reconfigureIfAuto = false)
        if (previewSurfaceReady && !stealthActive && !standbyActive) {
            previewOutputSurface?.let { s ->
                if (s.isValid) {
                    glPipeline.attachPreviewSurface(s, previewSurfaceWidth, previewSurfaceHeight)
                    glPipeline.setPreviewEnabled(true)
                }
            }
        }
        reconfigureVideoAndCamera(currentStreamConfig, currentCameraControl, forceRestartEncoder = true)
        audioRouter.applyConfig(currentAudioConfig)
        wsClient.start()
        telemetryCollector.start()
    }

    private fun reconfigureVideoAndCamera(
        streamCfg: StreamConfigPayload,
        camCtrl: CameraControlPayload,
        forceRestartEncoder: Boolean,
        allowDirectHighSpeed: Boolean = true
    ) {
        if (standbyActive) return

        val lockedStream = enforceBroadcastHardLock(streamCfg)
        val effectiveOrient = if (camCtrl.orientation == "portrait_9_16") "portrait_9_16" else "landscape_16_9"
        val lockedCam = camCtrl.copy(orientation = effectiveOrient)
        val (baseW, baseH) = lockedStream.parsedSize()
        val encW = if (effectiveOrient == "portrait_9_16") minOf(baseW, baseH) else maxOf(baseW, baseH)
        val encH = if (effectiveOrient == "portrait_9_16") maxOf(baseW, baseH) else minOf(baseW, baseH)

        // For 30fps and 60fps, always route through GlVideoPipeline -> VideoEncoder so
        // seamless Back <-> Ultrawide <-> Front camera switching NEVER interrupts VideoEncoder or TCP socket!
        val useDirectHs = lockedStream.fps > 60 &&
            allowDirectHighSpeed &&
            cameraController.willUseDirectHighSpeedEncoder(lockedStream, lockedCam, effectiveOrient)

        glPipeline.updateTransform(
            orientation = effectiveOrient,
            rotateDegrees = lockedCam.rotate,
            flipH = lockedCam.flipH,
            flipV = lockedCam.flipV
        )

        val modeSwitched = useDirectHs != lastDirectHighSpeedMode
        if (forceRestartEncoder || modeSwitched || !videoEncoder.isRunning()) {
            Log.i(
                TAG,
                "Reconfiguring video pipeline -> ${encW}x${encH}@${lockedStream.fps}fps ${lockedStream.codec.uppercase()} " +
                    "(${lockedStream.bitrateMbps} Mbps CBR, directHighSpeed=$useDirectHs, orient=$effectiveOrient)"
            )
            cameraController.pauseForEncoderReconfigSync()
            glPipeline.detachEncoderSurfaceSync()
            streamClient.flushQueue()
            mpegTsMuxer.resetForNewConnection()
            val encSurface = videoEncoder.start(
                width = encW,
                height = encH,
                fps = lockedStream.fps,
                codecType = lockedStream.codec,
                bitrateMbps = lockedStream.bitrateMbps,
                keyframeIntervalSec = lockedStream.keyframeIntervalSec
            )
            if (encSurface != null && !useDirectHs) {
                glPipeline.attachEncoderSurface(encSurface, encW, encH)
            }
            lastDirectHighSpeedMode = useDirectHs
        } else {
            videoEncoder.updateBitrate(lockedStream.bitrateMbps)
        }

        cameraController.configureAndStart(lockedStream, lockedCam, allowDirectHighSpeed = useDirectHs)
    }

    private fun connectMediaStreamForCurrentTransport() {
        if (standbyActive) return
        // Prefer Iriun-grade Direct Raw H.264 over TCP_NODELAY (`rawtcp://`) for BOTH USB and Wi-Fi LAN!
        // Eliminates SRT jitter buffer, MPEG-TS PES wait, and all PC FFmpeg subprocess pipes.
        val rawBaseUrl = if (currentConnectionType == "usb") {
            currentIngestUrls.tcpUrl
        } else {
            currentIngestUrls.lanTcpUrl.ifBlank { currentIngestUrls.tcpUrl }
        }

        val primaryUrl = if (rawBaseUrl.startsWith("tcp://", ignoreCase = true)) {
            videoEncoder.useRawDirectMode = true
            "rawtcp://" + rawBaseUrl.substring("tcp://".length)
        } else if (rawBaseUrl.isNotBlank()) {
            videoEncoder.useRawDirectMode = false
            rawBaseUrl
        } else {
            videoEncoder.useRawDirectMode = false
            currentIngestUrls.srtUrl
        }

        if (primaryUrl.isNotBlank()) {
            Log.i(TAG, "Connecting ultra-low-latency media stream -> $primaryUrl (rawDirect=${videoEncoder.useRawDirectMode})")
            streamClient.connectTo(primaryUrl, fallbackTcpUrl = null, forceReset = true)
        }
    }

    // --- Local On-Phone Settings Panel (Works Offline & Syncs With PC Hub) ---

    private fun showLocalSettingsDialog() {
        val dlgBinding = DialogSettingsBinding.inflate(layoutInflater)

        // Pre-fill Resolution
        when (currentStreamConfig.resolution) {
            "1280x720" -> dlgBinding.rbRes720.isChecked = true
            "2560x1440" -> dlgBinding.rbRes1440.isChecked = true
            "3840x2160" -> dlgBinding.rbRes4k.isChecked = true
            else -> dlgBinding.rbRes1080.isChecked = true
        }

        // Pre-fill FPS
        when {
            currentStreamConfig.fps <= 30 -> dlgBinding.rbFps30.isChecked = true
            currentStreamConfig.fps <= 60 -> dlgBinding.rbFps60.isChecked = true
            else -> dlgBinding.rbFps120.isChecked = true
        }

        // Pre-fill Bitrate (5..50 Mbps, progress = mbps - 5)
        val initialMbps = currentStreamConfig.bitrateMbps.toInt().coerceIn(5, 50)
        dlgBinding.seekBitrate.max = 45
        dlgBinding.seekBitrate.progress = initialMbps - 5
        dlgBinding.tvBitrateValue.text = "$initialMbps Mbps"
        dlgBinding.seekBitrate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                dlgBinding.tvBitrateValue.text = "${progress + 5} Mbps"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Suggest sensible default bitrate when user taps a different resolution preset
        dlgBinding.rgResolution.setOnCheckedChangeListener { _, checkedId ->
            val fps60Plus = dlgBinding.rgFps.checkedRadioButtonId != R.id.rbFps30
            val suggested = when (checkedId) {
                R.id.rbRes720 -> if (fps60Plus) 12 else 8
                R.id.rbRes1440 -> if (fps60Plus) 24 else 18
                R.id.rbRes4k -> if (fps60Plus) 35 else 25
                else -> if (fps60Plus) 18 else 12
            }
            dlgBinding.seekBitrate.progress = (suggested - 5).coerceIn(0, 45)
        }

        // Pre-fill Orientation
        when (localSettings.orientationMode) {
            "portrait_9_16" -> dlgBinding.rbOrientPortrait.isChecked = true
            "landscape_16_9" -> dlgBinding.rbOrientLandscape.isChecked = true
            else -> dlgBinding.rbOrientAuto.isChecked = true
        }

        // Pre-fill Video Codec
        if (currentStreamConfig.codec.equals("hevc", ignoreCase = true)) {
            dlgBinding.rbCodecHevc.isChecked = true
        } else {
            dlgBinding.rbCodecH264.isChecked = true
        }

        // Pre-fill Preferred Camera Slot (0 = Auto, 1..4 = CAM 1..4)
        when (localSettings.preferredSlotId) {
            1 -> dlgBinding.rbSlot1.isChecked = true
            2 -> dlgBinding.rbSlot2.isChecked = true
            3 -> dlgBinding.rbSlot3.isChecked = true
            4 -> dlgBinding.rbSlot4.isChecked = true
            else -> dlgBinding.rbSlotAuto.isChecked = true
        }

        // Pre-fill Connection Mode
        when (localSettings.connectionMode) {
            "usb" -> dlgBinding.rbConnUsb.isChecked = true
            "wifi" -> dlgBinding.rbConnWifi.isChecked = true
            else -> dlgBinding.rbConnAuto.isChecked = true
        }

        // Pre-fill Hub IP & Port + App Version & Manual OTA Update button
        dlgBinding.etHubIp.setText(mdnsDiscovery.getManualHubIp() ?: mdnsDiscovery.getCachedHubLanIp().orEmpty())
        dlgBinding.etHubPort.setText(mdnsDiscovery.getHubPort().toString())
        dlgBinding.tvAppVersionInfo.text = "OmniCam v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"
        dlgBinding.btnCheckUpdate.setOnClickListener {
            checkForHubAppUpdate(manual = true)
        }

        AlertDialog.Builder(this)
            .setTitle("OmniCam Settings")
            .setView(dlgBinding.root)
            .setPositiveButton("Apply") { _, _ ->
                val chosenRes = when (dlgBinding.rgResolution.checkedRadioButtonId) {
                    R.id.rbRes720 -> "1280x720"
                    R.id.rbRes1440 -> "2560x1440"
                    R.id.rbRes4k -> "3840x2160"
                    else -> "1920x1080"
                }
                val chosenFps = when (dlgBinding.rgFps.checkedRadioButtonId) {
                    R.id.rbFps30 -> 30
                    R.id.rbFps60 -> 60
                    else -> 120
                }
                val chosenBitrateMbps = (dlgBinding.seekBitrate.progress + 5).coerceIn(5, 50).toDouble()
                val chosenOrientMode = when (dlgBinding.rgOrientation.checkedRadioButtonId) {
                    R.id.rbOrientPortrait -> "portrait_9_16"
                    R.id.rbOrientLandscape -> "landscape_16_9"
                    else -> "auto"
                }
                val chosenCodec = if (dlgBinding.rgCodec.checkedRadioButtonId == R.id.rbCodecHevc) "hevc" else "h264"
                val chosenPreferredSlot = when (dlgBinding.rgPreferredSlot.checkedRadioButtonId) {
                    R.id.rbSlot1 -> 1
                    R.id.rbSlot2 -> 2
                    R.id.rbSlot3 -> 3
                    R.id.rbSlot4 -> 4
                    else -> 0
                }
                val chosenConnMode = when (dlgBinding.rgConnectionMode.checkedRadioButtonId) {
                    R.id.rbConnUsb -> "usb"
                    R.id.rbConnWifi -> "wifi"
                    else -> "auto"
                }
                val rawIpInput = dlgBinding.etHubIp.text?.toString()?.trim().orEmpty()
                val rawPortInput = dlgBinding.etHubPort.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1, 65535)
                val parsedEndpoint = HubEndpointParser.parse(rawIpInput)
                if (rawIpInput.isNotEmpty() && parsedEndpoint == null) {
                    Toast.makeText(
                        this,
                        "Invalid Hub IP format ('$rawIpInput'). Enter e.g. 192.168.0.237 or 192.168.0.237:8766",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                val chosenIp = parsedEndpoint?.host ?: ""
                // If user typed "192.168.0.237:8766" into the IP field, honor that embedded port automatically!
                val chosenPort = parsedEndpoint?.port
                    ?: rawPortInput
                    ?: MdnsDiscoveryManager.DEFAULT_HUB_PORT

                applyLocalSettings(
                    LocalCameraSettings(
                        resolution = chosenRes,
                        fps = chosenFps,
                        bitrateMbps = chosenBitrateMbps,
                        orientationMode = chosenOrientMode,
                        codec = chosenCodec,
                        hubIp = chosenIp,
                        hubPort = chosenPort,
                        connectionMode = chosenConnMode,
                        preferredSlotId = chosenPreferredSlot
                    )
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyLocalSettings(next: LocalCameraSettings) {
        val prev = localSettings
        localSettings = next
        settingsStore.save(next)
        applyActivityOrientationLock(next.orientationMode)

        val resolvedOrient = resolveEffectiveOrientation(next.orientationMode)
        val prevStream = currentStreamConfig
        val prevOrient = currentCameraControl.orientation

        currentStreamConfig = currentStreamConfig.copy(
            resolution = next.resolution,
            fps = next.fps,
            codec = next.codec,
            bitrateMbps = next.bitrateMbps
        )
        currentCameraControl = currentCameraControl.copy(
            orientation = resolvedOrient
        )

        val encoderRestartNeeded = prevStream.resolution != currentStreamConfig.resolution ||
            prevStream.fps != currentStreamConfig.fps ||
            prevStream.codec != currentStreamConfig.codec ||
            prevOrient != resolvedOrient ||
            prev.orientationMode != next.orientationMode
        val bitrateChanged = kotlin.math.abs(prevStream.bitrateMbps - currentStreamConfig.bitrateMbps) >= 0.1

        if (pipelineStarted && !standbyActive) {
            if (encoderRestartNeeded) {
                reconfigureVideoAndCamera(currentStreamConfig, currentCameraControl, forceRestartEncoder = true)
            } else if (bitrateChanged) {
                videoEncoder.updateBitrate(currentStreamConfig.bitrateMbps)
            }
        }

        val networkChanged = prev.hubIp != next.hubIp ||
            prev.hubPort != next.hubPort ||
            prev.connectionMode != next.connectionMode ||
            prev.preferredSlotId != next.preferredSlotId

        mdnsDiscovery.setManualHubIp(next.hubIp.takeIf { it.isNotBlank() })
        mdnsDiscovery.setManualHubPort(next.hubPort)
        wsClient.setPreferredConnectionMode(next.connectionMode)
        wsClient.setPreferredSlot(next.preferredSlotId.takeIf { it in 1..4 })

        if (networkChanged) {
            wsClient.triggerReconnect(
                preferredTransport = next.connectionMode.takeIf { it == "usb" || it == "wifi" }
            )
        } else if (wsClient.isConnected()) {
            // Sync updated local settings immediately back to PC Hub WebSocket state
            wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
        }
    }

    // --- Stealth Black Screen Mode & Remote Standby / Sleep ---

    private fun setStealthBlackScreen(enable: Boolean) {
        if (stealthActive == enable) return
        stealthActive = enable
        runOnUiThread {
            if (enable) {
                Log.i(TAG, "Entering Stealth Black Screen Mode (preview detached, 120fps encoding active).")
                glPipeline.detachPreviewSurface()
                binding.previewSurface.visibility = View.INVISIBLE

                val lp = window.attributes
                savedBrightness = lp.screenBrightness
                lp.screenBrightness = 0.0f
                window.attributes = lp
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

                binding.hudContainer.visibility = View.GONE
                binding.stealthOverlay.visibility = View.VISIBLE
                binding.stealthOverlay.flashWakeHint()
                enterImmersiveFullscreen()
            } else {
                Log.i(TAG, "Exiting Stealth Black Screen Mode.")
                binding.stealthOverlay.visibility = View.GONE
                binding.hudContainer.visibility = View.VISIBLE
                binding.previewSurface.visibility = View.VISIBLE

                val lp = window.attributes
                lp.screenBrightness = savedBrightness
                window.attributes = lp

                if (previewSurfaceReady && !standbyActive) {
                    previewOutputSurface?.let { s ->
                        if (s.isValid) {
                            glPipeline.attachPreviewSurface(s, previewSurfaceWidth, previewSurfaceHeight)
                            glPipeline.setPreviewEnabled(true)
                        }
                    }
                }
            }
            telemetryCollector.sendImmediateUpdate()
        }
    }

    private fun setStandbySleep(standby: Boolean) {
        if (standbyActive == standby) return
        standbyActive = standby
        runOnUiThread {
            if (standby) {
                Log.i(TAG, "Entering Remote Standby / Sleep (pausing camera, video, audio).")
                cameraController.setStandby(true)
                audioRouter.setStandby(true)
                streamClient.setPaused(true)
                glPipeline.detachEncoderSurface()
                videoEncoder.stop()
                binding.standbyOverlay.visibility = View.VISIBLE
            } else {
                Log.i(TAG, "Waking from Remote Standby / Sleep.")
                binding.standbyOverlay.visibility = View.GONE
                cameraController.setStandby(false)
                reconfigureVideoAndCamera(currentStreamConfig, currentCameraControl, forceRestartEncoder = true)
                audioRouter.setStandby(false)
                streamClient.setPaused(false)
                connectMediaStreamForCurrentTransport()
            }
            telemetryCollector.sendImmediateUpdate()
        }
    }

    // --- HubControlListener (PC Hub WebSocket Commands) ---

    override fun onConnectionStateChanged(connected: Boolean, connectionType: String, statusText: String) {
        currentConnectionType = connectionType
        if (!connected) {
            // Immediately close any stale/half-open USB TCP or SRT socket so replug starts fresh
            streamClient.disconnectMedia()
        }
        runOnUiThread {
            binding.tvConnectionStatus.text = statusText
            if (connected) {
                StreamingForegroundService.start(this, "Connected ($statusText)")
            }
        }
    }

    override fun onHubWelcome(welcome: HubWelcomePayload, connectionType: String) {
        currentConnectionType = connectionType
        currentIngestUrls = welcome.ingest
        // Preserve this phone's local saved resolution/FPS/bitrate on initial connect so an old
        // PC Hub default profile never forces 4K/120fps onto an older phone. Sync our active spec back to PC Hub!
        currentStreamConfig = enforceBroadcastHardLock(
            welcome.initialConfig.stream.copy(
                resolution = localSettings.resolution,
                fps = localSettings.fps,
                codec = localSettings.codec,
                bitrateMbps = localSettings.bitrateMbps
            )
        )
        currentCameraControl = welcome.initialConfig.camera.copy(
            orientation = resolveEffectiveOrientation(localSettings.orientationMode)
        )
        currentAudioConfig = welcome.initialConfig.audio

        runOnUiThread {
            applyTallyUi(welcome.tally)
            updateCameraFacingButton()
            rebuildLensButtons()
            updateFocusControlButtons()
            refreshExposureUiBounds()
            setStandbySleep(welcome.initialConfig.power.standbySleep)
            setStealthBlackScreen(welcome.initialConfig.power.stealthBlackScreen)

            if (!standbyActive) {
                reconfigureVideoAndCamera(currentStreamConfig, currentCameraControl, forceRestartEncoder = true)
                audioRouter.applyConfig(currentAudioConfig)
                connectMediaStreamForCurrentTransport()
            }
            // Announce our active resolution/FPS/bitrate back to PC Hub so Web Dashboard matches immediately
            wsClient.sendClientSettingsSync(currentStreamConfig, currentCameraControl)
            checkForHubAppUpdate(manual = false)
        }
    }

    override fun onStreamConfig(config: StreamConfigPayload, msgId: String) {
        val prev = currentStreamConfig
        val locked = enforceBroadcastHardLock(config)
        currentStreamConfig = locked
        Log.i(TAG, "Hub stream_config received -> applying ${locked.resolution}@${locked.fps}fps ${locked.codec} ${locked.bitrateMbps}Mbps (${locked.transport})")

        localSettings = localSettings.copy(
            resolution = locked.resolution,
            fps = locked.fps,
            codec = locked.codec,
            bitrateMbps = locked.bitrateMbps
        )
        settingsStore.save(localSettings)

        val needsEncoderRestart = prev.resolution != locked.resolution ||
            prev.fps != locked.fps ||
            prev.codec != locked.codec ||
            prev.keyframeIntervalSec != locked.keyframeIntervalSec

        val transportChanged = prev.transport != locked.transport

        runOnUiThread {
            if (!standbyActive) {
                reconfigureVideoAndCamera(locked, currentCameraControl, forceRestartEncoder = needsEncoderRestart)
                if (transportChanged) {
                    connectMediaStreamForCurrentTransport()
                }
            }
            wsClient.sendCommandAck(msgId, status = "ok")
        }
    }

    override fun onCameraControl(control: CameraControlPayload, msgId: String) {
        val prev = currentCameraControl
        val nextOrient = if (control.orientation == "portrait_9_16") "portrait_9_16" else "landscape_16_9"
        val lockedControl = control.copy(orientation = nextOrient)
        currentCameraControl = lockedControl

        val facingChanged = prev.facing != lockedControl.facing
        val orientChanged = prev.orientation != lockedControl.orientation

        runOnUiThread {
            if (orientChanged) {
                localSettings = localSettings.copy(orientationMode = nextOrient)
                settingsStore.save(localSettings)
                applyActivityOrientationLock(nextOrient)
                if (!standbyActive) {
                    reconfigureVideoAndCamera(currentStreamConfig, lockedControl, forceRestartEncoder = true)
                }
            } else {
                glPipeline.updateTransform(
                    orientation = nextOrient,
                    rotateDegrees = lockedControl.rotate,
                    flipH = lockedControl.flipH,
                    flipV = lockedControl.flipV
                )
                // Seamless camera/lens/EV/AE/focus control: NEVER tear down VideoEncoder or socket!
                cameraController.applyCameraControl(lockedControl)
            }

            if (facingChanged || prev.lens != lockedControl.lens) {
                updateCameraFacingButton()
                rebuildLensButtons()
            }
            if (kotlin.math.abs(prev.zoomRatio - lockedControl.zoomRatio) >= 0.05) {
                showZoomBadge(cameraController.getCurrentZoomRatio(), autoHide = true)
            }
            if (lockedControl.focus.mode == "manual") {
                binding.manualFocusPanel.visibility = View.VISIBLE
                binding.seekManualFocus.progress = (lockedControl.focus.distance * 100).toInt().coerceIn(0, 100)
                binding.tvManualFocusValue.text = String.format(Locale.US, "INF (%.2f)", lockedControl.focus.distance)
            } else {
                binding.manualFocusPanel.visibility = View.GONE
            }
            refreshExposureUiBounds()
            updateFocusControlButtons()
            wsClient.sendCommandAck(msgId, status = "ok")
        }
    }

    override fun onTapToFocus(cmd: TapToFocusPayload, msgId: String) {
        runOnUiThread {
            binding.framingOverlay.showFocusReticle(
                normalizedX = cmd.x.toFloat(),
                normalizedY = cmd.y.toFloat(),
                locked = cmd.lockAfterFocus
            )
            cameraController.triggerTapToFocus(cmd)
            wsClient.sendCommandAck(msgId, status = "ok")
        }
    }

    override fun onAudioConfig(config: AudioConfigPayload, msgId: String) {
        currentAudioConfig = config
        audioRouter.applyConfig(config)
        wsClient.sendCommandAck(msgId, status = "ok")
    }

    override fun onPowerControl(power: PowerControlPayload, msgId: String) {
        setStandbySleep(power.standbySleep)
        setStealthBlackScreen(power.stealthBlackScreen)
        wsClient.sendCommandAck(msgId, status = "ok")
    }

    override fun onTallyState(tally: TallyStatePayload) {
        runOnUiThread { applyTallyUi(tally) }
    }

    override fun onTransportSwitch(switchCmd: TransportSwitchPayload, msgId: String) {
        Log.i(TAG, "Received transport_switch -> ${switchCmd.targetTransport} (${switchCmd.ingestUrl})")
        val rawUrl = when {
            switchCmd.ingestUrl.startsWith("tcp://", ignoreCase = true) -> {
                videoEncoder.useRawDirectMode = true
                "rawtcp://" + switchCmd.ingestUrl.substring("tcp://".length)
            }
            switchCmd.ingestUrl.startsWith("srt://", ignoreCase = true) && currentIngestUrls.lanTcpUrl.startsWith("tcp://", ignoreCase = true) -> {
                videoEncoder.useRawDirectMode = true
                "rawtcp://" + currentIngestUrls.lanTcpUrl.substring("tcp://".length)
            }
            else -> {
                videoEncoder.useRawDirectMode = switchCmd.ingestUrl.startsWith("rawtcp://", ignoreCase = true)
                switchCmd.ingestUrl
            }
        }
        if (rawUrl.isNotBlank()) {
            streamClient.connectTo(
                primaryUrl = rawUrl,
                fallbackTcpUrl = null,
                forceReset = true
            )
        }
        if (switchCmd.targetTransport in listOf("usb", "wifi") && switchCmd.targetTransport != currentConnectionType) {
            wsClient.triggerReconnect(preferredTransport = switchCmd.targetTransport)
        }
        wsClient.sendCommandAck(msgId, status = "ok")
    }

    // --- UI Rendering Helpers & OTA Update UI ---

    private fun showZoomBadge(zoom: Float, autoHide: Boolean) {
        binding.tvZoomBadge.removeCallbacks(hideZoomBadgeRunnable)
        binding.tvZoomBadge.text = String.format(Locale.US, "%.1fx", zoom)
        binding.tvZoomBadge.visibility = View.VISIBLE
        if (autoHide) {
            binding.tvZoomBadge.postDelayed(hideZoomBadgeRunnable, 1200L)
        }
    }

    private fun checkForHubAppUpdate(manual: Boolean) {
        val baseUrl = wsClient.getActiveHttpBaseUrl()
        if (baseUrl.isNullOrBlank()) {
            if (manual) {
                Toast.makeText(this, "Connect to PC Hub first to check for updates.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        uiScope.launch {
            val res = appUpdateManager.checkForUpdate(baseUrl)
            res.onSuccess { info ->
                if (info.isNewerThanInstalled()) {
                    availableUpdateInfo = info
                    binding.btnUpdateBanner.text = "⬆ Update v${info.versionName}"
                    binding.btnUpdateBanner.visibility = View.VISIBLE
                    if (manual || info.versionCode > lastPromptedUpdateCode) {
                        lastPromptedUpdateCode = info.versionCode
                        showUpdateDialog(info)
                    }
                } else {
                    availableUpdateInfo = null
                    binding.btnUpdateBanner.visibility = View.GONE
                    if (manual) {
                        val msg = if (!info.apkAvailable) {
                            "Up to date (v${BuildConfig.VERSION_NAME}, build ${BuildConfig.VERSION_CODE}). No APK published on PC Hub."
                        } else {
                            "You are on the latest version (v${BuildConfig.VERSION_NAME}, build ${BuildConfig.VERSION_CODE})."
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }.onFailure { err ->
                if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        "Update check failed: ${err.message ?: "Hub unreachable"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showUpdateDialog(info: AppVersionInfo) {
        if (isFinishing || isDestroyed) return
        val sizeMb = info.apkSize / (1024.0 * 1024.0)
        val message = buildString {
            append("New OmniCam Android update available on your PC Hub:\n\n")
            append("Installed: v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})\n")
            append("Available: v${info.versionName} (build ${info.versionCode}) • ")
            append(String.format(Locale.US, "%.1f MB", sizeMb))
            if (info.changelog.isNotBlank()) {
                append("\n\nWhat's new:\n${info.changelog}")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("App Update Available")
            .setMessage(message)
            .setPositiveButton("Update Now") { _, _ ->
                startApkDownloadAndInstall(info)
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun startApkDownloadAndInstall(info: AppVersionInfo) {
        val baseUrl = wsClient.getActiveHttpBaseUrl() ?: return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val statusText = TextView(this).apply {
            text = "Downloading OmniCam v${info.versionName}..."
            textSize = 13f
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * resources.displayMetrics.density).toInt()
            }
        }
        container.addView(statusText)
        container.addView(progressBar)

        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Downloading Update")
            .setView(container)
            .setCancelable(false)
            .create()
        progressDialog.show()

        uiScope.launch {
            val res = appUpdateManager.downloadApk(baseUrl, info) { pct, dlBytes, totalBytes ->
                if (pct >= 0) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = pct
                    val dlMb = dlBytes / (1024.0 * 1024.0)
                    val totMb = totalBytes / (1024.0 * 1024.0)
                    statusText.text = String.format(Locale.US, "Downloading v%s... %d%% (%.1f / %.1f MB)", info.versionName, pct, dlMb, totMb)
                } else {
                    progressBar.isIndeterminate = true
                }
            }
            progressDialog.dismiss()
            res.onSuccess { apkFile ->
                appUpdateManager.launchInstaller(this@MainActivity, apkFile)
            }.onFailure { err ->
                Toast.makeText(
                    this@MainActivity,
                    "Download failed: ${err.message ?: "network error"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun applyTallyUi(tally: TallyStatePayload) {
        binding.tallyBorder.setTallyState(tally.state, tally.borderHex)
        binding.stealthOverlay.setTallyProgram(tally.state == "program")

        when (tally.state.lowercase()) {
            "program" -> {
                binding.tvTallyBadge.text = "● LIVE PGM"
                binding.tvTallyBadge.setBackgroundColor(Color.parseColor("#EF4444"))
            }
            "preview" -> {
                binding.tvTallyBadge.text = "PREVIEW"
                binding.tvTallyBadge.setBackgroundColor(Color.parseColor("#166534"))
            }
            else -> {
                binding.tvTallyBadge.text = "IDLE"
                binding.tvTallyBadge.setBackgroundColor(Color.parseColor("#334155"))
            }
        }
    }

    private fun updateFocusHud(status: CameraFocusStatus) {
        val afBadge = if (status.highSpeedAfLocked) {
            "AF: 120fps LOCKED"
        } else {
            "AF: ${status.focusMode.uppercase()} (${status.afState})"
        }
        val audioLabel = audioRouter.getActiveAudioSource().uppercase()
        binding.tvStatusBanner.text = "$afBadge  •  MIC: $audioLabel"
    }

    private fun renderTelemetryHud(tele: TelemetryPayload) {
        val resLabel = when (currentStreamConfig.resolution) {
            "3840x2160" -> "4K"
            "2560x1440" -> "1440p"
            "1280x720" -> "720p"
            else -> "1080p"
        }
        binding.tvStreamMetrics.text = String.format(
            Locale.US,
            "%s • %.0f fps • %.1f Mbps",
            resLabel,
            tele.actualFps,
            tele.actualBitrateMbps
        )
        val chg = if (tele.charging) "+" else ""
        binding.tvHealthMetrics.text = String.format(
            Locale.US,
            "BAT %d%%%s • %.1f°C",
            tele.batteryPct,
            chg,
            tele.thermalC
        )
        binding.tvHealthMetrics.setTextColor(
            if (tele.thermalC > 42.0) Color.parseColor("#EF4444") else Color.parseColor("#94A3B8")
        )
    }

    private fun enterImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
