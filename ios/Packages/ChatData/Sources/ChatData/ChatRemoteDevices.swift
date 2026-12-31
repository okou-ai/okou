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

}
