import Foundation

/// Search considers unconditional tag, class and ID rules without loading a document.
private struct PreviewStyles {
  private struct Declaration {
    let value: String
    let important: Bool
    let order: Int

    static func cascade(_ old: Self, _ new: Self) -> Self {
      old.important && !new.important ? old : new
    }

    static func bySourceOrder(_ lhs: Self, _ rhs: Self) -> Self {
      lhs.order > rhs.order ? cascade(rhs, lhs) : cascade(lhs, rhs)
    }
  }

  private typealias Style = [String: Declaration]
  private var rules: [String: Style] = [:]
  private var order = 0
  private let comment = #/(?s)/\*.*?\*//#
  private let property =
    #/(?i)(?:^|;)\s*(display|visibility)\s*:\s*([a-z-]+)\s*(!\s*important)?\s*(?=;|$)/#

  mutating func add(_ source: Substring) {
    let css = source.replacing(comment, with: " ")
    var start = css.startIndex
    var depth = 0
    for index in css.indices {
      if css[index] == "{" {
        depth += 1
      } else if css[index] == "}" {
        depth -= 1
        guard depth == 0 else { continue }
        let rule = css[start..<index]
        start = css.index(after: index)
        guard let open = rule.firstIndex(of: "{") else { continue }
        let body = rule[rule.index(after: open)...]
        // Skip conditional groups such as @media print, including their nested rules.
        guard !body.contains("{") else { continue }
        order += 1
        let style = declarations(body)
        guard !style.isEmpty else { continue }
        for part in rule[..<open].split(separator: ",") {
          var selector = part.trimmingCharacters(in: .whitespacesAndNewlines)
          if !selector.hasPrefix("#") && !selector.hasPrefix(".") {
            selector = selector.lowercased()
          }
          rules[selector, default: [:]].merge(style, uniquingKeysWith: Declaration.cascade)
        }
      }
    }
  }

  private func declarations(_ css: Substring) -> Style {
    var style: Style = [:]
    for match in css.matches(of: property) {
      let name = match.1.lowercased()
      let declaration = Declaration(
        value: match.2.lowercased(), important: match.3 != nil, order: order)
      style[name] = style[name].map { Declaration.cascade($0, declaration) } ?? declaration
    }
    return style
  }

  func resolve(_ name: String, _ attributes: [String: Substring], svg: Bool)
    -> (removed: Bool, invisible: Bool?)
  {
    // Apply rules in increasing specificity. Ties between classes depend on sheet order,
    // independent of how the author ordered the class attribute.
    var style = rules[name] ?? [:]
    var classes: Style = [:]
    for item in attributes["class"]?.split(whereSeparator: \.isWhitespace) ?? [] {
      if let rule = rules["." + item] {
        classes.merge(rule, uniquingKeysWith: Declaration.bySourceOrder)
      }
    }
    style.merge(classes, uniquingKeysWith: Declaration.cascade)
    if let id = attributes["id"], let rule = rules["#" + id] {
      style.merge(rule, uniquingKeysWith: Declaration.cascade)
    }
    if let inline = attributes["style"] {
      let css = inline.replacing(comment, with: " ")
      style.merge(declarations(css[...]), uniquingKeysWith: Declaration.cascade)
    }
    let display = style["display"]?.value ?? (svg ? attributes["display"]?.lowercased() : nil)
    let visibility =
      style["visibility"]?.value ?? (svg ? attributes["visibility"]?.lowercased() : nil)
    switch visibility {
    case "hidden", "collapse": return (display == "none", true)
    case "visible", "initial": return (display == "none", false)
    default: return (display == "none", nil)
    }
  }
}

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

  private enum Part {
    case text(Substring)
    case open(String, Substring, svg: Bool)
    case close(String)
  }

  private struct Element {
    let name: String
    let removed: Bool
    let invisible: Bool
    let collapsed: Bool
    var showsText: Bool { !removed && !invisible && !collapsed }
  }

  // Non-content elements and subtrees removed by StaticMessageDocument before rendering.
  private static let excluded: Set<String> = [
    "head", "datalist", "object", "form", "button", "select",
    "foreignobject", "animate", "animatemotion", "animatetransform", "set",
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
    // A stylesheet may follow the nodes it hides. Read tags once and retain source slices
    // so only real style elements supply rules, never examples inside comments or scripts.
    let (parts, styles) = read(html)
    var stack: [Element] = []
    for part in parts {
      switch part {
      case .text(let text):
        if stack.last?.showsText != false {
          append(text, nested: nested)
        }
      case .close(let name):
        if Self.breaks.contains(name) { space = true }
        if let start = stack.lastIndex(where: { $0.name == name }) {
          stack.removeSubrange(start...)
        }
      case .open(let name, let source, let svg):
        if Self.breaks.contains(name) { space = true }
        guard !Self.empty.contains(name) else { continue }
        let attributes = attributes(source)
        let style = styles.resolve(name, attributes, svg: svg)
        // A child can restore visibility, but cannot escape display:none or a removed subtree.
        let removed =
          stack.last?.removed == true || (stack.last?.collapsed == true && name != "summary")
          || Self.excluded.contains(name) || attributes["hidden"] != nil
          || attributes["popover"] != nil || (name == "dialog" && attributes["open"] == nil)
          || style.removed
        stack.append(
          Element(
            name: name, removed: removed,
            invisible: style.invisible ?? stack.last?.invisible ?? false,
            collapsed: name == "details" && attributes["open"] == nil))
      }
    }
  }

  private func read(_ html: Substring) -> ([Part], PreviewStyles) {
    // A quoted attribute may contain '>'. Consume the entire tag before considering text.
    let tag = #/<(/?)([A-Za-z][\w:-]*)((?:[^>"']++|"[^"]*"|'[^']*')*)>/#
    var parts: [Part] = []
    var styles = PreviewStyles()
    var svgDepth = 0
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
        if !match.1.isEmpty {
          if name == "svg" && svgDepth > 0 { svgDepth -= 1 }
          parts.append(.close(name))
        } else if match.3.hasSuffix("/"), name == "svg" || svgDepth > 0 {
          continue
        } else if ["script", "style", "title", "template", "textarea", "iframe"].contains(name) {
          // Raw text and inert content may itself contain an example stylesheet.
          guard
            let end = rest.range(
              of: "</\(name)\\s*>", options: [.regularExpression, .caseInsensitive])
          else { break }
          if name == "style" {
            let media =
              attributes(match.3)["media"]?.trimmingCharacters(in: .whitespacesAndNewlines)
              .lowercased() ?? ""
            if ["", "all", "screen"].contains(media) {
              styles.add(rest[..<end.lowerBound])
            }
          }
          rest = rest[end.upperBound...]
        } else {
          if name == "svg" { svgDepth += 1 }
          parts.append(.open(name, match.3, svg: svgDepth > 0))
        }
      } else {
        let end = rest.dropFirst().firstIndex(of: "<") ?? rest.endIndex
        parts.append(.text(rest[..<end]))
        rest = rest[end...]
      }
    }
    return (parts, styles)
  }

  private func attributes(_ source: Substring) -> [String: Substring] {
    guard !source.isEmpty else { return [:] }
    var values: [String: Substring] = [:]
    for match in source.matches(of: attribute) {
      let key = match.1.lowercased()
      if ["hidden", "popover", "open", "style", "id", "class", "display", "visibility", "media"]
        .contains(key)
      {
        values[key] = match.2 ?? match.3 ?? match.4 ?? ""
      }
    }
    return values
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
