import Foundation

/// Only rewrite the provider's introduction. Subjects, recipients and draft bodies are data.
func approvalPrompt(_ text: String) -> String {
  guard
    let intro = text.prefixMatch(
      of: #/^(?:To answer your request, )?(?:[Tt]his agent|[Tt]he agents?) (wants?|needs?) /#)
  else { return text }
  let verb = intro.1.hasPrefix("want") ? "wants" : "needs"
  var message = "Okou \(verb) " + text[intro.range.upperBound...]
  let question = " Do you want to allow this?"
  if !message.contains("\n"), message.hasSuffix("." + question) {
    message.removeLast(question.count)
  }
  return message
}

enum GmailApprovalReason: Equatable {
  case policy
  case externalSender(String)
  case externalResults([String])
  case message(String)

  init(tool: String, message: String) {
    let text = approvalPrompt(message)
    if text.replacingOccurrences(of: "’", with: "'")
      == "Okou needs your permission to read content from outside its approved list based on your organization's policy."
    {
      self = .policy
    } else if tool == "get_thread" || tool == "get_message",
      let match = text.wholeMatch(
        of: #/Okou wants to read \*\*"(.+)"\*\* from an external user\./#)
    {
      self = .externalSender(String(match.1))
    } else if tool == "search_threads",
      let match = text.wholeMatch(
        of: #/Okou needs permission to read \*\*([0-9]+) external items\*\*: \*\*"(.+)"\*\*\./#)
    {
      // A partial list or extra policy text must stay visible.
      let subjects = match.2.components(separatedBy: #""**, **""#)
      if Int(match.1) == subjects.count,
        subjects.allSatisfy({ !$0.isEmpty && !$0.contains("\"**") && !$0.contains("**\"") })
      {
        self = .externalResults(subjects)
      } else {
        self = .message(text)
      }
    } else {
      self = .message(text)
    }
  }
}
