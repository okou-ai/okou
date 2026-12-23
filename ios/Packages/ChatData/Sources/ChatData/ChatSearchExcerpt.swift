import ChatDomain
import Foundation

/// The search API indexes the original message, including card metadata. Only copy highlights
/// from source spans that survive in the excerpt, never from a matching ID or button.
struct ChatSearchExcerpt {
  typealias Hit = ChatSearchResult.MatchRange

  private(set) var text = ""
  private(set) var ranges: [Hit] = []
  private(set) var cardStart: Int?

  init(message: ChatSearchResult.Message, hits: [Hit]) {
    let source = message.content
    let cards = message.role == "assistant" ? SearchCard.read(source) : []
    guard !cards.isEmpty else {
      text = source
      ranges = hits
      return
    }

    var cursor = source.startIndex
    for card in cards {
      append(source[cursor..<card.block.lowerBound], hits: hits)
      let span = NSRange(card.block, in: source)
      if cardStart == nil, hits.contains(where: { NSLocationInRange($0.start, span) }) {
        cardStart = text.utf16.count
      }
      for (index, field) in card.fields.enumerated() {
        if index > 0 { text.append(" ") }
        if let literal = field.literal {
          // Each JSON escape represents one UTF-16 unit, including each half of a surrogate
          // pair. Only unescaped spans have a literal correspondence to indexed terms.
          var offset = text.utf16.count - literal.leadingWhitespace
          for token in literal.source.matches(of: #/\\u[0-9a-fA-F]{4}|\\.|([^\\]+)/#) {
            if let part = token.1 {
              copyHits(hits, in: part, to: offset)
              offset += part.utf16.count
            } else {
              offset += 1
            }
          }
        }
        text.append(field.value)
      }
      cursor = card.block.upperBound
    }
    append(source[cursor...], hits: hits)
  }

  private mutating func append(_ part: Substring, hits: [Hit]) {
    guard !part.isEmpty else { return }
    copyHits(hits, in: part, to: text.utf16.count)
    text.append(contentsOf: part)
  }

  private mutating func copyHits(_ hits: [Hit], in part: Substring, to offset: Int) {
    let span = NSRange(part.startIndex..<part.endIndex, in: part.base)
    let shift = offset - span.location
    for hit in hits where hit.start >= span.location && hit.end <= NSMaxRange(span) {
      ranges.append(Hit(start: hit.start + shift, end: hit.end + shift))
    }
  }
}

private struct SearchCard {
  struct Field {
    let key: String
    let value: String
    var literal: (source: Substring, leadingWhitespace: Int)?

    init(_ key: String, _ value: String) {
      self.key = key
      self.value = value
    }
  }

  private(set) var block: Range<String.Index>
  let fields: [Field]

  static func read(_ source: String) -> [Self] {
    // Saved recaps are standalone messages. An example in prose is still code.
    if source.hasPrefix("```workflow-recap\n"), source.utf16.count <= 24_000,
      let closing = source.range(of: "\n```", options: .backwards),
      source[closing.upperBound...].unicodeScalars.allSatisfy(
        CharacterSet.ecmaScriptWhitespace.contains),
      var card = SearchCard(block: source[..<closing.upperBound], fields: workflow)
    {
      // A saved recap owns the entire message, including any whitespace after its fence.
      card.block = source.startIndex..<source.endIndex
      return [card]
    }
    guard source.contains("okou-options"),
      let markdown = try? AttributedString(
        markdown: source, options: .init(appliesSourcePositionAttributes: true))
    else { return [] }

    // Let the same Markdown parser as the conversation distinguish top-level fences from
    // quotes, nested code samples and lists. Read the JSON from the unnormalized source.
    var cards: [Self] = []
    for run in markdown.runs {
      guard let components = run.presentationIntent?.components, components.count == 1,
        case .codeBlock(let language) = components[0].kind, language == "okou-options",
        let position = run.markdownSourcePosition, let range = Range(position, in: source),
        range.lowerBound >= (cards.last?.block.upperBound ?? source.startIndex),
        let card = SearchCard(block: source[range], fields: options)
      else { continue }
      cards.append(card)
    }
    return cards
  }

  typealias Object = [String: MessageJSON]

