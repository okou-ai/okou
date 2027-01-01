import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

extension View {
  /// Presents the viewer's open result preview, kept in the workspace session's Store.
  func messageArtifactPreview(
    viewer: MessageArtifactStore, markdown: MessageMarkdownCache
  ) -> some View {
    modifier(MessageArtifactPreviewPresentation(viewer: viewer, markdown: markdown))
  }
}

private struct MessageArtifactPreviewPresentation: ViewModifier {
  let viewer: MessageArtifactStore
  let markdown: MessageMarkdownCache
  @ResolvedValue private var presentation: MessageArtifactStore.Presentation?

  init(viewer: MessageArtifactStore, markdown: MessageMarkdownCache) {
    self.viewer = viewer
    self.markdown = markdown
    _presentation = ResolvedValue(viewer.presentationValue)
  }

  func body(content: Content) -> some View {
    let isPresented = (presentation ?? viewer.presentation).preview != nil
    content.sheet(
      isPresented: Binding(get: { isPresented }, set: { if !$0 { viewer.dismiss() } })
    ) {
      MessageArtifactPreview(viewer: viewer, markdown: markdown)
    }
  }
}

struct MessageArtifactPreview: View {
  let viewer: MessageArtifactStore
  let markdown: MessageMarkdownCache

  var body: some View {
    StoreProvider(viewer.graph) { MessageArtifactPreviewSheet(viewer: viewer, markdown: markdown) }
  }
}

private struct MessageArtifactPreviewSheet: View {
  let viewer: MessageArtifactStore
  let markdown: MessageMarkdownCache
  @ResolvedValue private var resolvedPresentation: MessageArtifactStore.Presentation?

  init(viewer: MessageArtifactStore, markdown: MessageMarkdownCache) {
    self.viewer = viewer
    self.markdown = markdown
    _resolvedPresentation = ResolvedValue(viewer.presentationValue)
  }

  var body: some View {
    let presentation = resolvedPresentation ?? viewer.presentation
    Group {
      if let preview = presentation.preview {
        StoreProvider(preview.store) {
          if preview.loadsMetadata {
            ArtifactMetadataPreview(viewer: viewer, preview: preview, markdown: markdown)
          } else {
            ArtifactPreviewContent(viewer: viewer, preview: preview, markdown: markdown)
          }
        }
        .id(preview.galleryID)
      }
    }
    .sheet(
      item: Binding(
        get: { presentation.sharing }, set: { if $0 == nil { viewer.dismissSharing() } })
    ) { share in
      ArtifactShareSheet(file: share.file) { viewer.dismissSharing() }
    }
  }
}

private struct ArtifactMetadataPreview: View {
  let viewer: MessageArtifactStore
  let preview: MessageArtifactPreviewRead
  let markdown: MessageMarkdownCache
  @LoadableValue private var detail: Loadable<ChatArtifact>

  init(
    viewer: MessageArtifactStore, preview: MessageArtifactPreviewRead,
    markdown: MessageMarkdownCache
  ) {
    self.viewer = viewer
    self.preview = preview
    self.markdown = markdown
    // Paging keeps this view alive. A pending file must not inherit the previous file’s warning.
    _detail = LoadableValue(task: preview.detail.value)
  }

  var body: some View {
    ArtifactPreviewContent(viewer: viewer, preview: preview, markdown: markdown, detail: detail)
  }
}

private struct ArtifactPreviewContent: View {
  let viewer: MessageArtifactStore
  let preview: MessageArtifactPreviewRead
  let markdown: MessageMarkdownCache
  let detail: Loadable<ChatArtifact>?
  @LoadableValue private var value: Loadable<MessageArtifactPreviewRead.Content>
  @LoadableValue private var download: Loadable<ChatAttachmentFile?>
  @State private var webError: String?
  @State private var webLoading = true
  @State private var imageCovers: [ChatArtifact.Source: Data] = [:]

  init(
    viewer: MessageArtifactStore, preview: MessageArtifactPreviewRead,
    markdown: MessageMarkdownCache,
    detail: Loadable<ChatArtifact>? = nil
  ) {
    self.viewer = viewer
    self.preview = preview
    self.markdown = markdown
    self.detail = detail
    _value = LoadableValue(task: preview.value)
    _download = LoadableValue(task: preview.download)
  }

  private var artifact: ChatArtifact {
    preview.reads.metadata(value.data?.artifact ?? preview.artifact)
  }

