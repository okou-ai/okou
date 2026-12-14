import Foundation

public enum RemoteDeviceAccessOption: String, CaseIterable, Equatable, Hashable, Sendable {
  case hours1
  case hours2
  case hours24
  case always
  case off

  public var shortLabel: String {
    switch self {
    case .hours1: return "1h"
    case .hours2: return "2h"
    case .hours24: return "24h"
    case .always: return "Always"
    case .off: return "Ask next time"
    }
  }

  public func menuActionTitle(currentlyOpen: Bool) -> String {
    let prefix = currentlyOpen ? "Extend to" : "Allow for"
    switch self {
    case .hours1: return "\(prefix) 1h"
    case .hours2: return "\(prefix) 2h"
    case .hours24: return "\(prefix) 24h"
    case .always: return "Allow always"
    case .off: return "Ask next time"
    }
  }

  public func requestBody(now: Date = Date()) -> JSONValue {
    switch self {
    case .hours1:
      return .object(["mode": .string("for"), "hours": .number(1)])
    case .hours2:
      let expiresAt = now.addingTimeInterval(2 * 3600)
      return .object([
        "mode": .string("until"),
        "expiresAt": .string(RemoteDeviceAccessState.formatISO8601(expiresAt)),
      ])
    case .hours24:
      return .object(["mode": .string("for"), "hours": .number(24)])
    case .always:
      return .object(["mode": .string("always")])
    case .off:
      return .object(["mode": .string("denied")])
    }
  }
}

public typealias ServicePolicy = RemoteDeviceDirectory.DevicesElement.ServicesElement

public enum ServiceAccessOption: String, CaseIterable, Sendable {
  case ask
  case hour = "1h"
  case day = "24h"
  case week = "7d"
  case always
  case deny

  public var title: String {
    switch self {
    case .ask: return "Ask"
    case .hour: return "Allow for 1 hour"
    case .day: return "Allow for 24 hours"
    case .week: return "Allow for 7 days"
    case .always: return "Always allow"
    case .deny: return "Deny"
    }
  }

  public func requestBody(for service: ServicePolicy.Service) -> JSONValue {
    var body: [String: JSONValue] = ["service": .string(service.rawValue)]
    switch self {
    case .ask, .deny: body["action"] = .string(rawValue)
    default:
      body["action"] = .string("allow")
      body["expiresIn"] = .string(rawValue)
    }
    return .object(body)
  }
}

extension ServicePolicy.Service {
  public static let all = Self(rawValue: "all")
  public static let mac = Self(rawValue: "mac")
  public static let resources = Self(rawValue: "resources")
}

extension ServicePolicy {
  public var title: String {
    switch service {
    case .mac: return "Agent access"
    case .exec: return "Run commands"
    case .fs: return "Access files"
    case .resources: return "View resources"
    case .forward: return "Forward any reachable TCP port"
    case .desktop: return "Remote desktop"
    default: return service.rawValue
    }
  }

  public func phase(at now: Date) -> RemoteDeviceAccessPhase {
    guard action == .allow else { return .off }
    guard let expiresAt else { return .always }
    guard let date = RemoteDeviceAccessState.parseISO8601(expiresAt) else { return .off }
    return .timed(until: date, now: now)
  }

  public func label(at now: Date) -> String {
    switch phase(at: now) {
    case .always: return "Always"
    case .timed(let date, _, _):
      let style: Date.FormatStyle.DateStyle = Calendar.current.isDate(date, inSameDayAs: now) ? .omitted : .abbreviated
      return "Until \(date.formatted(date: style, time: .shortened))"
    case .off:
      if action == .deny { return "Deny" }
      if action == .ask || (action == .allow && expiresAt.flatMap(RemoteDeviceAccessState.parseISO8601) != nil) {
        return "Ask"
      }
      return "Unavailable"
    }
  }
}

public enum RemoteDeviceAccessPhase: Equatable, Sendable {
  case off
  case timed(expiresAt: Date, remaining: TimeInterval, label: String)
  case always

  static func timed(until date: Date, now: Date) -> Self {
    let remaining = date.timeIntervalSince(now)
    guard let label = RemoteDeviceAccessState.formatRemaining(remaining) else { return .off }
    return .timed(expiresAt: date, remaining: remaining, label: label)
  }

  public var isOpen: Bool {
    switch self {
    case .off: return false
    case .timed, .always: return true
    }
  }
}

public struct RemoteDeviceAccessState: Equatable, Sendable {
  public let deviceId: String
  public let displayName: String
  public let accessAllowed: Bool
  public let accessExpiresAt: Date?
  public let ownerAccess: Bool
  public let services: [ServicePolicy]?
  public let batchAccess: Bool

  public init(
    deviceId: String,
    displayName: String,
    accessAllowed: Bool,
    accessExpiresAt: Date?,
    ownerAccess: Bool = false,
    services: [ServicePolicy]? = nil,
    batchAccess: Bool = false
  ) {
    self.ownerAccess = ownerAccess
    self.services = services
    self.batchAccess = batchAccess
    self.deviceId = deviceId
    self.displayName = displayName
    self.accessAllowed = accessAllowed
    self.accessExpiresAt = accessExpiresAt
  }

