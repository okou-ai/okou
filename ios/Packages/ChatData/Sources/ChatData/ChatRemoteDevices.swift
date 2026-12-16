import ChatDomain
import Foundation

public struct ChatRemoteDevice: Decodable, Sendable, Identifiable, Equatable {
  public struct Connection: Decodable, Sendable, Identifiable, Equatable {
    public enum Kind: String, Decodable, Sendable { case desktop, ios }

    public let id: UUID
    public let kind: Kind
    public let displayName: String
    public let lastSeenAt: Date?
  }

  public let id: UUID
  public let displayName: String
  public let accessAllowed: Bool
  public let accessExpiresAt: Date?
  public let connections: [Connection]
  public struct Grant: Decodable, Sendable, Equatable {
    public let service: String?
    public let action: String
    public let expiresAt: Date?
  }

  public let services: [Grant]?
  public let resourcePolicy: Grant?
  public let accessDurations: [String]?

  public var availablePolicies: [ChatRemoteDevices.Policy] {
    let policies = ChatRemoteDevices.Policy.allCases
    guard services != nil, let accessDurations else { return policies }
    return policies.filter { $0 == .denied || accessDurations.contains($0.rawValue) }
  }

  public var control: [Grant] {
    var grants = (services ?? []).filter { $0.service != "forward" }
    if let resourcePolicy { grants.append(resourcePolicy) }
    return grants
  }

  public func permitsRequest(_ action: ChatRemoteDeviceApprovalAction) -> Bool {
    guard let services else {
      return action.service == nil && connections.contains { $0.kind == .ios }
    }
    let grants = action.service == .network ? services.filter { $0.service == "forward" } : control
    return !grants.isEmpty && !grants.contains { $0.action == "deny" }
  }
}

public struct ChatRemoteDevices: Sendable {
  public enum Policy: String, Sendable, CaseIterable, Hashable {
    case always
    case oneHour = "1h"
    case twentyFourHours = "24h"
    case sevenDays = "7d"
    case denied

    fileprivate var body: PolicyBody {
      switch self {
      case .always: PolicyBody(mode: "always")
      case .oneHour: PolicyBody(mode: "for", hours: 1)
      case .twentyFourHours: PolicyBody(mode: "for", hours: 24)
      case .sevenDays: PolicyBody(mode: "for", hours: 168)
      case .denied: PolicyBody(mode: "denied")
      }
    }
  }

  fileprivate struct PolicyBody: Encodable {
    let mode: String
    var hours: Int?
  }
  private struct Directory: Decodable, Sendable { let devices: [ChatRemoteDevice] }
  private struct Create: Encodable {
    let id: UUID
    let displayName: String
  }
  private struct Rename: Encodable { let displayName: String }
  private struct Approval: Encodable { let deviceId: UUID }
  private let client: APIClient

  public init(client: APIClient) { self.client = client }

  public func list() async throws -> [ChatRemoteDevice] {
    try await client.request(
      "/api/remote-devices/directory", headers: ["X-Okou-Service-Access": "1"],
      as: Directory.self
    ).devices
  }

  public func create(id: UUID, displayName: String) async throws {
    try await client.data(
      "/api/remote-devices", method: "POST",
      body: JSONEncoder().encode(Create(id: id, displayName: displayName)))
  }

  public func rename(deviceID: UUID, displayName: String) async throws {
    try await client.data(
      "/api/remote-devices/\(deviceID.uuidString.lowercased())", method: "PATCH",
      body: JSONEncoder().encode(Rename(displayName: displayName)))
  }

  /// Deletes the device together with every connection it holds.
  public func delete(deviceID: UUID) async throws {
    try await client.data(
      "/api/remote-devices/\(deviceID.uuidString.lowercased())", method: "DELETE")
  }

  public func setPolicy(_ policy: Policy, deviceID: UUID) async throws {
    if policy != .denied { try await client.reverify() }
    try await client.data(
      "/api/remote-devices/\(deviceID.uuidString.lowercased())/access", method: "PUT",
      body: JSONEncoder().encode(policy.body))
  }

