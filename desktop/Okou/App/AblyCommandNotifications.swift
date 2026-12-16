import Ably
import Foundation
import OkouCore

@MainActor
final class AblyCommandNotifications: CommandNotifications {
  private var realtime: ARTRealtime?
  private var subscription: CommandNotificationSubscription?
  private var tokenProvider: (@Sendable () async throws -> JSONValue)?
  private var continuation: AsyncStream<CommandNotificationEvent>.Continuation?
  private var generation = UUID()
  private var offers: [String: Task<Void, Never>] = [:]
  private var recoveryAttempt = 0
  private var recoveryTask: Task<Void, Never>?
  private var authenticationTasks: [UUID: Task<Void, Never>] = [:]
  private var lastUnavailable: String?
  private var latencyTask: Task<Void, Never>?
  private var presenceReady = false {
    didSet {
      latencyTask?.cancel()
      latencyTask = nil
      if presenceReady {
        latencyTask = Task { @MainActor [weak self] in
          while !Task.isCancelled, self != nil {
            await self?.reportLatency()
            do { try await Task.sleep(for: .seconds(30)) } catch { return }
          }
        }
      }
    }
  }
  private var available = true
  private var enteringPresence = false

  func start(
    subscription: CommandNotificationSubscription,
    tokenProvider: @escaping @Sendable () async throws -> JSONValue
  ) async throws -> AsyncStream<CommandNotificationEvent> {
    try Task.checkCancellation()
    await stop()
    try Task.checkCancellation()
    available = true
    self.subscription = subscription
    self.tokenProvider = tokenProvider
    let stream = AsyncStream<CommandNotificationEvent>.makeStream(
      bufferingPolicy: .unbounded)
    continuation = stream.continuation
    connect()
    return stream.stream
  }

