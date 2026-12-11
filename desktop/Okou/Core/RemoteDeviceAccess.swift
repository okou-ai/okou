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

public enum RemoteDeviceAccessPhase: Equatable, Sendable {
  case off
  case timed(expiresAt: Date, remaining: TimeInterval, label: String)
  case always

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

  public init(
    deviceId: String,
    displayName: String,
    accessAllowed: Bool,
    accessExpiresAt: Date?
  ) {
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
    return RemoteDeviceAccessState(
      deviceId: device.id,
      displayName: device.displayName,
      accessAllowed: device.accessAllowed,
      accessExpiresAt: device.accessExpiresAt.flatMap(Self.parseISO8601)
    )
  }

  public func phase(at now: Date = Date()) -> RemoteDeviceAccessPhase {
    guard accessAllowed else { return .off }
    guard let expiresAt = accessExpiresAt else { return .always }
    let remaining = expiresAt.timeIntervalSince(now)
    guard let label = Self.formatRemaining(remaining) else { return .off }
    return .timed(expiresAt: expiresAt, remaining: remaining, label: label)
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