  private struct ServiceChange: Encodable {
    let service: String
    let action: String
    var expiresIn: String?
    var threadId: UUID?
  }

  private func change(_ body: ServiceChange, deviceID: UUID) async throws {
    if body.action == "allow" || body.action == "approve" { try await client.reverify() }
    try await client.data(
      "/api/remote-devices/\(deviceID.uuidString.lowercased())/service-access", method: "PUT",
      body: JSONEncoder().encode(body))
  }

  public func setControl(_ policy: Policy?, deviceID: UUID) async throws {
    let duration = policy == .denied ? nil : policy?.rawValue
    let action = policy == nil ? "ask" : (policy == .denied ? "deny" : "allow")
    try await change(
      ServiceChange(service: "control", action: action, expiresIn: duration), deviceID: deviceID)
  }

  public func approve(_ action: ChatRemoteDeviceApprovalAction, on device: ChatRemoteDevice)
    async throws
  {
    guard device.id == action.deviceID, device.permitsRequest(action) else {
      throw URLError(.noPermissionsToReadFile)
    }
    if device.services != nil {
      try await change(
        ServiceChange(
          service: action.service == .network ? "forward" : "control", action: "approve",
          threadId: action.threadID),
        deviceID: device.id)
    } else {
      try await approve(deviceID: device.id, threadID: action.threadID)
    }
  }

  public func approve(deviceID: UUID, threadID: UUID) async throws {
    try await client.reverify()
    try await client.data(
      "/api/chat-threads/\(threadID.uuidString.lowercased())/remote-connection-approval",
      method: "POST",
      body: JSONEncoder().encode(Approval(deviceId: deviceID)))
  }
}

public struct ChatRemoteDeviceApprovalAction: Hashable, Sendable {
  public let id: UUID
  public let deviceID: UUID
  public let threadID: UUID
  public let reason: String
  public let callbackPrompt: String?
  public enum Service: Sendable, Hashable { case control, network }
  public let service: Service?

  public static func parse(_ value: String, webURL: URL, threadID: String) -> Self? {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      url.scheme == webURL.scheme, url.host() == webURL.host(), url.port == webURL.port,
      url.user == nil, url.password == nil,
      let originThreadID = UUID(uuidString: threadID),
      var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
    else { return nil }
    let path = url.pathComponents
    guard path.count == 3, path[1] == "chats", UUID(uuidString: path[2]) == originThreadID
    else { return nil }
    components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(
      of: "+", with: "%20")
    let queries = components.queryItems ?? []
    func query(_ name: String) -> String? { queries.first { $0.name == name }?.value }
    let scoped = queries.filter { $0.name == "remoteService" }
    guard scoped.count <= 1, queries.filter({ $0.name == "remoteConnectionApproval" }).count == 1
    else { return nil }
    let service: Service?
    switch query("remoteService") {
    case "control", "exec", "fs", "resources", "desktop": service = .control
    case "network", "forward": service = .network
    case nil where scoped.isEmpty: service = nil
    default: return nil
    }
    guard let deviceID = query("remoteConnectionApproval").flatMap(UUID.init(uuidString:)),
      let actionID = query("actionId").flatMap(UUID.init(uuidString:)),
      let reason = query("reason")?.trimmingCharacters(in: .ecmaScriptWhitespace),
      !reason.isEmpty, reason.utf16.count <= 500
    else { return nil }
    let callback = query("callbackPrompt")
    if queries.contains(where: { $0.name == "callbackPrompt" }) {
      guard let callback, !callback.trimmingCharacters(in: .ecmaScriptWhitespace).isEmpty
      else { return nil }
    }
    let legacyThreadIDs = queries.filter { $0.name == "threadId" }
    if let claim = legacyThreadIDs.first {
      guard callback != nil, legacyThreadIDs.count == 1,
        claim.value.flatMap(UUID.init(uuidString:)) == originThreadID
      else { return nil }
    }
    return Self(
      id: actionID, deviceID: deviceID, threadID: originThreadID, reason: reason,
      callbackPrompt: callback, service: service)
  }
}
