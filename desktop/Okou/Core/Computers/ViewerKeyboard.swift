import AppKit

public enum ViewerShortcutTarget: String, Sendable {
  case local, remote
}

extension ComputerInput {
  struct Keyboard {
    var keys: [UInt16: UInt32] = [:]
    var modifiers: Set<UInt32> = []
    var escape: (start: TimeInterval, task: Task<Void, Never>)?
  }

  private static let holdDuration: TimeInterval = 0.6
  private static let modifierMap: [(NSEvent.ModifierFlags, UInt32)] = [
    (.command, 0xffeb), (.shift, 0xffe1), (.option, 0xffe9), (.control, 0xffe3),
    (.function, UInt32(ScreenKeyMap.fnSymbol)),
  ]

  /// Both the system event tap and the local AppKit path route through here.
  /// Returning true consumes the event before menus and window commands run.
  public func shortcut(_ event: NSEvent, target: ViewerShortcutTarget) -> Bool {
    guard controlling, target == .remote else { return false }
    if event.type == .keyUp { return keyUp(event) }
    guard event.type == .keyDown else { return false }
    let flags = event.modifierFlags
    let code = event.keyCode
    if code == ScreenKeyMap.escapeCode, event.isARepeat { return true }
    if code == ScreenKeyMap.escapeCode,
      flags.intersection([.command, .control, .option, .shift, .function]).isEmpty
    {
      updateModifiers(flags, releaseOnly: true)
      if keyboard.escape == nil { beginEscape(at: event.timestamp) }
      return true
    }
    guard Self.isShortcut(event), let symbol = ScreenKeyMap.symbols[code] else {
      return false
    }
    // A new shortcut ends the bare Escape gesture, including a pending hold.
    if keyboard.escape != nil { cancelEscape() }
    press(event, symbol: symbol)
    return true
  }

  private static func keyModifiers(_ event: NSEvent) -> NSEvent.ModifierFlags {
    // AppKit also sets the Fn bit on navigation keys and F1–F20 by themselves.
    let flags = event.modifierFlags
    if (115...126).contains(event.keyCode) || ScreenKeyMap.functionKeys.contains(event.keyCode) {
      return flags.subtracting(.function)
    }
    return flags
  }

  private static func isShortcut(_ event: NSEvent) -> Bool {
    let flags = keyModifiers(event)
    if !flags.intersection([.command, .control, .option, .function]).isEmpty { return true }
    if ScreenKeyMap.functionKeys.contains(event.keyCode) { return true }
    return flags.contains(.shift)
      && (ScreenKeyMap.symbols[event.keyCode] ?? 0) >= 0xff00
  }

  public func typeKey(_ event: NSEvent) {
    guard controlling, !Self.isShortcut(event), event.keyCode != ScreenKeyMap.escapeCode else {
      return
    }
    if let symbol = ScreenKeyMap.symbols[event.keyCode], symbol >= 0xff00,
      !(0xffaa...0xffbd).contains(symbol)
    {
      press(event, symbol: symbol)
    } else if let text = event.characters, text.unicodeScalars.count == 1,
      let scalar = text.unicodeScalars.first,
      scalar.value >= 32, !(0xf700...0xf8ff).contains(scalar.value)
    {
      press(event, symbol: scalar.value < 256 ? scalar.value : 0x0100_0000 | scalar.value)
    }
  }

  public func updateModifiers(_ flags: NSEvent.ModifierFlags, releaseOnly: Bool = false) {
    guard controlling else { return }
    for (flag, symbol) in Self.modifierMap {
      if flags.contains(flag) {
        if !releaseOnly, keyboard.modifiers.insert(symbol).inserted { key(symbol, down: true) }
      } else if keyboard.modifiers.remove(symbol) != nil {
        key(symbol, down: false)
      }
    }
  }

  private func press(_ event: NSEvent, symbol: UInt32) {
    updateModifiers(Self.keyModifiers(event))
    let held = keyboard.keys[event.keyCode] ?? symbol
    keyboard.keys[event.keyCode] = held
    key(held, down: true)
  }

  @discardableResult
  public func keyUp(_ event: NSEvent) -> Bool {
    if event.keyCode == ScreenKeyMap.escapeCode, let escape = keyboard.escape {
      cancelEscape()
      if event.timestamp >= escape.start + Self.holdDuration {
        control(false)
      } else {
        key(ScreenKeyMap.escapeSymbol, down: true)
        key(ScreenKeyMap.escapeSymbol, down: false)
      }
      return true
    }
    guard let symbol = keyboard.keys.removeValue(forKey: event.keyCode) else { return false }
    key(symbol, down: false)
    return true
  }

  // Defer only bare Escape. The timestamp check on key-up also covers a busy
  // main run loop that delivers the release before the hold timer can fire.
  private func beginEscape(at start: TimeInterval) {
    let deadline = ContinuousClock.now + .seconds(Self.holdDuration)
    let end = Date().addingTimeInterval(Self.holdDuration)
    let task = Task { [weak self] in
      try? await Task.sleep(for: .milliseconds(180))
      guard !Task.isCancelled else { return }
      self?.escapeProgress = end.addingTimeInterval(-Self.holdDuration)...end
      try? await Task.sleep(until: deadline, clock: .continuous)
      guard !Task.isCancelled else { return }
      self?.control(false)
    }
    keyboard.escape = (start, task)
  }

  private func cancelEscape() {
    keyboard.escape?.task.cancel()
    keyboard.escape = nil
    escapeProgress = nil
  }

  func resetKeyboard() {
    cancelEscape()
    keyboard = Keyboard()
  }
}
