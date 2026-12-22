package com.omnicam.hub.streaming

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Atomic MPEG-TS packetized frame (all 1,316-byte chunks for one complete video/audio access unit)
 * so StreamClient never splits or drops in the middle of an IDR keyframe.
 */
data class MuxedAccessUnit(
    val chunks: List<ByteArray>,
    val isKeyFrame: Boolean,
    val isAudio: Boolean = false
)

/**
 * Pure-Kotlin ultra-low-latency ISO/IEC 13818-1 MPEG-TS muxer.
 *
 * Features:
 * - Supports H.264 (AVC, stream_type 0x1B) and H.265 (HEVC, stream_type 0x24) Annex-B streams.
 * - Optionally multiplexes AAC-LC ADTS audio (stream_type 0x0F); omitted from PMT when audio disabled.
 * - Repeats PAT + PMT + cached SPS/PPS/VPS before every IDR keyframe so PC Hub FFmpeg/NVDEC locks immediately.
 * - Emits 7 x 188 = 1,316-byte chunks (exact SRT Live MTU) grouped into whole [MuxedAccessUnit]s.
 */
class MpegTsMuxer(
    private val onPacketChunk: (ByteArray) -> Unit = {},
    private val onAccessUnit: ((MuxedAccessUnit) -> Unit)? = null
) {
    enum class VideoCodec(val streamType: Byte) {
        H264(0x1B),
        HEVC(0x24)
    }

    companion object {
        const val TS_PACKET_SIZE = 188
        const val SRT_CHUNK_PACKETS = 7
        const val SRT_CHUNK_SIZE = TS_PACKET_SIZE * SRT_CHUNK_PACKETS // 1,316 bytes

        const val PID_PAT = 0x0000
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x0100
        const val PID_AUDIO = 0x0101

        private const val STREAM_TYPE_AAC_ADTS: Byte = 0x0F
        private const val STREAM_ID_VIDEO = 0xE0
        private const val STREAM_ID_AUDIO = 0xC0

        private val H264_AUD = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())
        private val HEVC_AUD = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x46, 0x01, 0x50)

        private val CRC32_TABLE = IntArray(256).apply {
            for (i in 0 until 256) {
                var crc = i shl 24
                for (bit in 0 until 8) {
                    crc = if ((crc and 0x80000000.toInt()) != 0) {
                        (crc shl 1) xor 0x04C11DB7
                    } else {
                        crc shl 1
                    }
                }
                this[i] = crc
            }
        }

        fun crc32Mpeg2(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
            var crc = 0xFFFFFFFF.toInt()
            for (i in offset until offset + length) {
                val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
                crc = (crc shl 8) xor CRC32_TABLE[idx]
            }
            return crc
        }

        /** Build a standard 7-byte ADTS header for a raw AAC-LC frame. */
        fun buildAdtsHeader(aacPayloadLength: Int, sampleRate: Int, channelCount: Int): ByteArray {
            val profile = 2 // AAC-LC
            val freqIdx = when (sampleRate) {
                96000 -> 0
                88200 -> 1
                64000 -> 2
                48000 -> 3
                44100 -> 4
                32000 -> 5
                24000 -> 6
                22050 -> 7
                16000 -> 8
                12000 -> 9
                11025 -> 10
                8000 -> 11
                else -> 3 // Default 48kHz
            }
            val chanCfg = channelCount.coerceIn(1, 2)
            val frameLen = aacPayloadLength + 7

            return byteArrayOf(
                0xFF.toByte(),
                0xF1.toByte(), // MPEG-4, Layer 0, no CRC
                (((profile - 1) shl 6) or (freqIdx shl 2) or (chanCfg shr 2)).toByte(),
                (((chanCfg and 3) shl 6) or (frameLen shr 11)).toByte(),
                ((frameLen and 0x7FF) shr 3).toByte(),
                (((frameLen and 7) shl 5) or 0x1F).toByte(),
                0xFC.toByte()
            )
        }
    }

    private val lock = Any()
    private var videoCodec: VideoCodec = VideoCodec.H264
    private var audioEnabled: Boolean = true
    private var codecConfigAnnexB: ByteArray? = null

    private var ccPat = 0
    private var ccPmt = 0
    private var ccVideo = 0
    private var ccAudio = 0
    private var basePtsUs: Long = -1L
    private var lastVideoPtsUs: Long = -1L
    private var lastAudioPtsUs: Long = -1L
    private var framesSincePatPmt = 0
    private var waitingForKeyFrame = false

    private val chunkBuffer = ByteArray(SRT_CHUNK_SIZE)
    private var chunkOffset = 0
    private var activeUnitCollector: MutableList<ByteArray>? = null

    fun configure(codec: VideoCodec, includeAudio: Boolean, resetStream: Boolean = true) = synchronized(lock) {
        val changed = (videoCodec != codec) || (audioEnabled != includeAudio) || resetStream
        videoCodec = codec
        audioEnabled = includeAudio
        if (changed) {
            codecConfigAnnexB = null
            basePtsUs = -1L
            lastVideoPtsUs = -1L
            lastAudioPtsUs = -1L
            framesSincePatPmt = 0
            chunkOffset = 0
            waitingForKeyFrame = true
        }
    }

    fun setAudioEnabled(includeAudio: Boolean) = synchronized(lock) {
        if (audioEnabled != includeAudio) {
            audioEnabled = includeAudio
            emitPatAndPmtLocked()
            flushChunkLocked()
        }
    }

    fun setVideoCodecConfig(configBytes: ByteArray) = synchronized(lock) {
        codecConfigAnnexB = ensureAnnexB(configBytes)
    }

    fun reset() = synchronized(lock) {
        ccPat = 0
        ccPmt = 0
        ccVideo = 0
        ccAudio = 0
        basePtsUs = -1L
        lastVideoPtsUs = -1L
        lastAudioPtsUs = -1L
        framesSincePatPmt = 0
        waitingForKeyFrame = false
        chunkOffset = 0
    }

    /**
     * Called right when an SRT/TCP stream connects so the very first bytes delivered to FFmpeg
     * are guaranteed to start with [PAT][PMT][AUD][SPS/PPS/VPS][IDR] rather than orphan P-frames.
     */
    fun resetForNewConnection() = synchronized(lock) {
        ccPat = 0
        ccPmt = 0
        ccVideo = 0
        ccAudio = 0
        basePtsUs = -1L
        lastVideoPtsUs = -1L
        lastAudioPtsUs = -1L
        framesSincePatPmt = 0
        chunkOffset = 0
        waitingForKeyFrame = true
    }

    /**
     * Converts an incoming microsecond timestamp into a strictly monotonic 90 kHz MPEG-TS PTS
     * tracked independently per elementary stream (video vs audio) so 120fps video frames never
     * collide with interleaved 48kHz AAC audio packets.
     */
    private fun normalizePts90kLocked(presentationTimeUs: Long, isAudio: Boolean): Long {
        val ptsUs = if (presentationTimeUs <= 0L) System.nanoTime() / 1000L else presentationTimeUs
        if (basePtsUs < 0L) {
            basePtsUs = ptsUs
        }
        val prevStreamPts = if (isAudio) lastAudioPtsUs else lastVideoPtsUs
        val safeUs = if (prevStreamPts < 0L) {
            maxOf(ptsUs, basePtsUs)
        } else {
            val deltaFromLast = ptsUs - prevStreamPts
            when {
                deltaFromLast > 5_000_000L || deltaFromLast < -1_000_000L -> {
                    val step = if (isAudio) 21_333L else 8_333L
                    val continued = prevStreamPts + step
                    if (!isAudio) {
                        basePtsUs += (ptsUs - continued)
                    }
                    continued
                }
                deltaFromLast <= 0L -> prevStreamPts + 1_000L
                else -> ptsUs
            }
        }
        if (isAudio) {
            lastAudioPtsUs = safeUs
        } else {
            lastVideoPtsUs = safeUs
        }
        val relUs = (safeUs - basePtsUs).coerceAtLeast(0L)
        return ((relUs * 90L) / 1000L) and 0x1FFFFFFFFL
    }

    /**
     * Write an encoded H.264 / HEVC video access unit into MPEG-TS and flush immediately.
     */
    fun writeVideoFrame(
        data: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean
    ) = synchronized(lock) {
        if (data.isEmpty()) return

        if (waitingForKeyFrame) {
            if (!isKeyFrame) return
            waitingForKeyFrame = false
        }

        val pts90k = normalizePts90kLocked(presentationTimeUs, isAudio = false)

        val collector = if (onAccessUnit != null) ArrayList<ByteArray>(16) else null
        activeUnitCollector = collector
        try {
            if (isKeyFrame || framesSincePatPmt >= 15) {
                emitPatAndPmtLocked()
                framesSincePatPmt = 0
            } else {
                framesSincePatPmt++
            }

            val frameOut = ByteArrayOutputStream(data.size + (codecConfigAnnexB?.size ?: 0) + 16)
            frameOut.write(if (videoCodec == VideoCodec.H264) H264_AUD else HEVC_AUD)

            val annexBData = ensureAnnexB(data)
            if (isKeyFrame) {
                val cfg = codecConfigAnnexB
                if (cfg != null && !containsConfigPrefix(annexBData, cfg)) {
                    frameOut.write(cfg)
                }
            }
            frameOut.write(annexBData)

            val esPayload = frameOut.toByteArray()
            emitPesLocked(
                pid = PID_VIDEO,
                streamId = STREAM_ID_VIDEO,
                payload = esPayload,
                pts90k = pts90k,
                includePcr = true,
                randomAccess = isKeyFrame
            )
            flushChunkLocked()
        } finally {
            activeUnitCollector = null
        }
        if (collector != null && collector.isNotEmpty()) {
            onAccessUnit?.invoke(MuxedAccessUnit(chunks = collector, isKeyFrame = isKeyFrame, isAudio = false))
        }
    }

    /**
     * Write a raw AAC-LC frame (without ADTS header) into MPEG-TS.
     */
    fun writeAudioFrame(
        rawAacData: ByteArray,
        presentationTimeUs: Long,
        sampleRate: Int = 48000,
        channels: Int = 1
    ) = synchronized(lock) {
        if (!audioEnabled || rawAacData.isEmpty() || waitingForKeyFrame) return

        val pts90k = normalizePts90kLocked(presentationTimeUs, isAudio = true)

        val adts = buildAdtsHeader(rawAacData.size, sampleRate, channels)
        val combined = ByteArray(adts.size + rawAacData.size)
        System.arraycopy(adts, 0, combined, 0, adts.size)
        System.arraycopy(rawAacData, 0, combined, adts.size, rawAacData.size)

        val collector = if (onAccessUnit != null) ArrayList<ByteArray>(4) else null
        activeUnitCollector = collector
        try {
            emitPesLocked(
                pid = PID_AUDIO,
                streamId = STREAM_ID_AUDIO,
                payload = combined,
                pts90k = pts90k,
                includePcr = false,
                randomAccess = true
            )
            flushChunkLocked()
        } finally {
            activeUnitCollector = null
        }
        if (collector != null && collector.isNotEmpty()) {
            onAccessUnit?.invoke(MuxedAccessUnit(chunks = collector, isKeyFrame = false, isAudio = true))
        }
    }

    private fun emitPatAndPmtLocked() {
        emitSectionPacketLocked(PID_PAT, buildPatSection())
        emitSectionPacketLocked(PID_PMT, buildPmtSection())
    }

    private fun buildPatSection(): ByteArray {
        // table_id(0x00), section_syntax_indicator=1, section_length=13
        val sectionNoCrc = byteArrayOf(
            0x00,
            0xB0.toByte(),
            0x0D, // 13 bytes follow (9 body + 4 CRC)
            0x00, 0x01, // transport_stream_id = 1
            0xC1.toByte(), // version 0, current_next = 1
            0x00, // section_number
            0x00, // last_section_number
            0x00, 0x01, // program_number = 1
            (0xE0 or ((PID_PMT ushr 8) and 0x1F)).toByte(),
            (PID_PMT and 0xFF).toByte()
        )
        return appendCrc32(sectionNoCrc)
    }

    private fun buildPmtSection(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0x00) // program_number hi
        body.write(0x01) // program_number lo = 1
        body.write(0xC1) // version 0, current_next = 1
        body.write(0x00) // section_number
        body.write(0x00) // last_section_number
        body.write(0xE0 or ((PID_VIDEO ushr 8) and 0x1F)) // PCR_PID = PID_VIDEO
        body.write(PID_VIDEO and 0xFF)
        body.write(0xF0) // program_info_length = 0
        body.write(0x00)

        // Video elementary stream entry
        body.write(videoCodec.streamType.toInt() and 0xFF)
        body.write(0xE0 or ((PID_VIDEO ushr 8) and 0x1F))
        body.write(PID_VIDEO and 0xFF)
        body.write(0xF0) // ES_info_length = 0
        body.write(0x00)

        // Optional Audio elementary stream entry
        if (audioEnabled) {
            body.write(STREAM_TYPE_AAC_ADTS.toInt() and 0xFF)
            body.write(0xE0 or ((PID_AUDIO ushr 8) and 0x1F))
            body.write(PID_AUDIO and 0xFF)
            body.write(0xF0)
            body.write(0x00)
        }

        val bodyBytes = body.toByteArray()
        val sectionLength = bodyBytes.size + 4 // + CRC32
        val header = byteArrayOf(
            0x02, // PMT table_id
            (0xB0 or ((sectionLength ushr 8) and 0x0F)).toByte(),
            (sectionLength and 0xFF).toByte()
        )
        val fullNoCrc = ByteArray(header.size + bodyBytes.size)
        System.arraycopy(header, 0, fullNoCrc, 0, header.size)
        System.arraycopy(bodyBytes, 0, fullNoCrc, header.size, bodyBytes.size)
        return appendCrc32(fullNoCrc)
    }

    private fun appendCrc32(sectionWithoutCrc: ByteArray): ByteArray {
        val crc = crc32Mpeg2(sectionWithoutCrc)
        val out = ByteArray(sectionWithoutCrc.size + 4)
        System.arraycopy(sectionWithoutCrc, 0, out, 0, sectionWithoutCrc.size)
        val n = sectionWithoutCrc.size
        out[n] = ((crc ushr 24) and 0xFF).toByte()
        out[n + 1] = ((crc ushr 16) and 0xFF).toByte()
        out[n + 2] = ((crc ushr 8) and 0xFF).toByte()
        out[n + 3] = (crc and 0xFF).toByte()
        return out
    }

    private fun emitSectionPacketLocked(pid: Int, section: ByteArray) {
        val packet = ByteArray(TS_PACKET_SIZE)
        packet.fill(0xFF.toByte())
        val cc = nextContinuityCounterLocked(pid)
        packet[0] = 0x47
        packet[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte() // PUSI = 1
        packet[2] = (pid and 0xFF).toByte()
        packet[3] = (0x10 or (cc and 0x0F)).toByte() // payload only
        packet[4] = 0x00 // pointer_field = 0
        val copyLen = minOf(section.size, TS_PACKET_SIZE - 5)
        System.arraycopy(section, 0, packet, 5, copyLen)
        appendTsPacketLocked(packet)
    }

    private fun emitPesLocked(
        pid: Int,
        streamId: Int,
        payload: ByteArray,
        pts90k: Long,
        includePcr: Boolean,
        randomAccess: Boolean
    ) {
        // 14-byte PES header (9 fixed + 5 PTS)
        val pesHeaderLen = 14
        val totalPesPayloadLen = payload.size + 8 // 3 optional header + 5 PTS
        val pesPacketLength = if (pid == PID_VIDEO || totalPesPayloadLen > 0xFFFF) 0 else totalPesPayloadLen

        val pes = ByteArray(pesHeaderLen + payload.size)
        pes[0] = 0x00
        pes[1] = 0x00
        pes[2] = 0x01
        pes[3] = (streamId and 0xFF).toByte()
        pes[4] = ((pesPacketLength ushr 8) and 0xFF).toByte()
        pes[5] = (pesPacketLength and 0xFF).toByte()
        pes[6] = 0x80.toByte() // Marker bits '10'
        pes[7] = 0x80.toByte() // PTS_DTS_flags = '10' (PTS only)
        pes[8] = 0x05 // PES_header_data_length = 5

        // Encode 33-bit PTS
        pes[9] = (0x21 or (((pts90k ushr 30) and 0x07L).toInt() shl 1)).toByte()
        pes[10] = ((pts90k ushr 22) and 0xFFL).toByte()
        pes[11] = (0x01 or (((pts90k ushr 15) and 0x7FL).toInt() shl 1)).toByte()
        pes[12] = ((pts90k ushr 7) and 0xFFL).toByte()
        pes[13] = (0x01 or ((pts90k and 0x7FL).toInt() shl 1)).toByte()

        System.arraycopy(payload, 0, pes, pesHeaderLen, payload.size)

        var offset = 0
        var firstPacket = true

        while (offset < pes.size) {
            val remaining = pes.size - offset
            val packet = ByteArray(TS_PACKET_SIZE)
            val cc = nextContinuityCounterLocked(pid)

            val needPcr = firstPacket && includePcr
            val needRai = firstPacket && randomAccess
            val minAdaptBytes = when {
                needPcr -> 8 // 1 length + 1 flags + 6 PCR
                needRai -> 2 // 1 length + 1 flags
                else -> 0
            }

            val maxPayloadWithoutStuff = TS_PACKET_SIZE - 4 - minAdaptBytes
            val needsStuffing = remaining < maxPayloadWithoutStuff
            val hasAdaptation = minAdaptBytes > 0 || needsStuffing

            packet[0] = 0x47
            packet[1] = ((if (firstPacket) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()
            packet[3] = ((if (hasAdaptation) 0x30 else 0x10) or (cc and 0x0F)).toByte()

            var writePos = 4
            if (hasAdaptation) {
                val payloadBytesToWrite = minOf(remaining, TS_PACKET_SIZE - 4 - maxOf(1, minAdaptBytes))
                val totalAdaptBytes = TS_PACKET_SIZE - 4 - payloadBytesToWrite
                val adaptFieldLength = totalAdaptBytes - 1
                packet[writePos++] = (adaptFieldLength and 0xFF).toByte()

                if (adaptFieldLength > 0) {
                    var flags = 0
                    if (needRai) flags = flags or 0x40 // random_access_indicator
                    if (needPcr) flags = flags or 0x10 // PCR_flag
                    packet[writePos++] = flags.toByte()

                    var writtenInAdapt = 1
                    if (needPcr) {
                        val pcrBase = pts90k
                        packet[writePos++] = ((pcrBase ushr 25) and 0xFFL).toByte()
                        packet[writePos++] = ((pcrBase ushr 17) and 0xFFL).toByte()
                        packet[writePos++] = ((pcrBase ushr 9) and 0xFFL).toByte()
                        packet[writePos++] = ((pcrBase ushr 1) and 0xFFL).toByte()
                        packet[writePos++] = ((((pcrBase and 0x01L) shl 7) or 0x7EL)).toByte()
                        packet[writePos++] = 0x00
                        writtenInAdapt += 6
                    }
                    val stuffCount = adaptFieldLength - writtenInAdapt
                    for (s in 0 until stuffCount) {
                        packet[writePos++] = 0xFF.toByte()
                    }
                }
            }

            val bytesToCopy = TS_PACKET_SIZE - writePos
            System.arraycopy(pes, offset, packet, writePos, bytesToCopy)
            offset += bytesToCopy
            firstPacket = false

            appendTsPacketLocked(packet)
        }
    }

    private fun nextContinuityCounterLocked(pid: Int): Int {
        return when (pid) {
            PID_PAT -> (ccPat++).and(0x0F)
            PID_PMT -> (ccPmt++).and(0x0F)
            PID_VIDEO -> (ccVideo++).and(0x0F)
            PID_AUDIO -> (ccAudio++).and(0x0F)
            else -> 0
        }
    }

    private fun appendTsPacketLocked(packet: ByteArray) {
        System.arraycopy(packet, 0, chunkBuffer, chunkOffset, TS_PACKET_SIZE)
        chunkOffset += TS_PACKET_SIZE
        if (chunkOffset >= SRT_CHUNK_SIZE) {
            flushChunkLocked()
        }
    }

    private fun flushChunkLocked() {
        if (chunkOffset > 0) {
            val out = chunkBuffer.copyOf(chunkOffset)
            chunkOffset = 0
            val collector = activeUnitCollector
            if (collector != null) {
                collector.add(out)
            }
            onPacketChunk(out)
        }
    }

    private fun ensureAnnexB(bytes: ByteArray): ByteArray {
        if (bytes.size >= 4 &&
            bytes[0] == 0.toByte() &&
            bytes[1] == 0.toByte() &&
            (bytes[2] == 1.toByte() || (bytes[2] == 0.toByte() && bytes[3] == 1.toByte()))
        ) {
            return bytes
        }
        val prefixed = ByteArray(bytes.size + 4)
        prefixed[0] = 0
        prefixed[1] = 0
        prefixed[2] = 0
        prefixed[3] = 1
        System.arraycopy(bytes, 0, prefixed, 4, bytes.size)
        return prefixed
    }

    private fun containsConfigPrefix(frame: ByteArray, config: ByteArray): Boolean {
        if (frame.size < config.size || config.isEmpty()) return false
        for (i in config.indices) {
            if (frame[i] != config[i]) return false
        }
        return true
    }

    /** Convenience helper to copy from MediaCodec ByteBuffer. */
    fun writeVideoBuffer(buffer: ByteBuffer, offset: Int, size: Int, ptsUs: Long, isKeyFrame: Boolean) {
        val bytes = ByteArray(size)
        buffer.position(offset)
        buffer.get(bytes, 0, size)
        writeVideoFrame(bytes, ptsUs, isKeyFrame)
    }
}
