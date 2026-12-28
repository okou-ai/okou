import SwiftUI
import UIKit

@MainActor
protocol ComputerKeyActions: AnyObject {
  var showsModifiers: Bool { get }
  var arrows: Bool { get }
  var modifiers: [DesktopModifier: DesktopModifier.Hold] { get }

  func toggleArrows()
  func tap(_ key: DesktopModifier)
  func lock(_ key: DesktopModifier)
  func release()
  func shortcut(_ key: String)
}

/// Keep the native responder, input method and keyboard until the user
/// explicitly requests navigation. Both viewers host the same accessory.
final class ComputerKeyBar: UIInputView {
  init(keys: any ComputerKeyActions, responder: UIResponder, onPanel: @escaping (UIView?) -> Void) {
    let height = OkouControl.largeHeight + OkouSpace.sm
    super.init(frame: CGRect(x: 0, y: 0, width: 0, height: height), inputViewStyle: .keyboard)
    autoresizingMask = .flexibleWidth
    overrideUserInterfaceStyle = .dark
    backgroundColor = UIColor(OkouColor.background)
    let content = UIHostingConfiguration { [weak self, weak responder] in
      ComputerKeys(
        keys: keys,
        close: { _ = responder?.resignFirstResponder() },
        showPanel: { show in
          guard let self, let responder, responder.isFirstResponder, let window = self.window
          else { return }
          onPanel(show ? self.navigation(keys, in: window) : nil)
          responder.reloadInputViews()
        })
    }
    .margins(.all, 0)
    .makeContentView()
    content.frame = bounds
    content.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    addSubview(content)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { nil }

  private func navigation(_ keys: any ComputerKeyActions, in window: UIWindow) -> UIView {
    let edge = convert(bounds, to: window as any UICoordinateSpace).maxY
    let height = max(OkouControl.minimumTarget * 5, window.bounds.maxY - edge)
    let content = UIHostingConfiguration { ComputerKeyPanel(keys: keys) }
      .margins(.all, 0)
      .makeContentView()
    content.frame = CGRect(x: 0, y: 0, width: bounds.width, height: height)
    content.autoresizingMask = .flexibleWidth
    content.overrideUserInterfaceStyle = .dark
    content.backgroundColor = UIColor(OkouColor.background)
    return content
  }
}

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

struct ComputerInputFeedback: View {
  let desktop: ComputerDesktopInput

  var body: some View {
    let modifiers = desktop.feedbackModifiers
    let active = DesktopModifier.allCases.filter { modifiers[$0] != nil }
    if desktop.dragging || !active.isEmpty {
      HStack(spacing: OkouSpace.sm) {
        ForEach(active, id: \.self) { key in
          let locked = modifiers[key] == .locked
          HStack(spacing: OkouSpace.xs) {
            Text(verbatim: key.glyph)
              .font(.okou(.headline))
              .foregroundStyle(OkouColor.primary)
            if locked {
              OkouIcon("lock", size: OkouIconSize.badge)
            } else if active.count == 1 && !desktop.dragging {
              Text(verbatim: key.name)
            }
          }
          .accessibilityElement(children: .ignore)
          .accessibilityLabel(Text(verbatim: key.name))
          .accessibilityValue(locked ? computerText("Locked") : "")
        }
        if desktop.dragging {
          Circle().fill(OkouColor.primary)
            .frame(width: OkouSpace.sm, height: OkouSpace.sm)
          Text(computerText("Dragging"))
        }
      }
      .font(.okou(.footnote).weight(.medium))
      .padding(.horizontal, OkouSpace.md)
      .padding(.vertical, OkouSpace.six)
      .background(.regularMaterial, in: Capsule())
      .accessibilityElement(children: .combine)
      .accessibilityIdentifier("computer-input-feedback")
      .padding(OkouSpace.md)
    }
  }
}

struct ComputerKeys: View {
  let keys: any ComputerKeyActions
  let close: () -> Void
  let showPanel: (Bool) -> Void
  var openKeyboard: (() -> Void)?

