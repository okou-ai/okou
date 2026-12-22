import ChatData
import Foundation

/// Presentation only. Keep the provider option intact for equality, submission and retries.
struct WorkspaceApprovalAction {
  private let name: String
  private let gmail: Bool

  init?(source: String?, context: String?) {
    guard let source, let parts = context?.components(separatedBy: " · "),
      parts.count == 4, parts.allSatisfy({ !$0.isEmpty })
    else { return nil }
    gmail = Self.isGmail(source) && Self.isGmail(parts[0])
    name = parts[1]
    guard source == parts[0] || (gmail && source == "gmail" && name == "forward") else {
      return nil
    }
  }

  // A send review can also challenge reading the draft. Keep other questions unchanged.
  init?(sendQuestion: String?) {
    switch sendQuestion {
    case "Allow Okou to use send_message?", "Allow Okou to use send_message for this recipient?",
      "Allow Okou to use send_message for these recipients?":
      name = "send_message"
      gmail = true
    default:
      return nil
    }
  }

  static func isGmail(_ slug: String) -> Bool {
    slug == "google-gmail-mcp" || slug == "gmail"
  }

  static func gmailName(_ tool: String?) -> String? {
    switch tool {
    case "get_thread": String(localized: "Read an email conversation", table: "ElicitationFeedback")
    case "get_message": String(localized: "Read an email", table: "ElicitationFeedback")
    case "search_threads": String(localized: "Search your emails", table: "ElicitationFeedback")
    case "create_label": String(localized: "Create a label", table: "ElicitationFeedback")
    case "create_filter": String(localized: "Create a filter", table: "ElicitationFeedback")
    default: nil
    }
  }

  func label(_ choice: ChatElicitation.Option) -> String {
    switch (choice.value, choice.label) {
    case ("ALLOW_ONCE", "Allow once"):
      return String(localized: "Allow once", table: "ElicitationFeedback")
    case ("DENY_ONCE", "Don't allow"):
      return String(localized: "Don't allow", table: "ElicitationFeedback")
    case ("ALLOW_TOOL_ALWAYS", "Always allow this tool"):
      return persistentLabel
    case ("ALLOW_AUDIENCE_ALWAYS", "Always allow for this recipient")
    where gmail && name == "send_message":
      return String(localized: "Always allow for this recipient only", table: "ElicitationFeedback")
    case ("ALLOW_AUDIENCE_ALWAYS", "Always allow for these recipients")
    where gmail && name == "send_message":
      return String(
        localized: "Always allow for these recipients only", table: "ElicitationFeedback")
    default:
      return choice.label
    }
  }

  private var persistentLabel: String {
    if gmail {
      switch name {
      case "get_thread":
        return String(
          localized: "Always allow Okou to read email conversations", table: "ElicitationFeedback")
      case "get_message":
        return String(
          localized: "Always allow Okou to read individual emails", table: "ElicitationFeedback")
      case "search_threads":
        return String(localized: "Always allow Okou to search email", table: "ElicitationFeedback")
      case "forward":
        return String(
          localized: "Always allow forwarding to any recipient", table: "ElicitationFeedback")
      case "send_message":
        return String(localized: "Always allow for any recipient", table: "ElicitationFeedback")
      default: break
      }
    }
    let action = gmail ? Self.gmailName(name) ?? name : name
    return String(localized: "Always allow “\(action)”", table: "ElicitationFeedback")
  }
}
