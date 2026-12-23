import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// The selection belongs to this occurrence of the gallery. The authenticated
/// thumbnail reads and full-screen viewer remain owned by the conversation.
struct MessageMediaGallery: View {
  let items: [MessageArtifactBody.Media]
  let card: MessageArtifactCard
  let reads: MessageArtifactResources
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @State private var selection: ChatArtifact.Source?
  @State private var position: ChatArtifact.Source?
  @State private var phase = ScrollPhase.idle

  var body: some View {
    if let selected = items.first(where: { $0.id == selection }) ?? items.first {
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        if card.loadsContent {
          let frame = reads.card(selected.resource, size: .galleryFrame)
          GalleryPages(
            items: items, selected: selected, reads: reads, frame: frame,
            placeholder: items.count > 1
              ? reads.card(selected.resource, size: .galleryStrip) : frame,
            position: $position, phase: $phase
          ) { resolved, data in
            let images = items.map(\.resource).filter { $0.kind == .image }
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
            .aspectRatio(16.0 / 9, contentMode: .fit)
        }
        if items.count > 1 { strip(selected) }
      }
      .frame(maxWidth: OkouControl.readableWidth, alignment: .leading)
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
                  GalleryThumbnail(item: item, reads: reads, thumbnail: true)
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
  let frame: MessageArtifactCardRead
  @Binding var position: ChatArtifact.Source?
  @Binding var phase: ScrollPhase
  @State private var displayedRatio: CGFloat?
  let open: (ChatArtifact, Data?) -> Void
  @Environment(\.accessibilityReduceMotion) private var reduceMotion
  @LoadableValue private var value: Loadable<MessageArtifactStore.Card>
  @LoadableValue private var placeholder: Loadable<MessageArtifactStore.Card>

  init(
    items: [MessageArtifactBody.Media], selected: MessageArtifactBody.Media,
    reads: MessageArtifactResources, frame: MessageArtifactCardRead,
    placeholder: MessageArtifactCardRead, position: Binding<ChatArtifact.Source?>,
    phase: Binding<ScrollPhase>, open: @escaping (ChatArtifact, Data?) -> Void
  ) {
    self.items = items
    self.selected = selected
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
    let ratio: CGFloat? =
      image.map { max(9.0 / 16, $0.size.width / max(1, $0.size.height)) }
      ?? (value.state == .loading ? nil : 16.0 / 9)
    Color.clear.aspectRatio(displayedRatio ?? ratio ?? 16.0 / 9, contentMode: .fit)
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

  // Animate the layout transaction so the strip and following message move
  // together with the image. Keep the previous size until a preview arrives.
  private func resize(to ratio: CGFloat?) {
    guard displayedRatio != nil else {
      displayedRatio = ratio ?? 16.0 / 9
      return
    }
    guard let ratio, ratio != displayedRatio else { return }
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

  init(item: MessageArtifactBody.Media, reads: MessageArtifactResources, thumbnail: Bool) {
    self.item = item
    self.thumbnail = thumbnail
    _value = LoadableValue(task: reads.card(item.resource, size: .galleryStrip).value)
  }

  var body: some View {
    GalleryPicture(
      image: value.data?.thumbnail.flatMap(UIImage.init(data:)), resource: item.resource,
      thumbnail: thumbnail, loading: value.state == .loading)
  }
}

private struct GalleryPicture: View {
  let image: UIImage?
  let resource: ChatArtifact
  let thumbnail: Bool
  let loading: Bool

  var body: some View {
    let outline = RoundedRectangle(cornerRadius: thumbnail ? OkouRadius.small : OkouRadius.chat)
    Group {
      if thumbnail {
        OkouColor.stateHover.frame(width: OkouControl.largeHeight, height: OkouControl.largeHeight)
      } else {
        OkouColor.stateHover
      }
    }
    .overlay(alignment: .top) {
      if let image {
        Image(uiImage: image).resizable().scaledToFill()
      } else if loading {
        OkouPictureLoading(icon: resource.symbol)
      } else {
        OkouIcon(resource.symbol, size: OkouIconSize.large)
          .foregroundStyle(OkouColor.mutedForeground)
          .frame(maxWidth: .infinity, maxHeight: .infinity)
      }
    }
    .clipShape(outline)
    .overlay { outline.strokeBorder(OkouColor.border, lineWidth: OkouSpace.hairline) }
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
