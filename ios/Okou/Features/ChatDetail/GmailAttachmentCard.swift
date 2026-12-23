import CCStateSwiftUI
import ChatData
import SwiftUI

struct GmailAttachmentCard: View {
  let store: GmailAttachmentStore
  let loadsState: Bool
  @Environment(\.scenePhase) private var scenePhase

  var body: some View {
    StoreProvider(store.graph) {
      GmailAttachmentPhase(store: store, loadsState: loadsState)
    }
    .onChange(of: scenePhase) { _, phase in
      if phase == .active && loadsState { store.refresh() }
    }
    .accessibilityIdentifier("gmail-run-attachment")
  }
}

private struct GmailAttachmentPhase: View {
  let store: GmailAttachmentStore
  let loadsState: Bool
  @ResolvedValue private var phase: GmailAttachmentStore.Phase?

  init(store: GmailAttachmentStore, loadsState: Bool) {
    self.store = store
    self.loadsState = loadsState
    _phase = ResolvedValue(store.phase)
  }

  var body: some View {
    ChatActionCard {
      ChatCardHeader(
        title: String(localized: "Read Gmail attachments?", table: "GmailAttachments"),
        icon: "paperclip"
      ) {
        Text("From: \(store.card.sender)", tableName: "GmailAttachments")
        ForEach(store.card.filenames, id: \.self) { name in
          Text(verbatim: name).foregroundStyle(OkouColor.foreground)
        }
      }
    } actions: {
      switch phase {
      case .review where loadsState:
        GmailAttachmentReview(store: store)
      case .submitted:
        Text("Files submitted for one run.", tableName: "GmailAttachments")
      case .closed:
        Text("This request is closed.", tableName: "GmailAttachments")
      case .working:
        OkouLoadingRow("Submitting…")
      case .unavailable, .unconfirmed:
        GmailAttachmentError(store: store, unconfirmed: phase == .unconfirmed)
      default:
        OkouLoadingRow("Checking request…")
      }
    }
  }
}

private struct GmailAttachmentReview: View {
  let store: GmailAttachmentStore
  @LoadableValue private var access: Loadable<ChatGmailAttachmentAccess>
  @Environment(\.aiDataSharingGate) private var requireAIDataSharing

  init(store: GmailAttachmentStore) {
    self.store = store
    _access = LoadableValue(task: store.access)
  }

  var body: some View {
    if let value = access.data {
      if value == .submitted {
        Text("Files submitted for one run.", tableName: "GmailAttachments")
      } else {
        VStack(alignment: .leading, spacing: OkouSpace.sm) {
          Group {
            if case .connect(let email, _) = value {
              Text(
                "Connect Gmail for \(email). The account stays connected. Only the next run can access these files, for up to 24 hours.",
                tableName: "GmailAttachments")
            } else {
              Text(
                "Okou will download these files from Gmail and continue in this chat. The private copies are available only to the next run, for up to 24 hours.",
                tableName: "GmailAttachments")
            }
          }
          .font(.okou(.subheadline))
          .foregroundStyle(OkouColor.mutedForeground)
          Button {
            Task {
              await store.approve(value) { await requireAIDataSharing.allows() }
            }
          } label: {
            Text("Allow once and continue", tableName: "GmailAttachments")
          }
          .buttonStyle(ChatCardButtonStyle(emphasis: .primary))
          Button("Cancel") { store.cancel() }
        }
      }
    } else if access.error != nil {
      GmailAttachmentError(store: store, unconfirmed: false)
    } else {
      OkouLoadingRow("Checking request…")
    }
  }
}

private struct GmailAttachmentError: View {
  let store: GmailAttachmentStore
  let unconfirmed: Bool

  var body: some View {
    VStack(spacing: OkouSpace.sm) {
      if unconfirmed {
        Text(
          "Couldn’t confirm submission. Check this chat before trying again.",
          tableName: "GmailAttachments")
      } else {
        Text(
          "Couldn’t retrieve these files. Check the Gmail account, sender, file names and size (25 MB total).",
          tableName: "GmailAttachments")
      }
      Button("Check status") { store.refresh() }
    }
  }
}
