import ChatDomain
import Foundation

public struct ChatRemoteDevice: Decodable, Sendable, Identifiable, Equatable {
  public struct Connection: Decodable, Sendable, Identifiable, Equatable {
    public enum Kind: String, Decodable, Sendable { case desktop, standalone, android }

    public let id: UUID
    public let kind: Kind
    public let hostKind: Kind?
    public var resolvedKind: Kind { hostKind ?? kind }
    public let displayName: String
    public let lastSeenAt: Date?
    public let supportsTerminal: Bool?
    public let supportsRemoteDesktop: Bool?
  }

  public let id: UUID
  public let displayName: String
  public let connections: [Connection]
  public struct Grant: Decodable, Sendable, Equatable {
    public let service: String?
    public let action: String
    public let expiresAt: Date?
  }

  public let services: [Grant]?
  public let resourcePolicy: Grant?
  public let accessDurations: [String]?
  public struct Software: Decodable, Sendable, Equatable {
    public let product: String
    public let version: String
  }
  public struct Sharing: Decodable, Sendable, Equatable { public let scope: String }
  public let software: Software?
  public let sharedWithMe: Bool?
  public let lastAccessedAt: Date?
  public let sharing: Sharing?
  public let supportsTunnelV3: Bool?
  public let supportsResources: Bool?
  public let serviceSessions: Bool?

  public var availablePolicies: [ChatRemoteDevices.Policy] {
    let policies = ChatRemoteDevices.Policy.allCases
    guard services != nil, let accessDurations else {
      return policies.filter { $0 != .fourteenDays && $0 != .thirtyDays }
    }
    return policies.filter { $0 == .denied || accessDurations.contains($0.rawValue) }
  }

  public var control: [Grant] {
    var grants = (services ?? []).filter { $0.service != "forward" }
    if let resourcePolicy { grants.append(resourcePolicy) }
    return grants
  }

  public func hasNetworkAccess(at date: Date) -> Bool {
    services?.contains {
      $0.service == "forward" && $0.action == "allow" && ($0.expiresAt ?? .distantFuture) > date
    } == true
  }

  private func grants(for action: ChatRemoteDeviceApprovalAction) -> [Grant] {
    guard id == action.deviceID, let services else { return [] }
    return action.service == .network ? services.filter { $0.service == "forward" } : control
  }

  public func permitsRequest(_ action: ChatRemoteDeviceApprovalAction) -> Bool {
    let grants = grants(for: action)
    return !grants.isEmpty && !grants.contains { $0.action == "deny" }
  }

  public func hasAccess(for action: ChatRemoteDeviceApprovalAction, at date: Date) -> Bool {
    let grants = grants(for: action)
    return !grants.isEmpty
      && grants.allSatisfy {
        $0.action == "allow" && ($0.expiresAt ?? .distantFuture) > date
      }
  }
}

public struct ChatRemoteDevices: Sendable {
  public enum Policy: String, Sendable, CaseIterable, Hashable {
    case oneHour = "1h"
    case twentyFourHours = "24h"
    case sevenDays = "7d"
    case fourteenDays = "14d"
    case thirtyDays = "30d"
    case always
    case denied
  }

  private struct Directory: Decodable, Sendable { let devices: [ChatRemoteDevice] }
  private struct Rename: Encodable { let displayName: String }
  let client: APIClient

  public init(client: APIClient) { self.client = client }

  public func list() async throws -> [ChatRemoteDevice] {
    try await client.request(
      "/api/remote-devices/directory", headers: ["X-Okou-Service-Access": "1"],
      as: Directory.self
    ).devices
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
      ServiceChange(service: "control", action: action, expiresIn: duration),
      deviceID: deviceID)
  }

  public func stopNetworkAccess(deviceID: UUID) async throws {
    try await change(ServiceChange(service: "forward", action: "ask"), deviceID: deviceID)
  }

  public func approveBatch(
    _ action: ChatRemoteDeviceApprovalAction, duration: Policy, devices: [ChatRemoteDevice]
  ) async throws {
    struct Body: Encodable {
      let actionId: UUID
      let threadId: UUID
      let items: String
      let callbackPrompt: String
      let expiresIn: String
    }
    guard let batch = action.batch, let prompt = action.callbackPrompt,
      action.choices(in: devices).contains(duration)
    else { throw URLError(.noPermissionsToReadFile) }
    try await client.reverify()
    let body = Body(
      actionId: action.id, threadId: action.threadID, items: batch.encoded,
      callbackPrompt: prompt, expiresIn: duration.rawValue)
    try await client.data(
      "/api/remote-devices/batch-approval", method: "POST", body: JSONEncoder().encode(body))
  }

  public func continuationReceipt(_ action: ChatRemoteDeviceApprovalAction) async throws
    -> ChatInputReceipt?
  {
    let status = try await client.inputStatus(
      threadID: action.threadID.uuidString.lowercased(),
      requestID: action.id.uuidString.lowercased())
    switch status {
    case "unavailable": return nil
    case "rejected": return .rejected
    case "revoked": return .revoked
    case "queued", "consumed", "completed", "failed", "cancelled": return .sent
    default: throw APIClientError.incompatibleData
    }
  }

  public func approve(
    _ action: ChatRemoteDeviceApprovalAction, on device: ChatRemoteDevice,
    duration: Policy = .oneHour
  )
    async throws
  {
    guard action.batch == nil, action.choices(in: [device]).contains(duration)
    else {
      throw URLError(.noPermissionsToReadFile)
    }
    try await change(
      ServiceChange(
        service: action.service == .network ? "forward" : "control", action: "approve",
        expiresIn: duration == .oneHour ? nil : duration.rawValue, threadId: action.threadID),
      deviceID: device.id)
  }
}