  private init?(block: Substring, fields: (Object) -> [Field]?) {
    guard let first = block.firstIndex(where: \.isNewline),
      let last = block.lastIndex(where: \.isNewline), first < last,
      let marker = block.first, marker == "`" || marker == "~"
    else { return nil }
    let fence = block.prefix(while: { $0 == marker })
    let close = block[block.index(after: last)...].trimmingCharacters(in: .whitespaces)
    guard fence.count >= 3, close.count >= fence.count, close.allSatisfy({ $0 == marker })
    else { return nil }
    let json = block[block.index(after: first)..<last]
    guard json.utf16.count <= 65_536,
      let object = try? JSONDecoder().decode(Object.self, from: Data(json.utf8)),
      var visible = fields(object)
    else { return nil }

    // Keep the source spelling for escapes and CRLF. Key and text together must resolve
    // to one property, so a button with the same label cannot supply a highlight.
    let properties = json.matches(
      of: #/"(displayName|name|title|description|label|note)"\s*:\s*("(?:\\.|[^"\\])*")/#)
    let decoder = JSONDecoder()
    var assigned = Set<Int>()
    for match in properties {
      guard let value = try? decoder.decode(String.self, from: Data(match.2.utf8)) else { continue }
      let trimmed = value.trimmingCharacters(in: .ecmaScriptWhitespace)
      guard let index = visible.firstIndex(where: { $0.key == match.1 && $0.value == trimmed }),
        let range = value.range(of: trimmed, options: .literal)
      else { continue }
      let raw = match.2.dropFirst().dropLast()
      let leading = value[..<range.lowerBound].utf16.count
      visible[index].literal = assigned.insert(index).inserted ? (raw, leading) : nil
    }
    self.block = block.startIndex..<block.endIndex
    self.fields = visible
  }
}

extension SearchCard {
  fileprivate static func options(_ card: Object) -> [Field]? {
    guard card.keys.allSatisfy(["title", "note", "options", "actions"].contains),
      let title = card["title"]?.label(limit: 128),
      case .array(let options) = card["options"], (1...6).contains(options.count),
      case .array(let actions) = card["actions"], (1...2).contains(actions.count)
    else { return nil }

    var fields = [Field("title", title)]
    var ids = Set<String>()
    for option in options {
      guard case .object(let item) = option,
        item.keys.allSatisfy(["id", "label", "description", "preview"].contains),
        let id = item["id"]?.label(limit: 64), ids.insert(id).inserted,
        let label = item["label"]?.label(limit: 128),
        item["preview"]?.label(limit: 4_000) != nil
      else { return nil }
      if let description = item["description"] {
        guard let value = description.string, value.utf16.count <= 512 else { return nil }
      }
      if options.count > 1 { fields.append(Field("label", label)) }
    }
    var types = Set<String>()
    for action in actions {
      guard case .object(let item) = action, let type = item["type"]?.string,
        item["label"]?.label(limit: 128) != nil, types.insert(type).inserted
      else { return nil }
      switch type {
      case "confirm" where item.count == 2: break
      case "prefill" where item.count == 3 && item["text"]?.label(limit: 512) != nil: break
      default: return nil
      }
    }
    guard types.contains("confirm") else { return nil }
    if let note = card["note"] {
      guard let value = note.string, value.utf16.count <= 512 else { return nil }
      if let text = note.label(limit: 512) { fields.append(Field("note", text)) }
    }
    return fields
  }

  fileprivate static func workflow(_ card: Object) -> [Field]? {
    guard card.keys.allSatisfy(["version", "workflowId", "displayName", "name", "recap"].contains),
      card["version"] == .number(1), let name = card["name"]?.label(limit: 64),
      let display = card["displayName"], display == .null || display.string != nil,
      (display.string?.utf16.count ?? 0) <= 256,
      case .object(let recap) = card["recap"],
      recap.keys.allSatisfy(["steps", "outputs", "mermaid", "icon"].contains),
      recap["icon"]?.isConnectorSlug != false,
      case .array(let steps) = recap["steps"], (1...12).contains(steps.count),
      case .array(let outputs) = recap["outputs"], outputs.count <= 8,
      outputs.allSatisfy({ $0.label(limit: 120) != nil }),
      let diagram = recap["mermaid"]?.string,
      diagram.contains(#/^\s*(?:flowchart|graph)\s+(?:TD|TB|BT|LR|RL)[\s;]+\S/#),
      !diagram.contains("```")
    else { return nil }
    if let id = card["workflowId"], id.string.flatMap(UUID.init(uuidString:)) == nil { return nil }
    var fields: [Field] = []
    if let title = display.label(limit: 256) { fields.append(Field("displayName", title)) }
    if fields.first?.value != name { fields.append(Field("name", name)) }
    for step in steps {
      guard case .object(let item) = step,
        item.keys.allSatisfy(["title", "description", "connectors"].contains),
        let title = item["title"]?.label(limit: 120)
      else { return nil }
      if let connectors = item["connectors"] {
        guard case .array(let values) = connectors, values.count <= 8,
          values.allSatisfy(\.isConnectorSlug)
        else { return nil }
      }
      fields.append(Field("title", title))
      if let description = item["description"] {
        guard let text = description.label(limit: 360) else { return nil }
        fields.append(Field("description", text))
      }
    }
    return fields
  }
}

extension MessageJSON {
  fileprivate var isConnectorSlug: Bool {
    string?.wholeMatch(of: #/[a-z0-9][a-z0-9-]{0,63}/#) != nil
  }

  fileprivate func label(limit: Int) -> String? {
    guard let text = string?.trimmingCharacters(in: .ecmaScriptWhitespace), !text.isEmpty,
      text.utf16.count <= limit
    else { return nil }
    return text
  }
}
