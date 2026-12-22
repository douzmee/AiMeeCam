package com.omnicam.hub.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.util.concurrent.Executors

data class DiscoveredHub(
    val host: String,
    val port: Int = 8765,
    val hubId: String = "omnicam-hub"
)

/**
 * Discovers OmniCam PC Receiver Hubs on LAN via mDNS/DNS-SD (`_omnicam._tcp.`)
 * and caches the latest known Hub LAN IP for fast USB-to-Wi-Fi failover.
 */
class MdnsDiscoveryManager(context: Context) {

    companion object {
        private const val TAG = "OmniCam.mDNS"
        private const val SERVICE_TYPE = "_omnicam._tcp."
        private const val PREFS_NAME = "omnicam_network_prefs"
        private const val KEY_CACHED_HUB_IP = "cached_hub_ip"
        private const val KEY_MANUAL_HUB_IP = "manual_hub_ip"
        private const val KEY_HUB_PORT = "hub_port"
        const val DEFAULT_HUB_PORT = 8765
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val resolveExecutor = Executors.newSingleThreadExecutor()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var discovering = false

    private val _discoveredHub = MutableStateFlow<DiscoveredHub?>(null)
    val discoveredHub: StateFlow<DiscoveredHub?> = _discoveredHub.asStateFlow()

    fun getManualHubIp(): String? {
        val raw = prefs.getString(KEY_MANUAL_HUB_IP, null)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = HubEndpointParser.parse(raw) ?: run {
            // Clear unparseable saved value so the app never crash-loops on startup
            prefs.edit().remove(KEY_MANUAL_HUB_IP).apply()
            return null
        }
        // Self-heal legacy "192.168.0.237:8766" stored in manual IP field
        if (parsed.host != raw) {
            val edit = prefs.edit().putString(KEY_MANUAL_HUB_IP, parsed.host)
            if (parsed.port != null) {
                edit.putInt(KEY_HUB_PORT, parsed.port)
            }
            edit.apply()
        }
        return parsed.host
    }

    fun setManualHubIp(ip: String?) {
        if (ip.isNullOrBlank()) {
            prefs.edit().putString(KEY_MANUAL_HUB_IP, "").apply()
            return
        }
        val parsed = HubEndpointParser.parse(ip)
        if (parsed == null) {
            prefs.edit().putString(KEY_MANUAL_HUB_IP, "").apply()
            return
        }
        val edit = prefs.edit().putString(KEY_MANUAL_HUB_IP, parsed.host)
        if (parsed.port != null) {
            edit.putInt(KEY_HUB_PORT, parsed.port)
        }
        edit.apply()
        cacheHubLanIp(parsed.host)
    }

    fun getHubPort(): Int {
        // Trigger self-heal if a legacy host:port string is stored in manual/cached IP
        getManualHubIp()
        val saved = prefs.getInt(KEY_HUB_PORT, 0)
        if (saved in 1..65535) return saved
        return _discoveredHub.value?.port?.takeIf { it in 1..65535 } ?: DEFAULT_HUB_PORT
    }

    fun setManualHubPort(port: Int?) {
        if (port == null || port !in 1..65535) {
            prefs.edit().remove(KEY_HUB_PORT).apply()
        } else {
            prefs.edit().putInt(KEY_HUB_PORT, port).apply()
        }
    }

    fun getCachedHubLanIp(): String? {
        val manual = getManualHubIp()
        if (manual != null) return manual
        _discoveredHub.value?.host?.let { return it }
        val rawCached = prefs.getString(KEY_CACHED_HUB_IP, null)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = HubEndpointParser.parse(rawCached) ?: run {
            prefs.edit().remove(KEY_CACHED_HUB_IP).apply()
            return null
        }
        if (parsed.host != rawCached) {
            val edit = prefs.edit().putString(KEY_CACHED_HUB_IP, parsed.host)
            if (parsed.port != null && prefs.getInt(KEY_HUB_PORT, 0) !in 1..65535) {
                edit.putInt(KEY_HUB_PORT, parsed.port)
            }
            edit.apply()
        }
        return parsed.host
    }

    fun cacheHubLanIp(ip: String) {
        val parsed = HubEndpointParser.parse(ip) ?: return
        if (parsed.host.isNotEmpty() && parsed.host != "127.0.0.1") {
            prefs.edit().putString(KEY_CACHED_HUB_IP, parsed.host).apply()
        }
    }

    fun startDiscovery() {
        if (discovering) return
        try {
            multicastLock = wifiManager.createMulticastLock("OmniCamMdnsLock").apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire MulticastLock: ${e.message}")
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                discovering = true
                Log.i(TAG, "mDNS discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.contains("_omnicam._tcp")) {
                    Log.i(TAG, "Found OmniCam Hub service: ${serviceInfo.serviceName}")
                    resolveService(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS service lost: ${serviceInfo.serviceName}")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                discovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                discovering = false
                Log.w(TAG, "mDNS startDiscovery failed: code=$errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                discovering = false
            }
        }

        discoveryListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "discoverServices failed: ${e.message}")
            discovering = false
        }
    }

    fun stopDiscovery() {
        discoveryListener?.let { listener ->
            if (discovering) {
                try {
                    nsdManager.stopServiceDiscovery(listener)
                } catch (_: Exception) {
                }
            }
        }
        discoveryListener = null
        discovering = false

        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                nsdManager.registerServiceInfoCallback(
                    serviceInfo,
                    resolveExecutor,
                    object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                            Log.w(TAG, "ServiceInfoCallback registration failed: $errorCode")
                        }

                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            val ipv4 = info.hostAddresses
                                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                                ?.hostAddress
                                ?: info.hostAddresses.firstOrNull()?.hostAddress
                            if (!ipv4.isNullOrBlank()) {
                                val hubId = info.attributes["hub_id"]?.let { String(it) } ?: info.serviceName
                                publishDiscovered(ipv4, info.port, hubId)
                            }
                            try {
                                nsdManager.unregisterServiceInfoCallback(this)
                            } catch (_: Exception) {
                            }
                        }

                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackUnregistered() {}
                    }
                )
            } else {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            Log.w(TAG, "mDNS resolve failed: code=$errorCode")
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = info.host?.hostAddress ?: return
                            val hubId = info.attributes["hub_id"]?.let { String(it) } ?: info.serviceName
                            publishDiscovered(host, info.port, hubId)
                        }
                    }
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed resolving mDNS service: ${e.message}")
        }
    }

    private fun publishDiscovered(host: String, port: Int, hubId: String) {
        Log.i(TAG, "Resolved OmniCam Hub via mDNS: $host:$port ($hubId)")
        cacheHubLanIp(host)
        _discoveredHub.value = DiscoveredHub(host = host, port = port, hubId = hubId)
    }
}
