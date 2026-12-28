import Foundation
import os
@_spi(Private) import Sentry

/// Enrich Sentry's existing AppHang event. Its watchdog takes a single snapshot
/// and considers every macOS app foreground, including a menu-bar-only host.
public final class DesktopHangDiagnostics: Sendable {
  static let timeout: TimeInterval = 5

  public enum UpdatePhase: String, Sendable {
    case idle, checking, offered, downloading, extracting, ready, installing, finished, failed
  }

  private struct Sample: Sendable {
    let delayMs: Int
    let frames: [String]
  }

  private struct State: Sendable {
    var appActive: Bool
    var lastWake: TimeInterval?
    var updatePhase: UpdatePhase = .idle
    var pendingSince: TimeInterval?
    var samples: [Sample] = []
  }

  private let state: OSAllocatedUnfairLock<State>
  @MainActor private var timer: DispatchSourceTimer?

  init(appActive: Bool) {
    state = OSAllocatedUnfairLock(initialState: State(appActive: appActive))
  }

  public func setActive(_ active: Bool) {
    state.withLock { $0.appActive = active }
  }

  public func didWake() {
    let now = ProcessInfo.processInfo.systemUptime
    state.withLock {
      $0.lastWake = now
      $0.pendingSince = nil
      $0.samples.removeAll()
    }
  }

  public func setUpdatePhase(_ phase: UpdatePhase) {
    state.withLock { $0.updatePhase = phase }
  }

  @MainActor func start() {
    let queue = DispatchQueue(label: "ai.okou.desktop.hang-samples", qos: .utility)
    let timer = DispatchSource.makeTimerSource(queue: queue)
    timer.schedule(deadline: .now(), repeating: .seconds(1), leeway: .milliseconds(100))
    timer.setEventHandler { @Sendable [weak self] in self?.poll() }
    self.timer = timer
    timer.activate()
  }

  @MainActor func stop() {
    timer?.cancel()
    timer = nil
  }

  private func poll() {
    let now = ProcessInfo.processInfo.systemUptime
    let pending = state.withLock { state -> TimeInterval? in
      if let start = state.pendingSince { return start }
      state.pendingSince = now
      state.samples.removeAll(keepingCapacity: true)
      return nil
    }
    guard let pending else {
      // Keep at most one outstanding block. Retain the last samples until the
      // next poll in case the main queue recovers during Sentry's capture.
      DispatchQueue.main.async { [weak self] in
        self?.state.withLock {
          if $0.pendingSince == now { $0.pendingSince = nil }
        }
      }
      return
    }
    let elapsed = now - pending
    guard elapsed >= 1.5, elapsed < Self.timeout,
      state.withLock({ $0.samples.count < 3 })
    else { return }

    // Share the pinned SDK's thread capture lock with its watchdog. Never
    // hold our state lock while inspecting threads, or wait for the UI here.
    let inspector = SentryDependencyContainer.sharedInstance().threadInspector
    let threads = inspector.getCurrentThreadsWithStackTrace()
    guard let main = threads.first, let stack = main.stacktrace else { return }
    let frames = stack.frames.suffix(32).compactMap(Self.describe)
    guard !frames.isEmpty else { return }
    state.withLock {
      guard $0.pendingSince == pending else { return }
      $0.samples.append(Sample(delayMs: Int(elapsed * 1_000), frames: frames))
    }
  }

  // Store image-relative offsets only. Absolute addresses, file paths, thread
  // names, locals and other threads never enter this context.
  private static func describe(_ frame: Frame) -> String? {
    guard let path = frame.package, let image = path.split(separator: "/").last,
      let base = frame.imageAddress, let pc = frame.instructionAddress,
      base.hasPrefix("0x"), pc.hasPrefix("0x"),
      let start = UInt64(base.dropFirst(2), radix: 16),
      let address = UInt64(pc.dropFirst(2), radix: 16), start > 0, address >= start
    else { return nil }
    return "\(image)+0x\(String(address - start, radix: 16))"
  }

  func annotate(_ event: Event) {
    guard event.exceptions?.contains(where: { $0.mechanism?.type == "AppHang" }) == true else {
      return
    }
    let snapshot = state.withLock { $0 }
    var context: [String: Any] = [
      "appActive": snapshot.appActive,
      "updatePhase": snapshot.updatePhase.rawValue,
      "mainThreadSamples": snapshot.samples.map { sample -> [String: Any] in
        ["delayMs": sample.delayMs, "frames": sample.frames]
      },
    ]
    if let wake = snapshot.lastWake {
      context["secondsSinceWake"] = Int(ProcessInfo.processInfo.systemUptime - wake)
    }
    var contexts = event.context ?? [:]
    contexts["desktopHang"] = context
    event.context = contexts
  }
}
