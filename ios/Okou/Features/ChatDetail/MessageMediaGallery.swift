import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

private let minimumGalleryRatio: CGFloat = 9.0 / 20

private func galleryFrameRatio(_ ratio: CGFloat) -> CGFloat {
  min(8, max(minimumGalleryRatio, ratio))
}

extension MessageArtifactBody {
  struct MediaRow: Identifiable {
    let id: ChatArtifact.Source
    var items: [Media]
    var ratio: CGFloat?
  }

  /// Compare the whole range so a series of small differences cannot stretch a row.
  /// Unmeasured previews stay in order until their existing thumbnail read completes.
  static func mediaRows(_ items: [Media], ratios: [ChatArtifact.Source: CGFloat]) -> [MediaRow] {
    // Allow for rounding both aspect ratios at the inclusive 10% boundary.
    let maximumHeightRatio = 1.1 + 2 * CGFloat.ulpOfOne
    var rows: [MediaRow] = []
    var narrowest = CGFloat.infinity
    var widest: CGFloat = 0
    for item in items {
      let ratio = (item.ratio ?? ratios[item.id]).map(galleryFrameRatio)
      if let ratio {
        narrowest = min(narrowest, ratio)
        widest = max(widest, ratio)
      }
      if rows.isEmpty || widest > narrowest * maximumHeightRatio
        || (rows.last?.items.first?.ratio == nil) != (item.ratio == nil)
      {
        rows.append(MediaRow(id: item.id, items: [item], ratio: ratio))
        narrowest = ratio ?? .infinity
        widest = ratio ?? 0
      } else {
        let last = rows.count - 1
        rows[last].items.append(item)
        if widest > 0 { rows[last].ratio = widest }
      }
    }
    return rows
  }
}

/// Splitting inline rows must not change the set or order of full-screen images.
struct MessageMediaGallery: View {
  let items: [MessageArtifactBody.Media]
  let card: MessageArtifactCard
  let reads: MessageArtifactResources
  @State private var ratios: [ChatArtifact.Source: CGFloat] = [:]

  var body: some View {
    let images = items.map(\.resource).filter { $0.kind == .image }
    VStack(alignment: .leading, spacing: OkouSpace.md) {
      ForEach(MessageArtifactBody.mediaRows(items, ratios: ratios)) { row in
        GalleryRow(
          items: row.items, ratio: row.ratio, images: images, card: card, reads: reads,
          measured: record)
      }
    }
  }

  private func record(_ id: ChatArtifact.Source, _ size: CGSize) {
    guard ratios[id] == nil, size.width > 0, size.height > 0 else { return }
    ratios[id] = size.width / size.height
  }
}

private struct GalleryRow: View {
  let items: [MessageArtifactBody.Media]
  let ratio: CGFloat?
  let images: [ChatArtifact]
  let card: MessageArtifactCard
  let reads: MessageArtifactResources
  let measured: (ChatArtifact.Source, CGSize) -> Void
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var selection: ChatArtifact.Source?
  @State private var position: ChatArtifact.Source?
  @State private var phase = ScrollPhase.idle

