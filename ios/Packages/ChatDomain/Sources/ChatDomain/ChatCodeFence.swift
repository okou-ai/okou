import Foundation

/// A Markdown code block can run to the end of the message without a closing fence.
/// Keep the original indices so search can distinguish visible and hidden occurrences.
public enum ChatCodeFence {
  public static func body(
    in source: Substring, parsed: AttributedString.CharacterView
  ) -> Substring? {
    guard let marker = source.first, marker == "`" || marker == "~",
      let first = source.firstIndex(where: \.isNewline),
      let last = source.lastIndex(where: \.isNewline)
    else { return nil }
    let length = source.prefix(while: { $0 == marker }).count
    let closing = source[source.index(after: last)...].trimmingCharacters(in: .whitespaces)
      .drop(while: { $0 == ">" || $0.isWhitespace })
    guard length >= 3, closing.count >= length, closing.allSatisfy({ $0 == marker })
    else { return nil }
    // Markdown keeps an over-indented or extra-quoted marker in the code. Let the
    // parser handle container indentation. A literal marker can also precede a real
    // closer, so compare line counts only when the code itself ends in a marker.
    if parsed.reversed().first(where: { !$0.isWhitespace }) == marker {
      let bodyLines = source[first..<last].count(where: \.isNewline)
      guard parsed.dropLast().count(where: \.isNewline) < bodyLines else { return nil }
    }
    let start = first == last ? last : source.index(after: first)
    return source[start..<last]
  }
}
