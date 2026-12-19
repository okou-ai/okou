import ChatData
import ChatDomain
import QuickLook
import SwiftUI

extension View {
  /// A sheet has its own interactive pull even when dismissal is disabled. Give the
  /// image gesture sole ownership of the transition, including the navigation bar.
  func messagePreview<Preview: View>(
    kind: ChatArtifact.Kind?, dismiss: @escaping () -> Void,
    @ViewBuilder preview: @escaping () -> Preview
  ) -> some View {
    func presented(_ active: Bool) -> Binding<Bool> {
      Binding(get: { active }, set: { if !$0 { dismiss() } })
    }
    return
      self
      .sheet(isPresented: presented(kind != nil && kind != .image), content: preview)
      .fullScreenCover(isPresented: presented(kind == .image)) {
        ImagePreviewSwipeDismiss(dismiss: dismiss, content: preview)
      }
  }
}

/// Shared navigation and actions for uploaded attachments and generated results.
struct MessagePreviewSheet<Content: View, Actions: View>: View {
  @Environment(\.imagePreviewInMotion) private var inMotion
  @State private var restingHeight: CGFloat?
  let title: String
  let dismiss: () -> Void
  var imageNavigation: MessageImageNavigation?
  var showsImageCount = false
  @ViewBuilder var content: () -> Content
  @ViewBuilder var actions: () -> Actions

  var body: some View {
    NavigationStack {
      viewport
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
          ToolbarItemGroup(placement: .topBarTrailing) {
            if let imageNavigation {
              MessageImageNavigationButtons(navigation: imageNavigation)
            }
            actions()
          }
          ToolbarSpacer(.fixed, placement: .topBarTrailing)
          OkouCloseToolbarItem(action: dismiss)
        }
    }
  }

  // UIKit updates the navigation stack's safe area as it moves past the home indicator.
  // Keep the photo and page counter in their resting positions until the pull finishes.
  @ViewBuilder private var viewport: some View {
    if let inMotion {
      GeometryReader { geometry in
        let size = geometry.size
        let height = inMotion ? restingHeight ?? size.height : size.height
        pageContent
          .frame(width: size.width, height: height)
          .onChange(of: size.height, initial: true) { _, height in
            if !inMotion && height > 0 { restingHeight = height }
          }
      }
    } else {
      pageContent
    }
  }

  @ViewBuilder private var pageContent: some View {
    if let imageNavigation {
      MessageImagePager(navigation: imageNavigation, content: content)
        .overlay(alignment: .bottom) {
          if showsImageCount {
            Text(verbatim: "\(imageNavigation.index + 1) / \(imageNavigation.count)")
              .font(.okou(.caption)).monospacedDigit()
              .padding(.horizontal, OkouSpace.md).padding(.vertical, OkouSpace.xs)
              .background(.regularMaterial, in: Capsule())
              .padding(.bottom, OkouSpace.sm)
              .allowsHitTesting(false)
          }
        }
    } else {
      content()
    }
  }
}

/// Keeps the loaded thumbnail visible while original bytes become available.
struct MessageFilePreview: View {
  let kind: ChatArtifact.Kind
  let symbol: String
  let file: ChatAttachmentFile?
  let thumbnail: UIImage?
  let error: String?
  let canRetry: Bool
  let retry: () -> Void