  var body: some View {
    MessagePreviewSheet(
      title: artifact.filename, dismiss: viewer.dismiss, imageNavigation: imageNavigation
    ) {
      VStack(spacing: 0) {
        content.frame(maxWidth: .infinity, maxHeight: .infinity)
        if let error = download.error {
          Text(MessageArtifactStore.message(for: error))
            .font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground).padding(OkouSpace.md)
        }
        if let detail {
          ArtifactDetailWarning(detail: detail, retry: viewer.refreshDetails)
        }
      }
    } actions: {
      if let text = value.data?.text {
        Button {
          UIPasteboard.general.string = text.text
        } label: {
          OkouToolbarIcon("copy")
        }
        .accessibilityLabel("Copy content")
      }
      if let url = preview.artifact.source.websiteShareURL {
        ShareLink(item: url) { OkouToolbarIcon("share") }
          .accessibilityLabel("Share website link")
      } else if artifact.kind == .image, value.data == nil {
        MessageImageDownloadStatus(error: value.error, retry: viewer.retry)
      } else if let content = value.data, content.downloadAllowed {
        if let file = (download.data ?? nil) ?? content.shareableFile {
          Button {
            viewer.share(file, previewID: preview.id)
          } label: {
            OkouToolbarIcon("share")
          }
          .accessibilityLabel("Share or save to Files")
        } else if artifact.kind == .image, let error = download.error {
          MessageImageDownloadStatus(error: error) {
            viewer.downloadForSharing(previewID: preview.id, retry: true)
          }
        } else if case .loading = download {
          ProgressView().accessibilityLabel("Downloading file")
        } else {
          Button {
            viewer.downloadForSharing(previewID: preview.id, retry: download.error != nil)
          } label: {
            OkouToolbarIcon("download")
          }
          .accessibilityLabel("Download file to share or save")
        }
      }
    }
    .task(id: imageGroup?.artifact.id) { await prepareImageCovers() }
  }

  @ViewBuilder private var content: some View {
    if let error = value.error, imageNavigation != nil {
      MessageFilePreview(
        kind: .image, symbol: artifact.symbol, file: nil, thumbnail: nil,
        error: MessageArtifactStore.message(for: error),
        canRetry: ChatRequestFailure.canRetry(error),
        retry: viewer.retry)
    } else if let limit = value.data?.zipLimit {
      OkouEmptyState(
        "Unable to preview file", icon: "file-archive",
        description: Text(verbatim: limit.localizedDescription))
    } else if let error = value.data?.previewError as? URLError,
      error.code == .dataLengthExceedsMaximum, value.data?.downloadAllowed == false
    {
      OkouEmptyState(
        "Preview unavailable", icon: artifact.symbol,
        description: Text("This file is too large to preview."))
    } else if let error = value.error ?? value.data?.previewError {
      OkouEmptyState(
        "Unable to open result", icon: "file-warning",
        description: Text(MessageArtifactStore.message(for: error))
      ) {
        if ChatRequestFailure.canRetry(error) {
          Button("Retry") { viewer.retry() }
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
        }
        if case .hostedSite(let url) = artifact.source {
          Link("Open in browser", destination: url)
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
        }
      }
    } else if (value.data?.artifact.kind ?? artifact.kind) == .video {
      MessageMediaPlayer(url: value.data?.contentURL, autoplays: true, retry: viewer.retry)
    } else if let content = value.data, let url = content.contentURL {
      pageContent(content, url: url)
    } else if artifact.kind == .html, value.state == .loading {
      pageLoading
    } else if let text = value.data?.text {
      ArtifactTextView(
        content: text, kind: artifact.kind, markdown: markdown, baseURL: viewer.webURL)
    } else if let archive = value.data?.zipArchive {
      ArtifactZipArchiveView(archive: archive, markdown: markdown, baseURL: viewer.webURL)
    } else {
      fileContent(value.data?.previewFile)
    }
  }

  private func pageContent(_ content: MessageArtifactPreviewRead.Content, url: URL) -> some View {
    VStack(spacing: 0) {
      if let webError {
        OkouLoadErrorRow(message: webError, actionTitle: "Retry") {
          self.webError = nil
          viewer.retry()
        }
        .padding(.horizontal, OkouSpace.lg)
      }
      ZStack {
        ArtifactWebView(
          url: url,
          didFail: { message, status in
            guard viewer.preview?.id == preview.id else { return }
            if !viewer.renewHTMLSignature(
              status: status, content: content, previewID: preview.id
            ) {
              webError = message
            }
          },
          loadingChanged: { value in
            guard viewer.preview?.id == preview.id else { return }
            webLoading = value
          }
        )
        .id(preview.id)
        if webLoading {
          pageLoading
        }
      }
    }
  }

  private var pageLoading: some View {
    OkouLoadingRow("Loading page…")
      .fixedSize()
      .padding(.horizontal, OkouSpace.lg)
      .modifier(OkouFloatingPanelStyle(radius: OkouRadius.control))
  }

  private func fileContent(_ file: ChatAttachmentFile?) -> some View {
    MessageFilePreview(
      kind: artifact.kind, symbol: artifact.symbol, file: file,
      thumbnail: artifact.kind == .image || artifact.isSlides
        ? preview.thumbnail.flatMap(UIImage.init(data:)) : nil,
      error: nil,
      canRetry: true, retry: viewer.retry, downloadAllowed: value.data?.downloadAllowed == true,
      imageViewport: preview.imageViewport)
  }

  private var imageGroup: MessageArtifactPreviewRead.Content? {
    value.data ?? preview.pendingImageStack
  }

  private var imageNavigation: MessageImageNavigation? {
    guard let content = imageGroup, artifact.kind == .image, content.images.count > 1,
      let index = content.images.firstIndex(where: { $0.id == content.artifact.id })
    else { return nil }
    return MessageImageNavigation(
      index: index, count: content.images.count,
      cover: { imageCovers[content.images[$0].id].flatMap(UIImage.init(data:)) },
      select: { destination in
        viewer.navigateImage(
          destination - index, content: content, previewID: preview.id,
          thumbnail: imageCovers[content.images[destination].id])
      })
  }

  private func prepareImageCovers() async {
    guard let content = imageGroup, content.artifact.kind == .image else { return }
    let keys = [content.image(-1)?.id, content.artifact.id, content.image(1)?.id]
    imageCovers = imageCovers.filter { keys.contains($0.key) }
    if let thumbnail = preview.thumbnail { imageCovers[content.artifact.id] = thumbnail }
    async let previous: Void = prepareImageCover(-1, content: content)
    async let next: Void = prepareImageCover(1, content: content)
    _ = await (previous, next)
  }

  private func prepareImageCover(_ direction: Int, content: MessageArtifactPreviewRead.Content)
    async
  {
    guard let image = content.image(direction) else { return }
    do {
      let card = try await viewer.card(image, thumbnail: true)
      guard !Task.isCancelled, viewer.preview?.id == preview.id else { return }
      if let cover = card.thumbnail { imageCovers[image.id] = cover }
    } catch {
      // A cover is optional; selecting the page still uses the normal preview/error path.
    }
  }

}

