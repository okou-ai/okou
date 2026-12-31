import ChatData
import Foundation

/// Presentation only. Keep the provider option intact for equality, submission and retries.
enum GmailSendAction {
  case readDraft, sendMessage

  // A send review can also challenge reading the draft. Keep other questions unchanged.
  init?(sendQuestion: String?) {
    switch sendQuestion {
    case "Allow Okou to use get_draft?":
      self = .readDraft
    case "Allow Okou to use send_message?", "Allow Okou to use send_message for this recipient?",
      "Allow Okou to use send_message for these recipients?":
      self = .sendMessage
    default:
      return nil
    }
  }

  var reviewTitle: String? {
    switch self {
    case .readDraft: String(localized: "Read an email draft", table: "ElicitationFeedback")
    case .sendMessage:
      String(localized: "Allow Okou to send this email via Gmail?", table: "ElicitationFeedback")
    }
  }

  func label(_ choice: ChatElicitation.Option, in sendReview: ChatGmailApproval) -> String {
    switch (choice.value, choice.label) {
    case ("ALLOW_ONCE", "Allow once"):
      return String(localized: "Allow once", table: "ElicitationFeedback")
    case ("DENY_ONCE", "Don't allow"):
      return String(localized: "Don't allow", table: "ElicitationFeedback")
    case ("ALLOW_RESOURCE_ALWAYS", "Always allow for this email"):
      return String(localized: "Always allow for this email", table: "ElicitationFeedback")
    case ("ALLOW_RESOURCE_ALWAYS", "Always allow for this conversation"):
      return String(localized: "Always allow for this conversation", table: "ElicitationFeedback")
    case ("ALLOW_TOOL_ALWAYS", "Always allow this tool"):
      switch self {
      case .readDraft:
        if sendReview.persistent.count == 1 {
          return String(localized: "Always allow", table: "ElicitationFeedback")
        }
        return String(
          localized: "Always allow Okou to read email drafts", table: "ElicitationFeedback")
      case .sendMessage:
        return String(localized: "Always allow for any recipient", table: "ElicitationFeedback")
      }
    case ("ALLOW_AUDIENCE_ALWAYS", "Always allow for this recipient") where self == .sendMessage:
      return String(localized: "Always allow for this recipient only", table: "ElicitationFeedback")
    case ("ALLOW_AUDIENCE_ALWAYS", "Always allow for these recipients") where self == .sendMessage:
      return String(
        localized: "Always allow for these recipients only", table: "ElicitationFeedback")
    default:
      return choice.label
    }
  }
}
