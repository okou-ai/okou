import CCState
import ChatData
import SwiftUI

/// Keep each decision bound to the original authenticated option, including denial.
struct WorkspaceApprovalCard<Status: View>: View {
  let form: ChatElicitation
  let approval: ChatGmailApproval
  let state: ElicitationStore.Presentation
  let pending: Bool
  let gmailIcon: Computed<Task<ChatConnectorIcon?, Error>>
  let choose: (ChatElicitation.Option) -> Void
  @ViewBuilder let status: () -> Status

  private var action: WorkspaceApprovalAction? {
    WorkspaceApprovalAction(source: form.source, context: form.toolContext)
  }

  var body: some View {
    VStack(alignment: .leading, spacing: OkouSpace.md) {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        if let action, action.gmail, let account = action.account {
          gmailSummary(action, account: account)
        } else {
          let title = approvalPrompt(form.title ?? form.source ?? "")
          ChatCardHeader(title: title, icon: "file-text") {
            if let context = form.toolContext { Text(verbatim: context) }
          }
          Text(verbatim: approvalPrompt(form.message))
          if let title = approval.title {
            Text(verbatim: approvalPrompt(title)).font(.okou(.body).weight(.medium))
          }
        }
        if let description = approval.description {
          Text(verbatim: approvalPrompt(description)).foregroundStyle(OkouColor.mutedForeground)
        }
        if pending, let error = state.error {
          Text(verbatim: error).foregroundStyle(OkouColor.destructive)
        }
      }
      .font(.okou(.subheadline))
      .fixedSize(horizontal: false, vertical: true)
      .textSelection(.enabled)

      if pending || state.submittingChoice != nil {
        ViewThatFits(in: .horizontal) {
          HStack(spacing: OkouSpace.sm) { actions }.fixedSize(horizontal: true, vertical: false)
          VStack(spacing: OkouSpace.sm) { actions }
        }
        .frame(maxWidth: .infinity, alignment: .trailing)
        .disabled(state.working)
      } else {
        status()
      }
    }
    .padding(.horizontal, OkouSpace.lg)
    .padding(.vertical, OkouSpace.md)
    .frame(maxWidth: .infinity, alignment: .leading)
    .modifier(ChatCardSurface())
  }

  @ViewBuilder private func gmailSummary(_ action: WorkspaceApprovalAction, account: String)
    -> some View
  {
    let title =
      action.gmailHeading(prompt: approval.title) ?? approval.title.map(approvalPrompt)
      ?? String(localized: "Review this Gmail request", table: "ElicitationFeedback")
    HStack(alignment: .top, spacing: OkouSpace.ten) {
      OkouLogoTile(size: OkouSpace.section) { MailProviderLogo(icon: gmailIcon) }
      VStack(alignment: .leading, spacing: OkouSpace.two) {
        Text(verbatim: title)
          .font(.okou(.callout).weight(.medium))
          .accessibilityAddTraits(.isHeader)
        Text(verbatim: [String(localized: "Gmail"), account].joined(separator: " · "))
          .foregroundStyle(OkouColor.mutedForeground)
      }
    }
    switch GmailApprovalReason(tool: action.name, message: form.message) {
    case .policy:
      Text(
        "Your organization requires approval before Okou can read these emails.",
        tableName: "ElicitationFeedback")
    case .externalSender(let subject):
      Text("External sender · \(subject)", tableName: "ElicitationFeedback")
    case .externalResults(let subjects):
      DisclosureGroup {
        VStack(alignment: .leading, spacing: OkouSpace.sm) {
          ForEach(subjects.indices, id: \.self) { index in
            Text(verbatim: subjects[index])
          }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
      } label: {
        Text("External results (\(subjects.count))", tableName: "ElicitationFeedback")
          .frame(minHeight: OkouControl.minimumTarget)
      }
    case .message(let message):
      Text(verbatim: message)
    }
  }

  @ViewBuilder private var actions: some View {
    button(approval.deny, emphasis: .standard)
    if !approval.persistent.isEmpty {
      let submitting = approval.persistent.contains { $0 == state.submittingChoice }
      Menu {
        ForEach(approval.persistent) { choice in
          Button {
            choose(choice)
          } label: {
            Text(verbatim: action?.label(choice) ?? choice.label)
          }
        }
      } label: {
        HStack(spacing: OkouSpace.xs) {
          Text("Always", tableName: "ElicitationFeedback")
          OkouIcon("chevron-down", size: OkouIconSize.inline).accessibilityHidden(true)
        }
        .opacity(submitting ? 0 : 1)
        .overlay { if submitting { ProgressView() } }
      }
      .buttonStyle(ChatCardButtonStyle())
    }
    button(approval.allow, emphasis: .primary)
  }

  private func button(_ choice: ChatElicitation.Option, emphasis: ChatCardButtonStyle.Emphasis)
    -> some View
  {
    Button {
      choose(choice)
    } label: {
      Text(verbatim: action?.label(choice) ?? choice.label)
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
        .opacity(state.submittingChoice == choice ? 0 : 1)
        .overlay {
          if state.submittingChoice == choice { ProgressView() }
        }
    }
    .buttonStyle(ChatCardButtonStyle(emphasis: emphasis))
  }
}