private struct ArtifactDetailWarning: View {
  let detail: Loadable<ChatArtifact>
  let retry: @MainActor () -> Void

  var body: some View {
    if let error = detail.error,
      (error as? APIClientError)?.statusCode != 401,
      (error as? APIClientError)?.statusCode != 426
    {
      DisclosureGroup("File details unavailable") {
        Text("Some file details could not be loaded.").font(.okou(.caption))
        Button("Refresh file details", action: retry)
      }.font(.okou(.caption)).foregroundStyle(OkouColor.mutedForeground).padding(OkouSpace.md)
    }
  }
}

private struct ArtifactTextView: View {
  let content: ArtifactTextContent
  let kind: ChatArtifact.Kind
  let markdown: MessageMarkdownCache
  let baseURL: URL

  var body: some View {
    if let rows = content.rows {
      ScrollView([.horizontal, .vertical]) {
        LazyVStack(alignment: .leading, spacing: 0) {
          ForEach(Array(rows.enumerated()), id: \.offset) { index, row in
            HStack(alignment: .top, spacing: 0) {
              ForEach(Array(row.enumerated()), id: \.offset) { _, cell in
                Text(cell).font(index == 0 ? .subheadline.weight(.semibold) : .subheadline)
                  .textSelection(.enabled).frame(width: 180, alignment: .leading)
                  .padding(OkouSpace.md)
              }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(index.isMultiple(of: 2) ? OkouColor.stateHover : Color.clear)
          }
        }.padding(OkouSpace.lg)
      }
      .accessibilityIdentifier("artifact-csv-table")
    } else {
      ScrollView(kind == .markdown ? .vertical : [.horizontal, .vertical]) {
        if kind == .markdown {
          MessageBodyView(
            text: content.text, baseURL: baseURL, markdown: markdown
          )
          .padding(OkouSpace.xl)
        } else {
          Text(content.text).font(.okou(.body, design: .monospaced)).textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading).padding(OkouSpace.xl)
        }
      }
      .accessibilityIdentifier("artifact-text-reader")
    }
  }
}

private struct ArtifactShareSheet: UIViewControllerRepresentable {
  let file: ChatAttachmentFile
  let didFinish: @MainActor () -> Void

  func makeCoordinator() -> Coordinator { Coordinator(file: file) }
  func makeUIViewController(context: Context) -> UIActivityViewController {
    let controller = UIActivityViewController(activityItems: [file.url], applicationActivities: nil)
    controller.completionWithItemsHandler = { _, _, _, _ in didFinish() }
    return controller
  }
  func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}

  final class Coordinator {
    // Keep bytes alive throughout the system's asynchronous file handoff.
    let file: ChatAttachmentFile
    init(file: ChatAttachmentFile) { self.file = file }
  }
}
