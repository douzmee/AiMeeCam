import Foundation
import UIKit

/// Callbacks delivered on the main queue from `HubControlClient`.
public protocol HubControlClientDelegate: AnyObject {
    func hubClient(_ client: HubControlClient, didChangeState connected: Bool, statusText: String)
    func hubClient(_ client: HubControlClient, didReceiveWelcome welcome: HubWelcomePayload)
    func hubClient(_ client: HubControlClient, didReceiveTally tally: TallyStatePayload)
    func hubClient(_ client: HubControlClient, didReceiveCameraControl control: CameraControlPayload, messageId: String)
    func hubClient(_ client: HubControlClient, didReceiveTapToFocus cmd: TapToFocusPayload, messageId: String)
    func hubClient(_ client: HubControlClient, didReceivePowerControl power: PowerControlPayload, messageId: String)
    func hubClient(_ client: HubControlClient, didReceiveStreamConfig config: StreamConfigPayload, messageId: String)
    func hubClient(_ client: HubControlClient, didReceiveTransportSwitch cmd: TransportSwitchPayload, messageId: String)
    func hubClient(_ client: HubControlClient, didReceiveError code: String, message: String)
}

/// Bidirectional OmniCam Protocol v1.0 WebSocket Control Client (`ws://<hub_ip>:<port>/ws/device`).
///
/// Mirrors `mobile_android/.../WebSocketControlClient.kt`:
/// - Sends `device_hello` (`platform: "ios"`) on connect to register CAM 1–4 in PC Hub & Desktop Launcher.
/// - Exchanges `heartbeat` / `heartbeat_ack` every 2s (measuring RTT latency) and auto-reconnects on timeout.
/// - Dispatches 1 Hz `telemetry` and bidirectional `client_settings_sync` updates.
public final class HubControlClient: NSObject {
    private static let heartbeatIntervalSec: TimeInterval = 2.0
    private static let maxMissedHeartbeats = 3
    private static let deviceIdDefaultsKey = "omnicam_ios_persistent_device_id"

    public weak var delegate: HubControlClientDelegate?
    public var capabilitiesProvider: (() -> DeviceCapabilities)?

    public let deviceId: String
    private let deviceName: String
    private let osVersion: String
    public private(set) var assignedSlotId: Int?
    public private(set) var isConnected: Bool = false
    public private(set) var latencyMs: Int = 0

