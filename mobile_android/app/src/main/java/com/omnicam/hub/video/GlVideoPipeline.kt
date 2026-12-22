package com.omnicam.hub.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Hardware-accelerated OpenGL ES 2.0 / EGL 1.4 frame router.
 *
 * Receives Camera2 frames on an external OES SurfaceTexture and renders to:
 *  1. Encoder EGLSurface (MediaCodec input surface) with real-time aspect-correct center crop,
 *     Auto / Landscape 16:9 / Portrait 9:16 orientation, rotation (0/90/180/270), and mirror/flip.
 *  2. Optional local Preview EGLSurface (SurfaceView) oriented accurately to the device's physical
 *     display rotation and live queried EGL buffer dimensions (no stretching or half-screen clipping),
 *     and detachable instantaneously during Stealth Black Screen Mode with 0 dropped stream frames.
 */
class GlVideoPipeline {

    companion object {
        private const val TAG = "OmniCam.GlPipeline"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private val FULL_QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )

        private val FULL_QUAD_TEXCOORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        /**
         * Inspects SurfaceTexture's 4x4 column-major transform matrix to detect whether the vendor
         * Camera2 HAL already baked a 90°/180°/270° clockwise rotation into [stMatrix].
         *
         * Per AOSP GLConsumer::computeTransformMatrix (FlipV * HAL_ROT):
         * - HAL_ROT_0   (FlipV only): m00=+1, m10= 0, m01= 0, m11=-1  ->   0° CW
         * - HAL_ROT_90  (90° CW):     m00= 0, m10=-1, m01=-1, m11= 0  ->  90° CW
         * - HAL_ROT_180 (180°):       m00=-1, m10= 0, m01= 0, m11=+1  -> 180° CW
         * - HAL_ROT_270 (270° CW):    m00= 0, m10=+1, m01=+1, m11= 0  -> 270° CW
         */
        fun extractStMatrixCwRotation(stMatrix: FloatArray): Int {
            if (stMatrix.size < 6) return 0
            val m00 = stMatrix[0]
            val m10 = stMatrix[1]
            val m01 = stMatrix[4]
            val m11 = stMatrix[5]
            return when {
                abs(m10) > 0.5f && abs(m01) > 0.5f -> if (m10 < 0f) 90 else 270
                m00 < -0.5f && abs(m11) > 0.5f -> 180
                else -> 0
            }
        }

        /**
         * Computes clockwise rotation (degrees) required to make the raw Camera2 sensor buffer upright
         * on the phone display for the current [displayRotationDegrees] (0, 90, 180, 270).
         */
        fun computePreviewRotation(
            sensorOrientation: Int,
            displayRotationDegrees: Int,
            isFrontCamera: Boolean
        ): Int {
            return if (isFrontCamera) {
                (sensorOrientation + displayRotationDegrees) % 360
            } else {
                (sensorOrientation - displayRotationDegrees + 360) % 360
            }
        }

        /**
         * Resolves effective display rotation using live surface dimensions as a guard against
         * transient Android display.rotation lag right after a Portrait <-> Landscape tilt.
         */
        fun resolveEffectivePreviewDisplayRotation(
            reportedDisplayRotation: Int,
            surfaceWidth: Int,
            surfaceHeight: Int
        ): Int {
            val norm = ((reportedDisplayRotation % 360) + 360) % 360
            if (surfaceWidth <= 0 || surfaceHeight <= 0) return norm
            val isSurfacePortrait = surfaceHeight > surfaceWidth
            val isReportedPortrait = (norm == 0 || norm == 180)
            return when {
                isSurfacePortrait && !isReportedPortrait -> 0
                !isSurfacePortrait && isReportedPortrait -> 90
                else -> norm
            }
        }