  var body: some View {
    if let error {
      OkouEmptyState("Unable to open result", icon: "file-warning", description: Text(error)) {
        if canRetry {
          Button("Retry", action: retry)
            .buttonStyle(OkouButtonStyle(isPrimary: false, isCompact: true))
        }
      }
    } else if let file {
      if kind == .image {
        MessageImagePreview(file: file, thumbnail: thumbnail)
      } else if kind == .video || kind == .audio {
        MessageMediaPlayer(url: file.url, autoplays: kind == .video, retry: retry)
      } else if QLPreviewController.canPreview(file.url as NSURL) {
        MessageFileQuickLook(file: file)
      } else {
        OkouEmptyState(
          "Preview unavailable", icon: symbol,
          description: Text("Share this file or save it to Files to open it in another app."))
      }
    } else if let thumbnail {
      Image(uiImage: thumbnail).resizable().scaledToFit()
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .overlay(alignment: .bottom) {
          if kind != .image {
            OkouLoadingRow("Loading result…").fixedSize().padding(OkouSpace.lg)
          }
        }
    } else {
      OkouLoadingRow("Loading result…").fixedSize()
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
  }
}

struct MessageImagePreview<File: QuickLookPreviewFile>: View {
  let file: File
  let thumbnail: UIImage?
  private struct Prepared {
    let url: URL
    let image: UIImage?
    let document: LocalImageDocument?
  }
  @State private var prepared: Prepared?
  @State private var paintedDocument: URL?
  @Environment(\.accessibilityReduceMotion) private var reduceMotion

  var body: some View {
    Group {
      if let prepared, prepared.url == file.url {
        if let image = prepared.image {
          MessageZoomableImage(image: image).id(file.url)
        } else if let document = prepared.document {
          MessageWebImage(document: document) { documentLoaded($0, document: document) }
            .overlay {
              if let thumbnail, paintedDocument != document.page {
                Image(uiImage: thumbnail).resizable().scaledToFit()
                  .allowsHitTesting(false).accessibilityHidden(true)
                  .transition(.opacity)
              }
            }
            .id(file.url)
        } else {
          OkouEmptyState(
            "Preview unavailable", icon: "image",
            description: Text("Share this file or save it to Files to open it in another app."))
        }
      } else if let thumbnail {
        Image(uiImage: thumbnail).resizable().scaledToFit()
      } else {
        OkouLoadingRow("Loading result…").fixedSize()
      }
    }
    .task(id: file.url) {
      let importer = AttachmentFileImporter.shared
      let data = await importer.previewImageData(file.url)
      guard !Task.isCancelled else { return }
      var image = data.flatMap(UIImage.init(data:))
      let document = image == nil ? await importer.imageDocument(file.url) : nil
      if image == nil, document == nil {
        let cover = await importer.documentCover(
          file.url, size: CGSize(width: 1_024, height: 1_024))
        image = cover.flatMap(UIImage.init(data:))
      }
      if let bitmap = image { image = await bitmap.byPreparingForDisplay() ?? bitmap }
      guard !Task.isCancelled else { return }
      prepared = Prepared(url: file.url, image: image, document: document)
    }
  }

  private func documentLoaded(_ result: Result<Void, Error>, document: LocalImageDocument) {
    guard prepared?.document === document else { return }
    switch result {
    case .success:
      withAnimation(reduceMotion ? nil : OkouMotion.press) { paintedDocument = document.page }
    case .failure:
      prepared = Prepared(url: file.url, image: nil, document: nil)
    }
  }
}

protocol QuickLookPreviewFile {
  var url: URL { get }
}

extension ChatAttachmentFile: QuickLookPreviewFile {}
extension ImportedAttachmentFile: QuickLookPreviewFile {}

struct MessageFileQuickLook<File: QuickLookPreviewFile>: UIViewControllerRepresentable {
  let file: File

  func makeCoordinator() -> Coordinator { Coordinator(file) }
  func makeUIViewController(context: Context) -> QLPreviewController {
    let controller = QLPreviewController()
    controller.dataSource = context.coordinator
    return controller
  }
  func updateUIViewController(_ controller: QLPreviewController, context: Context) {
    guard context.coordinator.file.url != file.url else { return }
    context.coordinator.file = file
    controller.reloadData()
  }
  final class Coordinator: NSObject, QLPreviewControllerDataSource {
    var file: File
    init(_ file: File) { self.file = file }
    func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }
    func previewController(_ controller: QLPreviewController, previewItemAt index: Int)
      -> any QLPreviewItem
    {
      file.url as NSURL
    }
  }
}
