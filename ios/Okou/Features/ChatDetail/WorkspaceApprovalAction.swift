import ChatData
import Foundation

/// Presentation only. Keep the provider option intact for equality, submission and retries.
struct WorkspaceApprovalAction {
  let name: String
  let account: String?
  private let source: String
  var gmail: Bool { Self.isGmail(source) }

  init?(source: String?, context: String?) {
    guard let source, let parts = context?.components(separatedBy: " · "),
      parts.count == 4, parts.allSatisfy({ !$0.isEmpty })
    else { return nil }
    self.source = source
    name = parts[1]
    account = parts[3]
    guard source == parts[0] || (Self.isGmail(parts[0]) && source == "gmail" && name == "forward")
    else {
      return nil
    }
  }

  // A send review can also challenge reading the draft. Keep other questions unchanged.
  init?(sendQuestion: String?) {
    source = "gmail"
    account = nil
    switch sendQuestion {
    case "Allow Okou to use get_draft?":
      name = "get_draft"
    case "Allow Okou to use send_message?", "Allow Okou to use send_message for this recipient?",
      "Allow Okou to use send_message for these recipients?":
      name = "send_message"
    default:
      return nil
    }
  }

  var reviewTitle: String? {
    switch name {
    case "get_draft": Self.gmailName(name)
    case "send_message":
      String(localized: "Allow Okou to send this email via Gmail?", table: "ElicitationFeedback")
    default: nil
    }
  }

  private var readsContent: Bool {
    switch name {
    case "get_thread", "get_message", "get_draft", "search_threads",
      "get_file", "read_file", "list_files", "search_files",
      "download_file_content", "get_file_metadata", "get_file_permissions",
      "get_shared_drive_metadata", "list_file_revisions", "list_recent_files",
      "list_shared_drives", "read_file_content", "read_presentation", "read_slide_page",
      "read_slide_page_thumbnail", "get_document", "read_doc", "get_values", "get_spreadsheet",
      "get_presentation":
      true
    default: false
    }
  }

  static func remediationKey(source: String?) -> String {
    switch source {
    case "google-drive", "google-workspace-drive-mcp": "_googleDriveOAuthRemediation"
    case "google-slides", "google-workspace-slides-mcp": "_googleSlidesOAuthRemediation"
    case "google-docs", "google-workspace-docs-mcp": "_googleDocsOAuthRemediation"
    case "google-sheets", "google-workspace-sheets-mcp": "_googleSheetsOAuthRemediation"
    default: "_googleOAuthRemediation"
    }
  }

  static func isGmail(_ slug: String) -> Bool {
    slug == "google-gmail-mcp" || slug == "gmail"
  }

  static func gmailName(_ tool: String?) -> String? {
    switch tool {
    case "create_draft": String(localized: "Create an email draft", table: "ElicitationFeedback")
    case "forward": String(localized: "Forward an email", table: "ElicitationFeedback")
    case "send_message": String(localized: "Send an email", table: "ElicitationFeedback")
    case "get_draft": String(localized: "Read an email draft", table: "ElicitationFeedback")
    case "trash_message": String(localized: "Move an email to Trash", table: "ElicitationFeedback")
    case "trash_thread":
      String(localized: "Move an email conversation to Trash", table: "ElicitationFeedback")
    case "get_thread": String(localized: "Read email conversations", table: "ElicitationFeedback")
    case "get_message": String(localized: "Read an email", table: "ElicitationFeedback")
    case "search_threads": String(localized: "Search your emails", table: "ElicitationFeedback")
    case "create_label": String(localized: "Create a label", table: "ElicitationFeedback")
    case "create_filter": String(localized: "Create a filter", table: "ElicitationFeedback")
    default: nil
    }
  }

