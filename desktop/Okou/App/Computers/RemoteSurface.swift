import AppKit
import ApplicationServices
import OkouCore

final class RemoteSurface: NSView {
  let video = VideoSurface(frame: .zero)
  var viewport = DesktopViewport() { didSet { needsLayout = true } }
  var panning = false
  private var lastPoint: CGPoint?
  private var cursor: NSCursor? {
    didSet { window?.invalidateCursorRects(for: self) }
  }

  override init(frame: NSRect) {
    super.init(frame: frame)
    wantsLayer = true
    layer?.masksToBounds = true
    addSubview(video)
    NotificationCenter.default.addObserver(
      self, selector: #selector(menuOpened(_:)), name: NSMenu.didBeginTrackingNotification,
      object: nil)
    NotificationCenter.default.addObserver(
      self, selector: #selector(deactivate(_:)), name: NSApplication.willResignActiveNotification,
      object: nil)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError() }

  var mapping: DesktopViewport.Layout? {
    guard let format = input?.format, !bounds.isEmpty else { return nil }
    return viewport.layout(
      in: bounds.size, pixels: CGSize(width: format.width, height: format.height),
      backing: window?.backingScaleFactor ?? 1)
  }

  override func layout() {
    super.layout()
    let frame = mapping?.frame ?? bounds
    if video.frame != frame {
      video.frame = frame
      if cursor != nil { window?.invalidateCursorRects(for: self) }
    }
  }

  override func resetCursorRects() {
    super.resetCursorRects()
    guard let cursor, focused else { return }
    let rect = video.frame.intersection(visibleRect)
    if !rect.isEmpty { addCursorRect(rect, cursor: cursor) }
  }

  private func updateFocus() {
    let active = focused
    input?.setClipboardFocus(active)
    if active {
      input?.trackCursor { [weak self] in self?.cursor = $0 }
    } else {
      input?.trackCursor(nil)
    }
  }

  override func hitTest(_ point: NSPoint) -> NSView? {
    super.hitTest(point) == nil ? nil : self
  }

  override func magnify(with event: NSEvent) {
    guard buttons == 0, let mapping else { return }
    session?.viewport.set(
      .zoom(mapping.factor * (1 + event.magnification)), in: mapping,
      anchor: convert(event.locationInWindow, from: nil))
  }

  func zoom(_ scale: DesktopViewport.Scale) {
    guard let mapping else { return }
    session?.viewport.set(scale, in: mapping)
  }

  private var canPan: Bool { input?.controlling != true || panning }

  weak var session: ViewerSession?
  private var input: ComputerInput? { session?.input }
  private var engaged = false
  private var capturing = false
  private var target: ViewerShortcutTarget = .local
  private var tap: CFMachPort?
  private var monitor: Any?
  private var buttons: UInt8 = 0
  private var remainder = CGSize.zero

  override var acceptsFirstResponder: Bool { true }
  private var focused: Bool {
    engaged && NSApp.isActive && window?.isKeyWindow == true && window?.firstResponder === self
      && window?.attachedSheet == nil && input?.controlling == true && !panning
  }

  var forwardsShortcuts: Bool { focused && target == .remote }

  override func viewDidMoveToWindow() {
    super.viewDidMoveToWindow()
    if window == nil {
      suspend()
    } else if !(window?.firstResponder is NSTextView) {
      focus()
    }
  }

  override func resignFirstResponder() -> Bool {
    suspend()
    return super.resignFirstResponder()
  }

  func focus() {
    guard let window, window.isKeyWindow, window.attachedSheet == nil,
      window.firstResponder === self || window.makeFirstResponder(self)
    else { return }
    engaged = true
    updateFocus()
    installCapture()
  }

  @objc private func deactivate(_ notification: Notification) {
    suspend()
    input?.clipboard?.deactivate()
  }

  @objc private func menuOpened(_ notification: Notification) { suspend() }

  // AppKit can keep the same first responder across a trip to another app.
  // Only a new interaction with the canvas should reclaim the keyboard.
  func suspend() {
    engaged = false
    updateFocus()
    resetCapture()
    reportTarget()
  }

  private func resetCapture() {
    if let tap {
      CFMachPortInvalidate(tap)
      self.tap = nil
    }
    if let monitor {
      NSEvent.removeMonitor(monitor)
      self.monitor = nil
    }
    input?.release()
    buttons = 0
    lastPoint = nil
    remainder = .zero
  }

  func updateCapture(controlling: Bool, hand: Bool, target: ViewerShortcutTarget) {
    defer { updateFocus() }
    guard capturing != controlling || hand != panning || target != self.target else { return }
    resetCapture()
    capturing = controlling
    panning = hand
    self.target = target
    installCapture()
  }

  private func reportTarget() {
    // The representable may still be updating. Publish the current route after that pass.
    Task { [weak self] in
      guard let self, let session, session.surface === self else { return }
      if !focused {
        session.shortcutStatus = .paused
      } else if target == .local {
        session.shortcutStatus = .local
      } else {
        session.limitedShortcuts = tap == nil
        session.shortcutStatus = tap == nil ? .partial : .remote
      }
    }
  }

