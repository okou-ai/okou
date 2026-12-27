import Foundation
import Observation
import SwiftUI

/// The first message is visible while its server-owned conversation is being created.
@MainActor @Observable
final class NewChatSubmission {
  let message: ConversationStore.PendingMessage
  let composer: ComposerDraftStore
  let viewer: MessageAttachmentStore
  let transition: ConversationSendTransition
  var isReadyForConversation = false { didSet { finishIfReady() } }
  private var isConversationPresented = false
  private var closed = false
  @ObservationIgnored private var presentationWaiters: [CheckedContinuation<Void, Never>] = []

  var isPresenting: Bool {
    !closed
      && (!isReadyForConversation || !isConversationPresented || transition.hidesBubbleID != nil)
  }

  init(
    message: ConversationStore.PendingMessage, composer: ComposerDraftStore,
    viewer: MessageAttachmentStore, transition: ConversationSendTransition
  ) {
    self.message = message
    self.composer = composer
    self.viewer = viewer
    self.transition = transition
    transition.didEnd = { [weak self] in self?.finishIfReady() }
  }

  func presentMessage(_ id: String) {
    guard !closed, id == message.id else { return }
    isConversationPresented = true
    finishIfReady()
  }

  func waitUntilPresented() async {
    guard !closed, isReadyForConversation, isPresenting else { return }
    await withCheckedContinuation { presentationWaiters.append($0) }
  }

  private func finishIfReady() {
    guard !isPresenting else { return }
    let waiters = presentationWaiters
    presentationWaiters.removeAll()
    for waiter in waiters { waiter.resume() }
  }

  func close() {
    guard !closed else { return }
    closed = true
    transition.cancel()
    finishIfReady()
    composer.close()
    viewer.close()
    viewer.artifacts.close()
  }
}

struct NewChatSubmissionView: View {
  let submission: NewChatSubmission
  let conversation: ConversationStore?
  let webURL: URL
  let showsReplyAvatars: Bool

  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: 0) {
        UserMessageView(
          message: submission.message.message, webURL: webURL, viewer: submission.viewer,
          loadsAttachments: true, voicePlayback: submission.composer.voicePlayback,
          sendTransition: submission.transition
        ) {
          if submission.isReadyForConversation, let conversation {
            ConversationSendingIndicator(
              messageID: submission.message.id, conversation: conversation)
          } else {
            UserMessageSendingIndicator(sentAt: submission.message.createdAt)
          }
        }
        .padding(.horizontal, ConversationCollectionRow.messageHorizontalInset)
        .padding(.top, OkouSpace.xl)
        ConversationFooterView(
          state: .running, showsAvatar: showsReplyAvatars, avatarMotion: .animated,
          sendTransition: submission.transition)
      }
      .frame(maxWidth: ConversationCollectionRow.readableWidth)
      .frame(maxWidth: .infinity)
    }
    .defaultScrollAnchor(.bottom, for: .initialOffset)
    .defaultScrollAnchor(.top, for: .alignment)
    .onDisappear { submission.transition.cancel() }
    .safeAreaInset(edge: .bottom, spacing: 0) {
      let composer = submission.composer
      ChatComposerView(
        isBusy: true, showsProgress: true, canStop: false,
        needsUpgrade: false, error: nil, attachmentURL: webURL,
        draftState: composer,
        submit: {}, refresh: nil
      )
      .disabled(true)
      .frame(maxWidth: ConversationCollectionRow.readableWidth)
      .frame(maxWidth: .infinity)
    }
    .messageAttachmentPreview(viewer: submission.viewer)
    .messageArtifactPreview(
      viewer: submission.viewer.artifacts, markdown: submission.viewer.artifacts.markdown)
  }
}

struct FirstInputRecovery: View {
  let store: WorkspaceStore
  let attempt: WorkspaceStore.FirstInputAttempt
  @State private var confirming = false

  var body: some View {
    VStack(spacing: 8) {
      Text("Delivery not confirmed").font(.subheadline.bold())
      if !attempt.message.text.isEmpty {
        Text(verbatim: attempt.message.text).lineLimit(2).font(.caption)
      } else if let attachment = attempt.message.attachments.first {
        Text(verbatim: attachment.filename).lineLimit(1).font(.caption)
      }
      HStack {
        Button("Keep editing") { confirming = true }
        if attempt.canRetry {
          Button("Check and retry") { Task { await store.checkFirstInput(retry: true) } }
        } else {
          Button("Check status") { Task { await store.checkFirstInput(retry: false) } }
        }
      }
      .buttonStyle(.bordered)
    }
    .alert("Delivery not confirmed", isPresented: $confirming) {
      Button("Cancel", role: .cancel) {}
      Button("Keep editing") { store.keepFirstInputDraft() }
    } message: {
      Text("Sending again may create a duplicate chat.", tableName: "FirstInput")
    }
  }
}
