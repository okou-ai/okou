import ChatData
import ChatDomain
import Foundation

/// Split only the same validated slots that the native Markdown renderer would display.
/// A question is independent of work expansion and of the current render window.
struct ConversationQuestions: Equatable, Sendable {
  private(set) var standalone: Set<String> = []
  private var latest: ChatElicitation?

  func pending(in history: ChatHistory?) -> ChatElicitation? {
    guard let latest, let history, history.executionState != .failed,
      !history.persistedEventIDs.contains(latest.requestID)
    else { return nil }
    return latest
  }

  mutating func include(_ message: ChatMessage, blocks: [MessageActionBody.Block]) {
    var question: ChatElicitation?
    var hasBody = !message.attachments.isEmpty
    for block in blocks {
      switch block {
      case .elicitation(let form?) where form.isChatQuestion:
        question = form
      case .markdown(let text) where text.characters.allSatisfy(\.isWhitespace):
        break
      default:
        hasBody = true
      }
    }
    guard let question else { return }
    if !hasBody { standalone.insert(message.id) }
    latest = question
  }

  mutating func retire() {
    latest = nil
  }
}
