import Ably
import ChatData
import Foundation
import OSLog

/// Notifications invalidate durable API reads. The one transient exception is a running
/// run's text output, which streams on its own channel until the durable event replaces it.
@MainActor
final class RealtimeService {
  typealias ClientFactory = (ARTClientOptions) -> ARTRealtime

  private let lifecycleTasks: LifecycleTasks
  private var tokenRequests: [UUID: Task<Void, Never>] = [:]
  /// One chunk of an assistant message while its run is live (`sessionOutputDeltaSchema`).
  struct RunOutputDelta: Sendable {
    let threadID: String
    let runID: String
    let eventID: String
    let chunkIndex: Int
    let delta: String
  }

  private let userID: String
  private let workspaceID: String
  private let tokenProvider: @Sendable () async throws -> String
  private let onChange: @MainActor (ChatInvalidation) -> Void
  private let onConnection: @MainActor (RealtimeConnectionStatus) -> Void
  private let createRealtime: ClientFactory
  private var isForeground = false
  private var realtime: ARTRealtime?
  private var generation = UUID()
  private var connectionAvailability = Availability.connecting
  private var channelAvailability: [String: Availability] = [:]
  private var catchUpPending = false
  private var transportRecoveryPending = false
  private var initialSubscriptionsReported = false
  private let retrySleep: @Sendable (Duration) async throws -> Void
  private var failureRetry: Task<Void, Never>?
  private var failureRetries = 0
  /// The SDK never leaves FAILED by itself, so a foreground client retries on Android's schedule.
  private static let failureRetryDelays: [Duration] = [
    .seconds(3), .seconds(3), .seconds(6), .seconds(12), .seconds(24), .seconds(48)
  ]

  var hasContinuousSubscription: Bool {
    guard let realtime, initialSubscriptionsReported, !catchUpPending else { return false }
    return realtime.connection.state == .connected
      && channelNames.allSatisfy { realtime.channels.get($0).state == .attached }
  }

  private enum Availability {
    case connecting, connected, unavailable, disconnected
  }

  /// An SDK FAILED state, read on the SDK's queue.
  private struct Failure: Sendable {
    /// The failed channel, or nil when the connection failed.
    let channel: String?
    let code: Int
    let statusCode: Int

    var scope: String { channel == nil ? "connection" : "channel" }

    init?(connection change: ARTConnectionStateChange) {
      guard change.current == .failed else { return nil }
      self.init(channel: nil, reason: change.reason)
    }

    init?(channel name: String, change: ARTChannelStateChange) {
      guard change.current == .failed else { return nil }
      self.init(channel: name, reason: change.reason)
    }

    private init(channel: String?, reason: ARTErrorInfo?) {
      self.channel = channel
      code = reason?.code ?? 0
      statusCode = reason?.statusCode ?? 0
    }

    /// Credential and capability errors repeat with the same token. Like Android, they wait for
    /// the next foreground activation or a manual retry instead of retrying on a timer.
    var isAuthorization: Bool {
      [401, 403].contains(statusCode) || [401, 403].contains(code / 100)
    }
  }

  private var channelNames: [String] {
    ["user-org:\(userID):\(workspaceID)", "user-org:\(userID):\(workspaceID):member"]
  }

  private var presenceChannel: String { "user-org-foreground:\(userID):\(workspaceID)" }