  var body: some View {
    if let selected = items.first(where: { $0.id == selection }) ?? items.first {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        if card.loadsContent {
          let frame = reads.card(selected.resource, size: .frame(for: selected.ratio))
          GalleryPages(
            items: items, selected: selected, ratio: ratio, reads: reads, frame: frame,
            placeholder: items.count > 1
              ? reads.card(selected.resource, size: .galleryStrip) : frame,
            position: $position, phase: $phase
          ) { resolved, data in
            if resolved.kind == .image, images.count > 1 {
              card.viewer.open(resolved, images: images, group: .imageStack, thumbnail: data)
            } else {
              card.viewer.open(resolved, images: card.images, group: card.group, thumbnail: data)
            }
          }
          .onChange(of: position) { _, _ in
            if phase == .idle { selection = position }
          }
          .onChange(of: phase) { _, newPhase in
            if newPhase == .idle { selection = position }
          }
        } else {
          GalleryPicture(image: nil, resource: selected.resource, thumbnail: false, loading: true)
            .aspectRatio(ratio ?? 16.0 / 9, contentMode: .fit)
        }
        if items.count > 1 { strip(selected) }
      }
      .frame(
        maxWidth: (ratio ?? 1) < 1.01 ? 400 : (ratio ?? 1) < 2 ? 480 : .infinity,
        alignment: .leading)
    }
  }

  private func strip(_ selected: MessageArtifactBody.Media) -> some View {
    ScrollViewReader { proxy in
      ScrollView(.horizontal) {
        LazyHStack(spacing: OkouSpace.sm) {
          ForEach(items) { item in
            let current = item.id == selected.id
            Button {
              withAnimation(reduceMotion ? nil : OkouMotion.transition) { position = item.id }
            } label: {
              Group {
                if card.loadsContent {
                  GalleryThumbnail(
                    item: item, reads: reads, thumbnail: true,
                    measured: item.ratio == nil ? measured : nil)
                } else {
                  GalleryPicture(
                    image: nil, resource: item.resource, thumbnail: true, loading: true)
                }
              }
              .padding(OkouSpace.xs)
              .overlay {
                if current {
                  RoundedRectangle(cornerRadius: OkouRadius.small + OkouSpace.xs)
                    .strokeBorder(OkouColor.link, lineWidth: 2)
                }
              }
            }
            .buttonStyle(.plain)
            .accessibilityLabel(item.title)
            .accessibilityAddTraits(current ? .isSelected : [])
            .id(item.id)
          }
        }
      }
      .scrollIndicators(.hidden)
      .onChange(of: selected.id) { _, id in
        withAnimation(reduceMotion ? nil : OkouMotion.transition) { proxy.scrollTo(id) }
      }
    }
  }
}

extension MessageArtifactBody.Media {
  fileprivate var title: String {
    let trimmed = label.trimmingCharacters(in: .whitespacesAndNewlines)
    if trimmed.isEmpty || trimmed == "\u{fffc}" || URL(string: trimmed)?.scheme != nil {
      return resource.filename
    }
    return trimmed
  }
}

/// Keep a single full-size reader. Native paging handles drag cancellation, edge bounce
/// and vertical scroll arbitration. Other pages only observe the strip's existing reads.
private struct GalleryPages: View {
  let items: [MessageArtifactBody.Media]
  let selected: MessageArtifactBody.Media
  let reads: MessageArtifactResources
  let rowRatio: CGFloat?
  let frame: MessageArtifactCardRead
  @Binding var position: ChatArtifact.Source?
  @Binding var phase: ScrollPhase
  @State private var displayedRatio: CGFloat?
  let open: (ChatArtifact, Data?) -> Void
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @LoadableValue private var value: Loadable<MessageArtifactStore.Card>
  @LoadableValue private var placeholder: Loadable<MessageArtifactStore.Card>

  init(
    items: [MessageArtifactBody.Media], selected: MessageArtifactBody.Media, ratio: CGFloat?,
    reads: MessageArtifactResources, frame: MessageArtifactCardRead,
    placeholder: MessageArtifactCardRead, position: Binding<ChatArtifact.Source?>,
    phase: Binding<ScrollPhase>, open: @escaping (ChatArtifact, Data?) -> Void
  ) {
    self.items = items
    self.selected = selected
    rowRatio = ratio
    self.reads = reads
    self.frame = frame
    _position = position
    _phase = phase
    self.open = open
    _value = LoadableValue(task: frame.value)
    _placeholder = LoadableValue(task: placeholder.value)
  }

  var body: some View {
    let data =
      value.data?.thumbnail ?? (value.state == .loading ? placeholder.data?.thumbnail : nil)
    let image = data.flatMap(UIImage.init(data:))
    let standalone = items.count == 1 ? image?.size : nil
    let ratio = galleryFrameRatio(
      rowRatio ?? standalone.map { $0.width / max(1, $0.height) } ?? 16.0 / 9)
    Color.clear.aspectRatio(displayedRatio ?? ratio, contentMode: .fit)
      .overlay {
        if items.count == 1 {
          page(image, data: data)
        } else {
          ScrollView(.horizontal) {
            LazyHStack(spacing: 0) {
              ForEach(items) { item in
                Group {
                  if item.id == selected.id {
                    page(image, data: data)
                  } else {
                    GalleryThumbnail(item: item, reads: reads, thumbnail: false)
                  }
                }
                .containerRelativeFrame(.horizontal)
                .accessibilityHidden(item.id != selected.id)
              }
            }
            .scrollTargetLayout()
          }
          .scrollIndicators(.hidden)
          .scrollTargetBehavior(.viewAligned(limitBehavior: .alwaysByOne))
          .scrollPosition(id: $position, anchor: .center)
          .onScrollPhaseChange { _, newPhase in scrollingChanged(to: newPhase) }
        }
      }
      .onChange(of: ratio, initial: true) { _, next in
        resize(to: next)
      }
  }

