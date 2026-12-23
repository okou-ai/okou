import AppKit
import ApplicationServices
import OkouCore

/// The normal responder chain handles typing. Only the two explicitly routed
/// system combinations need to be handled before macOS consumes them.
final class RemoteSurface: VideoSurface {
  weak var session: ViewerSession?
  private var input: ComputerInput? { session?.input }
  private var shortcuts = ViewerShortcutRouting(target: .local, sendTab: false, sendSpace: false)
  private var tap: CFMachPort?
  private var keys: [UInt16: UInt32] = [:]
  private var modifiers: Set<UInt32> = []
  private var buttons: UInt8 = 0
  private var remainder = CGSize.zero

  override var acceptsFirstResponder: Bool { true }
  private var focused: Bool {
    NSApp.isActive && window?.isKeyWindow == true && window?.firstResponder === self
      && window?.attachedSheet == nil && input?.controlling == true
  }

  override func viewDidMoveToWindow() {
    super.viewDidMoveToWindow()
    if window == nil { suspend() } else { focus() }
  }

  override func becomeFirstResponder() -> Bool {
    let accepted = super.becomeFirstResponder()
    if accepted { Task { [weak self] in self?.installTap() } }
    return accepted
  }

  override func resignFirstResponder() -> Bool {
    suspend()
    return super.resignFirstResponder()
  }

  func focus() {
    guard window?.isKeyWindow == true else { return }
    window?.makeFirstResponder(self)
    installTap()
  }

  func suspend() {
    if let tap {
      CFMachPortInvalidate(tap)
      self.tap = nil
    }
    input?.release()
    modifiers.removeAll()
    keys.removeAll()
    buttons = 0
    remainder = .zero
  }

  func updateCapture(controlling: Bool, shortcuts: ViewerShortcutRouting) {
    if !controlling || shortcuts != self.shortcuts { suspend() }
    self.shortcuts = shortcuts
    if controlling { focus() }
  }

  private func installTap() {
    guard focused, tap == nil else { return }
    guard shortcuts.requiresCapture else {
      Task { [weak self] in self?.session?.captureUnavailable = false }
      return
    }
    guard AXIsProcessTrusted() else {
      Task { [weak self] in self?.session?.captureUnavailable = true }
      return
    }
    let mask: CGEventMask = (1 << CGEventType.keyDown.rawValue) | (1 << CGEventType.keyUp.rawValue)
    let port = CGEvent.tapCreate(
      tap: .cgSessionEventTap, place: .headInsertEventTap, options: .defaultTap,
      eventsOfInterest: mask,
      callback: { _, type, event, context in
        let pass = Unmanaged.passUnretained(event)
        guard let context else { return pass }
        let view = Unmanaged<RemoteSurface>.fromOpaque(context).takeUnretainedValue()
        let code = UInt16(truncatingIfNeeded: event.getIntegerValueField(.keyboardEventKeycode))
        let flags = event.flags.rawValue
        let consumed = MainActor.assumeIsolated {
          view.handleSystemShortcut(type, code: code, flags: CGEventFlags(rawValue: flags))
        }
        return consumed ? nil : pass
      }, userInfo: Unmanaged.passUnretained(self).toOpaque())
    guard let port, let source = CFMachPortCreateRunLoopSource(nil, port, 0) else {
      Task { [weak self] in self?.session?.captureUnavailable = true }
      return
    }
    tap = port
    CFRunLoopAddSource(CFRunLoopGetMain(), source, .commonModes)
    CGEvent.tapEnable(tap: port, enable: true)
    Task { [weak self] in self?.session?.captureUnavailable = false }
  }

  private func handleSystemShortcut(_ type: CGEventType, code: UInt16, flags: CGEventFlags) -> Bool
  {
    guard focused else { return false }
    if type == .tapDisabledByTimeout || type == .tapDisabledByUserInput {
      suspend()
      session?.captureUnavailable = true
      return false
    }
    guard let shortcut = shortcuts.shortcut(for: code) else { return false }
    if type == .keyUp {
      guard keys[code] == shortcut.rawValue else { return false }
      keyUp(code)
      return true
    }
    // Let AppKit handle new shortcuts while it tracks a menu. Always finish a held key above.
    guard type == .keyDown, RunLoop.current.currentMode != .eventTracking,
      flags.contains(.maskCommand),
      flags.intersection([.maskAlternate, .maskControl]).isEmpty,
      shortcut == .switchApp || !flags.contains(.maskShift)
    else { return false }
    updateModifiers(flags.contains(.maskShift) ? [.command, .shift] : [.command])
    keys[code] = shortcut.rawValue
    input?.key(shortcut.rawValue, down: true)
    return true
  }

  private static let modifierMap: [(NSEvent.ModifierFlags, UInt32)] = [
    (.command, 0xffeb), (.shift, 0xffe1), (.option, 0xffe9), (.control, 0xffe3),
  ]

  private func updateModifiers(_ flags: NSEvent.ModifierFlags, releaseOnly: Bool = false) {
    for (flag, symbol) in Self.modifierMap {
      if flags.contains(flag) {
        if !releaseOnly, modifiers.insert(symbol).inserted { input?.key(symbol, down: true) }
      } else if modifiers.remove(symbol) != nil {
        input?.key(symbol, down: false)
      }
    }
  }

