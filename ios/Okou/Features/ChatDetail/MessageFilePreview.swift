import ChatData
import ChatDomain
import QuickLook
import SwiftUI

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