    private let workQueue = DispatchQueue(label: "com.omnicam.ws.control", qos: .utility)
    private lazy var urlSession: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 5
        cfg.waitsForConnectivity = false
        return URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
    }()

    private var webSocketTask: URLSessionWebSocketTask?
    private var shouldRun: Bool = false
    private var targetHost: String = ""
    private var targetPort: Int = OmniCamProtocolConstants.defaultControlPort
    private var preferredSlotId: Int = 1

    private var missedHeartbeats: Int = 0
    private var heartbeatTimer: DispatchSourceTimer?
    private var reconnectWorkItem: DispatchWorkItem?

    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()

    public init(deviceName: String = "iPhone", osVersion: String = "16.0") {
        self.deviceId = Self.loadOrCreateDeviceId()
        self.deviceName = deviceName
        self.osVersion = osVersion
        super.init()
    }

    deinit {
        disconnect()
    }

    // MARK: - Connection Lifecycle

    public func connect(host: String, port: Int, preferredSlot: Int) {
        let cleanHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanHost.isEmpty, port > 0, port <= 65535 else {
            notifyState(connected: false, text: "Enter Hub IP address")
            return
        }

        workQueue.async { [weak self] in
            guard let self else { return }
            self.targetHost = cleanHost
            self.targetPort = port
            self.preferredSlotId = max(1, min(4, preferredSlot))
            self.shouldRun = true
            self.reconnectWorkItem?.cancel()
            self.reconnectWorkItem = nil
            self.openSocketLocked()
        }
    }

    public func disconnect() {
        workQueue.async { [weak self] in
            guard let self else { return }
            self.shouldRun = false
            self.reconnectWorkItem?.cancel()
            self.reconnectWorkItem = nil
            self.closeSocketLocked(reason: "User stopped stream")
            self.assignedSlotId = nil
            self.notifyState(connected: false, text: "Offline")
        }
    }

    // MARK: - Outbound Protocol Messages

    public func sendTelemetry(_ payload: TelemetryPayload) {
        workQueue.async { [weak self] in
            guard let self, self.isConnected else { return }
            self.sendEnvelopeLocked(type: OmniMessageTypes.telemetry, payload: payload)
        }
    }

    public func sendClientSettingsSync(stream: StreamConfigPayload, camera: CameraControlPayload) {
        workQueue.async { [weak self] in
            guard let self, self.isConnected else { return }
            let payload = ClientSettingsSyncPayload(stream: stream, camera: camera)
            self.sendEnvelopeLocked(type: OmniMessageTypes.clientSettingsSync, payload: payload)
        }
    }

    public func sendCommandAck(ackId: String, status: String = "ok") {
        workQueue.async { [weak self] in
            guard let self, self.isConnected else { return }
            self.sendEnvelopeLocked(type: OmniMessageTypes.commandAck, payload: CommandAckPayload(ackId: ackId, status: status))
        }
    }

    public func sendError(code: String, message: String, refId: String? = nil) {
        workQueue.async { [weak self] in
            guard let self, self.isConnected else { return }
            self.sendEnvelopeLocked(type: OmniMessageTypes.error, payload: ErrorPayload(refId: refId, code: code, message: message))
        }
    }

    // MARK: - Internal Socket Operations (Runs Exclusively on workQueue)

    private func openSocketLocked() {
        closeSocketLocked(reason: "Reconnecting")

        let urlString = "ws://\(targetHost):\(targetPort)/ws/device"
        guard let url = URL(string: urlString) else {
            notifyState(connected: false, text: "Invalid Hub URL (\(targetHost):\(targetPort))")
            return
        }

        notifyState(connected: false, text: "Connecting \(targetHost):\(targetPort)...")
        let task = urlSession.webSocketTask(with: url)
        webSocketTask = task
        task.resume()
        receiveNextMessageLocked(task: task)
    }

    private func closeSocketLocked(reason: String) {
        stopHeartbeatTimerLocked()
        isConnected = false
        if let task = webSocketTask {
            webSocketTask = nil
            task.cancel(with: .normalClosure, reason: reason.data(using: .utf8))
        }
    }

    private func scheduleReconnectLocked() {
        guard shouldRun else { return }
        closeSocketLocked(reason: "Retry")
        notifyState(connected: false, text: "Reconnecting to \(targetHost):\(targetPort)...")

        reconnectWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.shouldRun else { return }
            self.openSocketLocked()
        }
        reconnectWorkItem = work
        workQueue.asyncAfter(deadline: .now() + 1.5, execute: work)
    }

    private func sendDeviceHelloLocked() {
        let caps = capabilitiesProvider?() ?? DeviceCapabilities()

        let hello = DeviceHelloPayload(
            deviceId: deviceId,
            deviceName: deviceName,
            platform: "ios",
            osVersion: osVersion,
            appVersion: OmniCamProtocolConstants.appVersion,
            connectionType: "wifi",
            preferredSlotId: assignedSlotId ?? preferredSlotId,
            lanIp: Self.getLocalWiFiIPv4(),
            capabilities: caps
        )
        sendEnvelopeLocked(type: OmniMessageTypes.deviceHello, payload: hello)
    }

    private func sendEnvelopeLocked<T: Codable>(type: String, payload: T) {
        guard let task = webSocketTask else { return }
        let env = ProtocolEnvelope(type: type, payload: payload, slotId: assignedSlotId)
        guard let data = try? encoder.encode(env),
              let jsonText = String(data: data, encoding: .utf8)
        else { return }

        task.send(.string(jsonText)) { [weak self, weak task] error in
            guard let self, let task else { return }
            if error != nil {
                self.workQueue.async {
                    guard self.webSocketTask === task else { return }
                    self.scheduleReconnectLocked()
                }
            }
        }
    }

    private func receiveNextMessageLocked(task: URLSessionWebSocketTask) {
        task.receive { [weak self, weak task] result in
            guard let self, let task else { return }
            self.workQueue.async {
                guard self.webSocketTask === task else { return }
                switch result {
                case .success(let message):
                    switch message {
                    case .string(let text):
                        self.handleIncomingTextLocked(text)
                    case .data(let data):
                        if let text = String(data: data, encoding: .utf8) {
                            self.handleIncomingTextLocked(text)
                        }
                    @unknown default:
                        break
                    }
                    self.receiveNextMessageLocked(task: task)

                case .failure:
                    self.scheduleReconnectLocked()
                }
            }
        }
    }

    private func handleIncomingTextLocked(_ text: String) {
        guard let data = text.data(using: .utf8),
              let header = try? decoder.decode(ProtocolEnvelopeHeader.self, from: data)
        else { return }

        let msgId = header.id ?? ""

        switch header.type {
        case OmniMessageTypes.hubWelcome:
            if let env = try? decoder.decode(ProtocolEnvelope<HubWelcomePayload>.self, from: data) {
                let welcome = env.payload
                assignedSlotId = welcome.assigned_slot_id
                notifyState(connected: true, text: "CAM \(welcome.assigned_slot_id) • WIFI")
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceiveWelcome: welcome)
                }
            }

        case OmniMessageTypes.heartbeatAck:
            if let env = try? decoder.decode(ProtocolEnvelope<HeartbeatAckPayload>.self, from: data) {
                missedHeartbeats = 0
                let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
                latencyMs = max(0, min(9999, Int(nowMs - env.payload.client_time_ms)))
            }

        case OmniMessageTypes.heartbeat:
            if let env = try? decoder.decode(ProtocolEnvelope<HeartbeatPayload>.self, from: data) {
                let ack = HeartbeatAckPayload(
                    clientTimeMs: env.payload.client_time_ms,
                    serverTimeMs: Int64(Date().timeIntervalSince1970 * 1000)
                )
                sendEnvelopeLocked(type: OmniMessageTypes.heartbeatAck, payload: ack)
            }

        case OmniMessageTypes.tallyState:
            if let env = try? decoder.decode(ProtocolEnvelope<TallyStatePayload>.self, from: data) {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceiveTally: env.payload)
                }
            }

        case OmniMessageTypes.cameraControl:
            if let env = try? decoder.decode(ProtocolEnvelope<CameraControlPayload>.self, from: data) {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceiveCameraControl: env.payload, messageId: msgId)
                }
            }

        case OmniMessageTypes.tapToFocus:
            if let env = try? decoder.decode(ProtocolEnvelope<TapToFocusPayload>.self, from: data) {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceiveTapToFocus: env.payload, messageId: msgId)
                }
            }

        case OmniMessageTypes.powerControl:
            if let env = try? decoder.decode(ProtocolEnvelope<PowerControlPayload>.self, from: data) {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceivePowerControl: env.payload, messageId: msgId)
                }
            }

        case OmniMessageTypes.streamConfig:
            if let env = try? decoder.decode(ProtocolEnvelope<StreamConfigPayload>.self, from: data) {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceiveStreamConfig: env.payload, messageId: msgId)
                }
            }

        case OmniMessageTypes.audioConfig:
            sendEnvelopeLocked(type: OmniMessageTypes.commandAck, payload: CommandAckPayload(ackId: msgId, status: "ok"))

        case OmniMessageTypes.transportSwitch:
            if let env = try? decoder.decode(ProtocolEnvelope<TransportSwitchPayload>.self, from: data) {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceiveTransportSwitch: env.payload, messageId: msgId)
                }
            }

        case OmniMessageTypes.error:
            if let env = try? decoder.decode(ProtocolEnvelope<ErrorPayload>.self, from: data) {
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    self.delegate?.hubClient(self, didReceiveError: env.payload.code, message: env.payload.message)
                }
            }

        default:
            break
        }
    }

    // MARK: - Heartbeat Timer

    private func startHeartbeatTimerLocked() {
        stopHeartbeatTimerLocked()
        missedHeartbeats = 0

        let timer = DispatchSource.makeTimerSource(queue: workQueue)
        timer.schedule(deadline: .now() + Self.heartbeatIntervalSec, repeating: Self.heartbeatIntervalSec)
        timer.setEventHandler { [weak self] in
            guard let self, self.isConnected else { return }
            self.missedHeartbeats += 1
            if self.missedHeartbeats > Self.maxMissedHeartbeats {
                self.scheduleReconnectLocked()
                return
            }
            self.sendEnvelopeLocked(type: OmniMessageTypes.heartbeat, payload: HeartbeatPayload())
        }
        timer.resume()
        heartbeatTimer = timer
    }

    private func stopHeartbeatTimerLocked() {
        heartbeatTimer?.cancel()
        heartbeatTimer = nil
    }

    private func notifyState(connected: Bool, text: String) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.delegate?.hubClient(self, didChangeState: connected, statusText: text)
        }
    }

    // MARK: - Device Identity & Local IPv4 Helpers

    private static func loadOrCreateDeviceId() -> String {
        let defaults = UserDefaults.standard
        if let existing = defaults.string(forKey: deviceIdDefaultsKey), !existing.isEmpty {
            return existing
        }
        let suffix = String(UUID().uuidString.prefix(6)).lowercased()
        let created = "ios-iphone-\(suffix)"
        defaults.set(created, forKey: deviceIdDefaultsKey)
        return created
    }

    public static func getLocalWiFiIPv4() -> String? {
        var address: String?
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else { return nil }
        defer { freeifaddrs(ifaddr) }

        for ptr in sequence(first: firstAddr, next: { $0.pointee.ifa_next }) {
            let interface = ptr.pointee
            guard let ifaAddr = interface.ifa_addr else { continue }
            let addrFamily = ifaAddr.pointee.sa_family
            guard addrFamily == UInt8(AF_INET) else { continue }

            let name = String(cString: interface.ifa_name)
            var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(
                ifaAddr,
                socklen_t(ifaAddr.pointee.sa_len),
                &hostname,
                socklen_t(hostname.count),
                nil,
                0,
                NI_NUMERICHOST
            ) == 0 {
                let ip = String(cString: hostname)
                if !ip.hasPrefix("127.") {
                    if name == "en0" {
                        return ip // Prefer primary Wi-Fi interface
                    }
                    if address == nil {
                        address = ip
                    }
                }
            }
        }
        return address
    }
}

// MARK: - URLSessionWebSocketDelegate

extension HubControlClient: URLSessionWebSocketDelegate {
    public func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didOpenWithProtocol protocol: String?
    ) {
        workQueue.async { [weak self] in
            guard let self, self.webSocketTask === webSocketTask else { return }
            self.isConnected = true
            self.missedHeartbeats = 0
            self.sendDeviceHelloLocked()
            self.startHeartbeatTimerLocked()
        }
    }

    public func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
        reason: Data?
    ) {
        workQueue.async { [weak self] in
            guard let self, self.webSocketTask === webSocketTask else { return }
            self.scheduleReconnectLocked()
        }
    }

    public func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didCompleteWithError error: Error?
    ) {
        guard error != nil else { return }
        workQueue.async { [weak self] in
            guard let self, self.webSocketTask === task else { return }
            self.scheduleReconnectLocked()
        }
    }
}


