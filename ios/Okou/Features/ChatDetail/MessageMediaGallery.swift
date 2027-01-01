import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI
import Textual

private let minimumGalleryRatio: CGFloat = 9.0 / 20

extension EnvironmentValues {
  @Entry fileprivate var mixedGalleryPage = false
}

extension MessageArtifactBody {
  struct MediaRow: Identifiable {
    let id: ChatArtifact.Source
    var items: [Media]
    var ratio: CGFloat
  }

  /// Compare the whole range so a series of small differences cannot stretch a row.
  /// Only the message supplies dimensions. Adjacent unsized items share a fixed frame.
  static func mediaRows(_ items: [Media]) -> [MediaRow] {
    // Allow for rounding both aspect ratios at the inclusive 10% boundary.
    let maximumHeightRatio = 1.1 + 2 * CGFloat.ulpOfOne
    var rows: [MediaRow] = []
    var narrowest = CGFloat.infinity
    var widest: CGFloat = 0
    for item in items {
      let ratio = item.ratio.map { min(8, max(minimumGalleryRatio, $0)) } ?? OkouControl.coverAspect
      narrowest = min(narrowest, ratio)
      widest = max(widest, ratio)
      if rows.isEmpty || widest > narrowest * maximumHeightRatio
        || (rows.last?.items.first?.ratio == nil) != (item.ratio == nil)
      {
        rows.append(MediaRow(id: item.id, items: [item], ratio: ratio))
        narrowest = ratio
        widest = ratio
      } else {
        let last = rows.count - 1
        rows[last].items.append(item)
        rows[last].ratio = widest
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
  @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
  @Environment(\.locale) private var locale
  @Environment(\.timeZone) private var timeZone

  var body: some View {
    let images = items.map(\.resource).filter { $0.kind == .image }
    if items.first?.grid == true {
      let ratio = items.first?.ratio ?? 1
      let aspect = items.allSatisfy { $0.ratio == ratio } ? min(2, max(0.5, ratio)) : 1
      let columns = Array(
        repeating: GridItem(.flexible(), spacing: OkouSpace.sm), count: min(3, items.count))
      LazyVGrid(columns: columns, spacing: OkouSpace.sm) {
        ForEach(items) { item in tile(item, images: images, aspect: aspect) }
      }
    } else if items.first?.caption != nil {
      VStack(alignment: .leading, spacing: OkouSpace.lg) {
        ForEach(Array(items.enumerated()), id: \.offset) { index, item in
          if index > 0 { Divider() }
          HStack(alignment: .top, spacing: OkouSpace.md) {
            tile(item, images: images).frame(width: 108)
            VStack(alignment: .leading, spacing: OkouSpace.xs) {
              Text(verbatim: item.title).font(.okou(.body).weight(.semibold))
              if let caption = item.caption {
                let timeFormat = MessageTime.format(locale: locale, timeZone: timeZone)
                StructuredText(
                  String(caption.characters),
                  parser: PreparedMessageParser(
                    content: caption, drawsInlineCode: !voiceOver, timeFormat: timeFormat)
                )
                .id(caption)
                .id(voiceOver)
                .id(timeFormat)
              }
            }
            .fixedSize(horizontal: false, vertical: true)
          }
        }
      }
    } else {
      VStack(alignment: .leading, spacing: OkouSpace.md) {
        ForEach(MessageArtifactBody.mediaRows(items)) { row in
          GalleryRow(items: row.items, ratio: row.ratio, images: images, card: card, reads: reads)
        }
      }
    }
  }

  private func tile(_ item: MessageArtifactBody.Media, images: [ChatArtifact], aspect: CGFloat = 1)
    -> some View
  {
    Color.clear.aspectRatio(aspect, contentMode: .fit)
      .overlay {
        if card.loadsContent {
          let frame = reads.card(item.resource, size: .frame(for: nil))
          let open = { (resolved: ChatArtifact, data: Data?) in
            card.openGalleryItem(resolved, images: images, data: data)
          }
          GalleryPage(item: item, reads: reads, frame: frame, placeholder: frame, open: open)
        } else {
          GalleryPicture(image: nil, item: item, thumbnail: false, loading: true)
        }
      }
  }
}

extension MessageArtifactCard {
  fileprivate func openGalleryItem(_ resolved: ChatArtifact, images: [ChatArtifact], data: Data?) {
    if resolved.kind == .image, images.count > 1 {
      viewer.open(resolved, images: images, group: .imageStack, thumbnail: data)
    } else {
      viewer.open(resolved, images: self.images, group: group, thumbnail: data)
    }
  }
}

private struct GalleryRow: View {
  let items: [MessageArtifactBody.Media]
  let ratio: CGFloat
  let images: [ChatArtifact]
  let card: MessageArtifactCard
  let reads: MessageArtifactResources
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var selection: ChatArtifact.Source?
  @State private var position: ChatArtifact.Source?
  @State private var phase = ScrollPhase.idle

  var body: some View {
    if let selected = items.first(where: { $0.id == selection }) ?? items.first {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        Color.clear.aspectRatio(ratio, contentMode: .fit)
          .overlay {
            if card.loadsContent {
              pages(selected)
                .onChange(of: position) { _, _ in
                  if phase == .idle { selection = position }
                }
            } else {
              GalleryPicture(image: nil, item: selected, thumbnail: false, loading: true)
            }
          }
        if items.count > 1 { strip(selected) }
      }
      .frame(
        maxWidth: ratio < 1.01 ? 400 : ratio < 2 ? 480 : .infinity,
        alignment: .leading)
    }
  }

  @ViewBuilder
  private func pages(_ selected: MessageArtifactBody.Media) -> some View {
    if items.count == 1 {
      let frame = reads.card(selected.resource, size: .frame(for: selected.ratio))
      GalleryPage(item: selected, reads: reads, frame: frame, placeholder: frame, open: open)
    } else {
      let frames = reads.galleryFrames(in: items, selected: selected, target: position)
      let mixed = items.contains { $0.resource.kind != selected.resource.kind }
      ScrollView(.horizontal) {
        LazyHStack(spacing: 0) {
          ForEach(items) { item in
            Group {
              if let frame = frames[item.id] {
                GalleryPage(
                  item: item, reads: reads, frame: frame,
                  placeholder: reads.card(item.resource, size: .galleryStrip), open: open)
              } else {
                GalleryThumbnail(item: item, reads: reads, thumbnail: false)
              }
            }
            .containerRelativeFrame(.horizontal)
            .allowsHitTesting(item.id == selected.id)
            .accessibilityHidden(item.id != selected.id)
          }
        }
        .scrollTargetLayout()
      }
      .environment(\.mixedGalleryPage, mixed)
      .scrollIndicators(.hidden)
      .scrollTargetBehavior(.viewAligned(limitBehavior: .alwaysByOne))
      .scrollPosition(id: $position, anchor: .center)
      .onScrollPhaseChange { _, newPhase in scrollingChanged(to: newPhase) }
      .onChange(of: frames.mapValues(ObjectIdentifier.init), initial: true) { _, _ in
        reads.prefetch(frames.values)
      }
    }
  }

  private func scrollingChanged(to nextPhase: ScrollPhase) {
    phase = nextPhase
    if nextPhase == .idle { selection = position }
  }

  private func open(_ resolved: ChatArtifact, _ data: Data?) {
    card.openGalleryItem(resolved, images: images, data: data)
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
                  GalleryThumbnail(item: item, reads: reads, thumbnail: true)
                } else {
                  GalleryPicture(image: nil, item: item, thumbnail: true, loading: true)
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
            .okouPlainButtonStyle()
            .accessibilityLabel(item.title)
            .accessibilityAddTraits(current ? .isSelected : [])
            .id(item.id)
          }
        }
      }
      .scrollIndicators(.hidden)
      .frame(height: OkouControl.largeHeight + 2 * OkouSpace.xs)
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

extension MessageArtifactResources {
  // Keep one reader per picture through the swipe. A distant tap can also
  // start its destination immediately without fetching the intervening pages.
  func galleryFrames(
    in items: [MessageArtifactBody.Media], selected: MessageArtifactBody.Media,
    target: ChatArtifact.Source?
  ) -> [ChatArtifact.Source: MessageArtifactCardRead] {
    var frames = [selected.id: card(selected.resource, size: .frame(for: selected.ratio))]
    guard let index = items.firstIndex(where: { $0.id == selected.id }) else { return frames }
    for (offset, item) in items.enumerated()
    where (abs(offset - index) == 1 || (item.id == target && item.id != selected.id))
      && item.resource.kind == .image
    {
      frames[item.id] = card(item.resource, size: .frame(for: item.ratio))
    }
    return frames
  }
}

private struct GalleryPage: View {
  let item: MessageArtifactBody.Media
  let reads: MessageArtifactResources
  let frame: MessageArtifactCardRead
  let open: (ChatArtifact, Data?) -> Void
  @LoadableValue private var value: Loadable<MessageArtifactStore.Card>
  @LoadableValue private var placeholder: Loadable<MessageArtifactStore.Card>

