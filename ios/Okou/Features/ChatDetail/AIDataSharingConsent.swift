import ChatData
import Foundation
import OSLog
import SwiftUI
import UIKit

/// The account's one-time permission for Okou to send what the reader submits to third-party AI
/// services. Only acceptance is kept: declining sends nothing, and the next attempt asks again.
/// Turning it off in Settings forgets it.
@MainActor
final class AIDataSharingConsent {
  /// Raising this asks every account that allowed sharing again, so raise it only when a change
  /// to the disclosed data or services needs a new answer.
  static let disclosureVersion = 1
  private let storage: AIDataSharingConsentStorage
  private var restored: Task<Bool, Never>?
  /// This session's answer, once the saved answer, Allow or Settings decided it.
  private var granted: Bool?
  private var saving: Task<Void, Never>?

  init(storage: AIDataSharingConsentStorage) {
    self.storage = storage
  }

  /// Whether the account has allowed sharing. The saved answer is read on the first attempt.
  func isGranted() async -> Bool {
    if let granted { return granted }
    let restore = restored ?? restoreAcceptance()
    restored = restore
    let saved = await restore.value
    // An answer given while the saved one was read wins over it.
    if granted == nil { granted = saved }
    return granted ?? saved
  }

  private func restoreAcceptance() -> Task<Bool, Never> {
    let storage = storage
    let version = Self.disclosureVersion
    return Task {
      do {
        guard let accepted = try await storage.acceptedVersion().value else { return false }
        return accepted >= version
      } catch {
        // An unreadable answer is not permission: the next attempt asks again.
        Logger(subsystem: "ai.okou.ios", category: "AIDataSharing").error(
          "event=ai_data_sharing.consent.restore.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code)"
        )
        return false
      }
    }
  }

  func grant() {
    granted = true
    save(storage.accept(version: Self.disclosureVersion))
  }

  /// Settings turns sharing off; the next action that shares content asks again.
  func withdraw() {
    granted = false
    save(storage.withdraw())
  }

  private func save(_ write: Task<Void, Error>) {
    // The queue keeps an earlier write; only its waiter is replaced.
    saving?.cancel()
    saving = Task {
      do { try await write.value } catch {
        // This session keeps the answer; after relaunch the saved one applies again.
        Logger(subsystem: "ai.okou.ios", category: "AIDataSharing").error(
          "event=ai_data_sharing.consent.save.failed error_domain=\((error as NSError).domain, privacy: .public) error_code=\((error as NSError).code)"
        )
      }
    }
  }

  /// The storage queue finishes a pending write before it closes.
  func close() -> Task<Void, Never> {
    let saving = saving
    self.saving = nil
    let closing = storage.close()
    return Task {
      await saving?.value
      await closing.value
    }
  }
}

/// Runs work that shares the reader's content with AI services. Until the account allows that,
/// each attempt asks first and only Allow runs the work; declining sends nothing and keeps the
/// control available, so the next attempt asks again.
struct AIDataSharingGate {
  /// The signed-in account's consent. Without one, every attempt asks and nothing is remembered.
  let consent: AIDataSharingConsent?

  @MainActor func callAsFunction(_ action: @escaping @MainActor () -> Void) {
    Task {
      if await allows() { action() }
    }
  }

  /// Whether the work may share content now: the account's answer, or the reader's answer.
  @MainActor func allows(asking ask: @MainActor () async -> Bool = AIDataSharingPrompt.ask) async
    -> Bool
  {
    if let consent, await consent.isGranted() { return true }
    guard await ask() else { return false }
    consent?.grant()
    return true
  }
}

extension EnvironmentValues {
  /// The workspace root provides the account's gate. Transcript rows hosted by UIKit do not
  /// inherit it, so ChatDetailView passes it to them again.
  @Entry var aiDataSharingGate = AIDataSharingGate(consent: nil)
}

/// The system alert that asks before content goes to AI services. UIKit presents it from the
/// frontmost screen, so a transcript row or a sheet asks without owning a presentation.
@MainActor
enum AIDataSharingPrompt {
  static func ask() async -> Bool {
    guard
      var presenter = UIApplication.shared.connectedScenes
        .compactMap({ $0 as? UIWindowScene })
        .first(where: { $0.activationState == .foregroundActive })?.keyWindow?.rootViewController
    else { return false }
    while let next = presenter.presentedViewController { presenter = next }
    // A closing screen or another alert cannot present this one. Nothing is sent, and the next
    // attempt asks again.
    guard !presenter.isBeingDismissed, !(presenter is UIAlertController) else { return false }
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
    for await allowed in answers { return allowed }
    return false
  }
}
