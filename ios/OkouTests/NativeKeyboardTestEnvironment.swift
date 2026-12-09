import ObjectiveC
import UIKit
import XCTest

/// The OkouTests principal class (`NSPrincipalClass`). XCTest creates it when it loads the bundle,
/// so process-wide test setup runs once, before any test, and independently of test order.
@objc(OkouTestEnvironment)
final class OkouTestEnvironment: NSObject, XCTestObservation, Sendable {
  override init() {
    super.init()
    MainActor.assumeIsolated { XCTestObservationCenter.shared.addTestObserver(self) }
  }

  func testBundleWillStart(_ testBundle: Bundle) {
    MainActor.assumeIsolated { NativeKeyboardTestEnvironment.prepare() }
  }
}

/// Hosted tests edit the product's real text inputs without the system keyboard UI.
///
/// In the simulator, UIKit waits for the keyboard daemon (kbd) while it drives the keyboard UI,
/// and kbd stops answering for seconds whenever it loads a language model: on first use, after a
/// linguistic asset update, and when input resumes after an idle period. Those loads landed in
/// unrelated focus and editing waits (#52829). An empty input view keeps the responder chain,
/// UITextInput editing, marked text and the product's input bridges real; only the keyboard UI,
/// which admission tests do not cover, is absent. UIKit still waits for kbd once, during the
/// first input session, so one warm-up session takes that wait before the first test starts.
@MainActor
enum NativeKeyboardTestEnvironment {
  static func prepare() {
    attachEmptyInputViews()
    warmUp()
  }

  /// Gives every UIKit text input an empty input view, unless it already has its own, just
  /// before it becomes first responder.
  private static func attachEmptyInputViews() {
    let selector = #selector(UIResponder.becomeFirstResponder)
    for inputClass in [UITextView.self, UITextField.self] as [AnyClass] {
      guard let method = class_getInstanceMethod(inputClass, selector) else {
        preconditionFailure("\(inputClass) does not respond to becomeFirstResponder")
      }
      typealias BecomeFirstResponder = @convention(c) (UIResponder, Selector) -> Bool
      let original = unsafeBitCast(
        method_getImplementation(method), to: BecomeFirstResponder.self)
      let replacement: @convention(block) (UIResponder) -> Bool = { responder in
        if let view = responder as? UITextView, view.inputView == nil {
          view.inputView = UIView(frame: .zero)
        }
        if let field = responder as? UITextField, field.inputView == nil {
          field.inputView = UIView(frame: .zero)
        }
        return original(responder, selector)
      }
      _ = class_replaceMethod(
        inputClass, selector, imp_implementationWithBlock(replacement),
        method_getTypeEncoding(method))
    }
  }

  /// Runs one complete input session: focus, typed and marked text, deletion and dismissal.
  private static func warmUp() {
    let window = UIWindow(windowScene: activeScene())
    let host = UIViewController()
    let input = UITextView(frame: CGRect(x: 0, y: 0, width: 320, height: 120))
    host.view.addSubview(input)
    window.rootViewController = host
    window.makeKeyAndVisible()
    defer {
      window.isHidden = true
      window.rootViewController = nil
    }
    guard input.becomeFirstResponder() else {
      preconditionFailure("The keyboard warm-up input did not become first responder")
    }
    input.insertText("Before @pl after 🌷")
    input.insertText(" 继续")
    input.setMarkedText("ni", selectedRange: NSRange(location: 2, length: 0))
    input.unmarkText()
    input.deleteBackward()
    _ = input.resignFirstResponder()
  }

  /// XCTest starts the bundle before the host app has activated its window scene.
  private static func activeScene() -> UIWindowScene {
    if let scene = foregroundScene() { return scene }
    let activation = XCTNSNotificationExpectation(name: UIScene.didActivateNotification)
    _ = XCTWaiter().wait(for: [activation], timeout: 60)
    guard let scene = foregroundScene() else {
      preconditionFailure("The OkouTests host has no foreground window scene")
    }
    return scene
  }

  private static func foregroundScene() -> UIWindowScene? {
    UIApplication.shared.connectedScenes.lazy.compactMap { $0 as? UIWindowScene }
      .first { $0.activationState == .foregroundActive }
  }
}