  init(
    item: MessageArtifactBody.Media, reads: MessageArtifactResources,
    frame: MessageArtifactCardRead, placeholder: MessageArtifactCardRead,
    open: @escaping (ChatArtifact, Data?) -> Void
  ) {
    self.item = item
    self.reads = reads
    self.frame = frame
    self.open = open
    _value = LoadableValue(task: frame.value)
    _placeholder = LoadableValue(task: placeholder.value)
  }

  var body: some View {
    let data =
      value.data?.thumbnail ?? (value.state == .loading ? placeholder.data?.thumbnail : nil)
    let image = data.flatMap(UIImage.init(data:))
    let activate = { open(value.data?.artifact ?? item.resource, data) }
    GalleryPicture(
      image: image, item: item, thumbnail: false, loading: value.state == .loading
    )
    .onTapGesture(perform: activate)
    .okouHoverEffect(.rect(cornerRadius: OkouRadius.chat))
    .accessibilityRepresentation {
      Button("Preview \(item.title)", action: activate)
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

  init(item: MessageArtifactBody.Media, reads: MessageArtifactResources, thumbnail: Bool) {
    self.item = item
    self.thumbnail = thumbnail
    _value = LoadableValue(task: reads.card(item.resource, size: .galleryStrip).value)
  }

  var body: some View {
    let image = value.data?.thumbnail.flatMap(UIImage.init(data:))
    GalleryPicture(image: image, item: item, thumbnail: thumbnail, loading: value.state == .loading)
  }
}

private struct GalleryPicture: View {
  let image: UIImage?
  let item: MessageArtifactBody.Media
  let thumbnail: Bool
  let loading: Bool
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @Environment(\.mixedGalleryPage) private var mixed

  var body: some View {
    let tall = image.map { $0.size.width < $0.size.height * minimumGalleryRatio } ?? false
    let crop =
      thumbnail || item.caption != nil || (!mixed && !item.grid && item.ratio != nil && tall)
    let side = thumbnail ? OkouControl.largeHeight : nil
    let alignment: Alignment =
      mixed || item.grid || item.caption != nil
      ? .center : crop ? .top : image != nil && item.resource.kind == .image ? .leading : .center
    let isVideo = item.resource.kind == .video
    let unsizedVideo = item.ratio == nil && isVideo
    let background =
      mixed || thumbnail || image == nil || unsizedVideo ? OkouColor.stateHover : Color.clear
    let outline = RoundedRectangle(cornerRadius: thumbnail ? OkouRadius.small : OkouRadius.chat)
    background.frame(width: side, height: side)
      .overlay(alignment: alignment) {
        if let image {
          Image(uiImage: image).resizable().aspectRatio(contentMode: crop ? .fill : .fit)
            .clipShape(outline)
            .transition(.opacity)
        } else if loading {
          OkouPictureLoading(icon: isVideo ? nil : item.resource.symbol)
        } else if !isVideo {
          OkouIcon(item.resource.symbol, size: OkouIconSize.large)
            .foregroundStyle(OkouColor.mutedForeground)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
      }
      // Animate the first picture only. A cached first render or a sharper replacement stays put.
      .animation(reduceMotion || image == nil ? nil : .easeOut(duration: 0.12), value: image != nil)
      .clipShape(outline)
      .overlay {
        if thumbnail { outline.strokeBorder(OkouColor.border, lineWidth: OkouSpace.hairline) }
      }
      .overlay {
        if isVideo {
          OkouVideoPlayMark(size: thumbnail ? OkouIconSize.large : OkouIconSize.mediaOverlay)
        }
      }
      .contentShape(outline)
  }
}
