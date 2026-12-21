import ChatData
import SwiftUI
import UIKit

struct ComputerTrackpad: View {
  let input: ComputerInput
  let controlling: Bool
  @State private var previous = CGSize.zero

  var body: some View {
    VStack(spacing: OkouSpace.sm) {
      OkouIcon("monitor", size: OkouIconSize.large)
      Text(computerText("Trackpad")).font(.okou(.subheadline))
      Text(
        controlling
          ? computerText("Slide to move, tap to click, hold for right-click.")
          : computerText("View only")
      )
      .font(.okou(.footnote)).multilineTextAlignment(.center)
    }
    .foregroundStyle(OkouColor.mutedForeground)
    .padding(OkouSpace.md)
    .frame(maxWidth: .infinity, maxHeight: .infinity)
    .background(OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.card))
    .contentShape(Rectangle())
    .gesture(
      DragGesture(minimumDistance: 3)
        .onChanged(move)
        .onEnded(finish)
    )
    .onTapGesture { if controlling { input.send("click") } }
    .onLongPressGesture { if controlling { input.send("click", "right") } }
    .accessibilityElement(children: .combine)
  }

  private func move(_ value: DragGesture.Value) {
    let translation = value.translation
    let delta = CGSize(
      width: translation.width - previous.width,
      height: translation.height - previous.height)
    previous = translation
    input.send("move", delta: delta)
  }

  private func finish(_ value: DragGesture.Value) { previous = .zero }
}

/// Keyboard events and the accessory belong to the same focus period.
@MainActor @Observable
final class ComputerKeyInput {
  let mode: ChatComputer.Mode
  var control = false
  private var send: ((String, String) -> Void)?

  init(mode: ChatComputer.Mode, send: @escaping (String, String) -> Void) {
    self.mode = mode
    self.send = send
  }

  func close() { send = nil }

  func shortcut(_ desktop: String, _ terminal: String) {
    if mode == .desktop { send?("key", desktop) } else { send?("text", terminal) }
  }

  func type(_ text: String) {
    if mode == .desktop {
      if text == "\u{7F}" { send?("key", "Backspace") } else { send?("text", text) }
    } else if control, text.utf8.count == 1, let ascii = text.uppercased().utf8.first,
      (64...95).contains(ascii)
    {
      send?("text", String(UnicodeScalar(ascii - 64)))
      control = false
    } else {
      send?("text", text == "\n" ? "\r" : text)
    }
  }
}

private struct ComputerKeys: View {
  let keys: ComputerKeyInput
  let close: () -> Void

  var body: some View {
    HStack(spacing: OkouSpace.xs) {
      GeometryReader { proxy in
        ScrollView(.horizontal, showsIndicators: false) {
          HStack(spacing: OkouSpace.xs) {
            key("Esc", "Escape", "\u{1B}")
            key("Tab", "Tab", "\t")
            if keys.mode == .terminal {
              Button {
                keys.control.toggle()
              } label: {
                Text(verbatim: "Ctrl").padding(.horizontal, OkouSpace.sm)
                  .frame(
                    minWidth: OkouControl.minimumTarget, maxWidth: .infinity,
                    minHeight: OkouControl.minimumTarget
                  )
                  .background(
                    keys.control ? OkouColor.primary : OkouColor.nestedFill,
                    in: RoundedRectangle(cornerRadius: OkouRadius.small))
              }
            }
            key("←", "ArrowLeft", "\u{1B}[D")
            key("↑", "ArrowUp", "\u{1B}[A")
            key("↓", "ArrowDown", "\u{1B}[B")
            key("→", "ArrowRight", "\u{1B}[C")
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
    .padding(.horizontal, OkouSpace.sm)
    .foregroundStyle(OkouColor.foreground)
    .buttonStyle(.plain)
    .lineLimit(1)
  }

  private func key(_ label: String, _ desktop: String, _ terminal: String) -> some View {
    Button {
      keys.shortcut(desktop, terminal)
    } label: {
      Text(verbatim: label)
        .frame(
          minWidth: OkouControl.minimumTarget, maxWidth: .infinity,
          minHeight: OkouControl.minimumTarget
        )
        .background(OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.small))
    }
  }
}

/// Do not retain a local transcript of the user's keys.
struct ComputerKeyboard: UIViewRepresentable {
  let input: ComputerInput
  let mode: ChatComputer.Mode
  let close: () -> Void

  func makeUIView(context: Context) -> Receiver {
    let keys = ComputerKeyInput(mode: mode) { [input] in input.send($0, $1) }
    return Receiver(keys: keys, close: close)
  }

  func updateUIView(_ view: Receiver, context: Context) { view.close = close }

  static func dismantleUIView(_ view: Receiver, coordinator: Void) {
    view.close = nil
    view.keys.close()
    _ = view.resignFirstResponder()
  }

  final class Receiver: UIView, UIKeyInput {
    let keys: ComputerKeyInput
    var close: (() -> Void)?
    private let bar = UIInputView(
      frame: CGRect(x: 0, y: 0, width: 0, height: OkouControl.largeHeight),
      inputViewStyle: .keyboard)

    init(keys: ComputerKeyInput, close: @escaping () -> Void) {
      self.keys = keys
      self.close = close
      super.init(frame: .zero)
      bar.autoresizingMask = .flexibleWidth
      bar.overrideUserInterfaceStyle = .dark
      bar.backgroundColor = UIColor(OkouColor.background)
      let content = UIHostingConfiguration {
        ComputerKeys(keys: keys) { [weak self] in _ = self?.resignFirstResponder() }
      }
      .margins(.horizontal, 0)
      .margins(.vertical, OkouSpace.xs)
      .makeContentView()
      content.frame = bar.bounds
      content.autoresizingMask = [.flexibleWidth, .flexibleHeight]
      bar.addSubview(content)
    }

    required init?(coder: NSCoder) { nil }
    override var inputAccessoryView: UIView? { bar }
    override var canBecomeFirstResponder: Bool { true }
    var hasText: Bool { true }
    var autocapitalizationType: UITextAutocapitalizationType = .none
    var autocorrectionType: UITextAutocorrectionType = .no
    var smartQuotesType: UITextSmartQuotesType = .no
    var smartDashesType: UITextSmartDashesType = .no
    func insertText(_ text: String) { keys.type(text) }
    func deleteBackward() { keys.type("\u{7F}") }

    override func didMoveToWindow() {
      super.didMoveToWindow()
      if window != nil { becomeFirstResponder() }
    }

    override func resignFirstResponder() -> Bool {
      guard super.resignFirstResponder() else { return false }
      keys.close()
      close?()
      return true
    }
  }
}
