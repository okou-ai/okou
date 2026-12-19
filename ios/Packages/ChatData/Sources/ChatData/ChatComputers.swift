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

  public let device: ChatRemoteDevice
  public let host: Host?
  public var id: UUID { device.id }
  public var shared: Bool { device.sharedWithMe == true }
  public var connection: ChatRemoteDevice.Connection? { device.connections.first }
  public var lastSeen: Date? { host?.lastSeenAt ?? connection?.lastSeenAt }
  public var isMac: Bool { device.software?.product == "desktop" }
  public var needsUpdate: Bool {
    device.desktopUpdateRequired == true
      || (device.tunnelV3Enabled == true
        && (device.supportsTunnelV3 != true || device.serviceSessions != true))
  }

  /// Shared hosts do not expose the owner's presence endpoint. The session
  /// endpoint checks live presence and membership when opening the connection.
  public var reachable: Bool { shared || host?.status == "online" }
  public var canOpenDesktop: Bool {
    reachable && !needsUpdate && connection?.supportsRemoteDesktop == true
  }
  public var canOpenTerminal: Bool {
    reachable && connection?.supportsTerminal == true
      && (device.tunnelV3Enabled != true
        || (device.supportsTunnelV3 == true && device.serviceSessions == true))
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
    public let connectionID: UUID
    public let mode: Mode
    public let usesV3: Bool

    fileprivate init(connectionID: UUID, mode: Mode, usesV3: Bool) {
      self.connectionID = connectionID
      self.mode = mode
      self.usesV3 = usesV3
    }
  }

  public func session(_ mode: Mode) -> Session? {
    guard let connection, mode == .desktop ? canOpenDesktop : canOpenTerminal else { return nil }
    return Session(connectionID: connection.id, mode: mode, usesV3: device.tunnelV3Enabled == true)
  }
}

public struct ChatComputerDirectory: Sendable, Equatable {
  public let computers: [ChatComputer]
  public let limit: Int?
  public var mine: [ChatComputer] { computers.filter { !$0.shared } }
  public var shared: [ChatComputer] { computers.filter(\.shared) }
  public var used: Int { mine.filter { $0.connection != nil }.count }
  public var full: Bool { limit.map { used >= $0 } ?? false }
}

extension ChatRemoteDevices {
  private struct Allowance: Decodable, Sendable { let computerLimit: Int? }

  /// Individual host lookups can fail independently of directory membership.
  /// Bound fan-out and retain the directory order even on slow connections.
  public func computers(for devices: [ChatRemoteDevice]) async throws -> ChatComputerDirectory {
    async let allowance = try? client.request("/api/org", as: Allowance.self)
    let computers = try await withThrowingTaskGroup(of: ChatComputer.self) { group in
      var entries: [UUID: ChatComputer] = [:]
      for (index, device) in devices.enumerated() {
        try Task.checkCancellation()
        if index >= 4, let entry = try await group.next() { entries[entry.id] = entry }
        group.addTask {
          guard device.sharedWithMe != true, let connection = device.connections.first else {
            return ChatComputer(device: device, host: nil)
          }
          let host = try? await client.request(
            "/api/computer-use/hosts/\(connection.id.uuidString.lowercased())",
            as: ChatComputer.Host.self)
          try Task.checkCancellation()
          return ChatComputer(device: device, host: host)
        }
      }
      for try await entry in group { entries[entry.id] = entry }
      return devices.compactMap { entries[$0.id] }
    }
    let limit = await allowance?.computerLimit
    try Task.checkCancellation()
    return ChatComputerDirectory(computers: computers, limit: limit)
  }

  private struct Open: Encodable {
    let connectionId: String
    var services: [String]?
  }

  /// The local renderer gets only this session's short-lived tunnel credentials.
  /// It never receives the account token or chooses an API path or a target.
  public func open(_ session: ChatComputer.Session) async throws -> Data {
    try await client.reverify()
    try Task.checkCancellation()
    let id = session.connectionID.uuidString.lowercased()
    if session.usesV3 {
      return try await client.data(
        "/api/node-tunnel/v3/connect", method: "POST",
        query: [URLQueryItem(name: "service", value: "control")],
        body: JSONEncoder().encode(
          Open(connectionId: id, services: ["svc:meta", "svc:fs", "svc:resources"]))
      ).data
    }
    let body = try JSONEncoder().encode(Open(connectionId: id))
    switch session.mode {
    case .desktop:
      return try await client.data(
        "/api/node-tunnel/desktop", method: "POST",
        query: [URLQueryItem(name: "screen", value: "native")], body: body
      ).data
    case .terminal:
      return try await client.data("/api/node-tunnel/terminal", method: "POST", body: body).data
    }
  }

  public func pair(_ session: ChatComputer.Session, sessionID: UUID) async throws -> Data {
    struct Pair: Encodable {
      let connectionId: String
      let sessionId: String
      let operation: String
      let transport = "iroh"
    }
    guard session.usesV3 else { throw APIClientError.invalidResponse }
    let body = Pair(
      connectionId: session.connectionID.uuidString.lowercased(),
      sessionId: sessionID.uuidString.lowercased(), operation: session.mode.rawValue)
    return try await client.data(
      "/api/node-tunnel/pair-stream", method: "POST", body: JSONEncoder().encode(body)
    ).data
  }
}
