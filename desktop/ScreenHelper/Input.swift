import CoreGraphics
import Foundation

/// The browser sends X11 keysyms and framebuffer pixels. CGEvent uses virtual key
/// codes and global display points (including on Retina displays).
final class Input {
  private let lock = NSLock()
  private let bounds: CGRect
  private let width: Int
  private let height: Int
  private var position: CGPoint = .zero
  private var buttons = 0
  private var held: Set<Int> = []
  private let source = CGEventSource(stateID: .privateState)

  init(bounds: CGRect, width: Int, height: Int) {
    self.bounds = bounds
    self.width = width
    self.height = height
  }

  func apply(_ line: String) {
    lock.lock()
    defer { lock.unlock() }
    let fields = line.split(separator: " ")
    let values = fields.dropFirst().compactMap { Int($0) }
    if fields.first == "P", values.count == 3 {
      position = point(values[1], values[2])
      pointer(values[0])
    } else if fields.first == "W", values.count == 4,
      let dx = Int16(exactly: values[2]), let dy = Int16(exactly: values[3])
    {
      let event = CGEvent(
        scrollWheelEvent2Source: source, units: .pixel, wheelCount: 2,
        wheel1: -Int32(dy), wheel2: -Int32(dx), wheel3: 0)
      event?.location = point(values[0], values[1])
      post(event)
    } else if fields.first == "K", values.count == 2 {
      key(values[1], down: values[0] == 1)
    }
  }

  private func point(_ x: Int, _ y: Int) -> CGPoint {
    CGPoint(
      x: bounds.minX + CGFloat(x) * bounds.width / CGFloat(width),
      y: bounds.minY + CGFloat(y) * bounds.height / CGFloat(height))
  }

  func release() {
    lock.lock()
    defer { lock.unlock() }
    if buttons != 0 { pointer(0) }
    for symbol in held { key(symbol, down: false) }
  }

  private var flags: CGEventFlags {
    var flags: CGEventFlags = []
    for symbol in held {
      switch symbol {
      case 0xffe1, 0xffe2: flags.insert(.maskShift)
      case 0xffe3, 0xffe4: flags.insert(.maskControl)
      case 0xffe9, 0xffea: flags.insert(.maskAlternate)
      case 0xffe7, 0xffe8, 0xffeb, 0xffec: flags.insert(.maskCommand)
      default: break
      }
    }
    return flags
  }

  private func post(_ event: CGEvent?) {
    event?.flags = flags
    event?.post(tap: .cghidEventTap)
  }

  private func pointer(_ mask: Int) {
    let mapping: [(Int, CGMouseButton, CGEventType, CGEventType, CGEventType)] = [
      (1, .left, .leftMouseDown, .leftMouseUp, .leftMouseDragged),
      (2, .center, .otherMouseDown, .otherMouseUp, .otherMouseDragged),
      (4, .right, .rightMouseDown, .rightMouseUp, .rightMouseDragged),
    ]
    if (buttons & 7) == (mask & 7) {
      let drag = mapping.first { buttons & $0.0 != 0 }
      post(CGEvent(mouseEventSource: source, mouseType: drag?.4 ?? .mouseMoved,
                   mouseCursorPosition: position, mouseButton: drag?.1 ?? .left))
    }
    for (bit, button, down, up, _) in mapping where (buttons ^ mask) & bit != 0 {
      post(CGEvent(mouseEventSource: source, mouseType: mask & bit != 0 ? down : up,
                   mouseCursorPosition: position, mouseButton: button))
    }
    let wheel = mask & ~buttons
    if wheel & 120 != 0 {
      post(CGEvent(scrollWheelEvent2Source: source, units: .line, wheelCount: 2,
                   wheel1: wheel & 8 != 0 ? 3 : (wheel & 16 != 0 ? -3 : 0),
                   wheel2: wheel & 32 != 0 ? 3 : (wheel & 64 != 0 ? -3 : 0), wheel3: 0))
    }
    buttons = mask
  }

  private static let codes: [Int: CGKeyCode] = {
    var map: [Int: CGKeyCode] = [
      0xff08: 51, 0xff09: 48, 0xff0d: 36, 0xff1b: 53, 0xffff: 117, 0xff8d: 76,
      0xff50: 115, 0xff51: 123, 0xff52: 126, 0xff53: 124, 0xff54: 125, 0xff55: 116,
      0xff56: 121, 0xff57: 119, 0xffe1: 56, 0xffe2: 60, 0xffe3: 59, 0xffe4: 62,
      0xffe5: 57, 0xffe7: 55, 0xffe8: 54, 0xffe9: 58, 0xffea: 61, 0xffeb: 55, 0xffec: 54,
    ]
    let functionKeys: [CGKeyCode] = [122, 120, 99, 118, 96, 97, 98, 100, 101, 109, 103, 111]
    for (index, code) in functionKeys.enumerated() { map[0xffbe + index] = code }
    let keys = #"asdfghjklzxcvbnmqwertyuiop1234567890-=[]\;',./` "#
    let codes: [CGKeyCode] = [
      0, 1, 2, 3, 5, 4, 38, 40, 37, 6, 7, 8, 9, 11, 45, 46, 12, 13, 14, 15, 17,
      16, 32, 34, 31, 35, 18, 19, 20, 21, 23, 22, 26, 28, 25, 29, 27, 24, 33, 30, 42,
      41, 39, 43, 47, 44, 50, 49,
    ]
    for (char, code) in zip(keys.utf8, codes) { map[Int(char)] = code }
    return map
  }()

  private func key(_ symbol: Int, down: Bool) {
    let plain = (65...90).contains(symbol) ? symbol + 32 : symbol
    let code = Self.codes[plain]
    let value = symbol >= 0x01000000 ? symbol - 0x01000000 : symbol
    let printable = (32...255).contains(symbol) || symbol >= 0x01000000
    guard code != nil || printable else { return }
    if down {
      guard held.count < 256 else { return }
      held.insert(symbol)
    } else {
      held.remove(symbol)
    }
    let event = CGEvent(keyboardEventSource: source, virtualKey: code ?? 0, keyDown: down)
    if printable, flags.intersection([.maskCommand, .maskControl, .maskAlternate]).isEmpty,
       let scalar = Unicode.Scalar(value) {
      let text = Array(String(scalar).utf16)
      event?.keyboardSetUnicodeString(stringLength: text.count, unicodeString: text)
    }
    post(event)
  }
}
