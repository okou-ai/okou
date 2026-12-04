import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

extension View {
  /// Presents the viewer's open attachment preview, kept in the workspace session's Store.
  func messageAttachmentPreview(viewer: MessageAttachmentStore) -> some View {
    modifier(MessageAttachmentPreviewPresentation(viewer: viewer))
  }
}

private struct MessageAttachmentPreviewPresentation: ViewModifier {
  let viewer: MessageAttachmentStore
  @ResolvedValue private var presentation: MessageAttachmentStore.Presentation?

  init(viewer: MessageAttachmentStore) {
    self.viewer = viewer
    _presentation = ResolvedValue(viewer.presentationValue)
  }

  func body(content: Content) -> some View {
    let isPresented = (presentation ?? viewer.presentation).preview != nil
    content.sheet(
      isPresented: Binding(get: { isPresented }, set: { if !$0 { viewer.dismiss() } })
    ) {
      MessageAttachmentPreview(viewer: viewer)
    }
  }
}

struct MessageAttachmentPreview: View {
  let viewer: MessageAttachmentStore

  var body: some View {
    StoreProvider(viewer.graph) { MessageAttachmentPreviewSheet(viewer: viewer) }
  }
}

private struct MessageAttachmentPreviewSheet: View {
  let viewer: MessageAttachmentStore
  @ResolvedValue private var presentation: MessageAttachmentStore.Presentation?

  init(viewer: MessageAttachmentStore) {
    self.viewer = viewer
    _presentation = ResolvedValue(viewer.presentationValue)
  }

  var body: some View {
    if let preview = (presentation ?? viewer.presentation).preview {
      StoreProvider(preview.store) {
        MessageAttachmentPreviewValue(preview: preview, viewer: viewer)
      }
      .id(preview.galleryID)
    }
  }
}

private struct MessageAttachmentPreviewValue: View {
  let preview: MessageAttachmentPreviewResource
  let viewer: MessageAttachmentStore
  @State private var covers: [String: UIImage] = [:]
  @LoadableValue private var download: Loadable<ChatAttachmentFile?>

  init(preview: MessageAttachmentPreviewResource, viewer: MessageAttachmentStore) {
    self.preview = preview
    self.viewer = viewer
    _download = LoadableValue(task: preview.file)
  }

  var body: some View {
    let artifact = ChatArtifact(
      source: .file(preview.attachment.downloadID), filename: preview.attachment.filename,
      contentType: preview.attachment.contentType, size: preview.attachment.size)
    let file = download.data ?? nil
    let failure = download.error
    let navigation = imageNavigation
    MessagePreviewSheet(
      title: artifact.filename, dismiss: viewer.dismiss, isImage: artifact.kind == .image,
      imageNavigation: navigation, showsImageCount: true
    ) {
      MessageFilePreview(
        kind: artifact.kind, symbol: artifact.symbol, file: file,
        thumbnail: preview.thumbnail, error: failure.map(MessageAttachmentStore.message(for:)),
        canRetry: failure.map(ChatRequestFailure.canRetry) ?? true,
        retry: preview.retry
      )
    } actions: {
      if let file {
        ShareLink(item: file.url) { OkouToolbarIcon("share") }
          .accessibilityLabel("Share or save to Files")
      } else if navigation != nil {
        Button {
        } label: {
          OkouToolbarIcon("share")
        }
        .accessibilityLabel("Share or save to Files")
        .disabled(true)
      }
    }
    .task(id: preview.id) {
      guard navigation != nil else { return }
      let keys = [preview.index - 1, preview.index, preview.index + 1]
        .filter(preview.attachments.indices.contains).map { preview.attachments[$0].downloadID }
      covers = covers.filter { keys.contains($0.key) }
      async let previous: Void = loadCover(-1)
      async let next: Void = loadCover(1)
      _ = await (previous, next)
    }
  }

  private var imageNavigation: MessageImageNavigation? {
    let files = preview.attachments
    guard files.count > 1 else { return nil }
    func cover(at index: Int) -> UIImage? {
      let attachment = files[index]
      return covers[attachment.downloadID] ?? viewer.cachedThumbnail(attachment)
    }
    return MessageImageNavigation(
      index: preview.index, count: files.count, cover: cover,
      select: { index in
        viewer.selectImage(at: index, previewID: preview.id, thumbnail: cover(at: index))
      })
  }

  private func loadCover(_ direction: Int) async {
    let index = preview.index + direction
    guard preview.attachments.indices.contains(index) else { return }
    let read = viewer.reads.thumbnail(preview.attachments[index])
    // A missing cover never prevents paging to the original file or its retry screen.
    if let image = try? await viewer.graph.get(read.value).value.image,
      !Task.isCancelled, viewer.preview?.id == preview.id
    {
      covers[preview.attachments[index].downloadID] = image
    }
  }
}
