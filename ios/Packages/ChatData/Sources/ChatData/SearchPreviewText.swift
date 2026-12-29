import Foundation

/// Extract static preview text without loading a document. Only verbatim parts can supply
/// search offsets. In particular, an entity name and an attribute are never visible matches.
struct SearchPreviewText {
  private(set) var text = ""
  private(set) var literals: [(source: Substring, offset: Int)] = []
  private var space = false
  private var offset = 0
  private let attribute = #/([^\s=/]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s]+)))?/#
  private let token = #/(\s+)|(&#(?:[xX][\da-fA-F]+|\d+);|&[a-zA-Z][a-zA-Z0-9]*;)|[^\s&]+|&/#
  private var entities: [Substring: String] = [:]
  private let hiddenStyle = #/(?i)(?:display\s*:\s*none|visibility\s*:\s*(?:hidden|collapse))\b/#

  private struct Element {
    let name: String
    let hidden: Bool
    let collapsed: Bool
  }

  // Non-content elements and subtrees removed by StaticMessageDocument before rendering.
  private static let excluded: Set<String> = [
    "head", "title", "template", "datalist", "iframe", "object", "form", "button", "select",
    "textarea", "foreignobject", "animate", "animatemotion", "animatetransform", "set",
    "audio", "video", "defs", "desc", "symbol"
  ]
  private static let empty: Set<String> = [
    "area", "base", "br", "col", "embed", "frame", "hr", "img", "input", "link", "meta",
    "param", "source", "track", "wbr"
  ]
  private static let breaks: Set<String> = [
    "address", "article", "aside", "blockquote", "br", "div", "dl", "dt", "dd", "figure",
    "figcaption", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "li",
    "main", "nav", "ol", "p", "pre", "section", "summary", "table", "td", "th", "tr", "ul",
    "text"
  ]

  init(_ html: Substring, nested: Bool) {
    // A quoted attribute may contain '>'. Consume the entire tag before considering text.
    let tag = #/<(/?)([A-Za-z][\w:-]*)((?:[^>"']++|"[^"]*"|'[^']*')*)>/#
    let hiddenSelectors = hiddenSelectors(in: html)
    var stack: [Element] = []
    var rest = html
    while !rest.isEmpty {
      if rest.hasPrefix("<!--") {
        guard let end = rest.range(of: "-->") else { break }
        rest = rest[end.upperBound...]
      } else if rest.hasPrefix("<!") || rest.hasPrefix("<?") {
        guard let end = rest.firstIndex(of: ">") else { break }
        rest = rest[rest.index(after: end)...]
      } else if rest.first == "<", let match = rest.prefixMatch(of: tag) {
        rest = rest[match.range.upperBound...]
        let name = match.2.lowercased()
        if Self.breaks.contains(name) { space = true }
        if !match.1.isEmpty {
          if let start = stack.lastIndex(where: { $0.name == name }) {
            stack.removeSubrange(start...)
          }
        } else if match.3.hasSuffix("/"),
          name == "svg" || stack.contains(where: { $0.name == "svg" })
        {
          // Self-closing SVG elements have no descendants. A hidden path must not hide labels.
          continue
        } else if name == "script" || name == "style" {
          // Raw text in a script or stylesheet may itself look like HTML.
          guard let end = rest.range(of: "</\(name)>", options: .caseInsensitive) else { break }
          rest = rest[end.upperBound...]
        } else if !Self.empty.contains(name) {
          let attributes = attributes(match.3)
          let hidden =
            stack.last?.hidden == true || (stack.last?.collapsed == true && name != "summary")
            || isHidden(name, attributes, hiddenSelectors)
          stack.append(
            Element(
              name: name, hidden: hidden,
              collapsed: name == "details" && attributes["open"] == nil))
        }
      } else {
        let end = rest.dropFirst().firstIndex(of: "<") ?? rest.endIndex
        if stack.last?.hidden != true && stack.last?.collapsed != true {
          append(rest[..<end], nested: nested)
        }
        rest = rest[end...]
      }
    }
  }

  private func attributes(_ source: Substring) -> [String: Substring] {
    guard !source.isEmpty else { return [:] }
    var values: [String: Substring] = [:]
    for match in source.matches(of: attribute) {
      let key = match.1.lowercased()
      if ["hidden", "popover", "open", "style", "id", "class"].contains(key) {
        values[key] = match.2 ?? match.3 ?? match.4 ?? ""
      }
    }
    return values
  }

  // Static search has no viewport. Recognize simple tag, class and ID selectors.
  private func hiddenSelectors(in html: Substring) -> Set<String> {
    var selectors: Set<String> = []
    for style in html.matches(of: #/(?is)<style\b[^>]*>(.*?)</style>/#) {
      for rule in style.1.matches(of: #/([^{}]+)\{([^{}]+)\}/#) where rule.2.contains(hiddenStyle) {
        for part in rule.1.split(separator: ",") {
          selectors.insert(part.trimmingCharacters(in: .whitespacesAndNewlines))
        }
      }
    }
    return selectors
  }

  private func isHidden(
    _ name: String, _ attributes: [String: Substring], _ selectors: Set<String>
  ) -> Bool {
    if Self.excluded.contains(name) || attributes["hidden"] != nil || attributes["popover"] != nil
      || (name == "dialog" && attributes["open"] == nil)
    {
      return true
    }
    if let style = attributes["style"], style.contains(hiddenStyle) { return true }
    if selectors.contains(name) { return true }
    if let id = attributes["id"], selectors.contains("#" + id) { return true }
    let classes = attributes["class"]?.split(whereSeparator: \.isWhitespace) ?? []
    return classes.contains { selectors.contains("." + $0) }
  }

  private mutating func append(_ source: Substring, nested: Bool) {
    for match in source.matches(of: token) {
      let value = match.2.flatMap { decode($0) }
      if match.1 != nil || value?.allSatisfy(\.isWhitespace) == true || (nested && match.0 == ">") {
        space = true
        continue
      }
      if space && !text.isEmpty {
        text.append(" ")
        offset += 1
      }
      space = false
      if let value, value != match.0 {
        text.append(value)
        offset += value.utf16.count
      } else {
        literals.append((match.0, offset))
        text.append(contentsOf: match.0)
        offset += match.0.utf16.count
      }
    }
  }

  // CommonMark recognizes HTML character references. Decode the isolated reference so
  // punctuation in the rest of the preview never acquires Markdown formatting.
  private mutating func decode(_ entity: Substring) -> String? {
    if let value = entities[entity] { return value }
    guard
      let decoded = try? AttributedString(
        markdown: String(entity), options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace)
      )
    else { return nil }
    let value = String(decoded.characters)
    entities[entity] = value
    return value
  }
}
