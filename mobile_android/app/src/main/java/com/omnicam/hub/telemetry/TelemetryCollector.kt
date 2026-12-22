package com.omnicam.hub.telemetry

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import com.omnicam.hub.audio.AudioRouter
import com.omnicam.hub.camera.Camera2Controller
import com.omnicam.hub.network.WebSocketControlClient
import com.omnicam.hub.protocol.TelemetryPayload
import com.omnicam.hub.video.VideoEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Collects real-time device & pipeline telemetry at 1 Hz and dispatches it over WebSocket:
 * - Battery %, Charging status, Battery/Device Temperature (°C)
 * - Connection Type ("usb" / "wifi"), Wi-Fi RSSI (dBm), WS RTT latency
 * - Active Audio Source, Mute state, RMS VU dB
 * - Actual FPS, Actual Bitrate (Mbps), Dropped frames
 * - Stealth Black Screen & Standby flags
 * - Focus Mode status, AF State, High-Speed 120fps AF Lock flag, and normalized Focus Distance
 */
class TelemetryCollector(
    context: Context,
    private val wsClient: WebSocketControlClient,
    private val cameraController: Camera2Controller,
    private val videoEncoder: VideoEncoder,
    private val audioRouter: AudioRouter,
    private val isStealthActive: () -> Boolean,
    private val isStandbyActive: () -> Boolean,
    private val onLocalTelemetryUpdate: (TelemetryPayload) -> Unit = {}
) {
    companion object {
        private const val TAG = "OmniCam.Telemetry"
        private const val INTERVAL_MS = 1000L
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                try {
                    val snapshot = collectSnapshot()
                    onLocalTelemetryUpdate(snapshot)
                    if (wsClient.isConnected()) {
                        wsClient.sendTelemetry(snapshot)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Telemetry sample error: ${e.message}")
                }
                delay(INTERVAL_MS)
            }
        }
    }

    fun sendImmediateUpdate() {
        scope.launch {
            try {
                val snapshot = collectSnapshot()
                onLocalTelemetryUpdate(snapshot)
                if (wsClient.isConnected()) {
                    wsClient.sendTelemetry(snapshot)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        scope.cancel()
    }

    fun collectSnapshot(): TelemetryPayload {
        val batteryIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) ((level * 100f) / scale).roundToInt().coerceIn(0, 100) else 0

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        // BatteryManager.EXTRA_TEMPERATURE is reported in tenths of a degree Celsius
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 320) ?: 320
        val thermalC = (tempTenths / 10.0)

        val encMetrics = videoEncoder.getMetrics()
        val focus = cameraController.getCurrentFocusStatus()
        val connType = if (wsClient.getConnectionType() == "usb") "usb" else "wifi"
        val standby = isStandbyActive()

        return TelemetryPayload(
            batteryPct = batteryPct,
            charging = charging,
            thermalC = (thermalC * 10.0).roundToInt() / 10.0,
            connectionType = connType,
            activeAudioSource = audioRouter.getActiveAudioSource(),
            audioMuted = audioRouter.isMuted(),
            audioLevelDb = (audioRouter.getAudioLevelDb() * 10.0).roundToInt() / 10.0,
            actualFps = if (standby) 0.0 else (encMetrics.actualFps * 10.0).roundToInt() / 10.0,
            actualBitrateMbps = if (standby) 0.0 else (encMetrics.actualBitrateMbps * 10.0).roundToInt() / 10.0,
            latencyMs = wsClient.getLatencyMs(),
            droppedFrames = encMetrics.droppedFrames,
            stealthActive = isStealthActive(),
            standbyActive = standby,
            wifiRssiDbm = if (connType == "wifi") readWifiRssiDbm() else null,
            focusMode = focus.focusMode,
            afState = focus.afState,
            highSpeedAfLocked = focus.highSpeedAfLocked,
            focusDistance = (focus.focusDistanceNormalized * 100.0).roundToInt() / 100.0
        )
    }

    private fun readWifiRssiDbm(): Int? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                val info = caps?.transportInfo as? WifiInfo
                if (info != null && info.rssi != -127) return info.rssi
            }
            @Suppress("DEPRECATION")
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val rssi = wm.connectionInfo?.rssi
            if (rssi != null && rssi != -127) rssi else null
        } catch (_: Exception) {
            null
        }
    }
}
