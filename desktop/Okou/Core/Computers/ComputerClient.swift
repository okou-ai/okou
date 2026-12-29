import Foundation

extension RemoteDeviceDirectory.DevicesElement.ConnectionsElement {
  var isComputer: Bool {
    kind == .desktop || kind == .standalone
  }
}

/// Agent access policy is independent of the signed-in person's stream authorization.
public struct RemoteComputer: Identifiable, Sendable, Equatable {
  public let device: RemoteDeviceDirectory.DevicesElement
  public let connection: RemoteDeviceDirectory.DevicesElement.ConnectionsElement
  private let isLocal: Bool
  let lastAccessedAt: Date?
  public var id: String { device.id }
  public var name: String { device.displayName }
  public var shared: Bool { device.sharedWithMe == true }
  public var isMac: Bool { device.software?.product == .desktop }
  public var supportsDesktop: Bool {
    !isLocal && compatible && connection.supportsRemoteDesktop == true
  }
  public var supportsTerminal: Bool { compatible && connection.supportsTerminal == true }
  public var supportsAgent: Bool { supportsTerminal && connection.supportsAgent == true }
  public var supportsResources: Bool { compatible && device.supportsResources == true }
  private var compatible: Bool {
    device.supportsTunnelV3 == true && device.serviceSessions == true
  }

  public init?(_ device: RemoteDeviceDirectory.DevicesElement, localHost: String?) {
    guard let connection = device.connections.first(where: {
      $0.isComputer && UUID(uuidString: $0.id) != nil
    })
    else { return nil }
    self.device = device
    self.connection = connection
    isLocal = device.connections.contains { $0.id == localHost }
    lastAccessedAt = device.lastAccessedAt.flatMap(RemoteDeviceAccessState.parseISO8601)
  }

  public func reachable(_ presence: ComputerPresence?) -> Bool {
    shared || (presence?.id == connection.id && presence?.status == .online)
  }

  public func terminalURL(platform: URL) -> URL? {
    guard supportsTerminal else { return nil }
    return platform.appendingPathComponent("computers").appending(queryItems: [
      URLQueryItem(name: "scope", value: "remote-control"),
      URLQueryItem(name: "terminal", value: connection.id),
      URLQueryItem(name: "sidebar", value: "1"),
    ])
  }
}

public enum ComputerFailure: LocalizedError, Equatable {
  case denied, unsupported, disconnected, invalidVideo, unavailable, agentUnavailable
  case replaced(String)

  public var errorDescription: String? {
    switch self {
    case .denied: "Access denied. Check your workspace and sharing permissions."
    case .unsupported: "Update Okou on the remote computer to use this feature."
    case .disconnected: "The remote connection ended. Check your network and reconnect."
    case .invalidVideo:
      "Couldn’t display the remote screen. Check Screen Recording on that computer."
    case .replaced(let device): "\(device) took control of this desktop."
    case .agentUnavailable: "This session is unavailable. Choose a running session in the Agent panel."
    case .unavailable: "This computer is unavailable. Check that it’s online and try again."
    }
  }
}

public struct ComputerClient: Sendable {
  let api: APIClient
  let version: String
  let helper: URL
  let token: @MainActor @Sendable (Bool) async throws -> String
  let reverify: @MainActor @Sendable () async throws -> Void
  let onAccess: @MainActor @Sendable (String) -> Void

  public init(
    api: APIClient, version: String, helper: URL,
    token: @escaping @MainActor @Sendable (Bool) async throws -> String,
    reverify: @escaping @MainActor @Sendable () async throws -> Void,
    onAccess: @escaping @MainActor @Sendable (String) -> Void
  ) {
    self.api = api
    self.version = version
    self.helper = helper
    self.token = token
    self.reverify = reverify
    self.onAccess = onAccess
  }

  private func request<T: Decodable & Sendable>(
    _ route: ApiRoute, body: JSONValue? = nil, refresh: Bool = false, as: T.Type
  ) async throws -> T {
    try Task.checkCancellation()
    let response = try await api.authenticatedRequest(
      route, body: body, timeout: 15, tokenProvider: { force in try await token(force || refresh) })
    try Task.checkCancellation()
    switch response.status {
    case 200: return try response.decode(T.self)
    case 401, 403: throw ComputerFailure.denied
    case 404, 409: throw ComputerFailure.unavailable
    default: throw ComputerFailure.disconnected
    }
  }

  public func directoryToken() async throws -> String {
    struct RealtimeToken: Decodable { let token: String }
    let result = try await request(ApiRoutes.platformRealtimeJwt, as: RealtimeToken.self)
    guard !result.token.isEmpty else { throw ComputerFailure.unavailable }
    return result.token
  }

  public func computers(localHost: String?) async throws -> [RemoteComputer] {
    let directory = try await request(
      ApiRoutes.remoteDevicesDirectory, as: RemoteDeviceDirectory.self)
    return directory.devices.compactMap { RemoteComputer($0, localHost: localHost) }
  }

  public func presence(_ computer: RemoteComputer) async throws -> ComputerPresence {
    // A shared computer's live presence is checked by connect, never via its owner's endpoint.
    guard !computer.shared else { throw ComputerFailure.denied }
    let id = computer.connection.id
    let result = try await request(ApiRoutes.computerUseHost(hostId: id), as: ComputerPresence.self)
    guard result.id == id else { throw ComputerFailure.denied }
    return result
  }

  enum Purpose: Sendable {
    case desktop, terminal, dashboard
  }

  func offer(for computer: RemoteComputer, purpose: Purpose = .desktop) async throws
    -> ComputerOffer
  {
    let service: String
    let refresh: Bool
    switch purpose {
    case .desktop, .terminal:
      let supported = purpose == .desktop ? computer.supportsDesktop : computer.supportsTerminal
      guard supported else { throw ComputerFailure.unsupported }
      let policy = try await request(
        ApiRoutes.orgReverification, as: OrganizationReverification.self)
      if policy.required { try await reverify() }
      refresh = policy.required
      // Both interactive modes obtain their own stream grant after the handshake.
      service = "svc:meta"
    case .dashboard:
      guard computer.supportsResources else { throw ComputerFailure.unsupported }
      service = "svc:resources"
      refresh = false
    }
    let id = computer.connection.id
    let route = ApiRoutes.nodeV3Connect
    let offer = try await request(
      ApiRoute(method: route.method, path: route.path + "?service=control"),
      body: .object([
        "connectionId": .string(id),
        "services": .array([.string(service)]),
      ]), refresh: refresh, as: ComputerOffer.self)
    guard offer.service == .control, !offer.ticket.isEmpty, offer.target.nodeId == id,
      !offer.target.relayUrls.isEmpty || !offer.target.directAddrs.isEmpty
    else { throw ComputerFailure.denied }
    return offer
  }

  func authorize(host: String, session: UUID, operation: ComputerChannel.Operation) async throws
    -> ComputerStreamGrant
  {
    try await request(
      ApiRoutes.nodeV3AuthorizeStream,
      body: .object([
        "connectionId": .string(host), "sessionId": .string(session.uuidString.lowercased()),
        "operation": .string(operation.rawValue),
      ]), as: ComputerStreamGrant.self)
  }
}
