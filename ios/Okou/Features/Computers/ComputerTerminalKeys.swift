import GhosttyTerminal
import Observation

/// One keyboard focus in the terminal. Send semantic keys through Ghostty so
/// the running program's keyboard mode decides how they are encoded.
@MainActor @Observable
final class ComputerTerminalKeys: ComputerKeyActions {
  let showsModifiers = true
  private(set) var arrows = false
  private var selection = ComputerModifiers()
  var modifiers: [DesktopModifier: DesktopModifier.Hold] { selection.values }
  private var send: ((TerminalKeyPress) -> Void)?

  init(send: @escaping (TerminalKeyPress) -> Void) {
    self.send = send
  }

  func toggleArrows() {
    guard send != nil else { return }
    arrows.toggle()
  }

  func tap(_ key: DesktopModifier) {
    guard send != nil else { return }
    selection.tap(key, at: .now)
  }

  func lock(_ key: DesktopModifier) {
    guard send != nil else { return }
    selection.lock(key)
  }

  func release() {
    selection = ComputerModifiers()
  }

  func close() {
    send = nil
    release()
    arrows = false
  }

  private static let navigation: [String: TerminalKey] = [
    "Escape": .escape, "Tab": .tab, "Home": .home, "End": .end,
    "PageUp": .pageUp, "PageDown": .pageDown, "ArrowLeft": .arrowLeft,
    "ArrowRight": .arrowRight, "ArrowUp": .arrowUp, "ArrowDown": .arrowDown
  ]

  func shortcut(_ key: String) {
    guard let code = Self.navigation[key] else { return }
    press(TerminalKeyPress(code))
  }

  /// Leave ordinary input, composition and text batches to the native terminal.
  func handle(_ text: String) -> Bool {
    guard send != nil, !modifiers.isEmpty, text.utf8.count == 1,
      let byte = text.utf8.first
    else { return false }
    switch byte {
    case 8, 127: press(TerminalKeyPress(.backspace))
    case 9: press(TerminalKeyPress(.tab))
    case 10, 13: press(TerminalKeyPress(.enter))
    case 32...126:
      guard let character = text.lowercased().first,
        let key = TerminalKeyPress(typing: character)
      else { return false }
      press(key)
    default: return false
    }
    return true
  }

  private func press(_ key: TerminalKeyPress) {
    guard let send else { return }
    var key = key
    for modifier in modifiers.keys {
      switch modifier {
      case .command: key.modifiers.insert(.super_)
      case .shift: key.modifiers.insert(.shift)
      case .option: key.modifiers.insert(.alt)
      case .control: key.modifiers.insert(.ctrl)
      }
    }
    selection.consume()
    send(key)
  }
}
