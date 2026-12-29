import ChatData
import ChatDomain
import QuickLook
import SwiftUI

/// One presentation surface for uploaded attachments and generated results.
struct MessagePreviewSheet<Content: View, Actions: View>: View {
  let title: String
  let dismiss: () -> Void
  var imageNavigation: MessageImageNavigation?
  var showsImageCount = false
  @ViewBuilder var content: () -> Content
  @ViewBuilder var actions: () -> Actions

  var body: some View {
    NavigationStack {
      pageContent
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
    .presentationSizing(.page)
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

/// Occupies the share slot while the viewer fetches the original behind a thumbnail.
struct MessageImageDownloadStatus: View {
  let error: Error?
  let retry: () -> Void

  var body: some View {
    if let error {
      if ChatRequestFailure.canRetry(error) {
        Button(action: retry) { OkouToolbarIcon("refresh-cw") }
          .accessibilityLabel("Retry download")
      }
    } else {
      ProgressView()
        .frame(width: OkouControl.minimumTarget, height: OkouControl.minimumTarget)
        .accessibilityLabel("Downloading file")
    }
  }
}

struct MessagePreviewUnavailable: View {
  let symbol: String
  let downloadAllowed: Bool

  var body: some View {
    OkouEmptyState(
      "Preview unavailable", icon: symbol,
      description: downloadAllowed
        ? Text("Share this file or save it to Files to open it in another app.") : nil)
  }
}

struct MessageImagePreview<File: QuickLookPreviewFile>: View {
  let file: File
  let thumbnail: UIImage?
  var downloadAllowed = true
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
          MessagePreviewUnavailable(symbol: "image", downloadAllowed: downloadAllowed)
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
