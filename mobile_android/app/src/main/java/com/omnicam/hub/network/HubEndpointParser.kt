package com.omnicam.hub.network

/**
 * Safely parses user-entered PC Hub addresses in any common format:
 * - "192.168.0.237"
 * - "192.168.0.237:8766"
 * - "http://192.168.0.237:8766/"
 * - "ws://192.168.0.237:8766/ws/device"
 * - "omnicam.local:8766"
 *
 * Never throws on malformed input, preventing URL-builder crashes and startup crash loops.
 */
data class ParsedHubEndpoint(
    val host: String,
    val port: Int?
)

object HubEndpointParser {
    private val VALID_HOST_REGEX = Regex("^[A-Za-z0-9._\\-]+$")

    fun parse(rawInput: String?): ParsedHubEndpoint? {
        if (rawInput.isNullOrBlank()) return null

        var s = rawInput.trim()

        // Strip any URL scheme (http://, https://, ws://, wss://, tcp://, srt://)
        val schemeIdx = s.indexOf("://")
        if (schemeIdx >= 0) {
            s = s.substring(schemeIdx + 3)
        }

        // Strip any path, query, or fragment
        val slashIdx = s.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (slashIdx >= 0) {
            s = s.substring(0, slashIdx)
        }

        // Strip optional userinfo (user@host)
        val atIdx = s.lastIndexOf('@')
        if (atIdx >= 0) {
            s = s.substring(atIdx + 1)
        }

        s = s.trim()
        if (s.isEmpty()) return null

        // Handle bracketed IPv6 like [::1]:8766
        if (s.startsWith("[")) {
            val closeBracket = s.indexOf(']')
            if (closeBracket <= 1) return null
            val host = s.substring(1, closeBracket)
            val rest = s.substring(closeBracket + 1)
            val port = if (rest.startsWith(":")) {
                rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 }
            } else {
                null
            }
            return ParsedHubEndpoint(host = host, port = port)
        }

        // Split host:port (if multiple colons appear from accidental double-port like 1.2.3.4:8766:8765,
        // take first segment as host and first valid port segment to self-heal corrupt saved preferences)
        val parts = s.split(":")
        val host = parts[0].trim()
        if (host.isEmpty() || !VALID_HOST_REGEX.matches(host)) {
            return null
        }

        var port: Int? = null
        if (parts.size >= 2) {
            for (i in 1 until parts.size) {
                val p = parts[i].trim().toIntOrNull()
                if (p != null && p in 1..65535) {
                    port = p
                    break
                }
            }
        }

        return ParsedHubEndpoint(host = host, port = port)
    }

    /**
     * Safely builds the `/ws/device` WebSocket URL or returns null if host/port are invalid.
     */
    fun buildDeviceWsUrl(host: String, port: Int): String? {
        val parsed = parse(host) ?: return null
        val effectivePort = parsed.port ?: port
        if (effectivePort !in 1..65535) return null
        val formattedHost = if (parsed.host.contains(":")) "[${parsed.host}]" else parsed.host
        return "ws://$formattedHost:$effectivePort/ws/device"
    }
}