  public init(device: RemoteDevice) {
    self.init(
      deviceId: device.id,
      displayName: device.displayName,
      accessAllowed: device.accessAllowed,
      accessExpiresAt: device.accessExpiresAt.flatMap(Self.parseISO8601)
    )
  }

  public static func from(
    directory: RemoteDeviceDirectory,
    hostId: String
  ) -> RemoteDeviceAccessState? {
    guard
      let device = directory.devices.first(where: { item in
        item.connections.contains { $0.kind == .desktop && $0.id == hostId }
      })
    else { return nil }
    var services = device.services
    if device.batchAccess != true, device.unifiedAccess == true, let policy = services?.first {
      services = [ServicePolicy(service: .mac, action: policy.action, expiresAt: policy.expiresAt)]
    } else if let resource = device.resourcePolicy {
      services?.append(
        ServicePolicy(
          service: .resources, action: .init(rawValue: resource.action.rawValue),
          expiresAt: resource.expiresAt))
    }
    return RemoteDeviceAccessState(
      deviceId: device.id,
      displayName: device.displayName,
      accessAllowed: device.accessAllowed,
      accessExpiresAt: device.accessExpiresAt.flatMap(Self.parseISO8601),
      ownerAccess: device.ownerAccess == true,
      services: services,
      batchAccess: device.batchAccess == true
    )
  }

  public func batchLabel(at now: Date) -> String {
    let policies = services ?? []
    guard let first = policies.first else { return "Unavailable" }
    let active = policies.filter { $0.phase(at: now).isOpen }
    if active.isEmpty && policies.allSatisfy({ ($0.action == .deny) == (first.action == .deny) }) {
      return first.label(at: now)
    }
    if active.count == policies.count && active.allSatisfy({ $0.expiresAt == first.expiresAt }) {
      return first.label(at: now)
    }
    return "Custom · \(active.count) of \(policies.count) allowed"
  }

  public func serviceSummary(at now: Date) -> String {
    if batchAccess { return "Agent access · \(batchLabel(at: now))" }
    if let policy = services?.first, policy.service == .mac {
      return "\(policy.title) · \(policy.label(at: now))"
    }
    let policies = services ?? []
    let allowed = policies.filter { $0.phase(at: now).isOpen }.count
    return "\(allowed) of \(policies.count) allowed"
  }

  public func phase(at now: Date = Date()) -> RemoteDeviceAccessPhase {
    if let services {
      // Keep the tray countdown and its next tick on the first active deadline.
      let active = services.filter { $0.action == .allow }
      let next = active.compactMap { $0.expiresAt.flatMap(Self.parseISO8601) }
        .filter { $0 > now }.min()
      if let next { return .timed(until: next, now: now) }
      return active.contains { $0.expiresAt == nil } ? .always : .off
    }
    guard accessAllowed else { return .off }
    guard let expiresAt = accessExpiresAt else { return .always }
    return .timed(until: expiresAt, now: now)
  }

  /// Formats a positive remaining duration into calm adaptive units:
  /// `1h 24m` / `1h` (>= 1h), `54m` (< 1h), `<1m` (final minute).
  public static func formatRemaining(_ remaining: TimeInterval) -> String? {
    guard remaining > 0 else { return nil }
    guard remaining >= 60 else { return "<1m" }
    // Small 5s grace avoids flashing "59m" immediately after choosing 1h / 2h / 24h.
    let totalMinutes = Int((remaining + 5) / 60)
    let hours = totalMinutes / 60
    let minutes = totalMinutes % 60
    if hours > 0 && minutes > 0 {
      return "\(hours)h \(minutes)m"
    }
    if hours > 0 {
      return "\(hours)h"
    }
    return "\(minutes)m"
  }

  public func menuBarTitle(at now: Date = Date()) -> String? {
    guard case .timed(_, _, let label) = phase(at: now) else { return nil }
    return label
  }

  public func menuItemTitle(at now: Date = Date()) -> String {
    if services != nil { return serviceSummary(at: now) }
    switch phase(at: now) {
    case .off:
      return "Access off"
    case .always:
      return "Access allowed · Always"
    case .timed(_, _, let label):
      return "Access allowed · \(label)"
    }
  }

  /// Delay until the next visible countdown transition or expiry, avoiding 1-second polling.
  public func nextRefreshDelay(at now: Date = Date()) -> TimeInterval? {
    guard case .timed(_, let remaining, _) = phase(at: now) else { return nil }
    if remaining < 60 {
      return max(0.1, remaining + 0.1)
    }
    let displayedMinutes = Int((remaining + 5) / 60)
    let nextBoundary: TimeInterval =
      displayedMinutes <= 1 ? 60.0 : Double(displayedMinutes * 60 - 5)
    return max(0.1, remaining - nextBoundary + 0.1)
  }

  public static func parseISO8601(_ value: String) -> Date? {
    let withFractional = ISO8601DateFormatter()
    withFractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    if let date = withFractional.date(from: value) {
      return date
    }
    let basic = ISO8601DateFormatter()
    basic.formatOptions = [.withInternetDateTime]
    return basic.date(from: value)
  }

  public static func formatISO8601(_ date: Date) -> String {
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    return formatter.string(from: date)
  }
}
