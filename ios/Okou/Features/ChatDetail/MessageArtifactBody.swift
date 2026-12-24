import ChatDomain
import Foundation
import Textual

enum MessageImageRatio: AttributedStringKey {
  typealias Value = CGFloat
  static let name = "ai.okou.image-ratio"

  // An image run's source position can cover just the alt text. Locate the
  // numeric title in the source and only annotate matching, parsed images.
  static func apply(to content: inout AttributedString, source: String, baseURL: URL) {
    let preview =
      #/!\[(?:\\.|[^\]\\\n])*\]\(\s*<?([^<>\s]+)>?\s+"([1-9][0-9]{0,6})x([1-9][0-9]{0,6})"\s*\)/#
    var hints: [String: [(range: Range<String.Index>, ratio: CGFloat)]] = [:]
    for match in source.matches(of: preview) {
      guard let url = URL(string: String(match.1), relativeTo: baseURL),
        let width = Double(match.2), let height = Double(match.3)
      else { continue }
      hints[url.absoluteString, default: []].append((match.range, CGFloat(width / height)))
    }
    guard !hints.isEmpty else { return }
    for run in content.runs {
      guard let image = run.imageURL,
        let url = URL(string: image.absoluteString, relativeTo: baseURL),
        let candidates = hints[url.absoluteString]
      else { continue }
      if let position = run.markdownSourcePosition, let range = Range(position, in: source),
        !range.isEmpty
      {
        guard let hint = candidates.first(where: { $0.range.overlaps(range) }) else { continue }
        content[run.range][Self.self] = hint.ratio
      } else {
        let label = String(content[run.range].characters)
        let matching = candidates.filter { source[$0.range].hasPrefix("![\(label)](") }
        if matching.count == 1 { content[run.range][Self.self] = matching[0].ratio }
      }
    }
  }
}

/// Markdown links keep their label and location. Image nodes reserve native preview/card slots.
enum MessageArtifactBody {
  enum Block: Equatable {
    case markdown(AttributedString)
    case artifact(ChatArtifact, label: String, destination: URL?, ratio: CGFloat?)
  }

  static func resources(_ content: AttributedString, resolve: (String) -> ChatArtifact?)
    -> [ChatArtifact]
  {
    var seen = Set<ChatArtifact.Source>()
    return content.runs.compactMap { run in
      guard !isCode(run), let url = run.imageURL ?? run.link,
        let resource = resolve(url.absoluteString), seen.insert(resource.id).inserted
      else { return nil }
      return resource
    }
  }

  /// Links in running text that point at a result (a hosted site, a file, a published page),
  /// each once, with the link's own text, in reading order. The text keeps the link; the card
  /// that follows the passage shows what it points at.
  static func links(_ content: AttributedString, resolve: (String) -> ChatArtifact?)
    -> [(resource: ChatArtifact, label: String)]
  {
    var links: [(resource: ChatArtifact, label: String)] = []
    var seen = Set<ChatArtifact.Source>()
    var previous: (url: URL, end: AttributedString.Index)?
    for run in content.runs {
      guard !isCode(run), run.imageURL == nil, let url = run.link,
        let resource = resolve(url.absoluteString)
      else { continue }
      let text = String(content[run.range].characters)
      if let previous, previous.url == url, previous.end == run.range.lowerBound,
        links.last?.resource.id == resource.id
      {
        // Styling inside one link splits its text into adjacent runs.
        links[links.count - 1].label += text
      } else if seen.insert(resource.id).inserted {
        links.append((resource, text))
      }
      previous = (url, run.range.upperBound)
    }
    return links
  }

  // A list marker and its punctuation belong to the paragraph. Only a top-level
  // paragraph made entirely of previews can be lifted out of the text view.
  private static func keepingInlineReferences(
    _ content: AttributedString, resolve: (String) -> ChatArtifact?
  ) -> AttributedString {
    var result = content
    for (intent, range) in content.runs[\.presentationIntent] {
      let paragraph = content[range]
      if let components = intent?.components, components.count == 1,
        case .paragraph = components[0].kind,
        paragraph.runs.allSatisfy({ run in
          (run.imageURL != nil && run.link == nil)
            || content[run.range].characters.allSatisfy(\.isWhitespace)
        })
      {
        continue
      }
      for run in paragraph.runs {
        guard let url = run.imageURL, run.link == nil, !isCode(run),
          let resource = resolve(url.absoluteString),
          resource.kind == .image || resource.kind == .video
        else { continue }
        result[run.range].imageURL = nil
        result[run.range].link = url
      }
    }
    return result
  }

