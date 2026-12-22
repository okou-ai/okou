import SwiftUI

extension DesktopModifier {
  var glyph: String {
    switch self {
    case .command: "⌘"
    case .shift: "⇧"
    case .option: "⌥"
    case .control: "⌃"
    }
  }

  fileprivate var name: String {
    switch self {
    case .command: "Command"
    case .shift: "Shift"
    case .option: "Option"
    case .control: "Control"
    }
  }
}

struct ComputerKeys: View {
  let keys: ComputerKeyInput
  let close: () -> Void
  let showPanel: (Bool) -> Void

  var body: some View {
    HStack(spacing: 0) {
      GeometryReader { proxy in
        ScrollView(.horizontal, showsIndicators: false) {
          HStack(spacing: 0) {
            if keys.isMac {
              ForEach(DesktopModifier.allCases, id: \.self) { modifier in
                modifierKey(modifier)
              }
            }
            key("Esc", "Escape")
            key("Tab", "Tab")
            if keys.isMac {
              Button(action: keys.toggleArrows) {
                Group {
                  if keys.arrows {
                    Text(verbatim: "ABC")
                  } else {
                    Text(verbatim: "↔").overlay { Text(verbatim: "↕") }.font(.okou(.title2))
                  }
                }
                .keycap()
              }
              .accessibilityLabel(
                keys.arrows ? computerText("Letter keys") : computerText("Arrow keys"))
            } else {
              key("←", "ArrowLeft")
              key("↑", "ArrowUp")
              key("↓", "ArrowDown")
              key("→", "ArrowRight")
            }
          }
          .frame(minWidth: proxy.size.width)
        }
        .scrollBounceBehavior(.basedOnSize, axes: .horizontal)
      }
      Button(action: close) {
        OkouIcon("chevron-down", size: OkouIconSize.standard)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
          .contentShape(Rectangle())
      }
      .accessibilityLabel(computerText("Hide keyboard"))
    }
    .font(.okou(.subheadline).weight(.medium))
    .padding(.horizontal, OkouSpace.xs)
    .foregroundStyle(OkouColor.foreground)
    .buttonStyle(.plain)
    .lineLimit(1)
    .onChange(of: keys.showsPanel) { _, show in showPanel(show) }
  }

  private func key(_ label: String, _ code: String) -> some View {
    Button {
      keys.shortcut(code)
    } label: {
      Text(verbatim: label).keycap()
    }
  }

  private func modifierKey(_ key: DesktopModifier) -> some View {
    let state = keys.desktop.modifiers[key]
    let locked = state == .locked
    let value = locked ? computerText("Locked") : state == .once ? computerText("Next key") : ""
    return Button {
      keys.tap(key)
    } label: {
      Text(verbatim: key.glyph)
        .font(.okou(.title2))
        .foregroundStyle(locked ? OkouColor.primaryForeground : OkouColor.foreground)
        .keycap(locked ? OkouColor.primary : OkouColor.nestedFill)
        .overlay(alignment: .bottom) {
          if state == .once {
            Capsule().fill(OkouColor.primary)
              .frame(width: OkouSpace.lg, height: OkouSpace.three)
              .padding(.bottom, OkouSpace.xs)
          }
        }
    }
    .accessibilityLabel(Text(verbatim: key.name))
    .accessibilityValue(value)
    .accessibilityAddTraits(state == nil ? [] : .isSelected)
    .accessibilityActions {
      if !locked {
        Button(computerText("Lock modifier")) { keys.lock(key) }
      }
    }
    // Keep the badge separate from the accessible, tappable key.
    .overlay(alignment: .topTrailing) {
      if locked {
        OkouIcon("lock", size: OkouIconSize.runningBadge)
          .foregroundStyle(OkouColor.primaryForeground)
          .padding(.trailing, OkouSpace.xs).padding(.top, OkouSpace.two)
          .allowsHitTesting(false)
      }
    }
  }
}

extension View {
  fileprivate func keycap(_ fill: Color = OkouColor.nestedFill) -> some View {
    frame(minWidth: OkouControl.minimumTarget - OkouSpace.xs, maxWidth: .infinity)
      .frame(height: OkouControl.minimumTarget)
      .background(fill, in: RoundedRectangle(cornerRadius: OkouRadius.small))
      .padding(.horizontal, OkouSpace.two)
      .contentShape(Rectangle())
  }
}

/// Only explicit taps on this panel generate printable shortcuts. The system
/// keyboard remains responsible for all ordinary text and marked input.
struct ComputerKeyPanel: View {
  let keys: ComputerKeyInput
  @State private var numbers = false

  var body: some View {
    VStack(spacing: 0) {
      if keys.arrows {
        HStack(spacing: 0) {
          key("Home")
          key("↑", "ArrowUp")
          key("End")
        }
        HStack(spacing: 0) {
          key("←", "ArrowLeft")
          button("ABC", action: keys.toggleArrows)
          key("→", "ArrowRight")
        }
        HStack(spacing: 0) {
          key("PgUp", "PageUp")
          key("↓", "ArrowDown")
          key("PgDn", "PageDown")
        }
      } else {
        row(numbers ? "1234567890" : "qwertyuiop")
        row(numbers ? #"-=[]\;'`"# : "asdfghjkl")
          .padding(.horizontal, OkouSpace.xl)
        HStack(spacing: 0) {
          button("⇧") { keys.tap(.shift) }
            .accessibilityLabel(Text(verbatim: "Shift"))
          characters(numbers ? ",./" : "zxcvbnm")
          key("⌫", "Backspace").accessibilityLabel(computerText("Backspace"))
        }
        HStack(spacing: 0) {
          button(numbers ? "ABC" : "123") { numbers.toggle() }
          key(computerText("Space"), " ").frame(minWidth: OkouControl.minimumTarget * 3)
          key(computerText("Return"), "Enter")
        }
      }
      if !keys.desktop.modifiers.isEmpty {
        Button {
          keys.release()
        } label: {
          HStack(spacing: OkouSpace.sm) {
            status(.locked, computerText("Locked"))
            status(.once, computerText("Next key"))
            OkouIcon("x", size: OkouIconSize.inline)
          }
          .font(.okou(.subheadline))
          .foregroundStyle(OkouColor.primary)
          .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget)
          .contentShape(Rectangle())
        }
        .accessibilityLabel(computerText("Release all modifiers"))
      }
    }
    .font(.okou(.headline))
    .foregroundStyle(OkouColor.foreground)
    .buttonStyle(.plain)
    .padding(.horizontal, OkouSpace.xs)
    .lineLimit(1)
  }

  @ViewBuilder
  private func status(_ state: DesktopModifier.Hold, _ title: String) -> some View {
    let selected = DesktopModifier.allCases.filter { keys.desktop.modifiers[$0] == state }
    if !selected.isEmpty {
      Text(verbatim: selected.map(\.glyph).joined())
      Text(verbatim: title)
    }
  }

  private func row(_ text: String) -> some View {
    HStack(spacing: 0) { characters(text) }
  }

  private func characters(_ text: String) -> some View {
    ForEach(Array(text), id: \.self) { character in
      key(character.uppercased(), String(character))
    }
  }

  private func key(_ title: String, _ code: String? = nil) -> some View {
    button(title) { keys.shortcut(code ?? title) }
  }

  private func button(_ title: String, action: @escaping () -> Void) -> some View {
    Button(action: action) {
      Text(verbatim: title)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(OkouColor.accent, in: RoundedRectangle(cornerRadius: OkouRadius.small))
        .padding(OkouSpace.two)
        .contentShape(Rectangle())
    }
  }
}