  init(
    userID: String, workspaceID: String,
    tokenProvider: @escaping @Sendable () async throws -> String,
    onChange: @escaping @MainActor (ChatInvalidation) -> Void,
    onConnection: @escaping @MainActor (RealtimeConnectionStatus) -> Void,
    createRealtime: ClientFactory? = nil,
    lifecycleTasks: LifecycleTasks? = nil,
    retrySleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    }
  ) {
    self.lifecycleTasks = lifecycleTasks ?? LifecycleTasks()
    self.userID = userID
    self.workspaceID = workspaceID
    self.tokenProvider = tokenProvider
    self.onChange = onChange
    self.onConnection = onConnection
    self.createRealtime = createRealtime ?? { ARTRealtime(options: $0) }
    self.retrySleep = retrySleep
  }

  func start() {
    guard realtime == nil else { return }
    let generation = generation
    connectionAvailability = .connecting
    channelAvailability = Dictionary(uniqueKeysWithValues: channelNames.map { ($0, .connecting) })
    reportAvailability()
    let options = clientOptions(generation: generation)
    let realtime = createRealtime(options)
    self.realtime = realtime
    realtime.connection.on { [weak self] change in
      let state = change.current
      let restored = state == .connected && change.previous != .connected
      let failure = Failure(connection: change)
      Task { @MainActor [weak self] in
        guard let self, self.generation == generation else { return }
        switch state {
        case .connected: connectionAvailability = .connected
        case .connecting, .initialized: connectionAvailability = .connecting
        case .closing, .closed: connectionAvailability = .disconnected
        case .disconnected, .suspended, .failed: connectionAvailability = .unavailable
        @unknown default: connectionAvailability = .connecting
        }
        if state == .connected {
          if restored, initialSubscriptionsReported { transportRecoveryPending = true }
          reconcilePresence()
        }
        reportAvailability()
        recover(from: failure)
      }
    }
    for name in channelNames {
      let channel = realtime.channels.get(name)
      channel.subscribe { [weak self] message in
        guard
          let invalidation = ChatInvalidation(notification: message.name ?? "", data: message.data)
        else { return }
        Task { @MainActor [weak self] in
          guard let self, self.generation == generation else { return }
          onChange(invalidation)
        }
      }
      channel.on { [weak self] change in
        let state = change.current
        let continuityLost = state == .attached && !change.resumed
        let failure = Failure(channel: name, change: change)
        Task { @MainActor [weak self] in
          guard let self, self.generation == generation else { return }
          switch state {
          case .attached: channelAvailability[name] = .connected
          case .initialized, .attaching: channelAvailability[name] = .connecting
          case .detaching, .detached, .failed, .suspended:
            channelAvailability[name] = .unavailable
          @unknown default: channelAvailability[name] = .unavailable
          }
          // This also covers SDK updates when an attached channel loses continuity
          // after initial startup subscriptions are established.
          if continuityLost && initialSubscriptionsReported { catchUpPending = true }
          reportAvailability()
          recover(from: failure)
        }
      }
    }
    realtime.connect()
  }

  private func clientOptions(generation: UUID) -> ARTClientOptions {
    let options = ARTClientOptions()
    options.autoConnect = false
    options.clientId = userID
    options.useTokenAuth = true
    options.authCallback = { [weak self, tokenProvider] _, completion in
      Task { @MainActor [weak self] in
        guard let self, self.generation == generation, self.realtime != nil else {
          completion(nil, CancellationError())
          return
        }
        let id = UUID()
        let task = Task { [weak self] in
          defer { self?.tokenRequests[id] = nil }
          do {
            try Task.checkCancellation()
            let token = try await tokenProvider()
            try Task.checkCancellation()
            guard !token.isEmpty else {
              throw APIClientError.invalidResponse
            }
            completion(token as NSString, nil)
          } catch { completion(nil, error) }
        }
        lifecycleTasks.track(task)
        tokenRequests[id] = task
      }
    }
    return options
  }

  func retry() {
    guard let realtime else { return }
    switch realtime.connection.state {
    case .initialized, .disconnected, .suspended, .closed, .failed:
      realtime.connect()
    default: break
    }
    // A FAILED connection also fails foreground presence, which cannot be entered until attached.
    for name in channelNames + [presenceChannel] {
      let channel = realtime.channels.get(name)
      switch channel.state {
      case .detached, .suspended, .failed:
        channel.attach()
      default: break
      }
    }
  }

  private func reportAvailability() {
    let attached = channelNames.allSatisfy({ channelAvailability[$0] == .connected })
    let unavailable = channelAvailability.values.contains(.unavailable)
    // Register the recovery intent before releasing model readers through onConnection.
    if connectionAvailability == .connected, attached || unavailable {
      if attached, !initialSubscriptionsReported {
        initialSubscriptionsReported = true
        catchUpPending = false
        transportRecoveryPending = false
      } else if catchUpPending {
        catchUpPending = false
        transportRecoveryPending = false
        onChange(initialSubscriptionsReported ? .realtimeGap : .reconnected)
      } else if transportRecoveryPending {
        transportRecoveryPending = false
        onChange(.realtimeResume)
      }
    }
    switch connectionAvailability {
    case .disconnected:
      onConnection(.disconnected)
    case .unavailable:
      onConnection(.unavailable)
    case .connecting:
      onConnection(.connecting)
    case .connected:
      if channelNames.allSatisfy({ channelAvailability[$0] == .connected }) {
        cancelFailureRetry()
        failureRetries = 0
        onConnection(.connected)
      } else if channelAvailability.values.contains(.unavailable) {
        onConnection(.unavailable)
      } else {
        onConnection(.connecting)
      }
    }
  }

  func setForeground(_ active: Bool) {
    isForeground = active
    if active {
      // A returning user should not wait for an SDK retry timer or a FAILED state.
      retry()
    } else {
      cancelFailureRetry()
    }
    reconcilePresence()
  }

  private func recover(from failure: Failure?) {
    guard let failure, let realtime else { return }
    // A queued change can arrive after a foreground retry has already left FAILED.
    let failed =
      if let channel = failure.channel {
        realtime.channels.get(channel).state == .failed
      } else {
        realtime.connection.state == .failed
      }
    let automatic = failed && isForeground && !failure.isAuthorization
    Logger(subsystem: "ai.okou.ios", category: "ChatSync")
      .warning(
        "event=chat.realtime.failed scope=\(failure.scope, privacy: .public) error_code=\(failure.code) status_code=\(failure.statusCode) automatic_retry=\(automatic)"
      )
    if automatic { scheduleFailureRetry() }
  }

  private func scheduleFailureRetry() {
    guard failureRetry == nil, realtime != nil else { return }
    let delay = Self.failureRetryDelays[min(failureRetries, Self.failureRetryDelays.count - 1)]
    failureRetries += 1
    let generation = generation
    let task = Task { [weak self, retrySleep] in
      do { try await retrySleep(delay) } catch { return }
      guard let self, self.generation == generation, !Task.isCancelled else { return }
      failureRetry = nil
      if isForeground { retry() }
    }
    failureRetry = task
    lifecycleTasks.track(task)
  }

  private func cancelFailureRetry() {
    failureRetry?.cancel()
    failureRetry = nil
  }

  private func reconcilePresence() {
    guard let realtime, realtime.connection.state == .connected else { return }
    let presence = realtime.channels.get(presenceChannel).presence
    if isForeground { presence.enter(nil) } else { presence.leave(nil) }
  }

  /// Streams one run's text. The channel and capability are the ones the web uses; the
  /// returned closure detaches it. Deltas carry the id of the event that will persist them.
  func subscribeRunOutput(
    runID: String, handler: @escaping @MainActor @Sendable (RunOutputDelta) -> Void
  ) -> (@MainActor () -> Void)? {
    guard let realtime else { return nil }
    let name = "run-output:\(userID):\(workspaceID):\(runID)"
    let channel = realtime.channels.get(name)
    let generation = generation
    channel.subscribe(runID) { [weak self] message in
      guard let delta = Self.decodeDelta(message.data) else { return }
      Task { @MainActor [weak self] in
        guard let self, self.generation == generation else { return }
        handler(delta)
      }
    }
    return { [weak self] in
      channel.unsubscribe()
      channel.detach()
      self?.realtime?.channels.release(name)
    }
  }

  nonisolated private static func decodeDelta(_ data: Any?) -> RunOutputDelta? {
    var object = data as? [String: Any]
    if object == nil, let text = data as? String,
      let json = try? JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any]
    {
      object = json
    }
    guard let object, let threadID = object["threadId"] as? String,
      let runID = object["runId"] as? String, let eventID = object["eventId"] as? String,
      let delta = object["delta"] as? String,
      let chunkIndex = (object["chunkIndex"] as? NSNumber)?.intValue, chunkIndex >= 0
    else { return nil }
    return RunOutputDelta(
      threadID: threadID.lowercased(), runID: runID.lowercased(), eventID: eventID.lowercased(),
      chunkIndex: chunkIndex, delta: delta)
  }

  func stop() {
    isForeground = false
    reconcilePresence()
    generation = UUID()
    for task in tokenRequests.values { task.cancel() }
    cancelFailureRetry()
    failureRetries = 0
    catchUpPending = false
    transportRecoveryPending = false
    initialSubscriptionsReported = false
    realtime?.close()
    realtime = nil
  }
}
