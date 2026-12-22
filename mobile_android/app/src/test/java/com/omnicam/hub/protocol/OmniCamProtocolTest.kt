package com.omnicam.hub.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OmniCamProtocolTest {

    @Test
    fun deviceHelloEnvelope_serializesExactProtocolKeys() {
        val hello = DeviceHelloPayload(
            deviceId = "android-pixel9pro-9f8a1b",
            deviceName = "Pixel 9 Pro",
            platform = "android",
            osVersion = "15",
            appVersion = "1.0.0",
            connectionType = "usb",
            preferredSlotId = 1,
            lanIp = "192.168.1.42",
            capabilities = DeviceCapabilities(
                lenses = listOf("0.5x", "1x", "2x", "3x"),
                codecs = listOf("h264", "hevc"),
                maxResolution = "3840x2160",
                maxFps = 120,
                supportsBtBleAudio = true,
                connectedBtDevice = "DJI Mic 2"
            )
        )

        val json = OmniCamJson.buildEnvelope(MessageTypes.DEVICE_HELLO, hello, slotId = null)
        assertTrue(json.contains("\"version\":\"1.0\""))
        assertTrue(json.contains("\"type\":\"device_hello\""))
        assertTrue(json.contains("\"connection_type\":\"usb\""))
        assertTrue(json.contains("\"max_fps\":120"))
        assertTrue(json.contains("\"connected_bt_device\":\"DJI Mic 2\""))

        val raw = OmniCamJson.parseRawEnvelope(json)
        val decoded = OmniCamJson.decodePayload<DeviceHelloPayload>(raw)
        assertEquals(hello.deviceId, decoded.deviceId)
        assertEquals(hello.capabilities.lenses, decoded.capabilities.lenses)
        assertEquals(120, decoded.capabilities.maxFps)
    }

    @Test
    fun hubWelcome_parsesCanonicalSpecPayload() {
        val specJson = """
            {
              "version": "1.0",
              "type": "hub_welcome",
              "id": "uuid-2",
              "timestamp_ms": 1734712443015,
              "slot_id": 1,
              "payload": {
                "hub_id": "omnicam-hub-main",
                "hub_lan_ips": ["192.168.1.10"],
                "assigned_slot_id": 1,
                "ingest": {
                  "srt_url": "srt://192.168.1.10:9001?mode=caller&latency=20&transtype=live&streamid=cam_1",
                  "tcp_url": "tcp://127.0.0.1:9101",
                  "lan_tcp_url": "tcp://192.168.1.10:9101"
                },
                "initial_config": {
                  "stream": { "resolution": "1920x1080", "fps": 120, "codec": "h264", "bitrate_mbps": 20.0, "transport": "srt", "keyframe_interval_sec": 1 },
                  "camera": { "lens": "1x", "facing": "back", "eis": "standard", "orientation": "landscape_16_9", "rotate": 0, "flip_h": false, "flip_v": false },
                  "audio": { "input": "bluetooth_mic", "muted": false, "sample_rate": 48000, "channels": 1, "bitrate_kbps": 128, "fallback_policy": "builtin_mic" },
                  "power": { "stealth_black_screen": false, "standby_sleep": false }
                },
                "tally": { "state": "program", "program_slot": 1, "preview_slot": 2, "border_hex": "#EF4444" }
              }
            }
        """.trimIndent()

        val env = OmniCamJson.parseRawEnvelope(specJson)
        assertEquals(MessageTypes.HUB_WELCOME, env.type)
        val welcome = OmniCamJson.decodePayload<HubWelcomePayload>(env)
        assertEquals(1, welcome.assignedSlotId)
        assertEquals("192.168.1.10", welcome.hubLanIps.first())
        assertEquals(120, welcome.initialConfig.stream.fps)
        assertEquals("bluetooth_mic", welcome.initialConfig.audio.input)
        assertEquals("program", welcome.tally.state)
    }

    @Test
    fun telemetryPayload_includesCanonicalAndFocusFields() {
        val tele = TelemetryPayload(
            batteryPct = 84,
            charging = true,
            thermalC = 38.4,
            connectionType = "usb",
            activeAudioSource = "builtin_mic",
            audioMuted = false,
            audioLevelDb = -18.5,
            actualFps = 119.8,
            actualBitrateMbps = 20.1,
            latencyMs = 14,
            droppedFrames = 0,
            stealthActive = true,
            standbyActive = false,
            wifiRssiDbm = null,
            focusMode = "high_speed_fixed",
            afState = "inactive",
            highSpeedAfLocked = true,
            focusDistance = 0.72
        )

        val json = OmniCamJson.buildEnvelope(MessageTypes.TELEMETRY, tele, slotId = 1)
        assertTrue(json.contains("\"battery_pct\":84"))
        assertTrue(json.contains("\"thermal_c\":38.4"))
        assertTrue(json.contains("\"stealth_active\":true"))
        assertTrue(json.contains("\"high_speed_af_locked\":true"))
        assertTrue(json.contains("\"focus_mode\":\"high_speed_fixed\""))
        assertFalse(json.contains("\"wifi_rssi_dbm\"")) // explicitNulls = false
    }

    @Test
    fun streamConfig_parsedSize_handlesValidAndFallback() {
        assertEquals(3840 to 2160, StreamConfigPayload(resolution = "3840x2160").parsedSize())
        assertEquals(1920 to 1080, StreamConfigPayload(resolution = "1920x1080").parsedSize())
        assertEquals(1920 to 1080, StreamConfigPayload(resolution = "invalid").parsedSize())
    }
}
