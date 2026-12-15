import UIKit

extension SessionReverification {
  func input(_ title: String) async throws -> String {
    try Task.checkCancellation()
    guard
      var presenter = UIApplication.shared.connectedScenes
        .compactMap({ $0 as? UIWindowScene })
        .first(where: { $0.activationState == .foregroundActive })?.keyWindow?.rootViewController
    else { throw CancellationError() }
    while let next = presenter.presentedViewController { presenter = next }
    guard !presenter.isBeingDismissed, !(presenter is UIAlertController) else {
      throw CancellationError()
    }
    let prompt = UIAlertController(title: title, message: nil, preferredStyle: .alert)
    let (codes, continuation) = AsyncStream<String>.makeStream()
    prompt.addTextField { field in
      field.placeholder = String(localized: "Verification code")
      field.keyboardType = .numberPad
      field.textContentType = .oneTimeCode
    }
    prompt.addAction(
      UIAlertAction(title: String(localized: "Cancel"), style: .cancel) { _ in
        continuation.finish()
      })
    let verifyTitle = String(localized: "Verify and continue")
    prompt.addAction(
      UIAlertAction(title: verifyTitle, style: .default) { [weak prompt] _ in
        if let code = prompt?.textFields?.first?.text, !code.isEmpty {
          continuation.yield(code)
        }
        continuation.finish()
      })
    presenter.present(prompt, animated: true)
    defer {
      if Task.isCancelled { prompt.dismiss(animated: true) }
    }
    for await code in codes {
      try Task.checkCancellation()
      return code
    }
    throw CancellationError()
  }
}
