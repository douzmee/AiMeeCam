import Combine
import Foundation
import Network

/// Represents a PC Hub advertised on the local LAN via mDNS (`_omnicam._tcp.local.`).
public struct DiscoveredHub: Identifiable, Equatable, Hashable {
    public let id: String
    public let name: String
    public let host: String
    public let port: Int
}

/// Discovers OmniCam PC Hubs on the local network via `Network.framework` (`NWBrowser`).
public final class HubDiscoveryBrowser: ObservableObject {
    @Published public private(set) var discoveredHubs: [DiscoveredHub] = []

    private let browserQueue = DispatchQueue(label: "com.omnicam.mdns.browser", qos: .utility)
    private var browser: NWBrowser?
    private var resolvers: [String: NWConnection] = [:]

    public init() {}

    deinit {
        stop()
    }

    public func start() {
        browserQueue.async { [weak self] in
            guard let self, self.browser == nil else { return }
            let params = NWParameters()
            params.includePeerToPeer = true
            let descriptor = NWBrowser.Descriptor.bonjour(
                type: OmniCamProtocolConstants.mdnsServiceType,
                domain: "local."
            )
            let nwBrowser = NWBrowser(for: descriptor, using: params)
            nwBrowser.browseResultsChangedHandler = { [weak self] results, _ in
                self?.handleBrowseResults(results)
            }
            nwBrowser.start(queue: self.browserQueue)
            self.browser = nwBrowser
        }
    }

    public func stop() {
        browserQueue.async { [weak self] in
            guard let self else { return }
            self.browser?.cancel()
            self.browser = nil
            for conn in self.resolvers.values {
                conn.cancel()
            }
            self.resolvers.removeAll()
        }
    }

    private func handleBrowseResults(_ results: Set<NWBrowser.Result>) {
        var activeKeys = Set<String>()

        for result in results {
            guard case let .service(name, _, _, _) = result.endpoint else { continue }
            activeKeys.insert(name)
            if resolvers[name] == nil {
                resolveServiceEndpoint(name: name, endpoint: result.endpoint)
            }
        }

        // Remove hubs that are no longer advertised
        for (key, conn) in resolvers where !activeKeys.contains(key) {
            conn.cancel()
            resolvers.removeValue(forKey: key)
        }
        DispatchQueue.main.async { [weak self] in
            self?.discoveredHubs.removeAll { !activeKeys.contains($0.id) }
        }
    }

    private func resolveServiceEndpoint(name: String, endpoint: NWEndpoint) {
        let tcpParams = NWParameters.tcp
        if let ipOptions = tcpParams.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ipOptions.version = .v4
        }

        let conn = NWConnection(to: endpoint, using: tcpParams)
        resolvers[name] = conn

        conn.stateUpdateHandler = { [weak self, weak conn] state in
            guard let self, let conn else { return }
            switch state {
            case .ready:
                if let remote = conn.currentPath?.remoteEndpoint,
                   case let .hostPort(host, port) = remote
                {
                    let ipString = Self.extractCleanIPv4(from: host)
                    let portInt = Int(port.rawValue)
                    if !ipString.isEmpty {
                        let hub = DiscoveredHub(id: name, name: name, host: ipString, port: portInt)
                        DispatchQueue.main.async { [weak self] in
                            guard let self else { return }
                            if let idx = self.discoveredHubs.firstIndex(where: { $0.id == hub.id }) {
                                self.discoveredHubs[idx] = hub
                            } else {
                                self.discoveredHubs.append(hub)
                            }
                        }
                    }
                }
                conn.cancel()
                self.resolvers.removeValue(forKey: name)

            case .failed, .cancelled:
                self.resolvers.removeValue(forKey: name)

            default:
                break
            }
        }
        conn.start(queue: browserQueue)
    }

    private static func extractCleanIPv4(from host: NWEndpoint.Host) -> String {
        let raw: String
        switch host {
        case .ipv4(let addr):
            raw = "\(addr)"
        case .name(let hostname, _):
            raw = hostname
        case .ipv6(let addr):
            raw = "\(addr)"
        @unknown default:
            return ""
        }
        // Strip interface scope suffix like "%en0" if present
        if let pctIdx = raw.firstIndex(of: "%") {
            return String(raw[..<pctIdx])
        }
        return raw
    }
}
