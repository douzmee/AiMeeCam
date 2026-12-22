import Foundation
import Network

/// Ultra-low-latency Direct Raw H.264 ('OMNI') media transport over Apple's `Network.framework` (`NWConnection`).
///
/// Protocol compatibility with `pc_hub/stream_manager.py` & `mobile_android/.../StreamClient.kt`:
/// - Connects via TCP (`noDelay = true`) to `<hub_ip>:<9100 + slot_id>` (ports 9101..9104).
/// - Sends 17-byte `OMNI` headers + Annex-B H.264 payloads so Python Server auto-detects `OMNI`
///   and decodes in-process with PyAV SLICE 0-frame-delay -> Spout2 RGBA directly.
/// - Enforces an ultra-tight 2-frame queue so Wi-Fi jitter NEVER accumulates progressive latency.
public final class OmniStreamTransport {
    private static let maxQueuedFrames = 2
    private static let congestionIdrThrottleSec: TimeInterval = 0.30
    private static let reconnectDelaySec: TimeInterval = 0.80

    private struct QueuedFrame {
        let packet: Data
        let isKeyOrConfig: Bool
    }

    private let txQueue = DispatchQueue(label: "com.omnicam.stream.tx", qos: .userInteractive)
    private var connection: NWConnection?
    private var isActive: Bool = false
    private var isConnected: Bool = false
    private var isSending: Bool = false
    private var targetHost: String = ""
    private var targetPort: UInt16 = 9101

    private var frameQueue: [QueuedFrame] = []
    private var lastConfigPacket: Data?
    private var lastCongestionIdrTime: TimeInterval = 0
    private var reconnectWorkItem: DispatchWorkItem?

    /// Fired on main queue when the media socket enters `.ready` (triggers immediate IDR keyframe).
    public var onStreamConnected: (() -> Void)?

    /// Fired on main queue when connection state changes.
    public var onStateChanged: ((Bool, String) -> Void)?

    /// Fired when 2-frame queue drops a stale P-frame under congestion so encoder emits a fresh IDR.
    public var onCongestionNeedKeyFrame: (() -> Void)?

    public init() {}

    deinit {
        disconnect()
    }

    // MARK: - Connection Lifecycle

    public func connect(host: String, port: Int) {
        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedHost.isEmpty, port > 0, port <= 65535 else { return }

        txQueue.async { [weak self] in
            guard let self else { return }
            self.targetHost = trimmedHost
            self.targetPort = UInt16(port)
            self.isActive = true
            self.reconnectWorkItem?.cancel()
            self.reconnectWorkItem = nil
            self.openConnectionLocked()
        }
    }

    public func disconnect() {
        txQueue.async { [weak self] in
            guard let self else { return }
            self.isActive = false
            self.reconnectWorkItem?.cancel()
            self.reconnectWorkItem = nil
            self.teardownConnectionLocked()
            self.frameQueue.removeAll()
            self.notifyState(connected: false, message: "Media stream stopped")
        }
    }

    public func flushQueue() {
        txQueue.async { [weak self] in
            self?.frameQueue.removeAll()
        }
    }

    // MARK: - Frame Enqueueing

    /// Wraps an encoded Annex-B H.264 frame in the 17-byte `OMNI` header and queues it for transmission.
    public func enqueueAnnexBFrame(
        annexBData: Data,
        ptsUs: Int64,
        isKeyFrame: Bool,
        isConfig: Bool
    ) {
        guard !annexBData.isEmpty else { return }

        var flags: OmniRawFlags = []
        if isKeyFrame { flags.insert(.keyframe) }
        if isConfig { flags.insert(.config) }

        let packet = OmniRawPacketBuilder.buildPacket(
            payload: annexBData,
            ptsUs: ptsUs,
            flags: flags
        )

        txQueue.async { [weak self] in
            guard let self else { return }
            if isConfig {
                self.lastConfigPacket = packet
            }
            guard self.isActive, self.isConnected else { return }

            let item = QueuedFrame(packet: packet, isKeyOrConfig: isKeyFrame || isConfig)

            if !self.isSending && self.frameQueue.isEmpty {
                self.sendPacketNowLocked(item.packet)
                return
            }

            if self.frameQueue.count < Self.maxQueuedFrames {
                self.frameQueue.append(item)
                return
            }

            // Ultra-tight 2-frame queue full:
            if item.isKeyOrConfig {
                // Fresh IDR keyframe/config clears stale backlog and snaps immediately to live edge
                self.frameQueue.removeAll(keepingCapacity: true)
                self.frameQueue.append(item)
            } else {
                // Drop stale P-frame and trigger a fast IDR keyframe so latency never accumulates
                let now = ProcessInfo.processInfo.systemUptime
                if (now - self.lastCongestionIdrTime) >= Self.congestionIdrThrottleSec {
                    self.lastCongestionIdrTime = now
                    self.onCongestionNeedKeyFrame?()
                }
            }
        }
    }

