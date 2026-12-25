import AppKit
import Carbon.HIToolbox

#if SWIFT_PACKAGE
  import OkouCore
#endif

/// The capture process owns all panels. Losing its parent also removes them.
@MainActor
final class PrivacyOverlay: NSObject {
  private(set) var style: PrivacyScreen = .off
  private var windows: [CGDirectDisplayID: PrivacyPanel] = [:]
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
    if style.enabled {
      // A style change must not open a gap between two sets of panels.
      guard coversAllScreens else { return false }
      style = requested
      for panel in windows.values {
        panel.contentView = PrivacyPoster(style: style, resources: resources)
        panel.display()
      }
      return true
    }
    guard !NSScreen.screens.isEmpty, registerShortcut() else { return false }
    NotificationCenter.default.addObserver(
      self, selector: #selector(refresh), name: NSApplication.didChangeScreenParametersNotification,
      object: nil)
    NSWorkspace.shared.notificationCenter.addObserver(
      self, selector: #selector(refresh), name: NSWorkspace.activeSpaceDidChangeNotification,
      object: nil)
    style = requested
    coverScreens()
    return true
  }

  // AppKit can return from orderFrontRegardless before WindowServer lists the
  // panels. Match this generation's IDs in global display coordinates.
  var coversAllScreens: Bool {
    let screens = NSScreen.screens
    guard !screens.isEmpty, screens.count == windows.count else { return false }
    var expected: [Int: CGRect] = [:]
    for screen in screens {
      guard let id = screen.privacyDisplayID, let panel = windows[id] else { return false }
      expected[panel.windowNumber] = CGDisplayBounds(id)
    }
    guard expected.count == screens.count,
      let visible = CGWindowListCopyWindowInfo(
        [.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]]
    else { return false }
    return Self.containsPanels(expected, in: visible)
  }

  static func containsPanels(_ expected: [Int: CGRect], in visible: [[String: Any]]) -> Bool {
    !expected.isEmpty && expected.allSatisfy { number, frame in
      !frame.isEmpty && visible.contains { info in
        guard info[kCGWindowOwnerPID as String] as? pid_t == getpid(),
          info[kCGWindowNumber as String] as? Int == number,
          info[kCGWindowLayer as String] as? Int == NSWindow.Level.screenSaver.rawValue,
          info[kCGWindowAlpha as String] as? Double == 1,
          let bounds = info[kCGWindowBounds as String] as? NSDictionary
        else { return false }
        return CGRect(dictionaryRepresentation: bounds) == frame
      }
    }
  }

  @objc private func refresh(_ notification: Notification) {
    if style.enabled { coverScreens() }
  }

  private func coverScreens() {
    // Reuse panels across Space and display changes. Close only retired displays.
    var previous = windows
    for screen in NSScreen.screens {
      guard let id = screen.privacyDisplayID else { continue }
      let panel = previous.removeValue(forKey: id) ?? makePanel(for: screen)
      windows[id] = panel
      panel.setFrame(screen.frame, display: true)
      panel.orderFrontRegardless()
      panel.display()
    }
    for (id, panel) in previous {
      panel.close()
      windows[id] = nil
    }
  }

  private func makePanel(for screen: NSScreen) -> PrivacyPanel {
    let panel = PrivacyPanel(
      contentRect: screen.frame, styleMask: [.borderless, .nonactivatingPanel],
      backing: .buffered, defer: false)
    panel.level = .screenSaver
    panel.collectionBehavior = [
      .canJoinAllSpaces, .stationary, .ignoresCycle, .fullScreenAuxiliary,
    ]
    panel.hidesOnDeactivate = false
    panel.ignoresMouseEvents = true
    panel.isReleasedWhenClosed = false
    panel.hasShadow = false
    panel.isOpaque = true
    panel.backgroundColor = .black
    panel.animationBehavior = .none
    panel.contentView = PrivacyPoster(style: style, resources: resources)
    return panel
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
    for panel in windows.values { panel.close() }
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
    // A shared registration can succeed without delivering events when another
    // app owns this chord exclusively. Never cover a Mac without a working exit.
    let id = EventHotKeyID(signature: 0x4F4B_4F55, id: 1)
    guard
      RegisterEventHotKey(
        UInt32(kVK_ANSI_P), UInt32(controlKey | optionKey), id, target,
        OptionBits(kEventHotKeyExclusive), &hotKey) == noErr
    else {
      stop()
      return false
    }
    return true
  }
}

private extension NSScreen {
  var privacyDisplayID: CGDirectDisplayID? {
    deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? CGDirectDisplayID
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
