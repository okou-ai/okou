import Foundation

/// The canonical workspace search response. Sequence IDs identify hits, not rendered row IDs.
public struct ChatSearchResult: Decodable, Identifiable, Sendable {
  public let chatThreadId: String
  public let matchedMessage: Message
  public let matchedRanges: [MatchRange]
  public let snippet: AttributedString
  public var id: String { "\(matchedMessage.chatThreadId):\(matchedMessage.seqId)" }

  public struct Message: Decodable, Sendable {
    public let chatThreadId: String
    public let role: String
    public let content: String
    public let createdAt: Date
    public let seqId: Int
    public let runId: String?
  }

  public struct MatchRange: Decodable, Sendable {
    public let start: Int
    public let end: Int
  }

  private enum CodingKeys: CodingKey { case chatThreadId, matchedMessage, matchedRanges }

  public init(from decoder: Decoder) throws {
    let values = try decoder.container(keyedBy: CodingKeys.self)
    chatThreadId = try values.decode(String.self, forKey: .chatThreadId)
    matchedMessage = try values.decode(Message.self, forKey: .matchedMessage)
    matchedRanges = try values.decode([MatchRange].self, forKey: .matchedRanges)
    // Project once at decode time. Keep the indexed message and offsets intact for navigation.
    let length = matchedMessage.content.utf16.count
    let hits = matchedRanges.filter { $0.start >= 0 && $0.end > $0.start && $0.end <= length }
    let excerpt = ChatSearchExcerpt(message: matchedMessage, hits: hits)
    snippet = excerpt.snippet
  }
}

extension ChatSearchExcerpt {
  /// Use a 140-unit UTF-16 window without splitting a surrogate pair.
  var snippet: AttributedString {
    let content = text as NSString
    let first = ranges.first
    let context = max(0, 140 - ((first?.end ?? 0) - (first?.start ?? 0)))
    var start = max(0, (first?.start ?? blockStart ?? 0) - context / 2)
    var end = min(content.length, start + 140)
    start = max(0, end - 140)
    // A two-line search row can truncate even a centered match. Keep a short lead-in
    // when a card or preview matched, especially for CJK text and hits near the end.
    if blockStart != nil, let first { start = max(start, first.start - 16) }
    if start > 0, start < content.length, (0xDC00...0xDFFF).contains(content.character(at: start)) {
      start -= 1
    }
    if end > 0, end < content.length, (0xD800...0xDBFF).contains(content.character(at: end - 1)) {
      end += 1
    }
    let text = content.substring(with: NSRange(location: start, length: end - start))
    var attributed = AttributedString(text)
    for range in ranges {
      let lower = max(start, range.start) - start
      let upper = min(end, range.end) - start
      guard lower < upper,
        let swiftRange = Range(NSRange(location: lower, length: upper - lower), in: text),
        let attributedRange = Range(swiftRange, in: attributed)
      else { continue }
      attributed[attributedRange].inlinePresentationIntent = .stronglyEmphasized
    }
    return AttributedString("… ") + attributed + AttributedString(" …")
  }
}
