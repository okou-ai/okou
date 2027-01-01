import SwiftUI

/// One visible navigation surface presents synchronization failures; routine updates stay silent.
struct ChatSyncStatusView: View {
  let state: ChatSynchronizationState?
  let dismiss: () -> Void
  let retry: @MainActor () async -> Void
  @State private var displayed: ChatSynchronizationState?
  @State private var isRetrying = false

  var body: some View {
    VStack(alignment: .leading, spacing: 0) {
      if let displayed, displayed == state {
        ChatFeedbackSurface(
          message: displayed.label,
          icon: "circle-alert",
          isWorking: isRetrying,
          actionTitle: String(localized: "Retry"),
          actionEnabled: state?.isFailure == true,
          actionIdentifier: "chat-sync-retry",
          action: {
            guard !isRetrying else { return }
            Task {
              isRetrying = true
              await retry()
              isRetrying = false
            }
          }, dismiss: dismiss)
      }
    }
    .task(id: state) {
      guard let state, state.isFailure else {
        displayed = nil
        return
      }
      do { try await Task.sleep(for: .milliseconds(300)) } catch { return }
      guard !Task.isCancelled else { return }
      displayed = state
    }
  }
}