  static func blocks(
    _ content: AttributedString, resolve: (String) -> ChatArtifact?, galleryEnabled: Bool = false
  ) -> [Block] {
    let content = galleryEnabled ? keepingInlineReferences(content, resolve: resolve) : content
    var blocks: [Block] = []
    var cursor = content.startIndex
    var previousImageEnd: AttributedString.Index?
    for run in content.runs {
      guard !isCode(run),
        run.presentationIntent?.components.contains(where: { component in
          switch component.kind {
          case .table, .tableRow, .tableCell, .tableHeaderRow: true
          default: false
          }
        }) != true,
        let url = run.imageURL, let resource = resolve(url.absoluteString)
      else { continue }
      if cursor < run.range.lowerBound {
        blocks.append(.markdown(AttributedString(content[cursor..<run.range.lowerBound])))
      }
      let label = String(content[run.range].characters)
      let target = run.link
      if previousImageEnd == run.range.lowerBound,
        case .artifact(let previous, let previousLabel, let destination, let ratio) = blocks.last,
        previous.source == resource.source, destination == target
      {
        // Styling may split a single image's alt text into adjacent attributed runs.
        blocks[blocks.count - 1] = .artifact(
          resource, label: previousLabel + label, destination: destination, ratio: ratio)
      } else {
        blocks.append(
          .artifact(resource, label: label, destination: target, ratio: run[MessageImageRatio.self])
        )
      }
      previousImageEnd = run.range.upperBound
      cursor = run.range.upperBound
    }
    if cursor < content.endIndex { blocks.append(.markdown(AttributedString(content[cursor...]))) }
    return blocks
  }

  struct Media: Identifiable, Sendable {
    let resource: ChatArtifact
    let label: String
    var ratio: CGFloat?
    var id: ChatArtifact.Source { resource.id }
  }

  struct Card: Sendable {
    let resource: ChatArtifact
    let label: String
    let destination: URL?
    var stack: [ChatArtifact]?
    var gallery: [Media]?
  }

  /// Deliver the visible prose and actionable results in the reply's reading order.
  static func forEachReplyPart(
    in content: AttributedString, resolve: (String) -> ChatArtifact?,
    galleryEnabled: Bool = false,
    markdown: (AttributedString) -> Void, card: (Card) -> Void
  ) {
    let blocks = blocks(content, resolve: resolve, galleryEnabled: galleryEnabled)
    var shown = Set<ChatArtifact.Source>()
    for block in blocks {
      if case .artifact(let resource, _, _, _) = block { shown.insert(resource.id) }
    }
    var media: [Media] = []
    var seen = Set<ChatArtifact.Source>()
    func flushMedia() {
      guard let first = media.first else { return }
      card(
        Card(
          resource: first.resource, label: first.label, destination: nil,
          stack: !galleryEnabled && media.count > 1 ? media.map(\.resource) : nil,
          gallery: galleryEnabled ? media : nil))
      media.removeAll(keepingCapacity: true)
      seen.removeAll(keepingCapacity: true)
    }
    func result(_ resource: ChatArtifact, label: String, destination: URL?, ratio: CGFloat? = nil) {
      if resource.kind == .image || (galleryEnabled && resource.kind == .video), destination == nil
      {
        if seen.insert(resource.id).inserted {
          media.append(Media(resource: resource, label: label, ratio: ratio))
        }
      } else {
        flushMedia()
        card(Card(resource: resource, label: label, destination: destination))
      }
    }
    for block in blocks {
      switch block {
      case .markdown(let fragment):
        guard fragment.characters.contains(where: { !$0.isWhitespace }) else { continue }
        flushMedia()
        markdown(fragment)
        // A linked result follows its passage unless the reply already contains its picture.
        let links = links(fragment, resolve: resolve)
        for link in links where shown.insert(link.resource.id).inserted {
          if galleryEnabled && (link.resource.kind == .image || link.resource.kind == .video) {
            continue
          }
          result(link.resource, label: link.label, destination: nil)
        }
      case .artifact(let resource, let label, let destination, let ratio):
        result(resource, label: label, destination: destination, ratio: ratio)
      }
    }
    flushMedia()
  }

  private static func isCode(_ run: AttributedString.Runs.Run) -> Bool {
    run.inlinePresentationIntent?.contains(.code) == true
      || run.presentationIntent?.components.contains(where: { component in
        if case .codeBlock = component.kind { return true }
        return false
      }) == true
  }
}