  // Only replace a generic title for the authenticated operation. A custom title can
  // carry a particular recipient, policy or resource not present in the message.
  func gmailHeading(prompt: String?) -> String? {
    if let prompt {
      let question = prompt.replacingOccurrences(
        of: "Allow okou-cli to use ", with: "Allow Okou to use ", options: .anchored)
      let base = "Allow Okou to use \(name)"
      let read = name == "get_thread" || name == "get_message"
      guard
        question == base + "?"
          || (read && question == base + " for this email?")
          || (name == "get_thread" && question == base + " for this conversation?")
      else { return nil }
    }
    switch name {
    case "get_thread":
      return String(localized: "Allow Okou to read this thread?", table: "ElicitationFeedback")
    case "get_message":
      return String(localized: "Allow Okou to read this email?", table: "ElicitationFeedback")
    case "search_threads":
      return String(localized: "Allow Okou to search your email?", table: "ElicitationFeedback")
    default: return Self.gmailName(name)
    }
  }

  func label(_ choice: ChatElicitation.Option, in sendReview: ChatGmailApproval? = nil) -> String {
    switch (choice.value, choice.label) {
    case ("ALLOW_ONCE", "Allow once"):
      return String(localized: "Allow once", table: "ElicitationFeedback")
    case ("DENY_ONCE", "Don't allow"):
      if sendReview != nil { return String(localized: "Don't allow", table: "ElicitationFeedback") }
      return String(localized: "Decline", table: "ElicitationFeedback")
    case ("ALLOW_RESOURCE_ALWAYS", "Always allow for this email") where gmail:
      return String(localized: "Always allow for this email", table: "ElicitationFeedback")
    case ("ALLOW_RESOURCE_ALWAYS", "Always allow for this conversation") where gmail:
      return String(localized: "Always allow for this conversation", table: "ElicitationFeedback")
    case ("ALLOW_TOOL_ALWAYS", "Always allow this tool"):
      if name == "get_draft", sendReview?.persistent.count == 1 {
        return String(localized: "Always allow", table: "ElicitationFeedback")
      }
      return persistentLabel
    case ("ALLOW_AUDIENCE_ALWAYS", "Always allow for this recipient"):
      return audienceLabel(single: true) ?? choice.label
    case ("ALLOW_AUDIENCE_ALWAYS", "Always allow for these recipients"):
      return audienceLabel(single: false) ?? choice.label
    case ("ALLOW_RESOURCE_ALWAYS", "Always allow for this file") where readsContent:
      return String(localized: "Always allow access to this file", table: "ElicitationFeedback")
    case ("ALLOW_RESOURCE_ALWAYS", "Always allow for these files") where readsContent:
      return String(localized: "Always allow access to these files", table: "ElicitationFeedback")
    case ("ALLOW_OWNER_ALWAYS", "Always allow for this owner") where readsContent:
      return String(
        localized: "Always allow access to items owned by this person", table: "ElicitationFeedback"
      )
    case ("ALLOW_OWNER_ALWAYS", "Always allow for these owners") where readsContent:
      return String(
        localized: "Always allow access to items owned by these people",
        table: "ElicitationFeedback")
    default:
      return choice.label
    }
  }

  private func audienceLabel(single: Bool) -> String? {
    switch name {
    case "send_message" where gmail:
      return single
        ? String(localized: "Always allow for this recipient only", table: "ElicitationFeedback")
        : String(localized: "Always allow for these recipients only", table: "ElicitationFeedback")
    case "forward" where gmail:
      return single
        ? String(
          localized: "Always allow forwarding to this recipient only", table: "ElicitationFeedback")
        : String(
          localized: "Always allow forwarding to these recipients only",
          table: "ElicitationFeedback")
    case "create_event" where source == "google-calendar":
      return single
        ? String(localized: "Always allow inviting this person only", table: "ElicitationFeedback")
        : String(localized: "Always allow inviting these people only", table: "ElicitationFeedback")
    default: return nil
    }
  }

  private var persistentLabel: String {
    if gmail {
      switch name {
      case "get_draft":
        return String(
          localized: "Always allow Okou to read email drafts", table: "ElicitationFeedback")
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
