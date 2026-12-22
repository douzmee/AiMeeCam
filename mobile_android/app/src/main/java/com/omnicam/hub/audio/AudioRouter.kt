package com.omnicam.hub.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.omnicam.hub.protocol.AudioConfigPayload
import com.omnicam.hub.protocol.AudioFallbackEventPayload
import com.omnicam.hub.protocol.AudioFallbackReasons
import com.omnicam.hub.streaming.MpegTsMuxer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Isolated Audio Capture, Bluetooth Microphone Routing (HFP/SCO & BLE Audio),
 * and AAC-LC MediaCodec Encoder for OmniCam Android.
 *
 * CRITICAL INVARIANT:
 * Failures to connect, route, or sustain a Bluetooth microphone (e.g., DJI Mic 2 disconnect,
 * SCO route rejected, missing BLUETOOTH_CONNECT permission) are caught cleanly inside this
 * module, emit [AudioFallbackEventPayload], and switch to `fallback_policy` ("builtin_mic" or
 * "disabled") WITHOUT EVER interrupting Camera2 or VideoEncoder.
 */
class AudioRouter(
    private val context: Context,
    private val muxer: MpegTsMuxer,
    private val onFallbackEvent: (AudioFallbackEventPayload) -> Unit
) {
    companion object {
        private const val TAG = "OmniCam.AudioRouter"
        private const val SCO_CONNECT_TIMEOUT_MS = 3500L
        private const val MIME_AAC = MediaFormat.MIMETYPE_AUDIO_AAC
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    private var config: AudioConfigPayload = AudioConfigPayload()

    @Volatile
    private var activeSource: String = "disabled" // "builtin_mic" | "bluetooth_mic" | "disabled"

    @Volatile
    private var currentLevelDb: Double = -60.0

    @Volatile
    private var activeBtDeviceName: String? = null

    @Volatile
    private var isStandby: Boolean = false

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var aacCodec: MediaCodec? = null
    private var deviceCallbackRegistered = false
    private val lock = Any()

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (activeSource != "bluetooth_mic" || isStandby) return
            val btRemoved = removedDevices.any { isBluetoothMicType(it.type) }
            if (btRemoved) {
                Log.w(TAG, "Active Bluetooth microphone disconnected mid-stream! Triggering graceful fallback.")
                val devName = activeBtDeviceName ?: "Bluetooth Mic"
                handleBluetoothFailureLockedAsync(
                    reasonCode = AudioFallbackReasons.BT_DEVICE_NOT_CONNECTED,
                    message = "Bluetooth microphone ($devName) disconnected mid-stream; fell back to ${config.fallbackPolicy} without interrupting video."
                )
            }
        }
    }

    fun getActiveAudioSource(): String = activeSource
    fun isMuted(): Boolean = config.muted
    fun getAudioLevelDb(): Double = if (activeSource == "disabled" || config.muted || isStandby) -60.0 else currentLevelDb

    fun hasBluetoothHfpSupport(): Boolean = audioManager.isBluetoothScoAvailableOffCall

    fun hasBluetoothBleAudioSupport(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    }

    fun getConnectedBluetoothMicName(): String? {
        if (!hasBluetoothPermission()) return null
        return findBluetoothInputDevice()?.productName?.toString()
    }

    /**
     * Applies remote/local [AudioConfigPayload]. Runs safely on a background thread so BT SCO
     * negotiation never blocks WebSocket control or Camera2 video frames.
     */
    fun applyConfig(newConfig: AudioConfigPayload) {
        config = newConfig
        if (isStandby) {
            muxer.setAudioEnabled(newConfig.input != "disabled")
            return
        }
        Thread({
            synchronized(lock) {
                reconfigureLocked(newConfig)
            }
        }, "OmniCam-AudioCfg").start()
    }

    fun setStandby(standby: Boolean) {
        if (isStandby == standby) return
        isStandby = standby
        Thread({
            synchronized(lock) {
                if (standby) {
                    stopPipelineLocked()
                    currentLevelDb = -60.0
                } else {
                    reconfigureLocked(config)
                }
            }
        }, "OmniCam-AudioStandby").start()
    }

    fun release() {
        isStandby = true
        synchronized(lock) {
            stopPipelineLocked()
            unregisterDeviceCallbackLocked()
        }
    }

    private fun reconfigureLocked(cfg: AudioConfigPayload) {
        registerDeviceCallbackLocked()

        // Fast-path: mute toggle only without restarting capture/Bluetooth routing
        if (running.get() && activeSource == cfg.input && cfg.input != "disabled") {
            if (cfg.muted) currentLevelDb = -60.0
            return
        }

        stopPipelineLocked()

        if (cfg.input == "disabled") {
            activeSource = "disabled"
            currentLevelDb = -60.0
            muxer.setAudioEnabled(false)
            Log.i(TAG, "Audio disabled (Video-only mode).")
            return
        }

        // Check RECORD_AUDIO permission before opening AudioRecord
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission missing; disabling audio safely without dropping video.")
            activeSource = "disabled"
            muxer.setAudioEnabled(false)
            if (cfg.input == "bluetooth_mic") {
                onFallbackEvent(
                    AudioFallbackEventPayload(
                        requestedInput = "bluetooth_mic",
                        activeInput = "disabled",
                        reasonCode = AudioFallbackReasons.BT_PERMISSION_DENIED,
                        message = "Microphone permission not granted; switched to Video-Only without dropping video."
                    )
                )
            }
            return
        }

        if (cfg.input == "bluetooth_mic") {
            val btResult = tryRouteBluetoothMicLocked()
            if (btResult.success) {
                val started = startCaptureAndEncodeLocked(
                    cfg = cfg,
                    audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    preferredDevice = btResult.device
                )
                if (started) {
                    activeSource = "bluetooth_mic"
                    activeBtDeviceName = btResult.deviceName
                    muxer.setAudioEnabled(true)
                    Log.i(TAG, "Bluetooth mic active: ${btResult.deviceName}")
                    return
                } else {
                    clearBluetoothRoutingLocked()
                    executeFallbackLocked(
                        cfg = cfg,
                        reasonCode = AudioFallbackReasons.AUDIO_HARDWARE_BUSY,
                        message = "Bluetooth microphone (${btResult.deviceName ?: "BT Mic"}) capture failed; fell back to ${cfg.fallbackPolicy} without interrupting video."
                    )
                    return
                }
            } else {
                clearBluetoothRoutingLocked()
                executeFallbackLocked(
                    cfg = cfg,
                    reasonCode = btResult.reasonCode,
                    message = btResult.message
                )
                return
            }
        }

        // Built-in Microphone path
        clearBluetoothRoutingLocked()
        val started = startCaptureAndEncodeLocked(
            cfg = cfg,
            audioSource = MediaRecorder.AudioSource.CAMCORDER,
            preferredDevice = null
        )
        if (started) {
            activeSource = "builtin_mic"
            muxer.setAudioEnabled(true)
            Log.i(TAG, "Built-in microphone active (${cfg.sampleRate}Hz, ${cfg.channels}ch).")
        } else {
            activeSource = "disabled"
            muxer.setAudioEnabled(false)
            Log.w(TAG, "Built-in microphone unavailable; continuing in video-only mode.")
        }
    }

    private fun handleBluetoothFailureLockedAsync(reasonCode: String, message: String) {
        Thread({
            synchronized(lock) {
                if (isStandby) return@synchronized
                stopPipelineLocked()
                executeFallbackLocked(config, reasonCode, message)
            }
        }, "OmniCam-BtFallback").start()
    }

    private fun executeFallbackLocked(
        cfg: AudioConfigPayload,
        reasonCode: String,
        message: String
    ) {
        val targetFallback = if (cfg.fallbackPolicy == "disabled") "disabled" else "builtin_mic"
        var finalSource = "disabled"

        if (targetFallback == "builtin_mic") {
            val ok = startCaptureAndEncodeLocked(
                cfg = cfg,
                audioSource = MediaRecorder.AudioSource.CAMCORDER,
                preferredDevice = null
            )
            if (ok) {
                finalSource = "builtin_mic"
                muxer.setAudioEnabled(true)
            } else {
                finalSource = "disabled"
                muxer.setAudioEnabled(false)
            }
        } else {
            muxer.setAudioEnabled(false)
        }

        activeSource = finalSource
        activeBtDeviceName = null
        Log.w(TAG, "BT fallback executed: requested=bluetooth_mic -> active=$finalSource ($reasonCode)")
        onFallbackEvent(
            AudioFallbackEventPayload(
                requestedInput = "bluetooth_mic",
                activeInput = finalSource,
                reasonCode = reasonCode,
                message = message
            )
        )
    }

    private data class BtRouteResult(
        val success: Boolean,
        val device: AudioDeviceInfo? = null,
        val deviceName: String? = null,
        val reasonCode: String = AudioFallbackReasons.BT_SCO_ROUTE_FAILED,
        val message: String = ""
    )

    private fun tryRouteBluetoothMicLocked(): BtRouteResult {
        if (!hasBluetoothPermission()) {
            return BtRouteResult(
                success = false,
                reasonCode = AudioFallbackReasons.BT_PERMISSION_DENIED,
                message = "BLUETOOTH_CONNECT permission denied; fell back to ${config.fallbackPolicy} without interrupting video."
            )
        }

        // Android 12+ (API 31+): Modern setCommunicationDevice supporting BLE Audio (DJI Mic 2) & SCO/HFP
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices = try {
                audioManager.availableCommunicationDevices
            } catch (e: Exception) {
                Log.w(TAG, "availableCommunicationDevices failed: ${e.message}")
                emptyList()
            }
            val bleDevice = commDevices.firstOrNull { isBleAudioType(it.type) }
            val scoDevice = commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            val chosen = bleDevice ?: scoDevice

            if (chosen == null) {
                return BtRouteResult(
                    success = false,
                    reasonCode = AudioFallbackReasons.BT_DEVICE_NOT_CONNECTED,
                    message = "No Bluetooth HFP/BLE microphone connected; fell back to ${config.fallbackPolicy} without interrupting video."
                )
            }

            val devName = chosen.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth Mic"
            return try {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                val routed = audioManager.setCommunicationDevice(chosen)
                if (routed) {
                    val inputDev = findBluetoothInputDevice() ?: chosen
                    BtRouteResult(success = true, device = inputDev, deviceName = devName)
                } else {
                    BtRouteResult(
                        success = false,
                        reasonCode = AudioFallbackReasons.BT_SCO_ROUTE_FAILED,
                        message = "Bluetooth microphone ($devName) routing rejected by Android AudioManager; fell back to ${config.fallbackPolicy}."
                    )
                }
            } catch (e: Exception) {
                BtRouteResult(
                    success = false,
                    reasonCode = AudioFallbackReasons.BT_SCO_ROUTE_FAILED,
                    message = "Bluetooth microphone ($devName) routing error (${e.message}); fell back to ${config.fallbackPolicy}."
                )
            }
        }

        // Android 8 - 11 (API 26-30): Classic Bluetooth SCO routing with timeout
        val btInput = findBluetoothInputDevice()
            ?: return BtRouteResult(
                success = false,
                reasonCode = AudioFallbackReasons.BT_DEVICE_NOT_CONNECTED,
                message = "No Bluetooth SCO microphone connected; fell back to ${config.fallbackPolicy} without interrupting video."
            )

        val devName = btInput.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth SCO Mic"
        if (!audioManager.isBluetoothScoAvailableOffCall) {
            return BtRouteResult(
                success = false,
                reasonCode = AudioFallbackReasons.BT_SCO_ROUTE_FAILED,
                message = "Device does not support off-call Bluetooth SCO recording; fell back to ${config.fallbackPolicy}."
            )
        }

        val scoLatch = CountDownLatch(1)
        var scoConnected = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ?: -1
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    scoConnected = true
                    scoLatch.countDown()
                } else if (state == AudioManager.SCO_AUDIO_STATE_ERROR) {
                    scoLatch.countDown()
                }
            }
        }

        return try {
            @Suppress("DEPRECATION")
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            context.registerReceiver(receiver, filter)
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.startBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = true

            scoLatch.await(SCO_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }

            if (scoConnected) {
                BtRouteResult(success = true, device = btInput, deviceName = devName)
            } else {
                BtRouteResult(
                    success = false,
                    reasonCode = AudioFallbackReasons.BT_SCO_ROUTE_FAILED,
                    message = "Bluetooth microphone ($devName) SCO handshake timed out; fell back to ${config.fallbackPolicy} without interrupting video."
                )
            }
        } catch (e: Exception) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            BtRouteResult(
                success = false,
                reasonCode = AudioFallbackReasons.BT_SCO_ROUTE_FAILED,
                message = "Bluetooth microphone ($devName) SCO error: ${e.message}; fell back to ${config.fallbackPolicy}."
            )
        }
    }

    private fun clearBluetoothRoutingLocked() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {
            Log.w(TAG, "Error clearing Bluetooth routing: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureAndEncodeLocked(
        cfg: AudioConfigPayload,
        audioSource: Int,
        preferredDevice: AudioDeviceInfo?
    ): Boolean {
        val sampleRate = cfg.sampleRate.coerceIn(16000, 48000)
        val channels = cfg.channels.coerceIn(1, 2)
        val channelConfig = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return false

        val pcmFrameBytes = 1024 * channels * 2 // 1024 samples per AAC-LC frame
        val bufferSize = maxOf(minBuf * 2, pcmFrameBytes * 4)

        val record = try {
            AudioRecord(audioSource, sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT, bufferSize)
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord creation failed: ${e.message}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        if (preferredDevice != null) {
            record.preferredDevice = preferredDevice
        }

        val codec = try {
            MediaCodec.createEncoderByType(MIME_AAC).apply {
                val fmt = MediaFormat.createAudioFormat(MIME_AAC, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, (cfg.bitrateKbps.coerceIn(64, 256)) * 1000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, pcmFrameBytes * 2)
                }
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "AAC MediaCodec setup failed: ${e.message}")
            record.release()
            return false
        }

        try {
            record.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord.startRecording failed: ${e.message}")
            try {
                codec.stop()
                codec.release()
            } catch (_: Exception) {
            }
            record.release()
            return false
        }

        audioRecord = record
        aacCodec = codec
        running.set(true)

        val worker = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            runCaptureEncodeLoop(record, codec, sampleRate, channels, pcmFrameBytes)
        }, "OmniCam-AudioCap")
        captureThread = worker
        worker.start()
        return true
    }

    private fun runCaptureEncodeLoop(
        record: AudioRecord,
        codec: MediaCodec,
        sampleRate: Int,
        channels: Int,
        pcmFrameBytes: Int
    ) {
        val pcmBuffer = ByteArray(pcmFrameBytes)
        val outInfo = MediaCodec.BufferInfo()

        while (running.get()) {
            val bytesRead = try {
                record.read(pcmBuffer, 0, pcmBuffer.size)
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord read interrupted: ${e.message}")
                break
            }

            if (bytesRead <= 0) {
                if (bytesRead < 0) break
                continue
            }

            if (config.muted) {
                pcmBuffer.fill(0, 0, bytesRead)
                currentLevelDb = -60.0
            } else {
                currentLevelDb = computeRmsDbfs(pcmBuffer, bytesRead)
            }

            val ptsUs = System.nanoTime() / 1000L

            try {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(pcmBuffer, 0, minOf(bytesRead, inBuf.remaining()))
                        codec.queueInputBuffer(inIdx, 0, bytesRead, ptsUs, 0)
                    }
                }

                var outIdx = codec.dequeueOutputBuffer(outInfo, 0)
                while (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    val isConfig = (outInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && outInfo.size > 0 && !isConfig) {
                        val aacBytes = ByteArray(outInfo.size)
                        outBuf.position(outInfo.offset)
                        outBuf.get(aacBytes, 0, outInfo.size)
                        muxer.writeAudioFrame(
                            rawAacData = aacBytes,
                            presentationTimeUs = outInfo.presentationTimeUs,
                            sampleRate = sampleRate,
                            channels = channels
                        )
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    outIdx = codec.dequeueOutputBuffer(outInfo, 0)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    Log.w(TAG, "AAC encode error: ${e.message}")
                }
                break
            }
        }
    }

    private fun computeRmsDbfs(pcm16Le: ByteArray, length: Int): Double {
        val sampleCount = length / 2
        if (sampleCount <= 0) return -60.0
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount)
        if (rms <= 1e-4) return -60.0
        return (20.0 * log10(rms)).coerceIn(-60.0, 0.0)
    }

    private fun stopPipelineLocked() {
        running.set(false)
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            captureThread?.join(600)
        } catch (_: Exception) {
        }
        captureThread = null

        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            aacCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            aacCodec?.release()
        } catch (_: Exception) {
        }
        aacCodec = null

        clearBluetoothRoutingLocked()
    }

    private fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun findBluetoothInputDevice(): AudioDeviceInfo? {
        val inputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Exception) {
            return null
        }
        return inputs.firstOrNull { isBleAudioType(it.type) }
            ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    private fun isBluetoothMicType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || isBleAudioType(type)
    }

    private fun isBleAudioType(type: Int): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    private fun registerDeviceCallbackLocked() {
        if (!deviceCallbackRegistered) {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
            deviceCallbackRegistered = true
        }
    }

    private fun unregisterDeviceCallbackLocked() {
        if (deviceCallbackRegistered) {
            try {
                audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
            } catch (_: Exception) {
            }
            deviceCallbackRegistered = false
        }
    }
}
