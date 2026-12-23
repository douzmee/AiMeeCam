package com.omnicam.hub.settings

import android.content.Context
import com.omnicam.hub.network.HubEndpointParser

/**
 * Local on-phone camera & connection settings persisted in SharedPreferences.
 * Defaults to universal safe 720p @ 30fps, 8 Mbps CBR H.264 so older phones work effortlessly,
 * while users can freely adjust up to 1080p/1440p/4K and 60/120fps from either phone or Web Dashboard.
 */
data class LocalCameraSettings(
    val resolution: String = "1280x720",        // "1280x720" | "1920x1080" | "2560x1440" | "3840x2160"
    val fps: Int = 30,                          // 30 | 60 | 120
    val bitrateMbps: Double = 8.0,              // 5.0 .. 50.0 Mbps
    val orientationMode: String = "landscape_16_9", // "auto" | "portrait_9_16" | "landscape_16_9"
    val codec: String = "h264",                 // "h264" | "hevc"
    val hubIp: String = "",                     // Optional manual LAN IP override
    val hubPort: Int = 8765,                    // PC Hub HTTP/WS port (default 8765)
    val connectionMode: String = "auto",        // "auto" | "usb" | "wifi"
    val preferredSlotId: Int = 0                // 0 = Auto, 1..4 = CAM 1..4
)

class LocalSettingsStore(context: Context) {

    companion object {
        private const val PREFS_NAME = "omnicam_local_settings"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_BITRATE_MBPS = "bitrate_mbps"
        private const val KEY_ORIENTATION = "orientation_mode"
        private const val KEY_CODEC = "codec"
        private const val KEY_HUB_IP = "hub_ip"
        private const val KEY_HUB_PORT = "hub_port"
        private const val KEY_CONN_MODE = "connection_mode"
        private const val KEY_PREFERRED_SLOT = "preferred_slot_id"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): LocalCameraSettings {
        val rawIp = prefs.getString(KEY_HUB_IP, "") ?: ""
        val storedPort = prefs.getInt(KEY_HUB_PORT, 8765).coerceIn(1, 65535)
        val parsed = HubEndpointParser.parse(rawIp)
        val cleanHost = parsed?.host ?: ""
        val cleanPort = parsed?.port ?: storedPort
        val storedBitrate = prefs.getFloat(KEY_BITRATE_MBPS, 8.0f).toDouble().coerceIn(5.0, 50.0)

        val loaded = LocalCameraSettings(
            resolution = prefs.getString(KEY_RESOLUTION, "1280x720") ?: "1280x720",
            fps = prefs.getInt(KEY_FPS, 30),
            bitrateMbps = storedBitrate,
            orientationMode = prefs.getString(KEY_ORIENTATION, "landscape_16_9") ?: "landscape_16_9",
            codec = prefs.getString(KEY_CODEC, "h264") ?: "h264",
            hubIp = cleanHost,
            hubPort = cleanPort,
            connectionMode = prefs.getString(KEY_CONN_MODE, "auto") ?: "auto",
            preferredSlotId = prefs.getInt(KEY_PREFERRED_SLOT, 0).coerceIn(0, 4)
        )
        if (cleanHost != rawIp || cleanPort != storedPort) {
            save(loaded)
        }
        return loaded
    }

    fun save(settings: LocalCameraSettings) {
        val parsed = HubEndpointParser.parse(settings.hubIp)
        val cleanHost = parsed?.host ?: ""
        val cleanPort = (parsed?.port ?: settings.hubPort).coerceIn(1, 65535)
        prefs.edit()
            .putString(KEY_RESOLUTION, settings.resolution)
            .putInt(KEY_FPS, settings.fps)
            .putFloat(KEY_BITRATE_MBPS, settings.bitrateMbps.coerceIn(5.0, 50.0).toFloat())
            .putString(KEY_ORIENTATION, settings.orientationMode)
            .putString(KEY_CODEC, settings.codec)
            .putString(KEY_HUB_IP, cleanHost)
            .putInt(KEY_HUB_PORT, cleanPort)
            .putString(KEY_CONN_MODE, settings.connectionMode)
            .putInt(KEY_PREFERRED_SLOT, settings.preferredSlotId.coerceIn(0, 4))
            .apply()
    }
}