  private func installCapture() {
    defer { reportTarget() }
    guard forwardsShortcuts, monitor == nil else { return }
    // Intercept app commands before AppKit dispatches menu equivalents, including
    // Command-key releases that the first responder does not normally receive.
    monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .keyUp]) { [weak self] event in
      guard let self, event.window == nil || event.window === self.window else { return event }
      return self.forward(event) ? nil : event
    }
    guard AXIsProcessTrusted() else { return }
    let mask: CGEventMask = (1 << CGEventType.keyDown.rawValue) | (1 << CGEventType.keyUp.rawValue)
    let port = CGEvent.tapCreate(
      tap: .cgSessionEventTap, place: .headInsertEventTap, options: .defaultTap,
      eventsOfInterest: mask,
      callback: { _, type, event, context in
        let pass = Unmanaged.passUnretained(event)
        guard let context else { return pass }
        let view = Unmanaged<RemoteSurface>.fromOpaque(context).takeUnretainedValue()
        let consumed = MainActor.assumeIsolated {
          if type == .tapDisabledByTimeout || type == .tapDisabledByUserInput {
            view.disableTap()
            return false
          }
          guard view.forwardsShortcuts, let key = NSEvent(cgEvent: event) else { return false }
          return view.forward(key)
        }
        return consumed ? nil : pass
      }, userInfo: Unmanaged.passUnretained(self).toOpaque())
    guard let port, let source = CFMachPortCreateRunLoopSource(nil, port, 0) else { return }
    tap = port
    CFRunLoopAddSource(CFRunLoopGetMain(), source, .commonModes)
    CGEvent.tapEnable(tap: port, enable: true)
  }

  private func disableTap() {
    if let tap { CFMachPortInvalidate(tap) }
    tap = nil
    buttons = 0
    input?.release()
    reportTarget()
  }

  private func forward(_ event: NSEvent) -> Bool {
    guard focused, RunLoop.current.currentMode != .eventTracking else { return false }
    return input?.shortcut(event, target: target) == true
  }

  override func flagsChanged(with event: NSEvent) {
    if focused { input?.updateModifiers(event.modifierFlags, releaseOnly: true) }
  }

  override func performKeyEquivalent(with event: NSEvent) -> Bool {
    if forward(event) { return true }
    guard window?.firstResponder === self, event.type == .keyDown,
      event.modifierFlags.contains(.command),
      event.modifierFlags.intersection([.control, .option]).isEmpty,
      let mapping, input?.hasVideo == true
    else { return super.performKeyEquivalent(with: event) }
    switch event.charactersIgnoringModifiers {
    case "0": zoom(.fit)
    case "1": zoom(.actual)
    case "=", "+": zoom(.zoom(mapping.factor + 0.25))
    case "-": zoom(.zoom(mapping.factor - 0.25))
    default: return super.performKeyEquivalent(with: event)
    }
    return true
  }

  override func keyDown(with event: NSEvent) {
    if forward(event) { return }
    if event.keyCode == 53 {
      if !event.isARepeat,
        event.modifierFlags.intersection([.command, .control, .option, .shift]).isEmpty
      {
        session?.hand = false
        input?.control(false)
      }
      return
    }
    if focused { input?.typeKey(event) }
  }

  override func keyUp(with event: NSEvent) {
    if focused { input?.keyUp(event) }
  }

  private func location(_ event: NSEvent) -> (Int, Int)? {
    guard focused else { return nil }
    return mapping?.hostPoint(convert(event.locationInWindow, from: nil), dragging: buttons != 0)
  }

  private func pointer(_ event: NSEvent, button: UInt8 = 0, down: Bool = false) {
    if down { focus() }
    guard let (x, y) = location(event) else { return }
    if down {
      buttons |= button
      input?.updateModifiers(event.modifierFlags)
    } else {
      buttons &= ~button
    }
    input?.pointer(x: x, y: y, buttons: buttons, move: button == 0)
  }

  override func mouseMoved(with event: NSEvent) { pointer(event) }
  override func mouseDown(with event: NSEvent) {
    if canPan {
      focus()
      lastPoint = event.locationInWindow
    } else {
      pointer(event, button: 1, down: true)
    }
  }

  override func mouseUp(with event: NSEvent) {
    lastPoint = nil
    if buttons & 1 != 0 { pointer(event, button: 1) }
  }

  override func mouseDragged(with event: NSEvent) {
    if canPan, let previous = lastPoint, let mapping {
      let next = event.locationInWindow
      lastPoint = next
      session?.viewport.move(dx: next.x - previous.x, dy: next.y - previous.y, in: mapping)
    } else if buttons & 1 != 0 {
      pointer(event)
    }
  }

  override func rightMouseDown(with event: NSEvent) { pointer(event, button: 4, down: true) }
  override func rightMouseUp(with event: NSEvent) { pointer(event, button: 4) }
  override func rightMouseDragged(with event: NSEvent) { pointer(event) }
  override func otherMouseDown(with event: NSEvent) { pointer(event, button: 2, down: true) }
  override func otherMouseUp(with event: NSEvent) { pointer(event, button: 2) }
  override func otherMouseDragged(with event: NSEvent) { pointer(event) }

  override func scrollWheel(with event: NSEvent) {
    if canPan, let mapping {
      session?.viewport.move(dx: event.scrollingDeltaX, dy: -event.scrollingDeltaY, in: mapping)
      return
    }
    guard buttons == 0, let (x, y) = location(event) else { return }
    let scale: CGFloat = event.hasPreciseScrollingDeltas ? 1 : 16
    let dx = remainder.width - event.scrollingDeltaX * scale
    let dy = remainder.height - event.scrollingDeltaY * scale
    remainder = CGSize(width: dx - dx.rounded(), height: dy - dy.rounded())
    input?.scroll(x: x, y: y, dx: Int(dx.rounded()), dy: Int(dy.rounded()))
  }
}
