import Foundation

public typealias ServicePolicy = RemoteDeviceDirectory.DevicesElement.ServicesElement

public enum ServiceAccessOption: String, CaseIterable, Sendable {
  case ask
  case hour = "1h"
  case day = "24h"
  case week = "7d"
  case twoWeeks = "14d"
  case thirtyDays = "30d"
  case always
  case deny

  public func title(currentlyOpen: Bool) -> String {
    switch self {
    case .ask: return currentlyOpen ? "Stop and ask next time" : "Ask every time"
    case .hour: return "Allow for 1 hour"
    case .day: return "Allow for 24 hours"
    case .week: return "Allow for 7 days"
    case .twoWeeks: return "Allow for 14 days"
    case .thirtyDays: return "Allow for 30 days"
    case .always: return "Always allow"
    case .deny: return "Block access"
    }
  }

  public func requestBody() -> JSONValue {
    var body: [String: JSONValue] = ["service": .string("control")]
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
  public static let resources = Self(rawValue: "resources")
}

extension ServicePolicy {
  public func phase(at now: Date) -> RemoteDeviceAccessPhase {
    guard action == .allow else { return .off }
    guard let expiresAt else { return .always }
    guard let date = RemoteDeviceAccessState.parseISO8601(expiresAt) else { return .off }
    return .timed(until: date, now: now)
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
  public let ownerAccess: Bool
  public let services: [ServicePolicy]
  public let serviceOptions: [ServiceAccessOption]
  private let deadlines: [Date]
  private let permanentCount: Int

  public init(
    deviceId: String,
    displayName: String,
    ownerAccess: Bool = false,
    services: [ServicePolicy],
    accessDurations: [String]? = nil
  ) {
    self.ownerAccess = ownerAccess
    self.services = services.filter { [.exec, .fs, .desktop, .resources].contains($0.service) }
    // Only an absent expiry grants permanent access. Ignore malformed dates.
    let allowed = self.services.filter { $0.action == .allow }
    permanentCount = allowed.count { $0.expiresAt == nil }
    deadlines = allowed.compactMap { $0.expiresAt.flatMap(Self.parseISO8601) }.sorted()
    serviceOptions = ServiceAccessOption.allCases.filter { option in
      if option == .ask || option == .deny { return true }
      // The directory omits durations when the organization uses the default policy.
      return accessDurations?.contains(option.rawValue) ?? (option != .twoWeeks && option != .thirtyDays)
    }
    self.deviceId = deviceId
    self.displayName = displayName
  }

  public static func from(
    directory: RemoteDeviceDirectory,
    connectionId: String
  ) -> RemoteDeviceAccessState? {
    guard
      let device = directory.devices.first(where: { item in
        item.connections.contains {
          $0.isComputer && $0.id == connectionId
        }
      })
    else { return nil }
    var services = device.services ?? []
    if let resource = device.resourcePolicy {
      services.append(
        ServicePolicy(
          service: .resources, action: .init(rawValue: resource.action.rawValue),
          expiresAt: resource.expiresAt))
    }
    return RemoteDeviceAccessState(
      deviceId: device.id,
      displayName: device.displayName,
      ownerAccess: device.ownerAccess == true,
      services: services,
      accessDurations: device.accessDurations
    )
  }

  public struct Presentation {
    public let phase: RemoteDeviceAccessPhase
    public let label: String
    public var menuItemTitle: String { "Agent access · \(label)" }
  }

  public func presentation(at now: Date) -> Presentation {
    // A grant can outlive the group. Keep the tray lit until the last one ends.
    let active = deadlines.drop(while: { $0 <= now })
    let phase: RemoteDeviceAccessPhase
    if let next = active.first {
      phase = .timed(until: next, now: now)
    } else {
      phase = permanentCount > 0 ? .always : .off
    }
    let label: String
    if phase.isOpen && active.count + permanentCount < services.count {
      label = "Access still active"
    } else if services.contains(where: { $0.action == .deny }) {
      label = "Blocked"
    } else {
      label = switch phase {
      case .off: "Ask every time"
      case .always: "Always allowed"
      case .timed(_, _, let remaining): "\(remaining) left"
      }
    }
    return Presentation(phase: phase, label: label)
  }

  public func accessLabel(at now: Date) -> String {
    presentation(at: now).label
  }

  public func phase(at now: Date = Date()) -> RemoteDeviceAccessPhase {
    presentation(at: now).phase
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

  public func menuItemTitle(at now: Date = Date()) -> String {
    presentation(at: now).menuItemTitle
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
}
