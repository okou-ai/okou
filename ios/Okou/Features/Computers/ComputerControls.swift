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
  let desktop: ComputerDesktopInput
  let isMac: Bool
  private(set) var arrows = false
  private var active: (() -> Bool)?

  init(desktop: ComputerDesktopInput, isMac: Bool, active: @escaping () -> Bool) {
    self.desktop = desktop
    self.isMac = isMac
    self.active = active
  }

  var showsPanel: Bool { isMac && (arrows || !desktop.modifiers.isEmpty) }

  func toggleArrows() {
    guard isMac, active?() == true else { return }
    arrows.toggle()
  }

  func close() {
    guard active != nil else { return }
    active = nil
    desktop.releaseModifiers()
  }

  func tap(_ key: DesktopModifier) {
    guard isMac, active?() == true else { return }
    desktop.tap(key)
  }

  func lock(_ key: DesktopModifier) {
    guard isMac, active?() == true else { return }
    desktop.lock(key)
  }

  func release() {
    guard active?() == true else { return }
    desktop.releaseModifiers()
  }

  func shortcut(_ key: String) {
    guard active?() == true else { return }
    desktop.key(key)
  }

  func type(_ text: String) {
    guard active?() == true else { return }
    if text == "\u{7F}" { shortcut("Backspace") } else { desktop.text(text) }
  }
}

/// Do not retain a local transcript of the user's keys.
struct ComputerKeyboard: UIViewRepresentable {
  let stream: ComputerStream
  let desktop: ComputerDesktopInput
  let close: () -> Void

  func makeUIView(context: Context) -> Receiver {
    let isMac = stream.selection.computer.isMac
    let keys = ComputerKeyInput(desktop: desktop, isMac: isMac) { [weak stream, desktop] in
      guard let stream else { return false }
      return stream.acceptsInput && stream.hasVideo && stream.desktop === desktop
    }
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
    private var panel: UIView?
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
        ComputerKeys(
          keys: keys, close: { [weak self] in _ = self?.resignFirstResponder() },
          showPanel: { [weak self] show in self?.showPanel(show) })
      }
      .margins(.horizontal, 0)
      .margins(.vertical, OkouSpace.xs)
      .makeContentView()
      content.frame = bar.bounds
      content.autoresizingMask = [.flexibleWidth, .flexibleHeight]
      bar.addSubview(content)
    }

    // Match the current software keyboard so the accessory stays under the
    // finger during a double tap. Keep the same responder and input language.
    private func showPanel(_ show: Bool) {
      guard isFirstResponder, let window, show != (panel != nil) else { return }
      if show {
        let edge = bar.convert(bar.bounds, to: window as any UICoordinateSpace).maxY
        let height = max(OkouControl.minimumTarget * 5, window.bounds.maxY - edge)
        let content = UIHostingConfiguration { [keys] in ComputerKeyPanel(keys: keys) }
          .margins(.all, 0)
          .makeContentView()
        content.frame = CGRect(x: 0, y: 0, width: bar.bounds.width, height: height)
        content.autoresizingMask = .flexibleWidth
        content.overrideUserInterfaceStyle = .dark
        content.backgroundColor = UIColor(OkouColor.background)
        panel = content
      } else {
        panel = nil
      }
      reloadInputViews()
    }

    required init?(coder: NSCoder) { nil }
    override var inputView: UIView? { panel }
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
