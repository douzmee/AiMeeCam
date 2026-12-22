package com.omnicam.hub.settings

import android.content.Context
import com.omnicam.hub.network.HubEndpointParser

/**
 * Local on-phone camera & connection settings persisted in SharedPreferences.
 * Works offline (even before connecting to PC Hub) and stays synced with PC Hub over WebSocket.
 */
data class LocalCameraSettings(
    val resolution: String = "1920x1080",     // "1280x720" | "1920x1080" | "3840x2160"
    val fps: Int = 120,                       // 30 | 60 | 120
    val orientationMode: String = "auto",     // "auto" | "portrait_9_16" | "landscape_16_9"
    val codec: String = "h264",               // "h264" | "hevc"
    val hubIp: String = "",                   // Optional manual LAN IP override
    val hubPort: Int = 8765,                  // PC Hub HTTP/WS port (default 8765)
    val connectionMode: String = "auto"       // "auto" | "usb" | "wifi"
)

class LocalSettingsStore(context: Context) {

    companion object {
        private const val PREFS_NAME = "omnicam_local_settings"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_ORIENTATION = "orientation_mode"
        private const val KEY_CODEC = "codec"
        private const val KEY_HUB_IP = "hub_ip"
        private const val KEY_HUB_PORT = "hub_port"
        private const val KEY_CONN_MODE = "connection_mode"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): LocalCameraSettings {
        val rawIp = prefs.getString(KEY_HUB_IP, "") ?: ""
        val storedPort = prefs.getInt(KEY_HUB_PORT, 8765).coerceIn(1, 65535)
        val parsed = HubEndpointParser.parse(rawIp)
        val cleanHost = parsed?.host ?: ""
        val cleanPort = parsed?.port ?: storedPort

        val loaded = LocalCameraSettings(
            resolution = prefs.getString(KEY_RESOLUTION, "1920x1080") ?: "1920x1080",
            fps = prefs.getInt(KEY_FPS, 120),
            orientationMode = prefs.getString(KEY_ORIENTATION, "auto") ?: "auto",
            codec = prefs.getString(KEY_CODEC, "h264") ?: "h264",
            hubIp = cleanHost,
            hubPort = cleanPort,
            connectionMode = prefs.getString(KEY_CONN_MODE, "auto") ?: "auto"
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
            .putString(KEY_ORIENTATION, settings.orientationMode)
            .putString(KEY_CODEC, settings.codec)
            .putString(KEY_HUB_IP, cleanHost)
            .putInt(KEY_HUB_PORT, cleanPort)
            .putString(KEY_CONN_MODE, settings.connectionMode)
            .apply()
    }
}
