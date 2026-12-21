import UIKit

/// The App and share extension present the same disclosure from their own native controller.
@MainActor
enum AIDataSharingDisclosure {
  static func ask(from controller: UIViewController) async -> Bool {
    var presenter = controller
    while let next = presenter.presentedViewController { presenter = next }
    // A closing screen or another alert cannot present this one. Nothing is sent, and the next
    // attempt asks again.
    guard !Task.isCancelled, presenter.viewIfLoaded?.window != nil,
      !presenter.isBeingDismissed, !(presenter is UIAlertController)
    else { return false }
    let prompt = UIAlertController(
      title: String(localized: "Share with AI services?", table: "AIDataSharing"),
      message: String(
        localized:
          "To reply and complete your tasks, Okou sends your messages, attachments, voice recordings and content from connected apps to third-party AI services: OpenRouter and the model providers it uses, fal.ai and the image model providers it uses, Anthropic, OpenAI, Google and Perplexity. Nothing is sent unless you allow it.",
        table: "AIDataSharing"),
      preferredStyle: .alert)
    prompt.view.tintColor = OkouNameDialog.actionTint
    let (answers, answer) = AsyncStream<Bool>.makeStream()
    prompt.addAction(
      UIAlertAction(
        title: String(localized: "Don't Allow", table: "AIDataSharing"), style: .cancel
      ) { _ in
        answer.yield(false)
        answer.finish()
      })
    prompt.addAction(
      UIAlertAction(title: String(localized: "Allow"), style: .default) { _ in
        answer.yield(true)
        answer.finish()
      })
    presenter.present(prompt, animated: true)
    defer {
      if Task.isCancelled { prompt.dismiss(animated: false) }
    }
    for await allowed in answers { return allowed }
    return false
  }
}
