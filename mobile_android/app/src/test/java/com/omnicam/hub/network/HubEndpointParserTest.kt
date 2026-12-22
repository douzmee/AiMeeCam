package com.omnicam.hub.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HubEndpointParserTest {

    @Test
    fun parse_handlesIpOnly_IpPort_HttpAndWsUrls() {
        assertEquals(ParsedHubEndpoint("192.168.0.237", null), HubEndpointParser.parse("192.168.0.237"))
        assertEquals(ParsedHubEndpoint("192.168.0.237", 8766), HubEndpointParser.parse("192.168.0.237:8766"))
        assertEquals(ParsedHubEndpoint("192.168.0.237", 8766), HubEndpointParser.parse("http://192.168.0.237:8766/"))
        assertEquals(ParsedHubEndpoint("192.168.0.237", 8766), HubEndpointParser.parse("ws://192.168.0.237:8766/ws/device"))
        assertEquals(ParsedHubEndpoint("omnicam.local", 8766), HubEndpointParser.parse("  omnicam.local:8766  "))
    }

    @Test
    fun parse_selfHealsLegacyDoublePortAndRejectsGarbage() {
        // Previously saved corrupt double-port strings should self-heal instead of crashing
        assertEquals(ParsedHubEndpoint("192.168.0.237", 8766), HubEndpointParser.parse("192.168.0.237:8766:8765"))
        assertNull(HubEndpointParser.parse(""))
        assertNull(HubEndpointParser.parse("   "))
        assertNull(HubEndpointParser.parse("not a valid host!!"))
    }

    @Test
    fun buildDeviceWsUrl_neverProducesDoublePort() {
        assertEquals(
            "ws://192.168.0.237:8766/ws/device",
            HubEndpointParser.buildDeviceWsUrl("192.168.0.237:8766", 8765)
        )
        assertEquals(
            "ws://192.168.0.237:8766/ws/device",
            HubEndpointParser.buildDeviceWsUrl("192.168.0.237", 8766)
        )
        assertNull(HubEndpointParser.buildDeviceWsUrl("bad host name", 8766))
    }
}
