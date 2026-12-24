import Foundation

public struct ChatComputer: Sendable, Identifiable, Equatable {
  public struct Host: Decodable, Sendable, Equatable {
    public struct Permissions: Decodable, Sendable, Equatable {
      public let accessibility: Bool
      public let screenRecording: Bool
    }
    public let status: String
    public let appVersion: String
    public let osVersion: String
    public let lastSeenAt: Date?
    public let permissions: Permissions
  }

  public init(device: ChatRemoteDevice) {
    self.device = device
    host = nil
  }

  fileprivate init(device: ChatRemoteDevice, host: Host) {
    self.device = device
    self.host = host
  }

  public let device: ChatRemoteDevice
  public let host: Host?
  public var id: UUID { device.id }
  public var shared: Bool { device.sharedWithMe == true }
  public var connection: ChatRemoteDevice.Connection? { device.connections.first }
  public var lastSeen: Date? { host?.lastSeenAt ?? connection?.lastSeenAt }
  public var isAndroid: Bool { connection?.resolvedKind == .android }
  public var isMac: Bool { device.software?.product == "desktop" }
  public var needsUpdate: Bool {
    device.supportsTunnelV3 == false || device.serviceSessions == false
  }

  /// The directory can describe an action before presence is known. Only
  /// session(_:) can turn that capability into an authorization target.
  public func supports(_ mode: Mode) -> Bool {
    guard device.supportsTunnelV3 == true, device.serviceSessions == true,
      let connection, !isAndroid
    else { return false }
    return mode == .desktop
      ? connection.supportsRemoteDesktop == true : connection.supportsTerminal == true
  }

  /// Shared hosts do not expose the owner's presence endpoint. The session
  /// endpoint checks live presence and membership when opening the connection.
  public var reachable: Bool { shared || host?.status == "online" }
  public var canOpenDesktop: Bool {
    reachable && supports(.desktop)
  }
  public var supportsResources: Bool {
    !isAndroid && connection != nil && device.supportsTunnelV3 == true
      && device.serviceSessions == true && device.supportsResources == true
  }

  public var canOpenTerminal: Bool {
    reachable && supports(.terminal)
  }

  public enum Access: Sendable, Equatable {
    case ask, denied, partial
    case allowed(until: Date?)
  }

  public func access(at date: Date) -> Access {
    let grants = device.control
    guard !grants.isEmpty else { return .ask }
    if grants.allSatisfy({ $0.action == "deny" }) { return .denied }
    let active = grants.filter { $0.action == "allow" && ($0.expiresAt ?? .distantFuture) > date }
    if active.count == grants.count { return .allowed(until: active.compactMap(\.expiresAt).min()) }
    if !active.isEmpty || grants.contains(where: { $0.action == "deny" }) { return .partial }
    return .ask
  }

  public enum Mode: String, Identifiable, Sendable {
    case desktop, terminal
    public var id: String { rawValue }
  }

  public struct Session: Sendable, Equatable {
    public let deviceID: UUID
    public let connectionID: UUID
    public let mode: Mode

    fileprivate init(deviceID: UUID, connectionID: UUID, mode: Mode) {
      self.deviceID = deviceID
      self.connectionID = connectionID
      self.mode = mode
    }
  }

  public func session(_ mode: Mode) -> Session? {
    guard let connection, mode == .desktop ? canOpenDesktop : canOpenTerminal else { return nil }
    return Session(deviceID: id, connectionID: connection.id, mode: mode)
  }
}

public struct ChatComputerDirectory: Sendable, Equatable {
  public let computers: [ChatComputer]
  public init(devices: [ChatRemoteDevice]) {
    computers = devices.map { ChatComputer(device: $0) }
  }

  public var mine: [ChatComputer] { computers.filter { !$0.shared } }
  public var shared: [ChatComputer] { computers.filter(\.shared) }
  public var used: Int { mine.filter { $0.connection != nil }.count }
  public func full(limit: Int?) -> Bool { limit.map { used >= $0 } ?? false }
}

extension ChatRemoteDevices {
  private struct Allowance: Decodable, Sendable { let computerLimit: Int }

  public func computerLimit() async throws -> Int {
    try await client.request("/api/org", as: Allowance.self).computerLimit
  }

  public func checkComputer(_ computer: ChatComputer) async throws -> ChatComputer {
    guard !computer.shared, let connection = computer.connection else { return computer }
    let host = try await client.request(
      "/api/computer-use/hosts/\(connection.id.uuidString.lowercased())",
      as: ChatComputer.Host.self)
    try Task.checkCancellation()
    return ChatComputer(device: computer.device, host: host)
  }

  /// The renderer receives only the selected host's short-lived Control ticket.
  /// Desktop and Terminal each require separate, single-use authorization.
  public func open(_ session: ChatComputer.Session) async throws -> Data {
    try await client.reverify()
    try Task.checkCancellation()
    return try await openControl(session.connectionID)
  }

  /// The project supplies the immutable host binding. File searches only use the
  /// Control service ticket, never a Desktop or Terminal stream grant.
  public func openProjectFiles(_ project: ChatProject) async throws -> Data {
    guard let connectionID = project.connectionId, project.path?.isEmpty == false else {
      throw APIClientError.invalidURL
    }
    return try await openControl(connectionID)
  }

  /// A device overview is read-only. It never needs a grant for a desktop or a shell.
  public func openResources(_ computer: ChatComputer) async throws -> Data {
    guard computer.reachable, computer.supportsResources, let connection = computer.connection
    else {
      throw APIClientError.invalidURL
    }
    return try await openControl(connection.id, services: ["svc:resources"])
  }

  private func openControl(
    _ connectionID: UUID, services: [String] = ["svc:meta", "svc:fs", "svc:resources"]
  ) async throws -> Data {
    struct Open: Encodable {
      let connectionId: String
      let services: [String]
    }
    let body = Open(connectionId: connectionID.uuidString.lowercased(), services: services)
    return try await client.data(
      "/api/node-tunnel/v3/connect", method: "POST",
      query: [URLQueryItem(name: "service", value: "control")],
      body: JSONEncoder().encode(body)
    ).data
  }

  public func authorizeStream(
    _ session: ChatComputer.Session, sessionID: UUID
  ) async throws -> Data {
    struct Request: Encodable {
      let connectionId: String
      let sessionId: String
      let operation: String
    }
    let request = Request(
      connectionId: session.connectionID.uuidString.lowercased(),
      sessionId: sessionID.uuidString.lowercased(), operation: session.mode.rawValue)
    return try await client.data(
      "/api/node-tunnel/v3/authorize-stream", method: "POST", body: JSONEncoder().encode(request)
    ).data
  }
}