    // MARK: - Internal NWConnection Management (Runs Exclusively on txQueue)

    private func openConnectionLocked() {
        teardownConnectionLocked()

        guard let nwPort = NWEndpoint.Port(rawValue: targetPort) else {
            notifyState(connected: false, message: "Invalid media port \(targetPort)")
            return
        }

        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true // CRITICAL: TCP_NODELAY for instant 0-frame-delay delivery
        tcpOptions.enableKeepalive = true
        tcpOptions.keepaliveIdle = 5
        tcpOptions.keepaliveInterval = 2
        tcpOptions.keepaliveCount = 3
        tcpOptions.connectionTimeout = 3

        let params = NWParameters(tls: nil, tcp: tcpOptions)
        params.serviceClass = .interactiveVideo

        let conn = NWConnection(host: NWEndpoint.Host(targetHost), port: nwPort, using: params)
        connection = conn

        conn.stateUpdateHandler = { [weak self, weak conn] state in
            guard let self, let conn, self.connection === conn else { return }
            switch state {
            case .ready:
                self.isConnected = true
                self.isSending = false
                self.frameQueue.removeAll(keepingCapacity: true)
                self.notifyState(connected: true, message: "Streaming OMNI-RAW -> \(self.targetHost):\(self.targetPort)")
                if let cfg = self.lastConfigPacket {
                    self.sendPacketNowLocked(cfg)
                }
                DispatchQueue.main.async { [weak self] in
                    self?.onStreamConnected?()
                }

            case .waiting(let err):
                self.isConnected = false
                self.notifyState(connected: false, message: "Media waiting (\(err.localizedDescription))...")
                self.scheduleReconnectLocked()

            case .failed(let err):
                self.isConnected = false
                self.notifyState(connected: false, message: "Media failed (\(err.localizedDescription)); retrying...")
                self.scheduleReconnectLocked()

            case .cancelled:
                self.isConnected = false

            default:
                break
            }
        }

        conn.start(queue: txQueue)
    }

    private func teardownConnectionLocked() {
        isConnected = false
        isSending = false
        if let conn = connection {
            conn.stateUpdateHandler = nil
            conn.cancel()
            connection = nil
        }
    }

    private func scheduleReconnectLocked() {
        guard isActive else { return }
        teardownConnectionLocked()
        reconnectWorkItem?.cancel()

        let work = DispatchWorkItem { [weak self] in
            guard let self, self.isActive else { return }
            self.openConnectionLocked()
        }
        reconnectWorkItem = work
        txQueue.asyncAfter(deadline: .now() + Self.reconnectDelaySec, execute: work)
    }

    private func sendPacketNowLocked(_ data: Data) {
        guard let conn = connection, isConnected else {
            isSending = false
            return
        }
        isSending = true
        conn.send(content: data, completion: .contentProcessed { [weak self, weak conn] error in
            guard let self, let conn, self.connection === conn else { return }
            if error != nil {
                self.isSending = false
                self.scheduleReconnectLocked()
                return
            }

            if !self.frameQueue.isEmpty && self.isConnected && self.isActive {
                let next = self.frameQueue.removeFirst()
                self.sendPacketNowLocked(next.packet)
            } else {
                self.isSending = false
            }
        })
    }

    private func notifyState(connected: Bool, message: String) {
        DispatchQueue.main.async { [weak self] in
            self?.onStateChanged?(connected, message)
        }
    }
}
