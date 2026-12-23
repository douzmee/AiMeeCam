package com.omnicam.hub.network

import android.content.Context
import android.os.Build
import android.util.Log
import com.omnicam.hub.BuildConfig
import com.omnicam.hub.protocol.AudioConfigPayload
import com.omnicam.hub.protocol.AudioFallbackEventPayload
import com.omnicam.hub.protocol.CameraControlPayload
import com.omnicam.hub.protocol.ClientSettingsSyncPayload
import com.omnicam.hub.protocol.CommandAckPayload
import com.omnicam.hub.protocol.DeviceCapabilities
import com.omnicam.hub.protocol.DeviceHelloPayload
import com.omnicam.hub.protocol.ErrorPayload
import com.omnicam.hub.protocol.HeartbeatAckPayload
import com.omnicam.hub.protocol.HeartbeatPayload
import com.omnicam.hub.protocol.HubWelcomePayload
import com.omnicam.hub.protocol.MessageTypes
import com.omnicam.hub.protocol.OmniCamJson
import com.omnicam.hub.protocol.PowerControlPayload
import com.omnicam.hub.protocol.RawProtocolEnvelope
import com.omnicam.hub.protocol.StreamConfigPayload
import com.omnicam.hub.protocol.TallyStatePayload
import com.omnicam.hub.protocol.TapToFocusPayload
import com.omnicam.hub.protocol.TelemetryPayload
import com.omnicam.hub.protocol.TransportSwitchPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Callbacks delivered from PC Hub over `/ws/device`.
 */
interface HubControlListener {
    fun onConnectionStateChanged(connected: Boolean, connectionType: String, statusText: String)
    fun onHubWelcome(welcome: HubWelcomePayload, connectionType: String)
    fun onStreamConfig(config: StreamConfigPayload, msgId: String)
    fun onCameraControl(control: CameraControlPayload, msgId: String)
    fun onTapToFocus(cmd: TapToFocusPayload, msgId: String)
    fun onAudioConfig(config: AudioConfigPayload, msgId: String)
    fun onPowerControl(power: PowerControlPayload, msgId: String)
    fun onTallyState(tally: TallyStatePayload)
    fun onTransportSwitch(switchCmd: TransportSwitchPayload, msgId: String)
}

/**
 * Bidirectional OmniCam Protocol v1.0 WebSocket Control Client with:
 * - Automatic USB (`127.0.0.1:8765` via ADB reverse) detection & priority.
 * - Automatic Wi-Fi discovery (mDNS / cached `hub_lan_ips` / manual IP).
 * - 2,000 ms heartbeat loop with 3-miss (6,000 ms) USB-to-Wi-Fi automatic failover
 *   preserving persistent `device_id` and `preferred_slot_id`.
 * - Exponential backoff reconnect loop that never crashes the app.
 */
