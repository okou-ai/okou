import CoreGraphics
import Foundation

#if SWIFT_PACKAGE
  import OkouCore
#endif

/// The browser sends X11 keysyms and framebuffer pixels. CGEvent uses virtual key
/// codes and global display points (including on Retina displays).
final class Input {
  private let lock = NSLock()
  private let bounds: CGRect
  private let width: Int
  private let height: Int
  private let doubleClickInterval: TimeInterval
  private let deliver: (CGEvent) -> Void
  private var firstPress: TimeInterval?
  private var clickCount: Int64 = 1
  private var position: CGPoint = .zero
  private var buttons = 0
  private var held: Set<Int> = []
  private let source = CGEventSource(stateID: .privateState)

  init(
    bounds: CGRect, width: Int, height: Int, doubleClickInterval: TimeInterval,
    deliver: @escaping (CGEvent) -> Void = { $0.post(tap: .cghidEventTap) }
  ) {
    self.bounds = bounds
    self.width = width
    self.height = height
    self.doubleClickInterval = doubleClickInterval
    self.deliver = deliver
  }

  func apply(_ line: String, at time: TimeInterval = ProcessInfo.processInfo.systemUptime) {
    lock.lock()
    defer { lock.unlock() }
    let fields = line.split(separator: " ")
    let values = fields.dropFirst().compactMap { Int($0) }
    if fields.first == "P", values.count == 3 {
      let next = point(values[1], values[2])
      if next != position || values[0] & ~1 != 0 { firstPress = nil }
      position = next
      pointer(values[0], at: time)
    } else if fields.first == "W", values.count == 4,
      let dx = Int16(exactly: values[2]), let dy = Int16(exactly: values[3])
    {
      firstPress = nil
      let event = CGEvent(
        scrollWheelEvent2Source: source, units: .pixel, wheelCount: 2,
        wheel1: -Int32(dy), wheel2: -Int32(dx), wheel3: 0)
      event?.location = point(values[0], values[1])
      post(event)
    } else if fields.first == "K", values.count == 2 {
      firstPress = nil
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
    firstPress = nil
    if buttons != 0 { pointer(0, at: ProcessInfo.processInfo.systemUptime) }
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
      case ScreenKeyMap.fnSymbol: flags.insert(.maskSecondaryFn)
      default: break
      }
    }
    return flags
  }

  private func post(_ event: CGEvent?, preserving mask: CGEventFlags = []) {
    guard let event else { return }
    event.flags = mask.isEmpty ? flags : flags.union(event.flags.intersection(mask))
    deliver(event)
  }

  private func pointer(_ mask: Int, at time: TimeInterval) {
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
      let pressed = mask & bit != 0
      let event = CGEvent(mouseEventSource: source, mouseType: pressed ? down : up,
                          mouseCursorPosition: position, mouseButton: button)
      // The wire carries button edges. AppKit also needs the same click count
      // on both edges of the second click to open an item or select a word.
      if button == .left {
        if pressed {
          let repeated = firstPress.map { time - $0 <= doubleClickInterval } ?? false
          clickCount = repeated ? 2 : 1
          firstPress = repeated ? nil : time
        }
        event?.setIntegerValueField(.mouseEventClickState, value: clickCount)
      }
      post(event)
    }
    let wheel = mask & ~buttons
    if wheel & 120 != 0 {
      post(CGEvent(scrollWheelEvent2Source: source, units: .line, wheelCount: 2,
                   wheel1: wheel & 8 != 0 ? 3 : (wheel & 16 != 0 ? -3 : 0),
                   wheel2: wheel & 32 != 0 ? 3 : (wheel & 64 != 0 ? -3 : 0), wheel3: 0))
    }
    buttons = mask
  }

  private func key(_ symbol: Int, down: Bool) {
    let plain = (65...90).contains(symbol) ? symbol + 32 : symbol
    let code = ScreenKeyMap.codes[plain]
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
    if printable,
      flags.intersection([.maskCommand, .maskControl, .maskAlternate, .maskSecondaryFn]).isEmpty,
      let scalar = Unicode.Scalar(value)
    {
      let text = Array(String(scalar).utf16)
      event?.keyboardSetUnicodeString(stringLength: text.count, unicodeString: text)
    }
    // Spaces and Mission Control match the native arrow flags as well as Control.
    let isArrow = (0xff51...0xff54).contains(symbol)
    post(event, preserving: isArrow ? [.maskSecondaryFn, .maskNumericPad] : [])
  }
}
