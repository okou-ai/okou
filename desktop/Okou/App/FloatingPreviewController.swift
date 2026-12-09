import AppKit
@preconcurrency import ApplicationServices
import Foundation
import OkouCore

/// Coordinates `ShellSessions` lifecycle events, `AgentDesktopActivityTracker`,
/// ScreenCaptureKit live capture, orphan `cursor-overlay` teardown, and the floating PiP panel.
@MainActor
final class FloatingPreviewController {
  private static let cornerPrefKey = "floatingPreviewCorner"
  private static let widthPrefKey = "floatingPreviewWidth"
  private static let pollInterval: Duration = .milliseconds(350)

  private let preferences: Preferences
  private let agentDesktopURL: URL
  var onStopComputerUse: (() -> Void)?
  private var tracker = AgentDesktopActivityTracker()
  private let panel: FloatingPreviewPanel
  private let capture = FloatingPreviewCapture()
  private var pollTask: Task<Void, Never>?
  private var activeCaptureTarget: AgentDesktopWindowTarget?
  private var enabled: Bool
  private var stopped = false

  init(
    preferences: Preferences,
    agentDesktopURL: URL,
    enabled: Bool
  ) {
    self.preferences = preferences
    self.agentDesktopURL = agentDesktopURL
    self.enabled = enabled

    let savedCorner =
      preferences.string(Self.cornerPrefKey).flatMap(FloatingPreviewCorner.init(rawValue:))
      ?? .bottomRight
    let savedWidth =
      preferences.number(Self.widthPrefKey).map { CGFloat($0) }
      ?? FloatingPreviewPanel.defaultWidth

    self.panel = FloatingPreviewPanel(corner: savedCorner, width: savedWidth)
    wireCallbacks()
  }

  func setEnabled(_ nextEnabled: Bool) {
    enabled = nextEnabled
    if !enabled {
      stopCaptureAndHide()
    } else {
      syncUI()
    }
  }

  func handleShellLifecycle(_ event: ShellSessionLifecycleEvent) {
    let now = Date()
    switch event {
    case .opened(let shellSessionId, let agentDesktopHome):
      guard !stopped else { return }
      tracker.registerShell(sessionId: shellSessionId, agentDesktopHome: agentDesktopHome, now: now)
      ensurePolling()
    case .activity(let shellSessionId):
      guard !stopped else { return }
      tracker.noteShellActivity(sessionId: shellSessionId, now: now)
      pollNow()
    case .closed(let shellSessionId, let agentDesktopHome, _):
      let cleanup = tracker.closeShell(sessionId: shellSessionId, now: now)
      let stateRoot = cleanup.agentDesktopHome ?? agentDesktopHome
      let unendedIds =
        cleanup.agentDesktopHome != nil
        ? cleanup.unendedAgentSessionIds
        : AgentDesktopStateReader.unendedSessionIds(stateRoot: stateRoot)
      cleanupOrphanSessions(stateRoot: stateRoot, unendedIds: unendedIds)
      guard !stopped else { return }
      syncUI()
      if tracker.hasLiveShells || tracker.hasTrackedItems {
        ensurePolling()
      }
    }
  }

  func stopAll() {
    stopped = true
    pollTask?.cancel()
    pollTask = nil
    stopCaptureAndHide()
  }

  // MARK: - Internal Wiring

