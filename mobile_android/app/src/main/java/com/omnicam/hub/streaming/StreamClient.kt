package com.omnicam.hub.streaming

import android.net.Uri
import android.util.Log
import io.github.thibaultbee.srtdroid.core.enums.SockOpt
import io.github.thibaultbee.srtdroid.core.enums.Transtype
import io.github.thibaultbee.srtdroid.core.models.SrtSocket as SrtNativeSocket
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket as TcpSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency MPEG-TS media transport client supporting:
 * - Raw TCP (`tcp://127.0.0.1:910{slot}` via USB ADB reverse or `tcp://<hub_ip>:910{slot}` over LAN)
 * - SRT Caller (`srt://<hub_ip>:900{slot}?mode=caller&latency=20&transtype=live&streamid=cam_{slot}`)
 *
 * Uses a bounded packet queue on a dedicated sender thread so network jitter never stalls
 * Camera2 or MediaCodec, and automatically reconnects (with SRT -> LAN TCP fallback if needed).
 */
class StreamClient(
    private val onStreamConnected: () -> Unit = {},
    private val onTransportError: (String) -> Unit = {},
    private val onCongestionNeedKeyFrame: () -> Unit = {}
) {
    companion object {
        private const val TAG = "OmniCam.StreamClient"
        // Ultra-tight 2-frame queue (max ~16-33ms at 60fps!) so latency can NEVER accumulate like a 6-frame buffer.
        private const val FRAME_QUEUE_CAPACITY = 2
        private const val TCP_CONNECT_TIMEOUT_MS = 2500
        // 64 KB kernel TCP send buffer prevents Android OS from queuing 100-250ms of stale frames on Wi-Fi hiccups.
        private const val TCP_SEND_BUFFER_BYTES = 64 * 1024
        private const val SRT_SEND_BUFFER_BYTES = 256 * 1024
        private const val SRT_DEFAULT_LATENCY_MS = 20
        private const val SRT_FAILURES_BEFORE_TCP_FALLBACK = 3

        private const val OMNI_HEADER_SIZE = 17
        private const val OMNI_FLAG_KEYFRAME = 0x01
        private const val OMNI_FLAG_CONFIG = 0x02
        private const val OMNI_FLAG_HEVC = 0x04
    }

    data class TargetEndpoint(
        val primaryUrl: String,
        val fallbackTcpUrl: String? = null
    )

    private val frameQueue = ArrayBlockingQueue<MuxedAccessUnit>(FRAME_QUEUE_CAPACITY)
    private val running = AtomicBoolean(false)

    @Volatile
    private var activeEndpoint: TargetEndpoint? = null

    @Volatile
    private var forceReconnect = false

    @Volatile
    private var paused = false

    @Volatile
    private var lastConfigPacket: ByteArray? = null

    @Volatile
    private var lastCongestionIdrMs: Long = 0L

    private var senderThread: Thread? = null
    private var tcpSocket: TcpSocket? = null
    private var tcpOut: OutputStream? = null
    private var srtSocket: SrtNativeSocket? = null

    /**
     * Switches or starts streaming to [primaryUrl] (with optional [fallbackTcpUrl] if SRT is blocked).
     * Pass [forceReset] = true on reconnect / USB replug so stale TCP/SRT sockets are always closed cleanly.
     */
    fun connectTo(primaryUrl: String, fallbackTcpUrl: String? = null, forceReset: Boolean = false) {
        val cleaned = primaryUrl.trim()
        if (cleaned.isEmpty()) return

        val next = TargetEndpoint(cleaned, fallbackTcpUrl?.trim()?.takeIf { it.isNotEmpty() })
        val changed = activeEndpoint != next
        activeEndpoint = next
        paused = false

        if (changed || forceReset) {
            forceReconnect = true
            frameQueue.clear()
            closeSocketsQuietly()
        }

        if (running.compareAndSet(false, true)) {
            senderThread = Thread({ runSenderLoop() }, "OmniCam-StreamTx").apply { start() }
        }
    }

    /** Discards any queued frames from a previous resolution/FPS/codec configuration cleanly. */
    fun flushQueue() {
        frameQueue.clear()
    }

    /** Closes any stale media socket immediately (e.g., when USB is unplugged or WS drops). */
    fun disconnectMedia() {
        paused = true
        forceReconnect = true
        frameQueue.clear()
        closeSocketsQuietly()
    }

    fun setPaused(pause: Boolean) {
        paused = pause
        if (pause) {
            frameQueue.clear()
            closeSocketsQuietly()
        } else {
            forceReconnect = true
        }
    }

    /**
     * Enqueues a complete, atomic MPEG-TS [MuxedAccessUnit] (e.g., an entire IDR keyframe with
     * PAT+PMT+SPS/PPS or a complete P-frame/audio frame).
     *
     * CRITICAL: Never splits or flushes mid-IDR! If the queue is full during congestion:
     * - Non-keyframes are dropped cleanly without corrupting any in-flight IDR.
     * - A new IDR keyframe clears stale older frames ahead of it and enters atomically so the
     *   receiver snaps cleanly to the live edge.
     */
    fun enqueueAccessUnit(unit: MuxedAccessUnit) {
        if (!running.get() || paused || activeEndpoint == null || unit.chunks.isEmpty()) return
        if (frameQueue.offer(unit)) return

        if (unit.isKeyFrame) {
            // Fresh complete IDR keyframe: discard stale backlog and jump cleanly to live edge
            frameQueue.clear()
            frameQueue.offer(unit)
        }
        // Else: drop this stale non-keyframe rather than corrupting any queued keyframe
    }

    /**
     * Enqueues a raw H.264/HEVC Annex-B frame wrapped in the 17-byte 'OMNI' zero-container header
     * for Iriun-grade ultra-low-latency direct TCP transmission (`rawtcp://`).
     *
     * Sent as a single contiguous `ByteArray` in ONE `out.write()` syscall (zero MPEG-TS, zero chunking).
     */
    fun enqueueRawFrame(
        nalBytes: ByteArray,
        ptsUs: Long,
        isKeyFrame: Boolean,
        isConfig: Boolean,
        isHevc: Boolean
    ) {
        if (nalBytes.isEmpty()) return
        val packet = buildOmniPacket(nalBytes, ptsUs, isKeyFrame, isConfig, isHevc)
        if (isConfig) {
            lastConfigPacket = packet
        }
        if (!running.get() || paused || activeEndpoint == null) return

        val unit = MuxedAccessUnit(
            chunks = listOf(packet),
            isKeyFrame = isKeyFrame || isConfig,
            isAudio = false
        )
        if (frameQueue.offer(unit)) return

        if (isKeyFrame || isConfig) {
            frameQueue.clear()
            frameQueue.offer(unit)
        } else {
            // Queue congested during brief Wi-Fi hiccup: drop stale P-frame and trigger an IDR
            // so the receiver snaps straight back to the live edge without accumulating delay!
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastCongestionIdrMs >= 300L) {
                lastCongestionIdrMs = nowMs
                onCongestionNeedKeyFrame()
            }
        }
    }

    private fun buildOmniPacket(
        payload: ByteArray,
        ptsUs: Long,
        isKeyFrame: Boolean,
        isConfig: Boolean,
        isHevc: Boolean
    ): ByteArray {
        val len = payload.size
        val out = ByteArray(OMNI_HEADER_SIZE + len)
        out[0] = 'O'.code.toByte()
        out[1] = 'M'.code.toByte()
        out[2] = 'N'.code.toByte()
        out[3] = 'I'.code.toByte()
        var flags = 0
        if (isKeyFrame) flags = flags or OMNI_FLAG_KEYFRAME
        if (isConfig) flags = flags or OMNI_FLAG_CONFIG
        if (isHevc) flags = flags or OMNI_FLAG_HEVC
        out[4] = flags.toByte()
        out[5] = ((len ushr 24) and 0xFF).toByte()
        out[6] = ((len ushr 16) and 0xFF).toByte()
        out[7] = ((len ushr 8) and 0xFF).toByte()
        out[8] = (len and 0xFF).toByte()
        out[9] = ((ptsUs ushr 56) and 0xFFL).toByte()
        out[10] = ((ptsUs ushr 48) and 0xFFL).toByte()
        out[11] = ((ptsUs ushr 40) and 0xFFL).toByte()
        out[12] = ((ptsUs ushr 32) and 0xFFL).toByte()
        out[13] = ((ptsUs ushr 24) and 0xFFL).toByte()
        out[14] = ((ptsUs ushr 16) and 0xFFL).toByte()
        out[15] = ((ptsUs ushr 8) and 0xFFL).toByte()
        out[16] = (ptsUs and 0xFFL).toByte()
        System.arraycopy(payload, 0, out, OMNI_HEADER_SIZE, len)
        return out
    }

    /** Legacy helper for single-chunk enqueueing. */
    fun enqueueChunk(chunk: ByteArray) {
        enqueueAccessUnit(MuxedAccessUnit(chunks = listOf(chunk), isKeyFrame = false, isAudio = false))
    }

    fun stop() {
        running.set(false)
        paused = true
        frameQueue.clear()
        closeSocketsQuietly()
        try {
            senderThread?.interrupt()
            senderThread?.join(800)
        } catch (_: Exception) {
        }
        senderThread = null
    }

    private fun runSenderLoop() {
        var consecutiveSrtFailures = 0

        while (running.get()) {
            val endpoint = activeEndpoint
            if (paused || endpoint == null) {
                try {
                    Thread.sleep(150)
                } catch (_: InterruptedException) {
                }
                continue
            }

            val useFallbackTcp = endpoint.primaryUrl.startsWith("srt://", ignoreCase = true) &&
                endpoint.fallbackTcpUrl != null &&
                consecutiveSrtFailures >= SRT_FAILURES_BEFORE_TCP_FALLBACK

            val targetUrl = if (useFallbackTcp) endpoint.fallbackTcpUrl!! else endpoint.primaryUrl
            forceReconnect = false

            val connected = try {
                if (targetUrl.startsWith("srt://", ignoreCase = true)) {
                    openSrtSocket(targetUrl)
                } else {
                    openTcpSocket(targetUrl)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Stream connect failed ($targetUrl): ${t.message}")
                false
            }

            if (!connected) {
                if (targetUrl.startsWith("srt://", ignoreCase = true)) {
                    consecutiveSrtFailures++
                    if (consecutiveSrtFailures == SRT_FAILURES_BEFORE_TCP_FALLBACK && endpoint.fallbackTcpUrl != null) {
                        Log.w(TAG, "SRT failed $consecutiveSrtFailures times; falling back to LAN TCP (${endpoint.fallbackTcpUrl})")
                        onTransportError("SRT UDP blocked or unreachable; switched media stream to LAN TCP.")
                    }
                }
                closeSocketsQuietly()
                sleepQuietly(1000L)
                continue
            }

            consecutiveSrtFailures = 0
            frameQueue.clear()
            Log.i(TAG, "Media stream connected -> $targetUrl")
            // If using ultra-low-latency rawtcp://, immediately push cached SPS/PPS before the first IDR
            if (targetUrl.startsWith("rawtcp://", ignoreCase = true)) {
                lastConfigPacket?.let { cfgPkt ->
                    sendChunk(cfgPkt)
                }
            }
            onStreamConnected()

            // Drain whole frames until disconnected, paused, or endpoint swapped
            while (running.get() && !paused && !forceReconnect) {
                val unit = try {
                    frameQueue.poll(250, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue

                var ok = true
                for (chunk in unit.chunks) {
                    if (!running.get() || paused || forceReconnect) {
                        ok = false
                        break
                    }
                    if (!sendChunk(chunk)) {
                        ok = false
                        break
                    }
                }
                if (!ok && running.get() && !paused && !forceReconnect) {
                    Log.w(TAG, "Stream write failed on $targetUrl; reconnecting...")
                    break
                }
            }

            closeSocketsQuietly()
            if (running.get() && !paused && !forceReconnect) {
                sleepQuietly(600L)
            }
        }
    }

    private fun openTcpSocket(url: String): Boolean {
        return try {
            val normalizedUrl = if (url.startsWith("rawtcp://", ignoreCase = true)) {
                "tcp://" + url.substring("rawtcp://".length)
            } else {
                url
            }
            val uri = Uri.parse(normalizedUrl)
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
            val port = uri.port.takeIf { it in 1..65535 } ?: return false

            val sock = TcpSocket()
            sock.tcpNoDelay = true
            sock.sendBufferSize = TCP_SEND_BUFFER_BYTES
            sock.soTimeout = TCP_CONNECT_TIMEOUT_MS
            sock.connect(InetSocketAddress(host, port), TCP_CONNECT_TIMEOUT_MS)
            tcpSocket = sock
            tcpOut = sock.getOutputStream()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "TCP connect failed ($url): ${t.message}")
            false
        }
    }

    private fun openSrtSocket(url: String): Boolean {
        return try {
            val uri = Uri.parse(url)
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
            val port = uri.port.takeIf { it in 1..65535 } ?: return false
            val latencyMs = uri.getQueryParameter("latency")?.toIntOrNull() ?: SRT_DEFAULT_LATENCY_MS
            val streamId = uri.getQueryParameter("streamid")

            val srt = SrtNativeSocket()
            try {
                srt.setSockFlag(SockOpt.TRANSTYPE, Transtype.LIVE)
                srt.setSockFlag(SockOpt.PAYLOADSIZE, MpegTsMuxer.SRT_CHUNK_SIZE)
                srt.setSockFlag(SockOpt.LATENCY, latencyMs)
                srt.setSockFlag(SockOpt.CONNTIMEO, TCP_CONNECT_TIMEOUT_MS)
                srt.setSockFlag(SockOpt.TLPKTDROP, true)
                srt.setSockFlag(SockOpt.NAKREPORT, false)
                srt.setSockFlag(SockOpt.SNDBUF, SRT_SEND_BUFFER_BYTES)
                if (!streamId.isNullOrBlank()) {
                    srt.setSockFlag(SockOpt.STREAMID, streamId)
                }
                srt.connect(host, port)
                srtSocket = srt
                true
            } catch (t: Throwable) {
                Log.w(TAG, "SRT connect failed ($host:$port): ${t.message}")
                try {
                    srt.close()
                } catch (_: Throwable) {
                }
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SRT init failed ($url): ${t.message}")
            false
        }
    }

    private fun sendChunk(chunk: ByteArray): Boolean {
        return try {
            val out = tcpOut
            val srt = srtSocket
            when {
                out != null -> {
                    out.write(chunk)
                    out.flush()
                    true
                }
                srt != null -> {
                    // SRT live mode requires <= 1316 bytes per send call
                    var offset = 0
                    while (offset < chunk.size) {
                        val len = minOf(MpegTsMuxer.SRT_CHUNK_SIZE, chunk.size - offset)
                        val slice = if (offset == 0 && len == chunk.size) chunk else chunk.copyOfRange(offset, offset + len)
                        srt.send(slice)
                        offset += len
                    }
                    true
                }
                else -> false
            }
        } catch (e: Exception) {
            Log.w(TAG, "sendChunk error: ${e.message}")
            false
        }
    }

    private fun closeSocketsQuietly() {
        try {
            tcpOut?.close()
        } catch (_: Exception) {
        }
        tcpOut = null

        try {
            tcpSocket?.close()
        } catch (_: Exception) {
        }
        tcpSocket = null

        try {
            srtSocket?.close()
        } catch (_: Exception) {
        }
        srtSocket = null
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
