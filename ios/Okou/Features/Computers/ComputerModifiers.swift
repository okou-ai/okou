import Foundation

enum DesktopModifier: UInt32, CaseIterable {
  case command = 0xffeb
  case shift = 0xffe1
  case option = 0xffe9
  case control = 0xffe3

  enum Hold {
    case once, locked
  }
}

/// Each input owner keeps its own selection. Only the desktop writer holds
/// actual keys down between packets. Ghostty receives complete key presses.
struct ComputerModifiers {
  var values: [DesktopModifier: DesktopModifier.Hold] = [:]
  private var lastTap: (key: DesktopModifier, time: ContinuousClock.Instant)?

  mutating func tap(_ key: DesktopModifier, at now: ContinuousClock.Instant) {
    let previous = lastTap
    lastTap = nil
    switch values[key] {
    case nil:
      values[key] = .once
      lastTap = (key, now)
    case .once:
      if let previous, previous.key == key, now - previous.time < .milliseconds(350) {
        values[key] = .locked
      } else {
        values[key] = nil
      }
    case .locked:
      values[key] = nil
    }
  }

  mutating func lock(_ key: DesktopModifier) {
    lastTap = nil
    values[key] = .locked
  }

  mutating func consume() {
    values = values.filter { $0.value == .locked }
    lastTap = nil
  }
}
