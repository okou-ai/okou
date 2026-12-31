import CCStateSwiftUI
import ChatDomain
import SwiftUI

extension MessageArtifactBody.Card {
  @MainActor func view(
    viewer: MessageArtifactStore, images: [ChatArtifact], group: MessageArtifactGroup?,
    loadsContent: Bool
  ) -> MessageArtifactCard {
    MessageArtifactCard(
      resource: resource, label: label, destination: destination,
      images: images, group: group,
      viewer: viewer, loadsContent: loadsContent, gallery: gallery)
  }
}

/// A result in the transcript. Each gallery row keeps a stable frame. Linked tiles,
/// document covers and file headers keep the height determined from the original message.
struct MessageArtifactCard: View {
  let resource: ChatArtifact
  let label: String
  let destination: URL?
  let images: [ChatArtifact]
  let group: MessageArtifactGroup?
  let viewer: MessageArtifactStore
  let loadsContent: Bool
  var gallery: [MessageArtifactBody.Media]?
  fileprivate var displaysImageStack: Bool { group == .imageStack }

  fileprivate var needsThumbnail: Bool {
    resource.kind == .image || resource.kind == .video || resource.hasCover
  }

  func open(_ resolved: ChatArtifact, thumbnail: Data?, openURL: (URL) -> Void) {
    if let destination {
      openURL(destination)
    } else {
      viewer.open(resolved, images: images, group: group, thumbnail: thumbnail)
    }
  }

  var body: some View {
    // Transcript cells host the card outside the workspace root, so it provides the session
    // Store that keeps the viewer's current reads.
    StoreProvider(viewer.graph) { MessageArtifactCardReads(card: self) }
  }
}

/// The card under the viewer's current reads, which leaving the detail replaces.
private struct MessageArtifactCardReads: View {
  let card: MessageArtifactCard
  @ResolvedValue private var resolvedReads: MessageArtifactResources?

  init(card: MessageArtifactCard) {
    self.card = card
    _resolvedReads = ResolvedValue(card.viewer.readsValue, equals: { $0 === $1 })
  }

  var body: some View {
    let reads = resolvedReads ?? card.viewer.reads
    Group {
      if let gallery = card.gallery {
        MessageMediaGallery(items: gallery, card: card, reads: reads)
          .id(card.resource.id)
      } else if card.loadsContent {
        MessageArtifactCardValue(card: card, reads: reads)
      } else {
        MessageArtifactCardContent(card: card, value: .loading, retry: nil)
      }
    }
    .id(ObjectIdentifier(reads))
  }
}

private struct MessageArtifactCardValue: View {
  let card: MessageArtifactCard
  let reads: MessageArtifactResources
  private let read: MessageArtifactCardRead
  @LoadableValue private var value: Loadable<MessageArtifactStore.Card>

  init(card: MessageArtifactCard, reads: MessageArtifactResources) {
    self.card = card
    self.reads = reads
    let read = reads.card(card.resource, thumbnail: card.needsThumbnail)
    self.read = read
    _value = LoadableValue(task: read.value)
  }

  var body: some View {
    MessageArtifactCardContent(card: card, value: value, retry: { reads.retry(read) })
  }
}

private struct MessageArtifactCardContent: View {
  let card: MessageArtifactCard
  let value: Loadable<MessageArtifactStore.Card>
  let retry: (() -> Void)?
  private enum Layout { case tile, cover, header }
  @Environment(\.openURL) private var openURL

  private var unavailable: Bool {
    value.error.flatMap(MessageArtifactStore.cardStatus(for:)) != nil
  }
  private var error: String? {
    guard let error = value.error else { return nil }
    if let status = MessageArtifactStore.cardStatus(for: error) { return status }
    return ChatRequestFailure.isTransient(error)
      ? String(localized: "Tap to load preview") : MessageArtifactStore.message(for: error)
  }
  private var artifact: ChatArtifact { value.data?.artifact ?? card.resource }
  private var layout: Layout {
    if card.resource.kind == .image || card.resource.kind == .video { return .tile }
    return card.resource.hasCover ? .cover : .header
  }
  private var title: String {
    if let title = artifact.title { return title }
    let text = card.label.trimmingCharacters(in: .whitespacesAndNewlines)
    // A bare link names the result by its address; the page's own title or the file's name
    // reads better.
    if text.isEmpty || text == "\u{fffc}" || URL(string: text)?.scheme != nil {
      return value.data?.title ?? artifact.displayName
    }
    return text
  }
  private var detail: String {
    if unavailable, let error {
      return artifact.subtitle(showsAddress: false) + " · " + error
    }
    return error ?? artifact.subtitle(showsAddress: title != artifact.filename)
  }
  private var preview: OkouPreviewState {
    if let picture = value.data?.thumbnail.flatMap(UIImage.init(data:)) { return .image(picture) }
    if card.loadsContent, value.state == .loading { return .loading }
    return .placeholder(icon: artifact.symbol)
  }