  // Only the first measurement changes the frame. Paging leaves it untouched.
  private func resize(to ratio: CGFloat) {
    guard displayedRatio != nil else {
      displayedRatio = ratio
      return
    }
    guard ratio != displayedRatio else { return }
    withAnimation(reduceMotion ? nil : OkouMotion.transition) { displayedRatio = ratio }
  }

  private func scrollingChanged(to nextPhase: ScrollPhase) {
    phase = nextPhase
  }

  private func page(_ image: UIImage?, data: Data?) -> some View {
    let activate = { open(value.data?.artifact ?? selected.resource, data) }
    return GalleryPicture(
      image: image, resource: selected.resource, thumbnail: false, loading: value.state == .loading
    )
    .onTapGesture(perform: activate)
    .accessibilityRepresentation {
      Button("Preview \(selected.title)", action: activate)
        .accessibilityIdentifier("generated-result-card")
    }
    .contextMenu {
      if value.error != nil { Button("Retry preview") { reads.retry(frame) } }
    }
  }
}

private struct GalleryThumbnail: View {
  let item: MessageArtifactBody.Media
  let thumbnail: Bool
  @LoadableValue private var value: Loadable<MessageArtifactStore.Card>

  let measured: ((ChatArtifact.Source, CGSize) -> Void)?

  init(
    item: MessageArtifactBody.Media, reads: MessageArtifactResources, thumbnail: Bool,
    measured: ((ChatArtifact.Source, CGSize) -> Void)? = nil
  ) {
    self.measured = measured
    self.item = item
    self.thumbnail = thumbnail
    _value = LoadableValue(task: reads.card(item.resource, size: .galleryStrip).value)
  }

  var body: some View {
    let image = value.data?.thumbnail.flatMap(UIImage.init(data:))
    GalleryPicture(
      image: image, resource: item.resource, thumbnail: thumbnail, loading: value.state == .loading
    )
    .onChange(of: image?.size, initial: true) { _, size in
      if let size { measured?(item.id, size) }
    }
  }
}

private struct GalleryPicture: View {
  let image: UIImage?
  let resource: ChatArtifact
  let thumbnail: Bool
  let loading: Bool

  var body: some View {
    let crop =
      thumbnail || (image.map { $0.size.width < $0.size.height * minimumGalleryRatio } ?? false)
    let alignment: Alignment = image != nil && resource.kind == .image ? .leading : .center
    let outline = RoundedRectangle(cornerRadius: thumbnail ? OkouRadius.small : OkouRadius.chat)
    Group {
      if thumbnail {
        OkouColor.stateHover.frame(width: OkouControl.largeHeight, height: OkouControl.largeHeight)
      } else {
        if image == nil { OkouColor.stateHover } else { Color.clear }
      }
    }
    .overlay(alignment: crop ? .top : alignment) {
      if let image {
        Image(uiImage: image).resizable().aspectRatio(contentMode: crop ? .fill : .fit)
          .clipShape(outline)
      } else if loading {
        OkouPictureLoading(icon: resource.symbol)
      } else {
        OkouIcon(resource.symbol, size: OkouIconSize.large)
          .foregroundStyle(OkouColor.mutedForeground)
          .frame(maxWidth: .infinity, maxHeight: .infinity)
      }
    }
    .clipShape(outline)
    .overlay {
      if thumbnail { outline.strokeBorder(OkouColor.border, lineWidth: OkouSpace.hairline) }
    }
    .overlay {
      if resource.kind == .video, image != nil {
        OkouIcon("circle-play", size: thumbnail ? OkouIconSize.large : OkouIconSize.mediaOverlay)
          .foregroundStyle(OkouMediaColor.foreground)
          .background(OkouMediaColor.scrim.opacity(0.55), in: Circle())
      }
    }
    .contentShape(outline)
  }
}
