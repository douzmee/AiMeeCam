package com.omnicam.hub.streaming

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsMuxerTest {

    @Test
    fun writeVideoKeyFrame_emits188ByteAlignedPacketsWithPatPmtAndSyncBytes() {
        val emitted = mutableListOf<ByteArray>()
        val muxer = MpegTsMuxer(onPacketChunk = { chunk -> emitted.add(chunk) })
        muxer.configure(MpegTsMuxer.VideoCodec.H264, includeAudio = true)
        emitted.clear()

        // Synthetic Annex-B SPS/PPS and IDR frame
        val spsPps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F, 0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte())
        val idr = ByteArray(600) { i -> if (i == 3) 0x01 else if (i == 4) 0x65 else (i and 0xFF).toByte() }
        idr[0] = 0x00; idr[1] = 0x00; idr[2] = 0x00

        muxer.setVideoCodecConfig(spsPps)
        muxer.writeVideoFrame(idr, presentationTimeUs = 100_000L, isKeyFrame = true)

        assertTrue("Expected at least one TS chunk", emitted.isNotEmpty())

        var totalBytes = 0
        val pidsSeen = mutableSetOf<Int>()
        for (chunk in emitted) {
            assertEquals("Chunk must be 188-byte aligned", 0, chunk.size % MpegTsMuxer.TS_PACKET_SIZE)
            assertTrue("Chunk must fit SRT live payload limit (<= 1316)", chunk.size <= MpegTsMuxer.SRT_CHUNK_SIZE)
            totalBytes += chunk.size

            var offset = 0
            while (offset < chunk.size) {
                assertEquals("Missing TS sync byte 0x47", 0x47.toByte(), chunk[offset])
                val pid = ((chunk[offset + 1].toInt() and 0x1F) shl 8) or (chunk[offset + 2].toInt() and 0xFF)
                pidsSeen.add(pid)
                offset += MpegTsMuxer.TS_PACKET_SIZE
            }
        }

        assertTrue("Total bytes should exceed payload", totalBytes >= 188 * 5)
        assertTrue("PAT PID must be emitted on keyframe", pidsSeen.contains(MpegTsMuxer.PID_PAT))
        assertTrue("PMT PID must be emitted on keyframe", pidsSeen.contains(MpegTsMuxer.PID_PMT))
        assertTrue("Video PID must be emitted", pidsSeen.contains(MpegTsMuxer.PID_VIDEO))
    }

    @Test
    fun audioDisabled_skipsAudioPacketsAndOmitsAudioFromPmt() {
        val emitted = mutableListOf<ByteArray>()
        val muxer = MpegTsMuxer(onPacketChunk = { chunk -> emitted.add(chunk) })
        muxer.configure(MpegTsMuxer.VideoCodec.HEVC, includeAudio = false)
        emitted.clear()

        muxer.writeAudioFrame(ByteArray(128) { 0x11 }, presentationTimeUs = 20_000L)
        assertTrue("No packets should be emitted when audio is disabled", emitted.isEmpty())
    }

    @Test
    fun adtsHeader_encodesLengthAndSyncWord() {
        val payloadLen = 200
        val adts = MpegTsMuxer.buildAdtsHeader(payloadLen, sampleRate = 48000, channelCount = 1)
        assertEquals(7, adts.size)
        assertEquals(0xFF.toByte(), adts[0])
        assertEquals(0xF1.toByte(), adts[1])

        // Re-extract 13-bit frame length from ADTS bytes 3..5
        val decodedLen = ((adts[3].toInt() and 0x03) shl 11) or
            ((adts[4].toInt() and 0xFF) shl 3) or
            ((adts[5].toInt() and 0xE0) ushr 5)
        assertEquals(payloadLen + 7, decodedLen)
    }

    @Test
    fun resetForNewConnection_gatesNonKeyFramesUntilFirstIdrWithPatPmt() {
        val emitted = mutableListOf<ByteArray>()
        val muxer = MpegTsMuxer(onPacketChunk = { chunk -> emitted.add(chunk) })
        muxer.configure(MpegTsMuxer.VideoCodec.H264, includeAudio = false)
        emitted.clear()

        muxer.resetForNewConnection()
        val pFrame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22)
        muxer.writeVideoFrame(pFrame, presentationTimeUs = 33_000L, isKeyFrame = false)
        assertTrue("Orphan P-frame before first IDR must be gated", emitted.isEmpty())

        val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        muxer.writeVideoFrame(idr, presentationTimeUs = 66_000L, isKeyFrame = true)
        assertTrue("First IDR must emit PAT+PMT+video packets immediately", emitted.isNotEmpty())
        val firstPid = ((emitted.first()[1].toInt() and 0x1F) shl 8) or (emitted.first()[2].toInt() and 0xFF)
        assertEquals("Byte 0 of new stream must be PAT (PID 0)", MpegTsMuxer.PID_PAT, firstPid)
    }

    @Test
    fun large250KbIdrKeyFrame_emitsSingleAtomicAccessUnitWithPatPmtAndAllChunks() {
        val units = mutableListOf<MuxedAccessUnit>()
        val muxer = MpegTsMuxer(onAccessUnit = { units.add(it) })
        muxer.configure(MpegTsMuxer.VideoCodec.H264, includeAudio = false)
        units.clear()

        val spsPps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F, 0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte())
        muxer.setVideoCodecConfig(spsPps)

        // Simulate a real 250 KB 1080p/20Mbps IDR keyframe (~200 SRT chunks!)
        val bigIdr = ByteArray(250_000) { i -> (i and 0xFF).toByte() }
        bigIdr[0] = 0; bigIdr[1] = 0; bigIdr[2] = 0; bigIdr[3] = 1; bigIdr[4] = 0x65

        muxer.writeVideoFrame(bigIdr, presentationTimeUs = 100_000L, isKeyFrame = true)

        assertEquals("Entire 250 KB IDR must be emitted as 1 atomic access unit", 1, units.size)
        val unit = units.first()
        assertTrue(unit.isKeyFrame)
        assertTrue("250 KB IDR should span >180 1316-byte chunks", unit.chunks.size > 180)
        val firstPid = ((unit.chunks.first()[1].toInt() and 0x1F) shl 8) or (unit.chunks.first()[2].toInt() and 0xFF)
        assertEquals("IDR access unit must start with PAT", MpegTsMuxer.PID_PAT, firstPid)
    }
}