class WebSocketControlClient(
    context: Context,
    private val mdnsDiscovery: MdnsDiscoveryManager,
    private val capabilitiesProvider: () -> DeviceCapabilities,
    private val listener: HubControlListener
) {
    companion object {
        private const val TAG = "OmniCam.WSControl"
        private const val HUB_PORT = 8765
        private const val USB_LOOPBACK_HOST = "127.0.0.1"
        private const val HEARTBEAT_INTERVAL_MS = 2000L
        private const val MAX_MISSED_HEARTBEATS = 3 // 6,000 ms -> failover!
        private const val USB_PROBE_TIMEOUT_MS = 400
        private const val PREFS_NAME = "omnicam_device_prefs"
        private const val KEY_DEVICE_ID = "persistent_device_id"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Long-lived WS
        .writeTimeout(5, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    val deviceId: String = getOrCreateDeviceId()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var assignedSlotId: Int? = null

    @Volatile
    private var preferredSlotOverride: Int? = null

    @Volatile
    private var activeConnectionType: String = "wifi" // "usb" | "wifi"

    @Volatile
    private var activeHost: String = USB_LOOPBACK_HOST

    @Volatile
    private var activePort: Int = HUB_PORT

    @Volatile
    private var lastRttMs: Int = 0

    @Volatile
    private var isConnected: Boolean = false

    @Volatile
    private var forceNextTransport: String? = null // "usb" | "wifi" | null

    @Volatile
    private var preferredConnectionMode: String = "auto" // "auto" | "usb" | "wifi"

    private val started = AtomicBoolean(false)
    private val missedHeartbeats = AtomicInteger(0)
    private var connectionLoopJob: Job? = null
    private var heartbeatJob: Job? = null

    fun getAssignedSlotId(): Int? = assignedSlotId
    fun getConnectionType(): String = activeConnectionType
    fun getLatencyMs(): Int = lastRttMs
    fun isConnected(): Boolean = isConnected

    /** Returns the HTTP base URL of the currently connected (or configured) PC Hub for OTA update checks. */
    fun getActiveHttpBaseUrl(): String? {
        if (isConnected && activeHost.isNotBlank()) {
            return "http://$activeHost:$activePort"
        }
        val parsed = HubEndpointParser.parse(mdnsDiscovery.getCachedHubLanIp())
        if (parsed != null) {
            return "http://${parsed.host}:${parsed.port ?: mdnsDiscovery.getHubPort()}"
        }
        return "http://$USB_LOOPBACK_HOST:${mdnsDiscovery.getHubPort()}"
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        mdnsDiscovery.startDiscovery()
        startConnectionSupervisor()
    }

    fun stop() {
        started.set(false)
        heartbeatJob?.cancel()
        heartbeatJob = null
        connectionLoopJob?.cancel()
        connectionLoopJob = null
        closeActiveSocket("Client stopped")
        mdnsDiscovery.stopDiscovery()
        scope.cancel()
    }

    /**
     * Configures preferred connection mode ("auto" | "usb" | "wifi") from local Settings.
     */
    fun setPreferredConnectionMode(mode: String) {
        preferredConnectionMode = when (mode.lowercase()) {
            "usb" -> "usb"
            "wifi" -> "wifi"
            else -> "auto"
        }
    }

    /**
     * Configures preferred camera slot (1..4, or null for Auto) sent during device_hello.
     */
    fun setPreferredSlot(slot: Int?) {
        preferredSlotOverride = slot?.takeIf { it in 1..4 }
    }

    /**
     * Trigger an immediate reconnect (e.g., after user updates manual Hub IP/Port or PC Hub sends transport_switch).
     */
    fun triggerReconnect(preferredTransport: String? = null) {
        forceNextTransport = preferredTransport
        closeActiveSocket("Reconnect requested ($preferredTransport)")
    }

    fun sendClientSettingsSync(stream: StreamConfigPayload, camera: CameraControlPayload) {
        if (!isConnected) return
        val json = OmniCamJson.buildEnvelope(
            type = MessageTypes.CLIENT_SETTINGS_SYNC,
            payload = ClientSettingsSyncPayload(stream = stream, camera = camera),
            slotId = assignedSlotId
        )
        webSocket?.send(json)
    }

    fun sendTelemetry(payload: TelemetryPayload) {
        if (!isConnected) return
        val json = OmniCamJson.buildEnvelope(
            type = MessageTypes.TELEMETRY,
            payload = payload,
            slotId = assignedSlotId
        )
        webSocket?.send(json)
    }

    fun sendAudioFallbackEvent(payload: AudioFallbackEventPayload) {
        if (!isConnected) return
        val json = OmniCamJson.buildEnvelope(
            type = MessageTypes.AUDIO_FALLBACK_EVENT,
            payload = payload,
            slotId = assignedSlotId
        )
        webSocket?.send(json)
    }

    fun sendCommandAck(ackId: String, status: String = "ok", applied: JsonObject? = null) {
        if (!isConnected) return
        val json = OmniCamJson.buildEnvelope(
            type = MessageTypes.COMMAND_ACK,
            payload = CommandAckPayload(ackId = ackId, status = status, applied = applied),
            slotId = assignedSlotId
        )
        webSocket?.send(json)
    }

    fun sendError(code: String, message: String, refId: String? = null) {
        if (!isConnected) return
        val json = OmniCamJson.buildEnvelope(
            type = MessageTypes.ERROR,
            payload = ErrorPayload(refId = refId, code = code, message = message),
            slotId = assignedSlotId
        )
        webSocket?.send(json)
    }

    private fun startConnectionSupervisor() {
        connectionLoopJob?.cancel()
        connectionLoopJob = scope.launch {
            var backoffMs = 1000L
            while (isActive && started.get()) {
                try {
                    if (!isConnected && webSocket == null) {
                        val target = resolveNextTarget()
                        if (target != null) {
                            val (host, port, connType) = target
                            activeHost = host
                            activePort = port
                            activeConnectionType = connType
                            listener.onConnectionStateChanged(
                                connected = false,
                                connectionType = connType,
                                statusText = "Connecting (${connType.uppercase()} $host:$port)..."
                            )
                            openWebSocket(host, port, connType)
                            backoffMs = 1500L
                        } else {
                            listener.onConnectionStateChanged(
                                connected = false,
                                connectionType = "offline",
                                statusText = "Searching for PC Hub (USB / mDNS)..."
                            )
                            delay(backoffMs)
                            backoffMs = (backoffMs * 2).coerceAtMost(5000L)
                            continue
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Connection supervisor caught error: ${t.message}")
                    listener.onConnectionStateChanged(
                        connected = false,
                        connectionType = "offline",
                        statusText = "Hub unreachable (${t.message?.take(40) ?: "retry"})"
                    )
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(5000L)
                    continue
                }
                delay(1500L)
            }
        }
    }

    private suspend fun resolveNextTarget(): Triple<String, Int, String>? = withContext(Dispatchers.IO) {
        val forced = forceNextTransport
        forceNextTransport = null

        val configuredPort = mdnsDiscovery.getHubPort()
        val parsedLan = HubEndpointParser.parse(mdnsDiscovery.getCachedHubLanIp())
        val lanHost = parsedLan?.host
        val lanPort = parsedLan?.port ?: configuredPort
        val effectiveMode = forced ?: preferredConnectionMode

        if (effectiveMode == "wifi") {
            return@withContext if (!lanHost.isNullOrBlank()) Triple(lanHost, lanPort, "wifi") else null
        }

        // Probe USB ADB reverse tunnel (configured port first, then 8765 & 8766 fallback)
        val usbPorts = listOf(configuredPort, 8765, 8766).distinct()
        if (effectiveMode == "usb") {
            val openUsbPort = usbPorts.firstOrNull { isTcpPortReachable(USB_LOOPBACK_HOST, it, USB_PROBE_TIMEOUT_MS) }
            return@withContext if (openUsbPort != null) Triple(USB_LOOPBACK_HOST, openUsbPort, "usb") else null
        }

        // Auto mode: Priority 1 USB ADB reverse tunnel
        val openUsbPort = usbPorts.firstOrNull { isTcpPortReachable(USB_LOOPBACK_HOST, it, USB_PROBE_TIMEOUT_MS) }
        if (openUsbPort != null) {
            return@withContext Triple(USB_LOOPBACK_HOST, openUsbPort, "usb")
        }

        // Auto mode: Priority 2 Wi-Fi mDNS / cached / manual Hub LAN IP
        if (!lanHost.isNullOrBlank()) {
            return@withContext Triple(lanHost, lanPort, "wifi")
        }

        null
    }

    private fun openWebSocket(host: String, port: Int, connType: String) {
        val url = HubEndpointParser.buildDeviceWsUrl(host, port)
        if (url == null) {
            Log.w(TAG, "Refusing to open WebSocket with invalid endpoint: host='$host' port=$port")
            listener.onConnectionStateChanged(
                connected = false,
                connectionType = "offline",
                statusText = "Invalid Hub address ($host:$port)"
            )
            return
        }
        Log.i(TAG, "Opening Control WebSocket -> $url ($connType)")
        val req = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            Log.e(TAG, "Malformed WebSocket URL '$url': ${e.message}")
            listener.onConnectionStateChanged(
                connected = false,
                connectionType = "offline",
                statusText = "Invalid Hub URL: ${e.message?.take(36) ?: "check settings"}"
            )
            return
        }

        val wsListener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (webSocket !== ws) return
                isConnected = true
                missedHeartbeats.set(0)
                Log.i(TAG, "WS connected ($connType @ $host:$port). Sending device_hello...")
                sendDeviceHello(ws, connType)
                startHeartbeatLoop(ws, connType)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (webSocket !== ws) return
                handleIncomingMessage(text, connType)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
                handleSocketClosed(ws, connType, "Closing ($code): $reason")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                handleSocketClosed(ws, connType, "Closed ($code): $reason")
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                handleSocketClosed(ws, connType, "Failure: ${t.message}")
            }
        }

        try {
            webSocket = okHttpClient.newWebSocket(req, wsListener)
        } catch (t: Throwable) {
            Log.e(TAG, "okHttpClient.newWebSocket failed: ${t.message}")
            webSocket = null
            isConnected = false
            listener.onConnectionStateChanged(
                connected = false,
                connectionType = "offline",
                statusText = "WS connect error: ${t.message?.take(36) ?: "retry"}"
            )
        }
    }

    private fun sendDeviceHello(ws: WebSocket, connType: String) {
        val deviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()
        val requestedSlot = preferredSlotOverride ?: assignedSlotId
        val hello = DeviceHelloPayload(
            deviceId = deviceId,
            deviceName = deviceName,
            platform = "android",
            osVersion = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString(),
            appVersion = BuildConfig.VERSION_NAME,
            connectionType = connType,
            preferredSlotId = requestedSlot,
            lanIp = getLocalLanIpv4(),
            capabilities = capabilitiesProvider()
        )
        val json = OmniCamJson.buildEnvelope(
            type = MessageTypes.DEVICE_HELLO,
            payload = hello,
            slotId = requestedSlot
        )
        ws.send(json)
    }

    private fun startHeartbeatLoop(ws: WebSocket, connType: String) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && webSocket === ws && isConnected) {
                delay(HEARTBEAT_INTERVAL_MS)
                val misses = missedHeartbeats.incrementAndGet()
                if (misses > MAX_MISSED_HEARTBEATS) {
                    Log.w(TAG, "Heartbeat timeout ($misses misses / ${misses * HEARTBEAT_INTERVAL_MS}ms) on $connType! Initiating failover...")
                    if (connType == "usb" && !mdnsDiscovery.getCachedHubLanIp().isNullOrBlank()) {
                        forceNextTransport = "wifi"
                    }
                    closeActiveSocket("Heartbeat timeout")
                    break
                }
                val hb = OmniCamJson.buildEnvelope(
                    type = MessageTypes.HEARTBEAT,
                    payload = HeartbeatPayload(clientTimeMs = System.currentTimeMillis()),
                    slotId = assignedSlotId
                )
                ws.send(hb)
            }
        }
    }

    private fun handleIncomingMessage(rawJson: String, connType: String) {
        val env: RawProtocolEnvelope = try {
            OmniCamJson.parseRawEnvelope(rawJson)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed JSON from Hub: ${e.message}")
            return
        }

        try {
            when (env.type) {
                MessageTypes.HUB_WELCOME -> {
                    val welcome = OmniCamJson.decodePayload<HubWelcomePayload>(env)
                    assignedSlotId = welcome.assignedSlotId
                    // Cache Hub LAN IPs for instant USB -> Wi-Fi failover
                    welcome.hubLanIps.firstOrNull { it != "127.0.0.1" }?.let { ip ->
                        mdnsDiscovery.cacheHubLanIp(ip)
                    }
                    listener.onConnectionStateChanged(
                        connected = true,
                        connectionType = connType,
                        statusText = "CAM ${welcome.assignedSlotId} • ${connType.uppercase()}"
                    )
                    listener.onHubWelcome(welcome, connType)
                }

                MessageTypes.HEARTBEAT_ACK -> {
                    val ack = OmniCamJson.decodePayload<HeartbeatAckPayload>(env)
                    missedHeartbeats.set(0)
                    val rtt = (System.currentTimeMillis() - ack.clientTimeMs).toInt().coerceIn(0, 9999)
                    lastRttMs = rtt
                }

                MessageTypes.HEARTBEAT -> {
                    // Respond if PC Hub initiates a heartbeat
                    val hb = OmniCamJson.decodePayload<HeartbeatPayload>(env)
                    val ack = OmniCamJson.buildEnvelope(
                        type = MessageTypes.HEARTBEAT_ACK,
                        payload = HeartbeatAckPayload(
                            clientTimeMs = hb.clientTimeMs,
                            serverTimeMs = System.currentTimeMillis()
                        ),
                        slotId = assignedSlotId
                    )
                    webSocket?.send(ack)
                }

                MessageTypes.STREAM_CONFIG -> {
                    val cfg = OmniCamJson.decodePayload<StreamConfigPayload>(env)
                    listener.onStreamConfig(cfg, env.id)
                }

                MessageTypes.CAMERA_CONTROL -> {
                    val ctrl = OmniCamJson.decodePayload<CameraControlPayload>(env)
                    listener.onCameraControl(ctrl, env.id)
                }

                MessageTypes.TAP_TO_FOCUS -> {
                    val cmd = OmniCamJson.decodePayload<TapToFocusPayload>(env)
                    listener.onTapToFocus(cmd, env.id)
                }

                MessageTypes.AUDIO_CONFIG -> {
                    val cfg = OmniCamJson.decodePayload<AudioConfigPayload>(env)
                    listener.onAudioConfig(cfg, env.id)
                }

                MessageTypes.POWER_CONTROL -> {
                    val pwr = OmniCamJson.decodePayload<PowerControlPayload>(env)
                    listener.onPowerControl(pwr, env.id)
                }

                MessageTypes.TALLY_STATE -> {
                    val tally = OmniCamJson.decodePayload<TallyStatePayload>(env)
                    listener.onTallyState(tally)
                }

                MessageTypes.TRANSPORT_SWITCH -> {
                    val sw = OmniCamJson.decodePayload<TransportSwitchPayload>(env)
                    listener.onTransportSwitch(sw, env.id)
                }

                MessageTypes.ERROR -> {
                    val err = OmniCamJson.decodePayload<ErrorPayload>(env)
                    Log.w(TAG, "Hub returned error [${err.code}]: ${err.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling Hub message type=${env.type}: ${e.message}", e)
        }
    }

    private fun handleSocketClosed(ws: WebSocket, connType: String, reason: String) {
        if (webSocket !== ws) return
        Log.w(TAG, "Control WS disconnected ($connType): $reason")
        webSocket = null
        isConnected = false
        heartbeatJob?.cancel()
        heartbeatJob = null

        // If USB dropped unexpectedly and we know a Hub LAN IP, prioritize immediate Wi-Fi failover
        if (connType == "usb" && forceNextTransport == null && !mdnsDiscovery.getCachedHubLanIp().isNullOrBlank()) {
            forceNextTransport = "wifi"
        }

        listener.onConnectionStateChanged(
            connected = false,
            connectionType = "offline",
            statusText = "Reconnecting..."
        )
    }

    private fun closeActiveSocket(reason: String) {
        val ws = webSocket
        webSocket = null
        isConnected = false
        heartbeatJob?.cancel()
        heartbeatJob = null
        try {
            ws?.close(1000, reason)
        } catch (_: Exception) {
        }
    }

    private fun isTcpPortReachable(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val slug = Build.MODEL.lowercase().replace(Regex("[^a-z0-9]"), "").take(12).ifEmpty { "device" }
        val suffix = UUID.randomUUID().toString().substring(0, 6)
        val created = "android-$slug-$suffix"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    private fun getLocalLanIpv4(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank() && !ip.startsWith("127.")) return ip
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
