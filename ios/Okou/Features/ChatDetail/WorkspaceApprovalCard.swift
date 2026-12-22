import ChatData
import SwiftUI

/// Provider labels describe each scope. The button always submits that option's wire value.
struct WorkspaceApprovalCard<Status: View>: View {
  let form: ChatElicitation
  let approval: ChatGmailApproval
  let state: ElicitationStore.Presentation
  let pending: Bool
  let choose: (ChatElicitation.Option) -> Void
  @ViewBuilder let status: () -> Status

  var body: some View {
    ChatActionCard {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        if form.source == "google-gmail-mcp", let context = form.toolContext {
          gmailSummary(context)
        } else {
          ChatCardHeader(title: form.title ?? form.source ?? "", icon: "file-text") {
            if let context = form.toolContext { Text(verbatim: context) }
          }
          Text(verbatim: form.message)
          if let title = approval.title {
            Text(verbatim: title).font(.okou(.body).weight(.medium))
          }
          supportingDetails
        }
      }
      .font(.okou(.subheadline))
      .fixedSize(horizontal: false, vertical: true)
      .textSelection(.enabled)
    } actions: {
      if pending || state.submittingChoice != nil {
        VStack(spacing: OkouSpace.sm) {
          button(approval.allow, emphasis: .primary)
          ForEach(approval.persistent) { choice in
            button(choice, emphasis: .standard)
          }
          button(approval.deny, emphasis: .detail)
        }
        .disabled(state.working)
      } else {
        status()
      }
    }
  }

  @ViewBuilder private var supportingDetails: some View {
    if let description = approval.description {
      Text(verbatim: description).foregroundStyle(OkouColor.mutedForeground)
    }
    if pending, let error = state.error {
      Text(verbatim: error).foregroundStyle(OkouColor.destructive)
    }
  }

  private func button(_ choice: ChatElicitation.Option, emphasis: ChatCardButtonStyle.Emphasis)
    -> some View
  {
    Button {
      choose(choice)
    } label: {
      Text(verbatim: choice.label)
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity)
        .opacity(state.submittingChoice == choice ? 0 : 1)
        .overlay {
          if state.submittingChoice == choice { ProgressView() }
        }
    }
    .buttonStyle(ChatCardButtonStyle(emphasis: emphasis))
  }

  @ViewBuilder private func gmailSummary(_ context: String) -> some View {
    let parts = context.components(separatedBy: " · ")
    let known = parts.count == 4 && parts.first == "google-gmail-mcp"
    let tool = known ? parts[1] : nil
    let account = known ? parts[3] : context
    ChatCardHeader(title: gmailTitle(tool), icon: "mail", titleAccessibilityTraits: .isHeader) {
      Text(verbatim: [String(localized: "Gmail"), account].joined(separator: " · "))
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        gmailReason
        supportingDetails
      }
      .lineSpacing(OkouSpace.two)
      .padding(.top, OkouSpace.sm)
    }
  }

  @ViewBuilder private var gmailReason: some View {
    if form.message.replacingOccurrences(of: "’", with: "'")
      == "This agent needs your permission to read content from outside its approved list based on your organization's policy. Do you want to allow this?"
    {
      Text(
        "Your organization requires approval before Okou can read these emails.",
        tableName: "ElicitationFeedback")
    } else {
      Text(verbatim: form.message)
    }
  }

  private func gmailTitle(_ tool: String?) -> String {
    let generic =
      tool.map { approval.title?.hasSuffix(" to use \($0)?") == true } == true
      && approval.title?.hasPrefix("Allow ") == true
    if approval.title == nil || generic {
      switch tool {
      case "search_threads":
        return String(localized: "Search your emails", table: "ElicitationFeedback")
      case "get_thread":
        return String(localized: "Read an email conversation", table: "ElicitationFeedback")
      case "get_message": return String(localized: "Read an email", table: "ElicitationFeedback")
      default: break
      }
    }
    return approval.title
      ?? String(localized: "Review this Gmail request", table: "ElicitationFeedback")
  }
}
