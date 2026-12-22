package com.omnicam.hub.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.omnicam.hub.protocol.ErrorCodes
import com.omnicam.hub.streaming.MpegTsMuxer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Rolling hardware video encoder telemetry snapshot.
 */
data class EncoderMetrics(
    val actualFps: Double = 0.0,
    val actualBitrateMbps: Double = 0.0,
    val droppedFrames: Int = 0,
    val activeCodec: String = "h264",
    val width: Int = 1920,
    val height: Int = 1080
)

/**
 * Low-latency hardware MediaCodec video encoder (H.264 default, HEVC optional).
 *
 * - Configured with COLOR_FormatSurface, zero B-frames, KEY_LATENCY = 0, KEY_PRIORITY = 0,
 *   KEY_OPERATING_RATE = fps, and CBR (fallback VBR) for ultra-low-latency 1080p@120fps and 4K60 streaming.
 * - Supports live dynamic bitrate changes (5-50 Mbps) and on-demand IDR keyframes without restarting.
 * - Feeds encoded Annex-B access units directly into [MpegTsMuxer].
 */
class VideoEncoder(
    private val muxer: MpegTsMuxer,
    private val onWarning: (code: String, message: String) -> Unit = { _, _ -> },
    private val onRawAccessUnit: ((bytes: ByteArray, ptsUs: Long, isKeyFrame: Boolean, isConfig: Boolean, isHevc: Boolean) -> Unit)? = null
) {
    companion object {
        private const val TAG = "OmniCam.VideoEncoder"
        private const val MIME_H264 = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC

        // Default universal safe broadcast spec (720p @ 30fps, H.264 HW CBR 8 Mbps, 1s GOP).
        // Hard-lock is disabled so users can select 720p/1080p/1440p/4K, 30/60/120fps, and 5-50 Mbps freely
        // while keeping the OMNI-RAW 0-B-frame low-latency engine intact!
        const val HARD_LOCK_BROADCAST_SPEC = false
        const val LOCKED_WIDTH = 1280
        const val LOCKED_HEIGHT = 720
        const val LOCKED_FPS = 30
        const val LOCKED_BITRATE_BPS = 8_000_000
        const val LOCKED_GOP_SEC = 1
        const val LOCKED_CODEC = "h264"
    }

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null

    private val running = AtomicBoolean(false)
    private val droppedFrames = AtomicInteger(0)

    // Rolling 1-second metrics window
    private val windowFrames = AtomicInteger(0)
    private val windowBytes = AtomicLong(0L)
    private var windowStartNs = System.nanoTime()
    private var lastLogNs = System.nanoTime()

    // Offset mapping Camera2 direct-surface timestamps (CLOCK_BOOTTIME) onto CLOCK_MONOTONIC
    // so video PTS stays strictly locked to AudioRouter without losing hardware sensor cadence.
    @Volatile
    private var ptsClockOffsetUs: Long = Long.MIN_VALUE

    @Volatile
    private var lastFps: Double = 0.0

    @Volatile
    private var lastBitrateMbps: Double = 0.0

    @Volatile
    private var currentCodecName: String = "h264"

    @Volatile
    private var currentWidth: Int = 1280

    @Volatile
    private var currentHeight: Int = 720

    @Volatile
    private var currentFps: Int = 30

    @Volatile
    private var currentBitrateBps: Int = 8_000_000

    @Volatile
    private var currentGopSec: Int = 1

    @Volatile
    var useRawDirectMode: Boolean = true

    @Volatile
    private var cachedCsdBytes: ByteArray? = null

    fun getInputSurface(): Surface? = inputSurface
    fun isRunning(): Boolean = running.get()

    /**
     * Starts or restarts the hardware encoder for the requested dimensions, FPS, codec, bitrate, and GOP.
     * Returns the MediaCodec input [Surface] to attach to [GlVideoPipeline] (or Camera2 directly).
     */
    @Synchronized
    fun start(
        width: Int,
        height: Int,
        fps: Int,
        codecType: String,
        bitrateMbps: Double,
        keyframeIntervalSec: Int
    ): Surface? {
        stop()

        // Hard-lock broadcast spec: 1920x1080 @ 60fps, H.264 HW CBR 18 Mbps, 1s I-frame interval
        val alignedW = if (HARD_LOCK_BROADCAST_SPEC) LOCKED_WIDTH else (width / 2) * 2
        val alignedH = if (HARD_LOCK_BROADCAST_SPEC) LOCKED_HEIGHT else (height / 2) * 2
        val targetFps = if (HARD_LOCK_BROADCAST_SPEC) LOCKED_FPS else fps.coerceIn(24, 120)
        val clampedBitrateBps = if (HARD_LOCK_BROADCAST_SPEC) LOCKED_BITRATE_BPS else (bitrateMbps.coerceIn(5.0, 50.0) * 1_000_000.0).toInt()
        val gop = if (HARD_LOCK_BROADCAST_SPEC) LOCKED_GOP_SEC else keyframeIntervalSec.coerceIn(1, 5)

        var chosenCodecType = if (HARD_LOCK_BROADCAST_SPEC) LOCKED_CODEC
        else if (codecType.equals("hevc", ignoreCase = true)) "hevc" else "h264"
        var mime = if (chosenCodecType == "hevc") MIME_HEVC else MIME_H264

        var hwCodecName = selectHardwareEncoderName(mime)
        if (hwCodecName == null && chosenCodecType == "hevc") {
            onWarning(
                ErrorCodes.UNSUPPORTED_CODEC,
                "Hardware HEVC encoder unavailable on this device; falling back to H.264."
            )
            chosenCodecType = "h264"
            mime = MIME_H264
            hwCodecName = selectHardwareEncoderName(mime)
        }

        currentCodecName = chosenCodecType
        currentWidth = alignedW
        currentHeight = alignedH
        currentFps = targetFps
        currentBitrateBps = clampedBitrateBps
        currentGopSec = gop

        muxer.configure(
            codec = if (chosenCodecType == "hevc") MpegTsMuxer.VideoCodec.HEVC else MpegTsMuxer.VideoCodec.H264,
            includeAudio = true,
            resetStream = true
        )

        val thread = HandlerThread("OmniCam-VideoEnc", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        callbackThread = thread
        callbackHandler = Handler(thread.looper)

        val encoder = try {
            if (hwCodecName != null) {
                Log.i(TAG, "Creating hardware encoder $hwCodecName ($alignedW x $alignedH @ ${targetFps}fps, ${clampedBitrateBps / 1_000_000} Mbps)")
                MediaCodec.createByCodecName(hwCodecName)
            } else {
                MediaCodec.createEncoderByType(mime)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to instantiate encoder for $mime", e)
            return null
        }

        // Configure hardware H.264 encoder for TRUE 0-frame-lookahead low latency (Iriun-grade):
        // Try Baseline profile first (eliminates MediaTek/Qualcomm internal DPB reorder buffer!),
        // with KEY_LOW_LATENCY=1, KEY_LATENCY=1 (valid Android minimum), KEY_MAX_B_FRAMES=0,
        // KEY_PRIORITY=0 (realtime), CBR 18 Mbps, and 1s GOP.
        val configured = tryConfigure(encoder, mime, alignedW, alignedH, targetFps, clampedBitrateBps, gop, useCbr = true, useLowLatencyKey = true, latencyFrames = 1, useHalfSecGop = false, useBaselineProfile = true)
            || tryConfigure(encoder, mime, alignedW, alignedH, targetFps, clampedBitrateBps, gop, useCbr = true, useLowLatencyKey = true, latencyFrames = 1, useHalfSecGop = false, useBaselineProfile = false)
            || tryConfigure(encoder, mime, alignedW, alignedH, targetFps, clampedBitrateBps, gop, useCbr = true, useLowLatencyKey = false, latencyFrames = 1, useHalfSecGop = false, useBaselineProfile = true)
            || tryConfigure(encoder, mime, alignedW, alignedH, targetFps, clampedBitrateBps, gop, useCbr = true, useLowLatencyKey = false, latencyFrames = 1, useHalfSecGop = false, useBaselineProfile = false)
            || tryConfigure(encoder, mime, alignedW, alignedH, targetFps, clampedBitrateBps, gop, useCbr = false, useLowLatencyKey = true, latencyFrames = 1, useHalfSecGop = false, useBaselineProfile = false)
            || tryConfigure(encoder, mime, alignedW, alignedH, targetFps, clampedBitrateBps, gop, useCbr = false, useLowLatencyKey = false, latencyFrames = 1, useHalfSecGop = false, useBaselineProfile = false)

        if (!configured) {
            Log.e(TAG, "MediaCodec configure failed for $alignedW x $alignedH @ ${targetFps}fps")
            try {
                encoder.release()
            } catch (_: Exception) {
            }
            return null
        }

        val surface = encoder.createInputSurface()
        inputSurface = surface
        codec = encoder

        windowFrames.set(0)
        windowBytes.set(0L)
        windowStartNs = System.nanoTime()
        lastLogNs = windowStartNs
        ptsClockOffsetUs = Long.MIN_VALUE
        lastFps = 0.0
        lastBitrateMbps = 0.0

        encoder.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                    // Surface input mode: no input buffers used
                }

                override fun onOutputBufferAvailable(
                    mc: MediaCodec,
                    index: Int,
                    info: MediaCodec.BufferInfo
                ) {
                    if (!running.get()) return
                    try {
                        val outBuf = mc.getOutputBuffer(index)
                        if (outBuf != null && info.size > 0) {
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                val cfgBytes = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.get(cfgBytes, 0, info.size)
                                cachedCsdBytes = cfgBytes
                                muxer.setVideoCodecConfig(cfgBytes)
                                if (useRawDirectMode && onRawAccessUnit != null) {
                                    onRawAccessUnit.invoke(cfgBytes, System.nanoTime() / 1000L, false, true, currentCodecName == "hevc")
                                }
                            } else {
                                val rawPtsUs = info.presentationTimeUs
                                val nowMonotonicUs = System.nanoTime() / 1000L
                                val alignedPtsUs = if (rawPtsUs <= 0L) {
                                    nowMonotonicUs
                                } else {
                                    if (ptsClockOffsetUs == Long.MIN_VALUE ||
                                        kotlin.math.abs((rawPtsUs + ptsClockOffsetUs) - nowMonotonicUs) > 500_000L
                                    ) {
                                        ptsClockOffsetUs = nowMonotonicUs - rawPtsUs
                                    }
                                    rawPtsUs + ptsClockOffsetUs
                                }
                                if (useRawDirectMode && onRawAccessUnit != null) {
                                    val frameBytes = ByteArray(info.size)
                                    outBuf.position(info.offset)
                                    outBuf.get(frameBytes, 0, info.size)
                                    onRawAccessUnit.invoke(
                                        frameBytes,
                                        alignedPtsUs,
                                        isKeyFrame,
                                        false,
                                        currentCodecName == "hevc"
                                    )
                                } else {
                                    muxer.writeVideoBuffer(
                                        buffer = outBuf,
                                        offset = info.offset,
                                        size = info.size,
                                        ptsUs = alignedPtsUs,
                                        isKeyFrame = isKeyFrame
                                    )
                                }
                                recordFrameMetrics(info.size)
                            }
                        }
                    } catch (e: Exception) {
                        droppedFrames.incrementAndGet()
                        Log.w(TAG, "Error draining encoded video frame: ${e.message}")
                    } finally {
                        try {
                            mc.releaseOutputBuffer(index, false)
                        } catch (_: Exception) {
                        }
                    }
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    Log.e(TAG, "MediaCodec error: ${e.diagnosticInfo}", e)
                    droppedFrames.incrementAndGet()
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    Log.i(TAG, "Encoder output format changed: $format")
                    extractCsdToMuxer(format)
                }
            },
            callbackHandler
        )

        try {
            encoder.start()
            running.set(true)
            requestKeyFrame()
        } catch (e: Exception) {
            Log.e(TAG, "MediaCodec.start() failed", e)
            stop()
            return null
        }

        return surface
    }

    /**
     * Dynamically updates encoder bitrate (5-50 Mbps) without restarting the capture session.
     */
    fun updateBitrate(bitrateMbps: Double) {
        if (HARD_LOCK_BROADCAST_SPEC) return // Keep CBR hard-locked at 18 Mbps
        val bps = (bitrateMbps.coerceIn(5.0, 50.0) * 1_000_000.0).toInt()
        if (bps == currentBitrateBps) return
        currentBitrateBps = bps
        val mc = codec ?: return
        if (!running.get()) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps)
            }
            mc.setParameters(params)
            Log.i(TAG, "Updated live encoder bitrate -> ${bitrateMbps} Mbps")
        } catch (e: Exception) {
            Log.w(TAG, "Dynamic bitrate update failed: ${e.message}")
        }
    }

    /**
     * Requests an immediate IDR sync frame (used on connect, reconnect, and USB <-> Wi-Fi failover).
     */
    fun requestKeyFrame() {
        val mc = codec ?: return
        if (!running.get()) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            mc.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "requestKeyFrame failed: ${e.message}")
        }
    }

    fun getMetrics(): EncoderMetrics {
        val nowNs = System.nanoTime()
        val elapsedSec = (nowNs - windowStartNs) / 1_000_000_000.0
        if (elapsedSec >= 1.0) {
            val frames = windowFrames.getAndSet(0)
            val bytes = windowBytes.getAndSet(0L)
            windowStartNs = nowNs
            lastFps = frames / elapsedSec
            lastBitrateMbps = (bytes * 8.0) / (elapsedSec * 1_000_000.0)
            if ((nowNs - lastLogNs) >= 5_000_000_000L) {
                lastLogNs = nowNs
                Log.i(
                    TAG,
                    String.format(
                        java.util.Locale.US,
                        "Live encode stats: %.1f fps • %.1f Mbps (%dx%d %s target=%dfps)",
                        lastFps,
                        lastBitrateMbps,
                        currentWidth,
                        currentHeight,
                        currentCodecName,
                        currentFps
                    )
                )
            }
        }
        return EncoderMetrics(
            actualFps = if (running.get()) lastFps else 0.0,
            actualBitrateMbps = if (running.get()) lastBitrateMbps else 0.0,
            droppedFrames = droppedFrames.get(),
            activeCodec = currentCodecName,
            width = currentWidth,
            height = currentHeight
        )
    }

    @Synchronized
    fun stop() {
        running.set(false)
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null

        callbackThread?.quitSafely()
        callbackThread = null
        callbackHandler = null
        lastFps = 0.0
        lastBitrateMbps = 0.0
    }

    private fun tryConfigure(
        encoder: MediaCodec,
        mime: String,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        gopSec: Int,
        useCbr: Boolean,
        useLowLatencyKey: Boolean,
        latencyFrames: Int,
        useHalfSecGop: Boolean,
        useBaselineProfile: Boolean = false
    ): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                if (useHalfSecGop && gopSec <= 1) {
                    setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 0.5f)
                } else {
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gopSec)
                }
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    if (useCbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
                if (useBaselineProfile && mime == MIME_H264) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                }
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
                setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                setInteger(MediaFormat.KEY_LATENCY, latencyFrames)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                }
                if (useLowLatencyKey && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            Log.i(
                TAG,
                "Encoder configured OK: ${width}x${height}@${fps}fps (baseline=$useBaselineProfile, cbr=$useCbr, lowLat=$useLowLatencyKey, latency=$latencyFrames, gop=${if (useHalfSecGop && gopSec <= 1) "0.5s" else "${gopSec}s"})"
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Encoder configure (baseline=$useBaselineProfile, cbr=$useCbr, lowLat=$useLowLatencyKey, lat=$latencyFrames) failed: ${e.message}")
            try {
                encoder.reset()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun extractCsdToMuxer(format: MediaFormat) {
        try {
            val csd0 = format.getByteBuffer("csd-0")
            val csd1 = format.getByteBuffer("csd-1")
            if (csd0 != null) {
                val b0 = ByteArray(csd0.remaining())
                csd0.duplicate().get(b0)
                val finalCsd = if (csd1 != null) {
                    val b1 = ByteArray(csd1.remaining())
                    csd1.duplicate().get(b1)
                    ByteArray(b0.size + b1.size).also { combined ->
                        System.arraycopy(b0, 0, combined, 0, b0.size)
                        System.arraycopy(b1, 0, combined, b0.size, b1.size)
                    }
                } else {
                    b0
                }
                cachedCsdBytes = finalCsd
                muxer.setVideoCodecConfig(finalCsd)
                if (useRawDirectMode && onRawAccessUnit != null) {
                    onRawAccessUnit.invoke(finalCsd, System.nanoTime() / 1000L, false, true, currentCodecName == "hevc")
                }
            }
        } catch (_: Exception) {
        }
    }

    fun getCachedCodecConfig(): ByteArray? = cachedCsdBytes

    private fun recordFrameMetrics(sizeBytes: Int) {
        windowFrames.incrementAndGet()
        windowBytes.addAndGet(sizeBytes.toLong())
        val nowNs = System.nanoTime()
        val elapsedSec = (nowNs - windowStartNs) / 1_000_000_000.0
        if (elapsedSec >= 1.0) {
            val frames = windowFrames.getAndSet(0)
            val bytes = windowBytes.getAndSet(0L)
            windowStartNs = nowNs
            lastFps = frames / elapsedSec
            lastBitrateMbps = (bytes * 8.0) / (elapsedSec * 1_000_000.0)
            if ((nowNs - lastLogNs) >= 5_000_000_000L) {
                lastLogNs = nowNs
                Log.i(
                    TAG,
                    String.format(
                        java.util.Locale.US,
                        "Live encode stats: %.1f fps • %.1f Mbps (%dx%d %s target=%dfps)",
                        lastFps,
                        lastBitrateMbps,
                        currentWidth,
                        currentHeight,
                        currentCodecName,
                        currentFps
                    )
                )
            }
        }
    }

    private fun selectHardwareEncoderName(mime: String): String? {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val candidates = list.codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            val hw = candidates.firstOrNull { info ->
                val isSoftware = info.name.startsWith("OMX.google.", ignoreCase = true) ||
                    info.name.startsWith("c2.android.", ignoreCase = true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated && !isSoftware
                } else {
                    !isSoftware
                }
            }
            hw?.name ?: candidates.firstOrNull()?.name
        } catch (_: Exception) {
            null
        }
    }
}