  private func connect() {
    guard let subscription, tokenProvider != nil, continuation != nil else { return }
    generation = UUID()
    for task in offers.values { task.cancel() }
    offers.removeAll()
    presenceReady = false
    enteringPresence = false
    let expected = generation
    for task in authenticationTasks.values { task.cancel() }
    authenticationTasks.removeAll()
    realtime?.close()
    let options = ARTClientOptions()
    options.autoConnect = false
    options.useTokenAuth = true
    options.authCallback = { [weak self] _, completion in
      Task { @MainActor [weak self] in
        guard let self, generation == expected, let tokenProvider else { return }
        let id = UUID()
        authenticationTasks[id] = Task { @MainActor [weak self] in
          do {
            let value = try await tokenProvider()
            try Task.checkCancellation()
            guard let self, generation == expected else { return }
            if let tokenValue = value.object?["token"] {
              guard let token = tokenValue.string, !token.isEmpty else {
                throw DesktopFailure("invalid_response", "Invalid realtime token response")
              }
              completion(token as NSString, nil)
            } else {
              let data = try JSONEncoder().encode(value)
              guard let json = String(data: data, encoding: .utf8) else {
                throw DesktopFailure("invalid_response", "Invalid realtime token response")
              }
              let request = try ARTTokenRequest.fromJson(json as ARTJsonCompatible)
              completion(request, nil)
            }
          } catch {
            if let self, generation == expected, !Task.isCancelled {
              completion(nil, error)
            }
          }
          self?.authenticationTasks[id] = nil
        }
      }
    }
    let realtime = ARTRealtime(options: options)
    self.realtime = realtime
    let channel = realtime.channels.get(subscription.channelName)
    channel.subscribe(ApiConstants.computerUseAccessChangedEvent) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self, generation == expected else { return }
        continuation?.yield(.accessChanged)
      }
    }
    channel.subscribe(ApiConstants.computerUseUpdateRequestedEvent) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self, generation == expected else { return }
        continuation?.yield(.updateRequested)
      }
    }
    channel.subscribe("accessRevoked") { [weak self] message in
      let agentsOnly = message.data as? String == "agents"
      Task { @MainActor [weak self] in
        guard let self, generation == expected else { return }
        continuation?.yield(agentsOnly ? .agentAccessRevoked : .accessRevoked)
      }
    }
    channel.subscribe(ApiConstants.computerUseWorkspacesChangedEvent) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self, generation == expected else { return }
        continuation?.yield(.workspacesChanged)
      }
    }
    channel.subscribe(ApiConstants.computerUsePipeWakeEvent) { [weak self] message in
      guard let payload = Self.decodeMessageData(message.data) else { return }
      Task { @MainActor [weak self] in
        guard let self, generation == expected else { return }
        continuation?.yield(.pipeWake(payload))
        subscribeToOffer(payload, generation: expected)
      }
    }
    channel.on { [weak self] change in
      let state = change.current
      let message = change.reason?.message
      let code = change.reason?.code
      Task { @MainActor [weak self] in
        guard let self, generation == expected else { return }
        switch state {
        case .attached:
          // Covers initial attachment, reattachment, and UPDATE continuity gaps.
          refreshWhenReady()
        case .failed:
          unavailable(message ?? "Command notification subscription failed", code: code)
          recover(generation: expected)
        case .suspended, .detached:
          unavailable(message ?? "Command notifications are temporarily unavailable", code: code)
        default: break
        }
      }
    }
    realtime.connection.on { [weak self] change in
      let state = change.current
      let message = change.reason?.message
      let code = change.reason?.code
      Task { @MainActor [weak self] in
        guard let self, generation == expected else { return }
        switch state {
        case .connected: refreshWhenReady()
        case .failed:
          unavailable(message ?? "Command notification connection failed", code: code)
          recover(generation: expected)
        case .disconnected, .suspended:
          presenceReady = false
          enteringPresence = false
          unavailable(message ?? "Command notifications are temporarily unavailable", code: code)
        default: break
        }
      }
    }
    realtime.connect()
  }

  // Subscribe on the existing host connection. Rewind covers a browser
  // that published its offer before the wake reached Desktop.
  private func subscribeToOffer(_ payload: JSONValue, generation expected: UUID) {
    guard let realtime, let name = payload["rtcChannels"]["offer"].string,
      let pipeId = payload["pipeId"].string, name.hasPrefix("rtc-host:"),
      name.hasSuffix(":\(pipeId)"), offers[name] == nil, offers.count < 128
    else { return }
    let options = ARTRealtimeChannelOptions()
    options.params = ["rewind": "30s"]
    let channel = realtime.channels.get(name, options: options)
    channel.subscribe("rtc") { [weak self] message in
      guard let data = Self.decodeMessageData(message.data) else { return }
      Task { @MainActor [weak self] in
        guard let self, generation == expected, offers[name] != nil else { return }
        continuation?.yield(.rtcSignal(pipeId, data))
      }
    }
    // Normally rtcDone releases the channel. Bound its lifetime even if
    // a wake is rejected or the child exits before acknowledging it.
    offers[name] = Task { @MainActor [weak self] in
      try? await Task.sleep(for: .seconds(4))
      guard let self, !Task.isCancelled, generation == expected else { return }
      await releaseOffer(name)
    }
  }

  func releaseOffer(_ name: String) async {
    guard let task = offers.removeValue(forKey: name) else { return }
    task.cancel()
    realtime?.channels.release(name)
  }

  nonisolated private static func decodeMessageData(_ raw: Any?) -> JSONValue? {
    if let text = raw as? String, let data = text.data(using: .utf8) {
      return try? JSONDecoder().decode(JSONValue.self, from: data)
    }
    if let raw, JSONSerialization.isValidJSONObject(raw),
      let data = try? JSONSerialization.data(withJSONObject: raw)
    {
      return try? JSONDecoder().decode(JSONValue.self, from: data)
    }
    return nil
  }

  private func reportLatency() async {
    guard let realtime, let subscription, realtime.connection.state == .connected else { return }
    let start = ContinuousClock.now
    let succeeded = await withCheckedContinuation { continuation in
      realtime.connection.ping { error in
        continuation.resume(returning: error == nil)
      }
    }
    let elapsed = ContinuousClock.now - start
    guard succeeded, !Task.isCancelled, elapsed < .seconds(10),
      realtime.connection.state == .connected
    else { return }
    let channel = realtime.channels.get(subscription.channelName)
    guard channel.state == .attached else { return }
    let parts = elapsed.components
    let milliseconds = parts.seconds * 1000 + parts.attoseconds / 1_000_000_000_000_000
    channel.presence.update(["ablyLatencyMs": milliseconds])
  }

  private func refreshWhenReady() {
    guard let realtime, let subscription,
      realtime.connection.state == .connected,
      realtime.channels.get(subscription.channelName).state == .attached
    else { return }
    if subscription.presenceEnabled && !available { return }
    if subscription.presenceEnabled && !presenceReady {
      guard !enteringPresence else { return }
      enteringPresence = true
      let expected = generation
      realtime.channels.get(subscription.channelName).presence.enter(nil) { [weak self] error in
        let message = error?.message
        let code = error?.code
        Task { @MainActor [weak self] in
          guard let self, generation == expected else { return }
          enteringPresence = false
          if let message {
            unavailable(message, code: code)
            recover(generation: expected)
            return
          }
          if !available {
            self.realtime?.channels.get(subscription.channelName).presence.leave(nil)
            return
          }
          presenceReady = true
          refreshWhenReady()
        }
      }
      return
    }
    recoveryAttempt = 0
    recoveryTask?.cancel()
    recoveryTask = nil
    lastUnavailable = nil
    continuation?.yield(.ready)
  }

  private func unavailable(_ message: String, code: Int? = nil) {
    presenceReady = false
    enteringPresence = false
    guard lastUnavailable != message else { return }
    lastUnavailable = message
    continuation?.yield(.unavailable(message, code: code))
  }

  private func recover(generation expected: UUID) {
    guard recoveryTask == nil else { return }
    recoveryAttempt += 1
    let delay = min(60, 2 * pow(2, Double(min(recoveryAttempt - 1, 5))))
    recoveryTask = Task { @MainActor [weak self] in
      do { try await Task.sleep(for: .seconds(delay)) } catch { return }
      guard let self, generation == expected, continuation != nil else { return }
      recoveryTask = nil
      connect()
    }
  }

  func setAvailable(_ available: Bool, channelName: String) async {
    guard subscription?.channelName == channelName, self.available != available else { return }
    self.available = available
    if !available, let realtime, let subscription, subscription.presenceEnabled {
      presenceReady = false
      realtime.channels.get(subscription.channelName).presence.leave(nil)
    } else if available {
      refreshWhenReady()
    }
  }

  func stop() async {
    presenceReady = false
    generation = UUID()
    for task in offers.values { task.cancel() }
    offers.removeAll()
    recoveryTask?.cancel()
    recoveryTask = nil
    realtime?.close()
    realtime = nil
    let tasks = Array(authenticationTasks.values)
    authenticationTasks.removeAll()
    for task in tasks { task.cancel() }
    for task in tasks { await task.value }
    continuation?.finish()
    continuation = nil
    subscription = nil
    tokenProvider = nil
    recoveryAttempt = 0
    lastUnavailable = nil
  }
}
