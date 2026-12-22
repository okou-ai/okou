import ChatData
import SwiftUI

struct GmailSendReviewFooter: View {
  let prompt: GmailSendReview
  let card: MailDraftCardStore
  private var approval: ChatGmailApproval { prompt.approval }

  private var action: WorkspaceApprovalAction? {
    WorkspaceApprovalAction(sendQuestion: approval.title)
  }

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.sm) {
      ScrollView {
        VStack(alignment: .leading, spacing: OkouSpace.xs) {
          if prompt.batchID != nil {
            let draft = prompt.draft
            Text(
              verbatim: draft.subject.isEmpty ? String(localized: "(No subject)") : draft.subject
            )
            .font(.okou(.subheadline).weight(.medium))
            Text(
              verbatim: draft.from + " → "
                + (draft.to + draft.cc + draft.bcc).joined(separator: ", ")
            )
            .font(.okou(.footnote))
            .foregroundStyle(OkouColor.mutedForeground)
          }
          if let title = approval.title {
            Text(
              verbatim: action == nil
                ? title
                : String(
                  localized: "Allow Okou to send this email via Gmail?",
                  table: "ElicitationFeedback")
            )
            .font(.okou(.subheadline).weight(.medium))
          }
          Text(verbatim: approval.message)
          if let description = approval.description {
            Text(verbatim: description).foregroundStyle(OkouColor.mutedForeground)
          }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
      }
      .font(.okou(.subheadline))
      .foregroundStyle(OkouColor.foreground)
      .frame(maxHeight: 160)
      .scrollBounceBehavior(.basedOnSize)
      ViewThatFits(in: .horizontal) {
        HStack(spacing: OkouSpace.sm) { actions }.fixedSize(horizontal: true, vertical: false)
        VStack(alignment: .trailing, spacing: OkouSpace.sm) { actions }
      }
      .frame(maxWidth: .infinity, alignment: .trailing)
      .disabled(prompt.submitting != nil)
    }
  }

  @ViewBuilder private var actions: some View {
    choiceButton(approval.deny, primary: false)
    choiceButton(approval.allow, primary: true)
    if !approval.persistent.isEmpty {
      Menu {
        ForEach(approval.persistent) { choice in
          Button {
            card.choose(choice, for: prompt)
          } label: {
            Text(verbatim: action?.label(choice) ?? choice.label)
          }
        }
      } label: {
        if let submitting = prompt.submitting, approval.persistent.contains(submitting) {
          ProgressView()
        } else {
          OkouIcon("chevron-down", size: OkouIconSize.inline)
        }
      }
      .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true, isCapsule: true))
      .accessibilityLabel("More actions")
    }
  }

  private func choiceButton(_ choice: ChatElicitation.Option, primary: Bool) -> some View {
    Button {
      card.choose(choice, for: prompt)
    } label: {
      Text(verbatim: action?.label(choice) ?? choice.label)
        .opacity(prompt.submitting == choice ? 0 : 1)
        .overlay {
          if prompt.submitting == choice { ProgressView() }
        }
    }
    .buttonStyle(OkouButtonStyle(isPrimary: primary, isCompact: true, isCapsule: true))
  }
}
