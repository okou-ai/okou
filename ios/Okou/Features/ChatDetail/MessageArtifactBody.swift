import ChatDomain
import Foundation
import Textual

enum MessageImageHint: AttributedStringKey {
  enum Layout: String, Sendable {
    case grid = "image_grid"
    case list = "image_list"
  }

  struct Value: Hashable, Sendable {
    let ratio: CGFloat?
    let layout: Layout?

    init?(_ title: Substring) {
      let parts = title.split(separator: " ", omittingEmptySubsequences: false)
      guard let first = parts.first else { return nil }
      layout = Layout(rawValue: String(first))
      if layout != nil && parts.count == 1 {
        ratio = nil
        return
      }
      guard parts.count == (layout == nil ? 1 : 2),
        let size = parts.last?.wholeMatch(of: #/([1-9][0-9]{0,6})x([1-9][0-9]{0,6})/#),
        let width = Double(size.1), let height = Double(size.2)
      else { return nil }
      ratio = CGFloat(width / height)
    }
  }
  static let name = "ai.okou.image-hint"

  // An image run's source position can cover just the alt text. Locate the
  // title in the source and only annotate matching, parsed images.
  static func apply(to content: inout AttributedString, source: String, baseURL: URL) {
    let preview =
      #/!\[(?:\\.|[^\]\\\n])*\]\(\s*<?([^<>\s]+)>?\s+"([^"\n]+)"\s*\)/#
    var hints: [String: [(range: Range<String.Index>, hint: Value)]] = [:]
    for match in source.matches(of: preview) {
      guard let url = URL(string: String(match.1), relativeTo: baseURL),
        let hint = Value(match.2)
      else { continue }
      hints[url.absoluteString, default: []].append((match.range, hint))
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
        content[run.range][Self.self] = hint.hint
      } else {
        let label = String(content[run.range].characters)
        let matching = candidates.filter { source[$0.range].hasPrefix("![\(label)](") }
        if matching.count == 1 { content[run.range][Self.self] = matching[0].hint }
      }
    }
  }
}

/// Markdown links keep their label and location. Image nodes reserve native preview/card slots.
enum MessageArtifactBody {
  enum Block: Equatable {
    case markdown(AttributedString)
    case artifact(Media, destination: URL?)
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
  private struct Caption {
    let text: String
    let range: Range<AttributedString.Index>
  }

  private static func keepingInlineReferences(
    _ content: AttributedString, resolve: (String) -> ChatArtifact?,
    captions: inout ArraySlice<Caption>
  ) -> AttributedString {
    var result = content
    for (intent, range) in content.runs[\.presentationIntent] {
      let paragraph = content[range]
      if let components = intent?.components, components.count == 1,
        case .paragraph = components[0].kind
      {
        if paragraph.runs.allSatisfy({ run in
          (run.imageURL != nil && run.link == nil)
            || content[run.range].characters.allSatisfy(\.isWhitespace)
        }) {
          continue
        }

        // Only an explicit list title followed by plain text can consume the
        // rest of the paragraph. Never discard links or formatting in prose.
        if let first = paragraph.runs.first, first[MessageImageHint.self]?.layout == .list,
          let image = first.imageURL, first.link == nil,
          resolve(image.absoluteString)?.kind == .image,
          content[first.range].characters.contains(where: { !$0.isWhitespace && $0 != "\u{fffc}" }),
          paragraph.runs.dropFirst().allSatisfy({
            $0.link == nil && $0.imageURL == nil && ($0.inlinePresentationIntent?.isEmpty ?? true)
          })
        {
          let text = String(content[first.range.upperBound..<range.upperBound].characters)
            .trimmingCharacters(in: .whitespacesAndNewlines)
          if !text.isEmpty {
            captions.append(Caption(text: text, range: range))
            continue
          }
        }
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
    var captions: ArraySlice<Caption> = []
    let content =
      galleryEnabled
      ? keepingInlineReferences(content, resolve: resolve, captions: &captions) : content
    var blocks: [Block] = []
    var cursor = content.startIndex
    var previousImageEnd: AttributedString.Index?
    var previousIntent: PresentationIntent?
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
      let hint = run[MessageImageHint.self]
      let caption =
        captions.first?.range.lowerBound == run.range.lowerBound ? captions.popFirst() : nil
      if previousImageEnd == run.range.lowerBound,
        case .artifact(var previous, let destination) = blocks.last,
        previous.resource.source == resource.source, destination == target,
        previous.caption == nil, caption == nil,
        run.presentationIntent == previousIntent
      {
        // Styling may split a single image's alt text into adjacent attributed runs.
        previous.label += label
        blocks[blocks.count - 1] = .artifact(previous, destination: destination)
      } else {
        let grid = galleryEnabled && resource.kind == .image && hint?.layout == .grid
        let item = Media(
          resource: resource, label: label, ratio: hint?.ratio, grid: grid, caption: caption?.text)
        blocks.append(.artifact(item, destination: target))
      }
      previousIntent = run.presentationIntent
      previousImageEnd = run.range.upperBound
      cursor = caption?.range.upperBound ?? run.range.upperBound
    }
    if cursor < content.endIndex { blocks.append(.markdown(AttributedString(content[cursor...]))) }
    return blocks
  }

  struct Media: Identifiable, Equatable, Sendable {
    let resource: ChatArtifact
    var label: String
    var ratio: CGFloat?
    var grid = false
    var caption: String?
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
      if case .artifact(let item, _) = block { shown.insert(item.id) }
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
    func result(_ item: Media, destination: URL?) {
      if item.resource.kind == .image || (galleryEnabled && item.resource.kind == .video),
        destination == nil
      {
        if let first = media.first,
          first.grid != item.grid || (first.caption == nil) != (item.caption == nil)
        {
          flushMedia()
        }
        if item.caption != nil || seen.insert(item.id).inserted { media.append(item) }
      } else {
        flushMedia()
        card(Card(resource: item.resource, label: item.label, destination: destination))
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
          result(Media(resource: link.resource, label: link.label), destination: nil)
        }
      case .artifact(let item, let destination):
        result(item, destination: destination)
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