  override func flagsChanged(with event: NSEvent) {
    // A local shortcut must never press a stray modifier on the remote computer.
    if focused { updateModifiers(event.modifierFlags, releaseOnly: true) }
  }

  override func performKeyEquivalent(with event: NSEvent) -> Bool {
    guard focused, event.type == .keyDown, event.modifierFlags.contains(.command),
      ![12, 13, 46, 48, 49].contains(event.keyCode)
    else { return super.performKeyEquivalent(with: event) }
    return press(event)
  }

  override func keyDown(with event: NSEvent) {
    guard focused else { return }
    if event.keyCode == 53 {
      input?.control(false)
      return
    }
    if event.modifierFlags.contains(.command), [12, 13, 46, 48, 49].contains(event.keyCode) {
      return
    }
    _ = press(event)
  }

  private func press(_ event: NSEvent) -> Bool {
    guard let symbol = Self.symbol(event) else { return false }
    updateModifiers(event.modifierFlags)
    let key = keys[event.keyCode] ?? symbol
    keys[event.keyCode] = key
    input?.key(key, down: true)
    return true
  }

  override func keyUp(with event: NSEvent) { keyUp(event.keyCode) }

  private func keyUp(_ code: UInt16) {
    if let key = keys.removeValue(forKey: code) { input?.key(key, down: false) }
  }

  private static let special: [UInt16: UInt32] = [
    36: 0xff0d, 48: 0xff09, 51: 0xff08, 76: 0xff8d, 115: 0xff50, 116: 0xff55, 117: 0xffff,
    119: 0xff57, 121: 0xff56, 123: 0xff51, 124: 0xff53, 125: 0xff54, 126: 0xff52,
    122: 0xffbe, 120: 0xffbf, 99: 0xffc0, 118: 0xffc1, 96: 0xffc2, 97: 0xffc3,
    98: 0xffc4, 100: 0xffc5, 101: 0xffc6, 109: 0xffc7, 103: 0xffc8, 111: 0xffc9,
  ]

  private static func symbol(_ event: NSEvent) -> UInt32? {
    if let special = special[event.keyCode] { return special }
    let text =
      event.modifierFlags.intersection([.command, .control, .option]).isEmpty
      ? event.characters : event.charactersIgnoringModifiers
    guard let text, text.unicodeScalars.count == 1, let scalar = text.unicodeScalars.first,
      scalar.value >= 32, !(0xf700...0xf8ff).contains(scalar.value)
    else { return nil }
    return scalar.value < 256 ? scalar.value : 0x0100_0000 | scalar.value
  }

  private func location(_ event: NSEvent) -> (Int, Int)? {
    guard focused, let format = input?.format else { return nil }
    let point = convert(event.locationInWindow, from: nil)
    let width = CGFloat(format.width)
    let height = CGFloat(format.height)
    let scale = min(bounds.width / width, bounds.height / height)
    guard scale > 0 else { return nil }
    let x = (point.x - bounds.midX) / scale + width / 2
    let y = (bounds.midY - point.y) / scale + height / 2
    guard buttons != 0 || (x >= 0 && y >= 0 && x < width && y < height) else { return nil }
    return (max(0, min(format.width - 1, Int(x))), max(0, min(format.height - 1, Int(y))))
  }

  private func pointer(_ event: NSEvent, button: UInt8 = 0, down: Bool = false) {
    if down { focus() }
    guard let (x, y) = location(event) else { return }
    if down {
      buttons |= button
      updateModifiers(event.modifierFlags)
    } else {
      buttons &= ~button
    }
    input?.pointer(x: x, y: y, buttons: buttons, move: button == 0)
  }

  override func mouseMoved(with event: NSEvent) { pointer(event) }
  override func mouseDown(with event: NSEvent) { pointer(event, button: 1, down: true) }
  override func mouseUp(with event: NSEvent) { pointer(event, button: 1) }
  override func mouseDragged(with event: NSEvent) { pointer(event) }
  override func rightMouseDown(with event: NSEvent) { pointer(event, button: 4, down: true) }
  override func rightMouseUp(with event: NSEvent) { pointer(event, button: 4) }
  override func rightMouseDragged(with event: NSEvent) { pointer(event) }
  override func otherMouseDown(with event: NSEvent) { pointer(event, button: 2, down: true) }
  override func otherMouseUp(with event: NSEvent) { pointer(event, button: 2) }
  override func otherMouseDragged(with event: NSEvent) { pointer(event) }

  override func scrollWheel(with event: NSEvent) {
    guard buttons == 0, let (x, y) = location(event) else { return }
    let scale: CGFloat = event.hasPreciseScrollingDeltas ? 1 : 16
    let dx = remainder.width - event.scrollingDeltaX * scale
    let dy = remainder.height - event.scrollingDeltaY * scale
    remainder = CGSize(width: dx - dx.rounded(), height: dy - dy.rounded())
    input?.scroll(x: x, y: y, dx: Int(dx.rounded()), dy: Int(dy.rounded()))
  }
}
