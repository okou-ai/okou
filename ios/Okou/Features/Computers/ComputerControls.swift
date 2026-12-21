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

struct ComputerKeys: View {
  let input: ComputerInput
  let close: () -> Void

  var body: some View {
    HStack(spacing: OkouSpace.xs) {
      ScrollView(.horizontal, showsIndicators: false) {
        HStack(spacing: OkouSpace.xs) {
          key("Esc", "Escape")
          key("Tab", "Tab")
          key("←", "ArrowLeft")
          key("↑", "ArrowUp")
          key("↓", "ArrowDown")
          key("→", "ArrowRight")
        }
      }
      Button(action: close) {
        OkouIcon("chevron-down", size: OkouIconSize.standard)
          .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
      }
      .accessibilityLabel(computerText("Hide keyboard"))
    }
    .font(.okou(.subheadline).weight(.medium))
    .padding(.horizontal, OkouSpace.sm)
    .background {
      ComputerKeyboard(send: sendInput)
    }
  }

  private func sendInput(_ text: String) {
    if text == "\u{7F}" { input.send("key", "Backspace") } else { input.send("text", text) }
  }

  private func key(_ label: String, _ code: String) -> some View {
    Button {
      input.send("key", code)
    } label: {
      Text(verbatim: label)
        .frame(minWidth: OkouControl.minimumTarget, minHeight: OkouControl.minimumTarget)
        .background(OkouColor.nestedFill, in: RoundedRectangle(cornerRadius: OkouRadius.small))
    }
  }
}

/// Do not retain a local transcript of the user's keys.
private struct ComputerKeyboard: UIViewRepresentable {
  let send: (String) -> Void

  func makeUIView(context: Context) -> Receiver {
    let receiver = Receiver()
    receiver.send = send
    return receiver
  }

  func updateUIView(_ view: Receiver, context: Context) { view.send = send }
  static func dismantleUIView(_ view: Receiver, coordinator: Void) {
    view.resignFirstResponder()
    view.send = nil
  }

  final class Receiver: UIView, UIKeyInput {
    var send: ((String) -> Void)?
    override var canBecomeFirstResponder: Bool { true }
    var hasText: Bool { true }
    var autocapitalizationType: UITextAutocapitalizationType = .none
    var autocorrectionType: UITextAutocorrectionType = .no
    var smartQuotesType: UITextSmartQuotesType = .no
    var smartDashesType: UITextSmartDashesType = .no
    func insertText(_ text: String) { send?(text) }
    func deleteBackward() { send?("\u{7F}") }
    override func didMoveToWindow() {
      super.didMoveToWindow()
      if window != nil { becomeFirstResponder() }
    }
  }
}
