import CCStateSwiftUI
import ChatDomain
import SwiftUI

/// The selection belongs to this occurrence of the gallery. The authenticated
/// thumbnail reads and full-screen viewer remain owned by the conversation.
struct MessageMediaGallery: View {
  let items: [MessageArtifactBody.Media]
  let card: MessageArtifactCard
  let reads: MessageArtifactResources
  @State private var selection: ChatArtifact.Source?

  var body: some View {
    let index = items.firstIndex { $0.id == selection } ?? 0
    if items.indices.contains(index) {
      let selected = items[index]
      VStack(alignment: .leading, spacing: OkouSpace.sm) {
        preview(selected, thumbnail: false)
          .id(selected.id)
          .simultaneousGesture(
            DragGesture(minimumDistance: OkouSpace.xxl).onEnded { gesture in
              finishSwipe(gesture.translation, from: index)
            })
        if items.count > 1 {
          strip(selected)
        }
      }
      .frame(maxWidth: OkouControl.readableWidth, alignment: .leading)
    }
  }

  private func finishSwipe(_ delta: CGSize, from index: Int) {
    guard abs(delta.width) > max(40, abs(delta.height) * 1.5) else { return }
    let next = index + (delta.width < 0 ? 1 : -1)
    if items.indices.contains(next) { selection = items[next].id }
  }

  private func strip(_ selected: MessageArtifactBody.Media) -> some View {
    ScrollViewReader { proxy in
      ScrollView(.horizontal) {
        LazyHStack(spacing: OkouSpace.sm) {
          ForEach(items) { item in
            let current = item.id == selected.id
            Button {
              selection = item.id
            } label: {
              preview(item, thumbnail: true)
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
      .onChange(of: selected.id) { _, id in proxy.scrollTo(id) }
    }
  }

  @ViewBuilder
  private func preview(_ item: MessageArtifactBody.Media, thumbnail: Bool) -> some View {
    if card.loadsContent {
      GalleryPreview(
        item: item, thumbnail: thumbnail, read: reads.card(item.resource, thumbnail: true),
        reads: reads
      ) { resolved, data in
        let images = items.map(\.resource).filter { $0.kind == .image }
        if resolved.kind == .image, images.count > 1 {
          card.viewer.open(resolved, images: images, group: .imageStack, thumbnail: data)
        } else {
          card.viewer.open(resolved, images: card.images, group: card.group, thumbnail: data)
        }
      }
    } else {
      GalleryPicture(image: nil, resource: item.resource, thumbnail: thumbnail, loading: true)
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

private struct GalleryPreview: View {
  let item: MessageArtifactBody.Media
  let thumbnail: Bool
  let read: MessageArtifactCardRead
  let reads: MessageArtifactResources
  let open: (ChatArtifact, Data?) -> Void
  @LoadableValue private var value: Loadable<MessageArtifactStore.Card>

  init(
    item: MessageArtifactBody.Media, thumbnail: Bool, read: MessageArtifactCardRead,
    reads: MessageArtifactResources, open: @escaping (ChatArtifact, Data?) -> Void
  ) {
    self.item = item
    self.thumbnail = thumbnail
    self.read = read
    self.reads = reads
    self.open = open
    _value = LoadableValue(task: read.value)
  }

  var body: some View {
    let image = value.data?.thumbnail.flatMap(UIImage.init(data:))
    let picture = GalleryPicture(
      image: image, resource: item.resource, thumbnail: thumbnail, loading: value.state == .loading)
    if thumbnail {
      picture
    } else {
      // A plain Button can activate on finger-up inside its bounds even after
      // a horizontal drag. A tap recognizer cancels once the finger moves.
      picture
        .onTapGesture(perform: openSelected)
        .accessibilityRepresentation {
          Button("Preview \(item.title)", action: openSelected)
            .accessibilityIdentifier("generated-result-card")
        }
        .contextMenu {
          if value.error != nil { Button("Retry preview") { reads.retry(read) } }
        }
    }
  }

  private func openSelected() {
    open(value.data?.artifact ?? item.resource, value.data?.thumbnail)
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
      } else if let image {
        // Extremely tall pages start at the top. The viewer retains the entire original.
        let ratio = max(9.0 / 16, image.size.width / max(1, image.size.height))
        Color.clear.aspectRatio(ratio, contentMode: .fit)
      } else {
        OkouColor.stateHover.aspectRatio(16.0 / 9, contentMode: .fit)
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