  var body: some View {
    GeometryReader { proxy in
      // On narrower screens keep dismissal reachable without shrinking the touch targets.
      let count: CGFloat = keys.showsModifiers ? 8 : 7
      let width = max(OkouControl.minimumTarget, (proxy.size.width - OkouSpace.sm) / count)
      HStack(spacing: 0) {
        ScrollView(.horizontal, showsIndicators: false) {
          HStack(spacing: 0) {
            key("escape", "Esc", "Escape", width)
            key("arrow.right.to.line", "Tab", "Tab", width)
            if keys.showsModifiers {
              ForEach(DesktopModifier.allCases, id: \.self) { modifier in
                modifierKey(modifier, width: width)
              }
              if let openKeyboard {
                Button(action: openKeyboard) { symbol("keyboard").keycap(width) }
                  .accessibilityLabel(computerText("Keyboard"))
              } else {
                Button(action: keys.toggleArrows) {
                  symbol("arrow.up.and.down.and.arrow.left.and.right")
                    .keycap(width, selected: keys.arrows)
                }
                .accessibilityLabel(
                  keys.arrows ? computerText("Letter keys") : computerText("Arrow keys")
                )
                .accessibilityAddTraits(keys.arrows ? .isSelected : [])
              }
            } else {
              key("arrow.left", "←", "ArrowLeft", width)
              key("arrow.up", "↑", "ArrowUp", width)
              key("arrow.down", "↓", "ArrowDown", width)
              key("arrow.right", "→", "ArrowRight", width)
            }
          }
        }
        .scrollBounceBehavior(.basedOnSize, axes: .horizontal)
        Button(action: close) {
          symbol(openKeyboard == nil ? "keyboard.chevron.compact.down" : "xmark").keycap(width)
        }
        .accessibilityLabel(
          openKeyboard == nil ? computerText("Hide keyboard") : computerText("Close shortcuts"))
      }
      .padding(.horizontal, OkouSpace.xs)
      .background(OkouColor.accent, in: Capsule())
      .overlay {
        Capsule().strokeBorder(OkouColor.nestedFill, lineWidth: OkouSpace.one)
          .allowsHitTesting(false)
      }
    }
    .frame(height: OkouControl.largeHeight)
    .padding(.horizontal, OkouSpace.sm)
    .padding(.bottom, OkouSpace.sm)
    .okouPlainButtonStyle(.circle)
    .onChange(of: keys.arrows) { _, show in showPanel(show) }
  }

  private func symbol(_ name: String) -> some View {
    Image(systemName: name)
      .font(.system(size: OkouIconSize.toolbarMark, weight: .medium))
      .accessibilityHidden(true)
  }

  private func key(_ icon: String, _ label: String, _ code: String, _ width: CGFloat) -> some View {
    Button {
      keys.shortcut(code)
    } label: {
      symbol(icon).keycap(width)
    }
    .accessibilityLabel(Text(verbatim: label))
  }