public struct ChatRemoteDeviceApprovalAction: Hashable, Sendable {
  public let id: UUID
  public let deviceID: UUID
  public let threadID: UUID
  public let reason: String
  public let callbackPrompt: String?
  public enum Service: String, Sendable, Hashable, Decodable { case control, network }
  public let service: Service?
  public struct Item: Hashable, Sendable, Decodable {
    public let deviceId: UUID
    public let service: Service
    public let reason: String
    public let operations: [String]

    public func grants(on device: ChatRemoteDevice) -> [ChatRemoteDevice.Grant]? {
      let grants =
        service == .network
        ? (device.services ?? []).filter { $0.service == "forward" } : device.control
      let names = Set(grants.map { $0.service ?? "resources" })
      guard names == Set(operations), !grants.contains(where: { $0.action == "deny" })
      else { return nil }
      return grants
    }
  }
  public struct Batch: Hashable, Sendable {
    public let encoded: String
    public let items: [Item]
  }
  public let batch: Batch?

  public func batchGranted(in devices: [ChatRemoteDevice]) -> Bool {
    guard let batch else { return false }
    return batch.items.allSatisfy { item in
      guard let device = devices.first(where: { $0.id == item.deviceId }),
        let grants = item.grants(on: device)
      else { return false }
      return grants.allSatisfy { $0.action == "allow" }
    }
  }

  public func choices(in devices: [ChatRemoteDevice]) -> [ChatRemoteDevices.Policy] {
    guard let batch else {
      guard let device = devices.first(where: { $0.id == deviceID }),
        device.permitsRequest(self), !device.hasAccess(for: self, at: .now)
      else { return [] }
      return device.availablePolicies.filter { $0 != .denied }
    }
    if batchGranted(in: devices) { return [] }
    var choices = ChatRemoteDevices.Policy.allCases.filter { $0 != .denied }
    for item in batch.items {
      guard let device = devices.first(where: { $0.id == item.deviceId }),
        let grants = item.grants(on: device)
      else { return [] }
      if grants.contains(where: { $0.action != "allow" }) {
        choices = choices.filter { device.availablePolicies.contains($0) }
      }
    }
    return choices
  }

  public static func parse(_ value: String, webURL: URL, threadID: String) -> Self? {
    guard let url = URL(string: value, relativeTo: webURL)?.absoluteURL,
      url.scheme == webURL.scheme, url.host() == webURL.host(), url.port == webURL.port,
      url.user == nil, url.password == nil,
      let originThreadID = UUID(uuidString: threadID),
      var components = URLComponents(url: url, resolvingAgainstBaseURL: false)
    else { return nil }

    components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(
      of: "+", with: "%20")
    let queries = components.queryItems ?? []
    func query(_ name: String) -> String? { queries.first { $0.name == name }?.value }
    if components.percentEncodedPath == "/remote/permissions/batch" {
      guard value.utf8.count <= 8192, url.fragment == nil, queries.count == 4,
        query("threadId").flatMap(UUID.init(uuidString:)) == originThreadID,
        let id = query("actionId").flatMap(UUID.init(uuidString:)),
        let prompt = query("callbackPrompt"), (1...200).contains(prompt.unicodeScalars.count),
        !prompt.trimmingCharacters(in: .ecmaScriptWhitespace).isEmpty,
        let encoded = query("items"),
        let items = try? JSONDecoder().decode([Item].self, from: Data(encoded.utf8)),
        items.count <= 20, let first = items.first
      else { return nil }
      var seen = Set<String>()
      for item in items {
        let valid = item.service == .network ? ["forward"] : ["exec", "fs", "desktop", "resources"]
        guard seen.insert(item.deviceId.uuidString + item.service.rawValue).inserted,
          !item.reason.trimmingCharacters(in: .ecmaScriptWhitespace).isEmpty,
          item.reason.utf16.count <= 500, !item.operations.isEmpty,
          Set(item.operations).count == item.operations.count,
          item.operations.allSatisfy({ valid.contains($0) })
        else { return nil }
      }
      return Self(
        id: id, deviceID: first.deviceId, threadID: originThreadID, reason: first.reason,
        callbackPrompt: prompt, service: first.service, batch: Batch(encoded: encoded, items: items)
      )
    }
    let path = url.pathComponents
    guard path.count == 3, path[1] == "chats", UUID(uuidString: path[2]) == originThreadID
    else { return nil }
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
    if let callback {
      guard !callback.trimmingCharacters(in: .ecmaScriptWhitespace).isEmpty,
        query("threadId").flatMap(UUID.init(uuidString:)) == originThreadID
      else { return nil }
    } else if query("threadId") != nil {
      return nil
    }
    return Self(
      id: actionID, deviceID: deviceID, threadID: originThreadID, reason: reason,
      callbackPrompt: callback, service: service, batch: nil)
  }
}
