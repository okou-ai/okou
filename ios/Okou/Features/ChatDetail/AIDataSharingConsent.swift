import ChatData
import Foundation
import OSLog
import SwiftUI

/// The account's one-time permission for Okou to send what the reader submits to third-party AI
/// services. Only acceptance is kept: declining sends nothing, and the next attempt asks again.
/// Turning it off in Settings forgets it.
@MainActor
final class AIDataSharingConsent {
  /// Raise this when the disclosed data or services change, so every account is asked again.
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

  /// Settings turns sharing off; the next send or voice action asks again.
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

extension EnvironmentValues {
  /// The signed-in account's consent. Without one, every attempt asks and nothing is remembered.
  @Entry var aiDataSharingConsent: AIDataSharingConsent?
}

/// Asks before the waiting action shares the reader's content; only Allow runs it.
struct AIDataSharingConsentAlert: ViewModifier {
  @Binding var pendingAction: (@MainActor () -> Void)?
  let consent: AIDataSharingConsent?

  func body(content: Content) -> some View {
    content.alert(
      Text("Share with AI services?", tableName: "AIDataSharing"),
      isPresented: Binding(
        get: { pendingAction != nil },
        set: { if !$0 { pendingAction = nil } })
    ) {
      Button(role: .cancel) {
        pendingAction = nil
      } label: {
        Text("Don't Allow", tableName: "AIDataSharing")
      }
      Button("Allow") {
        let action = pendingAction
        pendingAction = nil
        consent?.grant()
        action?()
      }
    } message: {
      Text(
        "To reply and complete your tasks, Okou sends your messages, attachments, voice recordings and content from connected apps to third-party AI services: OpenRouter and the model providers it uses, Anthropic, OpenAI, Google and fal.ai. Nothing is sent unless you allow it.",
        tableName: "AIDataSharing")
    }
  }
}
