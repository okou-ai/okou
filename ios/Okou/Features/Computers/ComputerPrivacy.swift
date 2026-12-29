import SwiftUI

/// A handoff inherits the live cover. Only confirmed local changes are remembered.
@MainActor
struct ComputerPrivacy {
  enum Style: UInt8, CaseIterable, Sendable {
    case off, work, cloud, peek, black

    var name: String {
      switch self {
      case .off: computerText("Off")
      case .work: computerText("On the clock")
      case .cloud: computerText("In the cloud")
      case .peek: computerText("No peeking")
      case .black: computerText("Black screen")
      }
    }
  }

  enum Event: UInt8 {
    case applied, unavailable, locked, lockFailed
  }

  private(set) var current = Style.off
  private(set) var pending: Style?
  private(set) var last: Style
  private(set) var event: Event?
  private let remember: (Style) -> Void
  let locked: () -> Void

  init(
    saved: Style?, inherited: Style? = nil, remember: @escaping (Style) -> Void,
    locked: @escaping () -> Void
  ) {
    current = inherited ?? .off
    last = current == .off ? saved ?? .work : current
    self.remember = remember
    self.locked = locked
  }

  mutating func beginChange(to style: Style) -> Bool {
    guard pending == nil, current != style else { return false }
    event = nil
    pending = style
    return true
  }

  mutating func receive(_ bytes: Data) throws {
    guard bytes.count == 2, let style = Style(rawValue: bytes[bytes.startIndex]),
      let result = Event(rawValue: bytes[bytes.startIndex + 1])
    else { throw ComputerConnectionFailure.invalidVideo }
    switch result {
    case .applied:
      guard style == pending else { throw ComputerConnectionFailure.invalidVideo }
      if style != .off { last = style }
      remember(style)
      pending = nil
    case .unavailable:
      pending = nil
    case .locked:
      guard style == .off else { throw ComputerConnectionFailure.invalidVideo }
    case .lockFailed:
      guard style != .off else { throw ComputerConnectionFailure.invalidVideo }
    }
    current = style
    event = result
  }

  var message: String {
    if pending != nil { return computerText("Waiting for the remote Mac…") }
    switch event {
    case .unavailable: return computerText("Couldn’t change Privacy screen on the remote Mac.")
    case .locked: return computerText("The remote Mac was locked locally. Privacy screen is off.")
    case .lockFailed:
      return computerText("Couldn’t lock the remote Mac. Privacy screen is still on.")
    default:
      return current == .off
        ? computerText("Choose a screen to turn on privacy.")
        : computerText(
          "macOS dialogs may appear over the cover. The local keyboard and mouse still work.")
    }
  }
}

struct ComputerPrivacyControls: View {
  let privacy: ComputerPrivacy
  let select: (ComputerPrivacy.Style) -> Void

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      Toggle(
        computerText("Privacy screen"),
        isOn: Binding(
          get: { privacy.current != .off },
          set: { select($0 ? privacy.last : .off) })
      )
      .font(.okou(.subheadline).weight(.medium))
      .tint(OkouColor.primary)
      .accessibilityIdentifier("computer-privacy")
      HStack(spacing: OkouSpace.sm) {
        ForEach(ComputerPrivacy.Style.allCases.filter { $0 != .off }, id: \.self) { style in
          let selected = style == privacy.current
          Button {
            select(style)
          } label: {
            Image("ComputerPrivacy\(style.rawValue)")
              .resizable().scaledToFill()
              .frame(
                maxWidth: .infinity, minHeight: OkouControl.minimumTarget,
                maxHeight: OkouControl.largeHeight
              )
              .clipShape(RoundedRectangle(cornerRadius: OkouRadius.control))
              .overlay {
                RoundedRectangle(cornerRadius: OkouRadius.control)
                  .strokeBorder(
                    selected ? OkouColor.primary : OkouColor.border,
                    lineWidth: selected ? OkouSpace.two : OkouSpace.one)
              }
          }
          .accessibilityLabel(style.name)
          .accessibilityAddTraits(selected ? .isSelected : [])
          .accessibilityIdentifier("computer-privacy-\(style.rawValue)")
        }
      }
      Text(privacy.message)
        .font(.okou(.caption))
        .foregroundStyle(OkouColor.mutedForeground)
        .fixedSize(horizontal: false, vertical: true)
    }
    .disabled(privacy.pending != nil)
  }
}