  private func wireCallbacks() {
    capture.onFrame = { [weak self] surface, luminance in
      self?.panel.updateSurface(surface, luminance: luminance)
    }
    capture.onWindowAspectChanged = { [weak self] windowSize in
      guard let self else { return }
      self.panel.updateContentAspect(windowSize: windowSize)
      self.capture.updateDisplaySize(self.panel.cardSize, backingScale: self.panel.backingScale)
    }

    panel.onFocusWindow = { [weak self] target in
      self?.focusTargetWindow(target)
    }
    panel.onPromoteItem = { [weak self] id in
      guard let self else { return }
      self.tracker.promoteToLead(presentationId: id)
      self.syncUI()
    }
    panel.onDismissTask = { [weak self] id in
      guard let self else { return }
      self.tracker.dismiss(presentationId: id)
      self.syncUI()
    }
    panel.onDismissAll = { [weak self] in
      guard let self else { return }
      self.tracker.dismissAll()
      self.syncUI()
    }
    panel.onStopComputerUse = { [weak self] in
      self?.onStopComputerUse?()
    }
    panel.onCornerCommitted = { [weak self] corner in
      try? self?.preferences.set(Self.cornerPrefKey, .string(corner.rawValue))
    }
    panel.onWidthSettled = { [weak self] width in
      guard let self else { return }
      try? self.preferences.set(Self.widthPrefKey, .number(Double(width)))
      self.capture.updateDisplaySize(self.panel.cardSize, backingScale: self.panel.backingScale)
    }
  }

  private func ensurePolling() {
    guard pollTask == nil else { return }
    pollTask = Task { [weak self] in
      while !Task.isCancelled {
        guard let self else { return }
        self.pollNow()
        if !self.tracker.hasLiveShells && !self.tracker.hasTrackedItems {
          self.pollTask = nil
          return
        }
        do { try await Task.sleep(for: Self.pollInterval) } catch { return }
      }
    }
  }

  private func pollNow() {
    _ = tracker.poll(now: Date())
    syncUI()
  }

  private func syncUI() {
    guard enabled else {
      stopCaptureAndHide()
      return
    }
    let visible = tracker.visiblePresentations()
    panel.update(presentations: visible)

    guard let lead = visible.first else {
      activeCaptureTarget = nil
      capture.stop()
      return
    }

    if activeCaptureTarget != lead.target {
      activeCaptureTarget = lead.target
      capture.start(
        target: lead.target, displaySize: panel.cardSize, backingScale: panel.backingScale)
    }
  }

  private func stopCaptureAndHide() {
    activeCaptureTarget = nil
    capture.stop()
    panel.hideImmediately()
  }

  private func focusTargetWindow(_ target: AgentDesktopWindowTarget) {
    if let app = NSRunningApplication(processIdentifier: target.pid) {
      app.activate()
    }
    // Best-effort raise of the matching AX window when the app has multiple windows.
    let appElement = AXUIElementCreateApplication(target.pid)
    var value: CFTypeRef?
    guard
      AXUIElementCopyAttributeValue(appElement, kAXWindowsAttribute as CFString, &value)
        == .success,
      let windows = value as? [AXUIElement]
    else { return }

    if !target.windowTitle.isEmpty {
      for window in windows {
        var titleValue: CFTypeRef?
        if AXUIElementCopyAttributeValue(window, kAXTitleAttribute as CFString, &titleValue)
          == .success,
          let title = titleValue as? String, title == target.windowTitle
        {
          AXUIElementPerformAction(window, kAXRaiseAction as CFString)
          return
        }
      }
      return
    }
    if let first = windows.first {
      AXUIElementPerformAction(first, kAXRaiseAction as CFString)
    }
  }

  /// Ends any un-ended `agent-desktop` sessions when their parent shell closes
  /// so orphaned `cursor-overlay` renderers are torn down before removing state.
  private func cleanupOrphanSessions(stateRoot: URL, unendedIds: [String]) {
    let binary = agentDesktopURL
    Task.detached(priority: .utility) {
      if !unendedIds.isEmpty, FileManager.default.isExecutableFile(atPath: binary.path) {
        for sessionId in unendedIds {
          let process = Process()
          process.executableURL = binary
          process.arguments = ["session", "end", sessionId]
          var env = ProcessInfo.processInfo.environment
          env["AGENT_DESKTOP_HOME"] = stateRoot.path
          process.environment = env
          process.standardOutput = FileHandle.nullDevice
          process.standardError = FileHandle.nullDevice
          try? process.run()
          process.waitUntilExit()
        }
      }
      try? FileManager.default.removeItem(at: stateRoot)
    }
  }
}
