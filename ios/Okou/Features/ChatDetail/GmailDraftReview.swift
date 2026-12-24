import ChatData
import SwiftUI

struct GmailDraftMessage: View {
  let draft: ChatMailDraft

  var body: some View {
    Section {
      VStack(alignment: .leading, spacing: OkouSpace.xs) {
        Text(verbatim: draft.subject.isEmpty ? String(localized: "(No subject)") : draft.subject)
          .font(.okou(.title3).weight(.semibold))
          .accessibilityAddTraits(.isHeader)
          .padding(.bottom, OkouSpace.xs)
        Text("From: \(draft.from)", tableName: "GmailAttachments")
          .foregroundStyle(OkouColor.mutedForeground)
        if !draft.to.isEmpty {
          Text("To: \(draft.to.joined(separator: ", "))")
        }
        if !draft.cc.isEmpty {
          Text("Cc: \(draft.cc.joined(separator: ", "))")
        }
        if !draft.bcc.isEmpty {
          Text("Bcc: \(draft.bcc.joined(separator: ", "))", tableName: "MailBatch")
        }
      }
      .font(.okou(.subheadline))
      .foregroundStyle(OkouColor.foreground)
      .fixedSize(horizontal: false, vertical: true)
      .textSelection(.enabled)

      if !draft.body.isEmpty {
        Text(verbatim: draft.body)
          .font(.okou(.body))
          .foregroundStyle(OkouColor.foreground)
          .fixedSize(horizontal: false, vertical: true)
          .textSelection(.enabled)
      }
      GmailAttachmentNotice(draft: draft, reviewsGmail: true)
    } footer: {
      if draft.needsReconnect {
        Text("Reconnect your mail account on the web to send this draft.").okouSectionNote()
      }
    }
  }
}

struct GmailAttachmentNotice: View {
  let draft: ChatMailDraft
  let reviewsGmail: Bool

  var body: some View {
    if draft.gmailReview == .ready {
      if reviewsGmail {
        if let files = draft.gmailAttachmentLabels {
          ForEach(files.indices, id: \.self) { index in
            HStack(alignment: .firstTextBaseline, spacing: OkouSpace.sm) {
              OkouLineIcon("file-text", font: .okou(.subheadline), size: OkouIconSize.inline)
              Text(verbatim: files[index])
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
            }
            .font(.okou(.subheadline))
            .foregroundStyle(OkouColor.foreground)
          }
        } else {
          Text("Attachment list unavailable.", tableName: "MailBatch").okouSectionNote()
        }
      } else {
        let names = draft.gmailAttachmentMetadata?.compactMap { $0.filename ?? $0.mimeType } ?? []
        if !names.isEmpty {
          OkouApprovalDetailRow(title: "Attachments", value: names.joined(separator: ", "))
        }
        Text("Open Gmail to check or download attachments.", tableName: "MailBatch")
          .okouSectionNote()
      }
    }
  }
}

extension ChatMailDraft {
  // Reviewed drafts use MCP metadata. Their ordinary attachments array can be empty in all cases.
  var gmailAttachmentLabels: [String]? {
    gmailAttachmentMetadata?.map { file in
      for value in [file.filename, file.mimeType] {
        if let value, !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
          return value
        }
      }
      return String(localized: "File details unavailable")
    }
  }
}

struct GmailDraftActions: View {
  let card: MailDraftCardStore
  let draft: ChatMailDraft
  let isWorking: Bool
  let disabled: Bool
  @Environment(\.dynamicTypeSize) private var dynamicTypeSize
  @State private var confirmation = GmailDraftConfirmation()

  private var target: MailSendTarget {
    MailSendTarget(id: card.id, summary: ChatMailReviewDraft(draft: draft), draft: draft)
  }

  private var canSend: Bool {
    !disabled && !isWorking && !draft.needsReconnect
      && !(draft.to.isEmpty && draft.cc.isEmpty && draft.bcc.isEmpty)
  }

  var body: some View {
    VStack(spacing: OkouSpace.sm) {
      if let pending = confirmation.pending {
        confirmationActions(pending)
      } else if dynamicTypeSize.isAccessibilitySize {
        actions
      } else {
        HStack(spacing: OkouSpace.sm) { actions }
      }
    }
    .onChange(of: draft) { confirmation.cancel() }
    .onDisappear { confirmation.cancel() }
  }

  @ViewBuilder private func confirmationActions(_ pending: MailSendTarget) -> some View {
    Text("Send this email?")
      .font(.okou(.headline))
      .foregroundStyle(OkouColor.foreground)
      .accessibilityAddTraits(.isHeader)
    // Keep the final action above the first tap's location.
    Button("Send") {
      confirmation.send(pending, using: card)
    }
    .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
    .disabled(!canSend || !pending.matches(draft))
    .accessibilityIdentifier("mail-draft-confirm-send")
    Button("Cancel", role: .cancel) { confirmation.cancel() }
      .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
      .accessibilityIdentifier("mail-draft-cancel-send")
  }

  @ViewBuilder private var actions: some View {
    Button(role: .destructive) {
      Task { await card.discard(reviewed: target) }
    } label: {
      Text("Move to Trash", tableName: "MailBatch")
        .lineLimit(nil)
        .fixedSize(horizontal: false, vertical: true)
        .multilineTextAlignment(.center)
    }
    .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
    .disabled(isWorking || disabled)
    Button {
      confirmation.begin(target)
    } label: {
      ChatSettingsActionLabel(title: "Send", isBusy: isWorking)
    }
    .buttonStyle(OkouButtonStyle(isPrimary: true, isCompact: true, isCapsule: true))
    .disabled(!canSend)
    .accessibilityIdentifier("mail-draft-send")
  }
}
