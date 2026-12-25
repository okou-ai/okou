import AppKit
import Carbon.HIToolbox

#if SWIFT_PACKAGE
  import OkouCore
#endif

/// The capture process owns all panels. Losing its parent also removes them.
@MainActor
final class PrivacyOverlay: NSObject {
  private(set) var style: PrivacyScreen = .off
  private var windows: [NSPanel] = []
  private var hotKey: EventHotKeyRef?
  private var handler: EventHandlerRef?
  private let localExit: () -> Void
  private let resources: Bundle?

  init(localExit: @escaping () -> Void) {
    self.localExit = localExit
    let app = URL(fileURLWithPath: CommandLine.arguments[0])
      .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    resources = Bundle(url: app)
    super.init()
  }

  func show(_ requested: PrivacyScreen) -> Bool {
    if !requested.enabled {
      stop()
      return true
    }
    if !style.enabled {
      guard !NSScreen.screens.isEmpty, registerShortcut() else { return false }
      NotificationCenter.default.addObserver(
        self, selector: #selector(refresh), name: NSApplication.didChangeScreenParametersNotification,
        object: nil)
      NSWorkspace.shared.notificationCenter.addObserver(
        self, selector: #selector(refresh), name: NSWorkspace.activeSpaceDidChangeNotification,
        object: nil)
    }
    style = requested
    coverScreens()
    return true
  }

  @objc private func refresh(_ notification: Notification) {
    if style.enabled { coverScreens() }
  }

  private func coverScreens() {
    let screens = NSScreen.screens
    // Keep the previous cover in place while a replacement is being drawn.
    let previous = windows
    windows = screens.map { screen in
      let panel = PrivacyPanel(
        contentRect: screen.frame, styleMask: [.borderless, .nonactivatingPanel],
        backing: .buffered, defer: false)
      panel.level = .screenSaver
      panel.collectionBehavior = [.canJoinAllSpaces, .stationary, .ignoresCycle, .fullScreenAuxiliary]
      panel.hidesOnDeactivate = false
      panel.ignoresMouseEvents = true
      panel.isReleasedWhenClosed = false
      panel.hasShadow = false
      panel.isOpaque = true
      panel.backgroundColor = .black
      panel.animationBehavior = .none
      panel.contentView = PrivacyPoster(style: style, resources: resources)
      panel.setFrame(screen.frame, display: true)
      panel.orderFrontRegardless()
      panel.display()
      return panel
    }
    for panel in previous { panel.close() }
  }

  func stop() {
    guard style.enabled || handler != nil else { return }
    style = .off
    NotificationCenter.default.removeObserver(self)
    NSWorkspace.shared.notificationCenter.removeObserver(self)
    if let hotKey { UnregisterEventHotKey(hotKey) }
    if let handler { RemoveEventHandler(handler) }
    self.hotKey = nil
    self.handler = nil
    for panel in windows { panel.close() }
    windows.removeAll()
  }

  // Register just this chord. No general keyboard monitor or input suppression.
  private func registerShortcut() -> Bool {
    var type = EventTypeSpec(
      eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
    let target = GetApplicationEventTarget()
    let result = InstallEventHandler(
      target,
      { _, _, context in
        guard let context else { return OSStatus(eventNotHandledErr) }
        let overlay = Unmanaged<PrivacyOverlay>.fromOpaque(context).takeUnretainedValue()
        MainActor.assumeIsolated { overlay.localExit() }
        return noErr
      },
      1, &type, Unmanaged.passUnretained(self).toOpaque(), &handler)
    guard result == noErr else { return false }
    let id = EventHotKeyID(signature: 0x4F4B4F55, id: 1)
    guard
      RegisterEventHotKey(
        UInt32(kVK_ANSI_P), UInt32(controlKey | optionKey), id, target, 0, &hotKey) == noErr
    else {
      stop()
      return false
    }
    return true
  }
}

private final class PrivacyPanel: NSPanel {
  override var canBecomeKey: Bool { false }
  override var canBecomeMain: Bool { false }
  override func constrainFrameRect(_ frameRect: NSRect, to screen: NSScreen?) -> NSRect { frameRect }
}

@MainActor
struct PrivacyLock {
  var timeout: Duration = .seconds(3)
  var locked: () -> Bool = {
    let session = CGSessionCopyCurrentDictionary() as? [String: Any]
    return session?["CGSSessionScreenIsLocked"] as? Bool == true
  }
  var request: () -> Void = {
    // Use the system Lock Screen shortcut. Posting it is not proof of a lock.
    for down in [true, false] {
      let event = CGEvent(
        keyboardEventSource: nil, virtualKey: CGKeyCode(kVK_ANSI_Q), keyDown: down)
      event?.flags = [.maskControl, .maskCommand]
      event?.post(tap: .cghidEventTap)
    }
  }

  func exit(uncover: () -> Void) async throws -> PrivacyScreenEvent {
    if !locked() { request() }
    let deadline = ContinuousClock.now + timeout
    while !locked() {
      guard ContinuousClock.now < deadline else { return .lockFailed }
      try await Task.sleep(for: .milliseconds(50))
    }
    uncover()
    return .locked
  }
}