  private func modifierKey(_ key: DesktopModifier, width: CGFloat) -> some View {
    let state = keys.modifiers[key]
    let locked = state == .locked
    let value = locked ? computerText("Locked") : state == .once ? computerText("Next key") : ""
    let cap = symbol(key.name.lowercased())
      .keycap(width, selected: locked, armed: state == .once)
    return Group {
      if let desktop = keys as? ComputerKeyInput {
        cap.overlay { ModifierTouch(keys: desktop, key: key) }
          .okouHoverEffect(.circle)
          .accessibilityElement(children: .ignore)
          .accessibilityAddTraits(.isButton)
          .accessibilityAction { keys.tap(key) }
      } else {
        Button {
          keys.tap(key)
        } label: {
          cap
        }
      }
    }
    .overlay(alignment: .top) {
      if locked {
        OkouIcon("lock", size: OkouIconSize.runningBadge)
          .foregroundStyle(OkouColor.primaryForeground)
          .frame(width: OkouIconSize.badge, height: OkouIconSize.badge)
          .background(OkouColor.primary, in: Circle())
          .overlay { Circle().stroke(OkouColor.accent, lineWidth: OkouSpace.one) }
          .offset(x: OkouSpace.md, y: OkouSpace.six)
          .allowsHitTesting(false)
          .accessibilityHidden(true)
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
  }
}

/// Track the physical finger independently of gestures in the desktop window.
/// A SwiftUI Button alone only fires after the modifier finger lifts.
private struct ModifierTouch: UIViewRepresentable {
  let keys: ComputerKeyInput
  let key: DesktopModifier

  func makeUIView(context: Context) -> UIControl {
    let control = UIControl()
    control.addAction(UIAction { _ in keys.press(key) }, for: .touchDown)
    control.addAction(UIAction { _ in keys.lift(key, inside: true) }, for: .touchUpInside)
    control.addAction(
      UIAction { _ in keys.lift(key, inside: false) }, for: [.touchUpOutside, .touchCancel])
    return control
  }

  func updateUIView(_ view: UIControl, context: Context) {}
}

extension View {
  fileprivate func keycap(
    _ width: CGFloat, selected: Bool = false, armed: Bool = false
  ) -> some View {
    offset(y: armed ? -OkouSpace.two : 0)
      .foregroundStyle(
        selected ? OkouColor.primaryForeground : armed ? OkouColor.primary : OkouColor.foreground
      )
      .frame(width: OkouControl.inlineActionHeight, height: OkouControl.inlineActionHeight)
      .background(selected ? OkouColor.primary : OkouColor.card, in: Circle())
      .overlay(alignment: .bottom) {
        if armed {
          Capsule().fill(OkouColor.primary)
            .frame(width: OkouSpace.lg, height: OkouSpace.three)
            .padding(.bottom, OkouSpace.xs)
        }
      }
      .frame(width: width, height: OkouControl.largeHeight)
      .contentShape(Rectangle())
  }
}

/// Navigation is the only surface that replaces the system keyboard.
private struct ComputerKeyPanel: View {
  let keys: any ComputerKeyActions

  var body: some View {
    VStack(spacing: 0) {
      HStack(spacing: 0) {
        key("Home")
        key("↑", "ArrowUp")
        key("End")
      }
      HStack(spacing: 0) {
        key("←", "ArrowLeft")
        Button(action: keys.toggleArrows) {
          Image(systemName: "keyboard").panelKey()
        }
        .accessibilityLabel(computerText("Letter keys"))
        key("→", "ArrowRight")
      }
      HStack(spacing: 0) {
        key("PgUp", "PageUp")
        key("↓", "ArrowDown")
        key("PgDn", "PageDown")
      }
      if !keys.modifiers.isEmpty {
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
    .okouPlainButtonStyle()
    .padding(.horizontal, OkouSpace.xs)
    .lineLimit(1)
  }

  @ViewBuilder
  private func status(_ state: DesktopModifier.Hold, _ title: String) -> some View {
    let selected = DesktopModifier.allCases.filter { keys.modifiers[$0] == state }
    if !selected.isEmpty {
      Text(verbatim: selected.map(\.glyph).joined())
      Text(verbatim: title)
    }
  }

  private func key(_ title: String, _ code: String? = nil) -> some View {
    Button {
      keys.shortcut(code ?? title)
    } label: {
      Text(verbatim: title).panelKey()
    }
  }
}

extension View {
  fileprivate func panelKey() -> some View {
    frame(maxWidth: .infinity, maxHeight: .infinity)
      .background(OkouColor.accent, in: RoundedRectangle(cornerRadius: OkouRadius.control))
      .padding(OkouSpace.two)
      .contentShape(Rectangle())
  }
}
