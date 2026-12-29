import ChatDomain
import Foundation

/// The search API indexes the original message. Only copy highlights from source spans
/// that survive in the excerpt, even when hidden and visible text happen to match.
struct ChatSearchExcerpt {
  typealias Hit = ChatSearchResult.MatchRange

  private(set) var text = ""
  private(set) var ranges: [Hit] = []
  private(set) var blockStart: Int?

  init(message: ChatSearchResult.Message, hits: [Hit]) {
    let source = message.content
    let blocks = message.role == "assistant" ? SearchBlock.read(source) : []
    guard !blocks.isEmpty else {
      text = source
      ranges = hits
      return
    }

    var cursor = source.startIndex
    for block in blocks {
      append(source[cursor..<block.range.lowerBound], hits: hits)
      let span = NSRange(block.range, in: source)
      if blockStart == nil, hits.contains(where: { NSLocationInRange($0.start, span) }) {
        blockStart = text.utf16.count
      }
      switch block.content {
      case .card(let fields):
        append(fields, hits: hits)
      case .diagram:
        text.append("Mermaid")
      case .preview(let html, let origin):
        let preview = SearchPreviewText(html)
        let start = text.utf16.count
        for literal in preview.literals {
          copyHits(hits, in: literal.source, origin: origin, to: start + literal.offset)
        }
        text.append(preview.text)
      }
      cursor = block.range.upperBound
    }
    append(source[cursor...], hits: hits)
    // An image-only preview can be the entire reply, with no prose to show.
    if text.allSatisfy(\.isWhitespace) { text = "HTML" }
  }

  private mutating func append(_ fields: [SearchBlock.Field], hits: [Hit]) {
    for (index, field) in fields.enumerated() {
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
  }

  private mutating func append(_ part: Substring, hits: [Hit]) {
    guard !part.isEmpty else { return }
    copyHits(hits, in: part, to: text.utf16.count)
    // Blank lines around a block can use up the whole two-line row before the match.
    // Replace CR and LF individually to preserve the indexed UTF-16 length, including CRLF.
    text.append(
      part.replacingOccurrences(of: "\r", with: " ", options: .literal)
        .replacingOccurrences(of: "\n", with: " ", options: .literal))
  }

  private mutating func copyHits(
    _ hits: [Hit], in part: Substring, origin: Int = 0, to offset: Int
  ) {
    guard !hits.isEmpty else { return }
    let start = part.startIndex.utf16Offset(in: part.base) + origin
    let end = start + part.utf16.count
    let shift = offset - start
    // API ranges are sorted and disjoint, but SVG can draw the same label repeatedly
    // or out of source order. Find the first candidate for each displayed span.
    var low = hits.startIndex
    var high = hits.endIndex
    while low < high {
      let mid = (low + high) / 2
      if hits[mid].start < start { low = mid + 1 } else { high = mid }
    }
    for hit in hits[low...] {
      guard hit.end <= end else { break }
      ranges.append(Hit(start: hit.start + shift, end: hit.end + shift))
    }
  }
}

private struct SearchBlock {
  struct Field {
    let key: String
    let value: String
    var literal: (source: Substring, leadingWhitespace: Int)?

    init(_ key: String, _ value: String) {
      self.key = key
      self.value = value
    }
  }

  enum Content {
    case card([Field])
    case diagram
    case preview(Substring, origin: Int)
  }

  let range: Range<String.Index>
  let content: Content

  static func read(_ source: String) -> [Self] {
    // Saved recaps are standalone messages. An example in prose is still code.
    let header = "```workflow-recap\n"
    if source.hasPrefix(header), source.utf16.count <= 24_000,
      let closing = source.range(of: "\n```", options: .backwards),
      source[closing.upperBound...].unicodeScalars.allSatisfy(
        CharacterSet.ecmaScriptWhitespace.contains),
      let fields = cardFields(
        in: source[..<closing.lowerBound].dropFirst(header.count), read: workflow)
    {
      // A saved recap owns the entire message, including any whitespace after its fence.
      return [Self(range: source.startIndex..<source.endIndex, content: .card(fields))]
    }
    guard
      source.contains("okou-options") || source.contains("html-preview")
        || source.contains("mermaid"),
      let markdown = try? AttributedString(
        markdown: source, options: .init(appliesSourcePositionAttributes: true))
    else { return [] }

    // The conversation accepts nested visuals, but only top-level Options.
    var blocks: [Self] = []
    for run in markdown.runs {
      guard let components = run.presentationIntent?.components, let component = components.first,
        case .codeBlock(let language) = component.kind,
        let position = run.markdownSourcePosition, var range = Range(position, in: source),
        range.lowerBound >= (blocks.last?.range.upperBound ?? source.startIndex),
        let body = ChatCodeFence.body(in: source[range], parsed: markdown[run.range].characters)
      else { continue }
      let content: Content
      switch language {
      case "okou-options" where components.count == 1:
        guard let fields = cardFields(in: body, read: options) else { continue }
        content = .card(fields)
      case "mermaid": content = .diagram
      case "html-preview": content = preview(body, in: source[range])
      default: continue
      }
      if components.count > 1 {
        let before = source[..<range.lowerBound]
        let line =
          before.lastIndex(where: \.isNewline).map { source.index(after: $0) }
          ?? source.startIndex
        let prefix = before[line...]
        if prefix.contains(">") && prefix.allSatisfy({ $0 == ">" || $0.isWhitespace }) {
          range = line..<range.upperBound
        }
      }
      blocks.append(Self(range: range, content: content))
    }
    return blocks
  }

  private static func preview(_ body: Substring, in fence: Substring) -> Content {
    // Only the closing line is guaranteed to contain just the quote prefix and the fence.
    // Mask that many markers on each line before parsing tags, CSS or text. Spaces preserve
    // UTF-16 offsets, and comparisons like "Sales > 100" remain literal.
    let depth = fence[body.endIndex...].count(where: { $0 == ">" })
    guard depth > 0 else { return .preview(body, origin: 0) }
    let html = body.replacing(#/(?m)^[\t >]+/#) { prefix in
      var remaining = depth
      return String(
        prefix.0.map { character in
          guard remaining > 0, character == ">" else { return character }
          remaining -= 1
          return " "
        })
    }
    let origin = NSRange(body.startIndex..<body.endIndex, in: body.base).location
    return .preview(html[...], origin: origin)
  }

  typealias Object = [String: MessageJSON]

  private static func cardFields(in json: Substring, read: (Object) -> [Field]?) -> [Field]? {
    guard json.utf16.count <= 65_536,
      let object = try? JSONDecoder().decode(Object.self, from: Data(json.utf8)),
      var visible = read(object)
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
    return visible
  }
}

extension SearchBlock {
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
