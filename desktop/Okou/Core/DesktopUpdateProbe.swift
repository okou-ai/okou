/// Sparkle has a single update session. A silent check must not swallow
/// an explicit request or carry remote consent across a workspace change.
public struct DesktopUpdateProbe: Sendable {
  public enum Request: Equatable, Sendable {
    case local
    case remote(DesktopSessionIdentity)
  }

  public private(set) var nextCheck: ContinuousClock.Instant?
  public private(set) var isProbing = false
  private var pending: Request?

  public init() {}

  public mutating func beginIfDue(at now: ContinuousClock.Instant = .now) -> Bool {
    guard !isProbing else { return false }
    if let nextCheck, now < nextCheck { return false }
    // ContinuousClock includes sleep. One late wake starts a fresh interval.
    nextCheck = now + .seconds(24 * 60 * 60)
    isProbing = true
    return true
  }

  public mutating func deferIfProbing(_ request: Request) -> Bool {
    guard isProbing else { return false }
    // A local click always goes through the interactive confirmation.
    if pending != .local { pending = request }
    return true
  }

  public mutating func finish(owner: DesktopSessionIdentity?) -> Request? {
    isProbing = false
    defer { pending = nil }
    if case .remote(let requester) = pending, requester != owner { return nil }
    return pending
  }
}