  var body: some View {
    Button {
      card.open(artifact, thumbnail: value.data?.thumbnail) { openURL($0) }
    } label: {
      switch layout {
      case .tile:
        if card.displaysImageStack {
          OkouImageStack(count: card.images.count) { index in
            if index == 0 {
              OkouResultTile(state: preview)
            } else if card.loadsContent {
              ArtifactStackLayer(read: card.viewer.reads.card(card.images[index], thumbnail: true))
                .id(card.images[index].id)
            } else {
              OkouResultTile(state: .loading)
            }
          }
        } else {
          OkouResultTile(state: preview, isVideo: card.resource.kind == .video)
        }
      case .cover:
        OkouResultCard(
          title: title, detail: detail, icon: artifact.symbol, cover: preview,
          shape: card.resource.coverShape)
      case .header:
        OkouResultCard(title: title, detail: detail, icon: artifact.symbol)
      }
    }
    .okouPlainButtonStyle(.rect(cornerRadius: OkouRadius.chat))
    .frame(maxWidth: .infinity, alignment: .leading)
    .accessibilityLabel(
      card.displaysImageStack ? Text("\(card.images.count) images") : Text("Preview \(title)")
    )
    .accessibilityHint(detail)
    .accessibilityIdentifier("generated-result-card")
    .contextMenu {
      if error != nil, let retry { Button("Retry preview", action: retry) }
    }
  }
}

private struct ArtifactStackLayer: View {
  // A visible layer keeps its retry identity across memory pressure.
  private let read: MessageArtifactCardRead
  @LoadableValue private var card: Loadable<MessageArtifactStore.Card>

  init(read: MessageArtifactCardRead) {
    self.read = read
    _card = LoadableValue(task: read.value)
  }

  var body: some View {
    if let image = card.data?.thumbnail.flatMap(UIImage.init(data:)) {
      OkouResultTile(state: .image(image))
    } else {
      OkouResultTile(state: card.state == .loading ? .loading : .placeholder(icon: "image"))
    }
  }
}

extension ChatArtifact {
  var displayName: String {
    if let title { return title }
    if case .reference(let reference, _) = source, filename == reference { return kindName }
    return filename
  }

  private var format: String { (filename as NSString).pathExtension.lowercased() }

  var isSlides: Bool { isHTMLPresentation || ["ppt", "pptx", "key", "odp"].contains(format) }

  /// A website, slides or a document page: something whose first screen is worth a cover.
  var hasCover: Bool {
    if kind == .html || kind == .pdf || isSlides { return true }
    return kind == .file && ["doc", "docx", "pages", "odt", "rtf"].contains(format)
  }

  /// How the cover pictures the result, known from the result as the message writes it.
  var coverShape: OkouCoverShape {
    if isSlides { return .slide }
    return kind == .html ? .page : .document
  }

  var symbol: String {
    if isSlides { return "layers" }
    switch kind {
    case .image: return "image"
    case .video: return "video"
    case .audio: return "audio-lines"
    case .html: return "globe"
    case .csv, .json: return "table"
    case .pdf, .markdown, .text: return "file-text"
    case .zip: return "file-archive"
    case .file:
      switch format {
      case "xls", "xlsx", "numbers", "ods": return "table"
      default: return "file-text"
      }
    }
  }

  /// What the result is, in words a reader uses ("Slides", "Website"), before the file's
  /// format, the site's address or the size.
  private var kindName: String {
    if isSlides { return String(localized: "Slides") }
    switch kind {
    case .html: return String(localized: "Website")
    case .image: return String(localized: "Image")
    case .video: return String(localized: "Video")
    case .audio: return String(localized: "Audio")
    case .markdown, .text: return String(localized: "Document")
    case .pdf, .csv, .json: return format.isEmpty ? kind.rawValue.uppercased() : format.uppercased()
    case .zip: return String(localized: "Archive")
    case .file:
      switch format {
      case "doc", "docx", "pages", "odt", "rtf": return String(localized: "Document")
      case "xls", "xlsx", "numbers", "ods": return String(localized: "Spreadsheet")
      case "": return String(localized: "File")
      default: return format.uppercased()
      }
    }
  }

  var subtitle: String { subtitle(showsAddress: true) }

  /// "Slides · PPTX · 2.3 MB", "Website · lumina.okou.app". A page's address shows only when
  /// the title is not already that address; a page's "HTML" says nothing to a reader.
  func subtitle(showsAddress: Bool) -> String {
    var parts = [kindName]
    if kind == .html {
      if showsAddress, let host = address?.host { parts.append(host) }
    } else if !format.isEmpty, format.uppercased() != kindName {
      parts.append(format.uppercased())
    }
    if let size {
      parts.append(ByteCountFormatter.string(fromByteCount: Int64(size), countStyle: .file))
    }
    return parts.joined(separator: " · ")
  }

  private var address: URL? {
    switch source {
    case .hostedSite(let url), .publishedSite(let url), .published(let url): url
    case .reference, .file: nil
    }
  }
}