        /**
         * Computes clockwise rotation (degrees) for the encoded video stream based on the configured
         * [orientationMode] ("auto" | "portrait_9_16" | "landscape_16_9") and [displayRotationDegrees].
         */
        fun computeEncoderRotation(
            sensorOrientation: Int,
            displayRotationDegrees: Int,
            orientationMode: String,
            isFrontCamera: Boolean
        ): Int {
            return when (orientationMode) {
                "auto" -> computePreviewRotation(sensorOrientation, displayRotationDegrees, isFrontCamera)
                "portrait_9_16" -> {
                    val portraitDisplay = if (displayRotationDegrees == 180) 180 else 0
                    computePreviewRotation(sensorOrientation, portraitDisplay, isFrontCamera)
                }
                else -> {
                    // landscape_16_9: upright landscape (respect reverse-landscape 270° if phone is upside-down landscape)
                    val landscapeDisplay = if (displayRotationDegrees == 270) 270 else 90
                    computePreviewRotation(sensorOrientation, landscapeDisplay, isFrontCamera)
                }
            }
        }

        /**
         * Pure-Kotlin center-crop scale calculation for unit testing and shader MVP matrix setup.
         * Returns (scaleX, scaleY) in destination NDC space so pixels remain 1:1 (never stretched)
         * and 100% of the target surface is filled (never half-black).
         */
        fun computeCenterCropScale(
            captureWidth: Int,
            captureHeight: Int,
            rotationDegrees: Int,
            targetWidth: Int,
            targetHeight: Int
        ): Pair<Float, Float> {
            val rotated90 = abs(rotationDegrees % 180) == 90
            val srcW = if (rotated90) captureHeight.toFloat() else captureWidth.toFloat()
            val srcH = if (rotated90) captureWidth.toFloat() else captureHeight.toFloat()
            val srcAspect = srcW / srcH.coerceAtLeast(1f)
            val dstAspect = targetWidth.toFloat() / targetHeight.toFloat().coerceAtLeast(1f)

            return when {
                srcAspect > dstAspect -> (srcAspect / dstAspect) to 1f
                srcAspect < dstAspect -> 1f to (dstAspect / srcAspect)
                else -> 1f to 1f
            }
        }
    }

    data class TransformConfig(
        val orientation: String = "landscape_16_9", // "auto" | "landscape_16_9" | "portrait_9_16"
        val rotateDegrees: Int = 0,
        val flipH: Boolean = false,
        val flipV: Boolean = false,
        val isFrontCamera: Boolean = false,
        val sensorOrientation: Int = 90,
        val displayRotationDegrees: Int = 0
    )

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var pendingPreviewSurface: Surface? = null
    private var pendingEncoderSurface: Surface? = null

    private var programId = 0
    private var oesTextureId = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uMvpMatrixLoc = -1
    private var uTexMatrixLoc = -1

    private val vertexBuf: FloatBuffer = ByteBuffer
        .allocateDirect(FULL_QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(FULL_QUAD_VERTICES)
        .apply { position(0) }

    private val texCoordBuf: FloatBuffer = ByteBuffer
        .allocateDirect(FULL_QUAD_TEXCOORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(FULL_QUAD_TEXCOORDS)
        .apply { position(0) }

    private val stMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val surfaceDimQuery = IntArray(1)
    private var lastLoggedPreviewSig = ""

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraInputSurface: Surface? = null

    @Volatile
    private var captureWidth = 1920
    @Volatile
    private var captureHeight = 1080
    @Volatile
    private var encoderWidth = 1920
    @Volatile
    private var encoderHeight = 1080
    @Volatile
    private var previewWidth = 0
    @Volatile
    private var previewHeight = 0

    @Volatile
    private var previewEnabled = true
    @Volatile
    private var encoderEnabled = true
    @Volatile
    private var transform = TransformConfig()
    @Volatile
    private var released = false

    fun start() {
        if (glThread != null) return
        released = false
        val thread = HandlerThread("OmniCam-GL").apply { start() }
        glThread = thread
        glHandler = Handler(thread.looper)

        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                initEglAndShader()
                // Attach any preview/encoder surfaces queued before EGL finished initializing
                pendingPreviewSurface?.let { s ->
                    if (s.isValid) createPreviewEglSurfaceOnGlThread(s)
                }
                pendingEncoderSurface?.let { s ->
                    if (s.isValid) createEncoderEglSurfaceOnGlThread(s)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize EGL/GLES pipeline", e)
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun prepareCameraInputSurface(
        width: Int,
        height: Int,
        sensorOrientation: Int,
        isFront: Boolean
    ): Surface? {
        start()
        captureWidth = width
        captureHeight = height
        transform = transform.copy(
            sensorOrientation = sensorOrientation,
            isFrontCamera = isFront
        )

        var surface: Surface? = null
        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                val st = cameraSurfaceTexture
                if (st != null) {
                    st.setDefaultBufferSize(width, height)
                    surface = cameraInputSurface
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        return surface
    }

    fun attachEncoderSurface(surface: Surface?, width: Int, height: Int) {
        encoderWidth = width
        encoderHeight = height
        pendingEncoderSurface = surface
        glHandler?.post {
            createEncoderEglSurfaceOnGlThread(surface)
        }
    }

    fun detachEncoderSurface() {
        encoderEnabled = false
        pendingEncoderSurface = null
        glHandler?.post {
            makeCurrent(pbufferSurface)
            destroySurface(encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    /**
     * Synchronously destroys the encoder EGLSurface on the GL thread so the underlying
     * MediaCodec input Surface is completely disconnected from EGL before Camera2 binds it
     * directly for Constrained High-Speed 120fps capture.
     */
    fun detachEncoderSurfaceSync() {
        encoderEnabled = false
        pendingEncoderSurface = null
        val handler = glHandler ?: return
        if (Thread.currentThread() == glThread) {
            makeCurrent(pbufferSurface)
            destroySurface(encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try {
                makeCurrent(pbufferSurface)
                destroySurface(encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            } finally {
                latch.countDown()
            }
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    fun attachPreviewSurface(surface: Surface?, width: Int, height: Int) {
        previewWidth = width
        previewHeight = height
        pendingPreviewSurface = surface
        glHandler?.post {
            createPreviewEglSurfaceOnGlThread(surface)
        }
    }

    /**
     * Updates preview dimensions during Portrait <-> Landscape TextureView rotation without
     * destroying the active EGLSurface (eliminates black flashes on tilt).
     */
    fun updatePreviewSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            previewWidth = width
            previewHeight = height
        }
    }

    fun setPreviewEnabled(enabled: Boolean) {
        previewEnabled = enabled
    }

    fun detachPreviewSurface() {
        previewEnabled = false
        pendingPreviewSurface = null
        glHandler?.post {
            makeCurrent(pbufferSurface)
            destroySurface(previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun updateDisplayRotation(displayRotationDegrees: Int) {
        val norm = ((displayRotationDegrees % 360) + 360) % 360
        transform = transform.copy(displayRotationDegrees = norm)
    }

    fun updateTransform(
        orientation: String,
        rotateDegrees: Int,
        flipH: Boolean,
        flipV: Boolean
    ) {
        transform = transform.copy(
            orientation = orientation,
            rotateDegrees = rotateDegrees,
            flipH = flipH,
            flipV = flipV
        )
    }

    fun release() {
        if (released) return
        released = true
        val latch = CountDownLatch(1)
        glHandler?.post {
            try {
                cameraSurfaceTexture?.setOnFrameAvailableListener(null)
                cameraInputSurface?.release()
                cameraInputSurface = null
                cameraSurfaceTexture?.release()
                cameraSurfaceTexture = null

                makeCurrent(pbufferSurface)
                destroySurface(encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
                destroySurface(previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                }
                destroySurface(pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE

                if (programId != 0) {
                    GLES20.glDeleteProgram(programId)
                    programId = 0
                }
                if (oesTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                    oesTextureId = 0
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                    }
                    EGL14.eglTerminate(eglDisplay)
                }
                eglDisplay = EGL14.EGL_NO_DISPLAY
                eglContext = EGL14.EGL_NO_CONTEXT
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    private fun createEncoderEglSurfaceOnGlThread(surface: Surface?) {
        // CRITICAL: unbind from current surface before destroying so EGL immediately releases ANativeWindow
        makeCurrent(pbufferSurface)
        destroySurface(encoderEglSurface)
        encoderEglSurface = EGL14.EGL_NO_SURFACE
        if (surface != null && surface.isValid && eglConfig != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                encoderEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay,
                    eglConfig,
                    surface,
                    intArrayOf(EGL14.EGL_NONE),
                    0
                )
                encoderEnabled = encoderEglSurface != EGL14.EGL_NO_SURFACE
            } catch (e: Exception) {
                Log.e(TAG, "Failed to attach encoder EGLSurface", e)
            }
        }
    }

    private fun createPreviewEglSurfaceOnGlThread(surface: Surface?) {
        // CRITICAL: unbind from preview surface before destroying, otherwise rotating Portrait <-> Landscape
        // fails with EGL_NATIVE_WINDOW_IN_USE or retains the stale portrait 1080px buffer width!
        makeCurrent(pbufferSurface)
        destroySurface(previewEglSurface)
        previewEglSurface = EGL14.EGL_NO_SURFACE
        if (surface != null && surface.isValid && eglConfig != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                previewEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay,
                    eglConfig,
                    surface,
                    intArrayOf(EGL14.EGL_NONE),
                    0
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to attach preview EGLSurface", e)
            }
        }
    }

    private fun initEglAndShader() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize failed")
        }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw RuntimeException("Unable to find RGB888+recordable EGLConfig")
        }
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw RuntimeException("eglCreateContext failed")
        }

        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        makeCurrent(pbufferSurface)

        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(programId, "uMvpMatrix")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTextureId)
        st.setDefaultBufferSize(captureWidth, captureHeight)
        st.setOnFrameAvailableListener({ onCameraFrameAvailable() }, glHandler)
        cameraSurfaceTexture = st
        cameraInputSurface = Surface(st)
    }

    private fun onCameraFrameAvailable() {
        if (released) return
        val st = cameraSurfaceTexture ?: return

        makeCurrent(pbufferSurface)
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
        } catch (e: Exception) {
            Log.w(TAG, "updateTexImage failed: ${e.message}")
            return
        }

        // Use CLOCK_MONOTONIC (System.nanoTime) to match AudioRouter's audio PTS clock domain identically
        // across MediaTek/Qualcomm/Exynos/Tensor devices (avoids CLOCK_BOOTTIME vs CLOCK_MONOTONIC PTS jumps!).
        val timestampNs = System.nanoTime()
        val cfg = transform
        val stBakedCw = extractStMatrixCwRotation(stMatrix)

        // 1. Render to Hardware Video Encoder Surface (priority path)
        if (encoderEnabled && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            if (makeCurrent(encoderEglSurface)) {
                val encW = querySurfaceDim(encoderEglSurface, EGL14.EGL_WIDTH, encoderWidth)
                val encH = querySurfaceDim(encoderEglSurface, EGL14.EGL_HEIGHT, encoderHeight)
                val desiredEncCw = (
                    computeEncoderRotation(
                        sensorOrientation = cfg.sensorOrientation,
                        displayRotationDegrees = cfg.displayRotationDegrees,
                        orientationMode = cfg.orientation,
                        isFrontCamera = cfg.isFrontCamera
                    ) + cfg.rotateDegrees
                ) % 360
                val extraEncCw = (desiredEncCw - stBakedCw + 360) % 360
                drawFrame(
                    targetWidth = encW,
                    targetHeight = encH,
                    totalRotationDegrees = desiredEncCw,
                    extraRotationDegrees = extraEncCw,
                    flipH = cfg.flipH xor cfg.isFrontCamera,
                    flipV = cfg.flipV
                )
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs)
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            }
        }

        // 2. Render to Local Display Preview Surface (skipped completely during Stealth Black Screen!)
        if (previewEnabled && previewEglSurface != EGL14.EGL_NO_SURFACE) {
            // Self-heal if GPU driver retained stale pre-rotation buffer dimensions on TextureView resize
            val currentPvW = querySurfaceDim(previewEglSurface, EGL14.EGL_WIDTH, previewWidth)
            val currentPvH = querySurfaceDim(previewEglSurface, EGL14.EGL_HEIGHT, previewHeight)
            val pendingPv = pendingPreviewSurface
            if (previewWidth > 0 && previewHeight > 0 &&
                (abs(currentPvW - previewWidth) > 4 || abs(currentPvH - previewHeight) > 4) &&
                pendingPv != null && pendingPv.isValid
            ) {
                createPreviewEglSurfaceOnGlThread(pendingPv)
            }

            if (previewEglSurface != EGL14.EGL_NO_SURFACE && makeCurrent(previewEglSurface)) {
                val pvW = querySurfaceDim(previewEglSurface, EGL14.EGL_WIDTH, previewWidth)
                val pvH = querySurfaceDim(previewEglSurface, EGL14.EGL_HEIGHT, previewHeight)
                if (pvW > 0 && pvH > 0) {
                    val effectiveDisplayRot = resolveEffectivePreviewDisplayRotation(
                        reportedDisplayRotation = cfg.displayRotationDegrees,
                        surfaceWidth = pvW,
                        surfaceHeight = pvH
                    )
                    val desiredPreviewCw = computePreviewRotation(
                        sensorOrientation = cfg.sensorOrientation,
                        displayRotationDegrees = effectiveDisplayRot,
                        isFrontCamera = cfg.isFrontCamera
                    )
                    val extraPreviewCw = (desiredPreviewCw - stBakedCw + 360) % 360
                    val sig = "${pvW}x${pvH}:s=${cfg.sensorOrientation}:d=$effectiveDisplayRot:st=$stBakedCw:ex=$extraPreviewCw"
                    if (sig != lastLoggedPreviewSig) {
                        lastLoggedPreviewSig = sig
                        Log.i(TAG, "Preview orientation active: $sig")
                    }
                    drawFrame(
                        targetWidth = pvW,
                        targetHeight = pvH,
                        totalRotationDegrees = desiredPreviewCw,
                        extraRotationDegrees = extraPreviewCw,
                        flipH = cfg.flipH xor cfg.isFrontCamera,
                        flipV = cfg.flipV
                    )
                    EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
                }
            }
        }

        // Leave pbuffer current so future surface destroy/recreate calls never hit an in-use window surface
        makeCurrent(pbufferSurface)
    }

    private fun drawFrame(
        targetWidth: Int,
        targetHeight: Int,
        totalRotationDegrees: Int,
        extraRotationDegrees: Int,
        flipH: Boolean,
        flipV: Boolean
    ) {
        GLES20.glViewport(0, 0, targetWidth, targetHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val (rawScaleX, rawScaleY) = computeCenterCropScale(
            captureWidth = captureWidth,
            captureHeight = captureHeight,
            rotationDegrees = totalRotationDegrees,
            targetWidth = targetWidth,
            targetHeight = targetHeight
        )
        val scaleX = if (flipH) -rawScaleX else rawScaleX
        val scaleY = if (flipV) -rawScaleY else rawScaleY

        Matrix.setIdentityM(mvpMatrix, 0)
        // Applied to vertex v: v' = Scale(scaleX, scaleY) * Rotate(-extraRotationDegrees) * v
        Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f)
        if (extraRotationDegrees != 0) {
            Matrix.rotateM(mvpMatrix, 0, -extraRotationDegrees.toFloat(), 0f, 0f, 1f)
        }

        GLES20.glUseProgram(programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun querySurfaceDim(surface: EGLSurface, attrib: Int, fallback: Int): Int {
        return if (EGL14.eglQuerySurface(eglDisplay, surface, attrib, surfaceDimQuery, 0) && surfaceDimQuery[0] > 0) {
            surfaceDimQuery[0]
        } else {
            fallback
        }
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) {
            return false
        }
        return EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
    }

    private fun destroySurface(surface: EGLSurface) {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && surface != EGL14.EGL_NO_SURFACE) {
            try {
                EGL14.eglDestroySurface(eglDisplay, surface)
            } catch (_: Exception) {
            }
        }
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vShader)
        GLES20.glAttachShader(program, fShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw RuntimeException("GL program link failed: $log")
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("GL shader compile failed: $log")
        }
        return shader
    }
}
