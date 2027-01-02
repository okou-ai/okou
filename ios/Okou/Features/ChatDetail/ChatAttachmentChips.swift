import QuickLook
import SwiftUI

/// Everything the next message carries, in one 36 pt single-row Liquid Glass strip above the
/// composer: leading context chips (project, voice draft, template), then files and media.
struct ChatAttachmentChips<Leading: View>: View {
  let items: [ComposerAttachment]
  var importingCount = 0
  let isDisabled: Bool
  let remove: (UUID) -> Void
  var retry: ((UUID) -> Void)?
  @ViewBuilder let leading: Leading
  @ScaledMetric(relativeTo: .footnote) private var maxLabelWidth: CGFloat =
    OkouControl.composerItemMaxWidth
  @State private var previewURL: URL?
  @State private var previewImage: ComposerAttachment?

  var body: some View {
    ScrollView(.horizontal) {
      HStack(spacing: OkouSpace.sm) {
        leading
        ForEach(items) { item in
          attachment(item)
        }
        if importingCount > 0 {
          OkouAttachmentCard {
            OkouComposerItemLabel(title: Text("Preparing attachments…")) {
              ProgressView().controlSize(.mini)
            }
            .frame(maxWidth: maxLabelWidth, alignment: .leading)
            .accessibilityElement(children: .combine)
          }
        }
      }
    }
    .scrollIndicators(.hidden)
    // The cards are glass; the row's bounds would cut their shadows off.
    .scrollClipDisabled()
    .quickLookPreview($previewURL)
    .sheet(item: $previewImage) { item in
      MessagePreviewSheet(title: item.file.filename, dismiss: closeImagePreview) {
        MessageImagePreview(
          file: item.file, thumbnail: item.file.thumbnail.flatMap(UIImage.init(data:)))
      } actions: {
        ShareLink(item: item.file.url) { OkouToolbarIcon("share") }
          .accessibilityLabel("Share or save to Files")
      }
    }
  }

  private func closeImagePreview() { previewImage = nil }

  @ViewBuilder
  private func attachment(_ item: ComposerAttachment) -> some View {
    if case .failed(let message, let recovery) = item.state {
      failedChip(item, message: message, recovery: recovery)
    } else if item.file.isVisualMedia {
      mediaChip(item)
    } else {
      fileChip(item)
    }
  }

  private func mediaChip(_ item: ComposerAttachment) -> some View {
    let status = accessibilityStatus(for: item)
    let isVideo = item.file.contentType.hasPrefix("video/")
    return OkouAttachmentCard {
      HStack(spacing: OkouSpace.xs) {
        Button {
          openPreview(for: item)
        } label: {
          mediaPicture(for: item, isVideo: isVideo)
            .frame(
              width: OkouControl.composerItemThumbnail,
              height: OkouControl.composerItemThumbnail
            )
            .clipShape(RoundedRectangle(cornerRadius: OkouRadius.thumbnail))
            .frame(minHeight: OkouControl.composerItemHeight)
            .contentShape(Rectangle())
        }
        .okouPlainButtonStyle()
        .disabled(!item.file.url.isFileURL)
        .accessibilityLabel("Preview \(item.file.filename)")
        .accessibilityValue(status)
        OkouAttachmentRemoveButton(name: item.file.filename) { remove(item.id) }
          .disabled(isDisabled)
      }
    }
  }

  private func fileChip(_ item: ComposerAttachment) -> some View {
    let status = accessibilityStatus(for: item)
    let percentDetail: Text? =
      if case .uploading(let fraction) = item.state {
        Text(fraction, format: .percent.precision(.fractionLength(0)))
      } else {
        nil
      }
    return OkouAttachmentCard {
      HStack(spacing: OkouSpace.xs) {
        Button {
          openPreview(for: item)
        } label: {
          OkouComposerItemLabel(
            title: Text(verbatim: item.file.filename),
            detail: percentDetail
          ) {
            fileLeadingSlot(for: item)
          }
          .frame(maxWidth: maxLabelWidth, alignment: .leading)
          .contentShape(Rectangle())
        }
        .okouPlainButtonStyle()
        .disabled(!item.file.url.isFileURL)
        .accessibilityLabel("Preview \(item.file.filename)")
        .accessibilityValue(status)
        OkouAttachmentRemoveButton(name: item.file.filename) { remove(item.id) }
          .disabled(isDisabled)
      }
    }
  }

  private func failedChip(
    _ item: ComposerAttachment, message: String?, recovery: ComposerAttachment.Recovery
  ) -> some View {
    OkouAttachmentCard(isProblem: true) {
      HStack(spacing: OkouSpace.xs) {
        if let retry, recovery != .chooseAgain {
          Button {
            retry(item.id)
          } label: {
            OkouComposerItemLabel(
              title: Text("Retry attachment"),
              detail: Text(verbatim: item.file.filename),
              isProblem: true
            ) {
              OkouIcon("refresh-cw", size: OkouIconSize.badge)
                .foregroundStyle(OkouColor.destructive)
            }
            .frame(maxWidth: maxLabelWidth, alignment: .leading)
            .contentShape(Rectangle())
          }
          .okouPlainButtonStyle()
          .disabled(isDisabled)
          .accessibilityValue(message ?? item.file.filename)
        } else {
          OkouComposerItemLabel(
            title: Text(verbatim: message ?? item.file.filename),
            isProblem: true
          ) {
            OkouIcon("circle-alert", size: OkouIconSize.badge)
              .foregroundStyle(OkouColor.destructive)
          }
          .frame(maxWidth: maxLabelWidth, alignment: .leading)
          .accessibilityElement(children: .combine)
        }
        OkouAttachmentRemoveButton(name: item.file.filename, isProblem: true) { remove(item.id) }
          .disabled(isDisabled)
      }
    }
  }

  private func mediaPicture(for item: ComposerAttachment, isVideo: Bool) -> some View {
    let uploading = uploadFraction(for: item.state)
    let isBusyState = isTransferring(item.state)
    return Group {
      if let thumbnail = item.file.thumbnail, let image = UIImage(data: thumbnail) {
        Image(uiImage: image).resizable().scaledToFill()
      } else {
        OkouColor.muted
          .overlay {
            OkouIcon(isVideo ? "video" : "image", size: OkouIconSize.badge)
              .foregroundStyle(OkouColor.mutedForeground)
          }
      }
    }
    .overlay {
      if isBusyState {
        OkouMediaColor.scrim.opacity(0.55)
          .overlay {
            AttachmentProgressIndicator(fraction: uploading, onMedia: true)
          }
      } else if isVideo {
        OkouMediaColor.scrim.opacity(0.25)
          .overlay {
            OkouIcon("play", size: 10)
              .foregroundStyle(OkouMediaColor.foreground)
          }
      }
    }
  }

  @ViewBuilder
  private func fileLeadingSlot(for item: ComposerAttachment) -> some View {
    if isTransferring(item.state) {
      OkouColor.muted
        .overlay {
          AttachmentProgressIndicator(fraction: uploadFraction(for: item.state), onMedia: false)
        }
    } else if let thumbnail = item.file.thumbnail, let image = UIImage(data: thumbnail) {
      Image(uiImage: image).resizable().scaledToFill()
    } else {
      OkouColor.muted
        .overlay {
          OkouIcon(item.file.iconName, size: OkouIconSize.badge)
            .foregroundStyle(OkouColor.mutedForeground)
        }
    }
  }

  private func openPreview(for item: ComposerAttachment) {
    guard item.file.url.isFileURL else { return }
    if item.file.contentType.hasPrefix("image/") {
      previewImage = item
    } else {
      previewURL = item.file.url
    }
  }

  private func isTransferring(_ state: ComposerAttachment.UploadState) -> Bool {
    switch state {
    case .waiting, .uploading, .checking: true
    case .selected, .ready, .failed: false
    }
  }

  private func uploadFraction(for state: ComposerAttachment.UploadState) -> Double? {
    if case .uploading(let fraction) = state { return fraction }
    return nil
  }

  private func accessibilityStatus(for item: ComposerAttachment) -> Text {
    switch item.state {
    case .waiting: Text("Waiting to upload…")
    case .uploading(let fraction):
      Text("Uploading \(fraction, format: .percent.precision(.fractionLength(0)))")
    case .checking: Text("Checking uploaded file…")
    case .selected, .ready, .failed:
      Text(
        ByteCountFormatter.string(
          fromByteCount: Int64(item.file.size), countStyle: .file))
    }
  }
}

private struct AttachmentProgressIndicator: View {
  let fraction: Double?
  let onMedia: Bool

  var body: some View {
    if let fraction {
      let clamped = min(max(fraction, 0), 1)
      let trackColor =
        onMedia ? OkouMediaColor.foreground.opacity(0.3) : OkouColor.border
      let fillColor = onMedia ? OkouMediaColor.foreground : OkouColor.foreground
      ZStack {
        Circle().stroke(trackColor, lineWidth: 2)
        Circle()
          .trim(from: 0, to: clamped)
          .stroke(fillColor, style: StrokeStyle(lineWidth: 2, lineCap: .round))
          .rotationEffect(.degrees(-90))
      }
      .frame(width: 14, height: 14)
    } else {
      ProgressView()
        .controlSize(.mini)
        .tint(onMedia ? OkouMediaColor.foreground : OkouColor.mutedForeground)
    }
  }
}

extension ImportedAttachmentFile {
  private static let extensionIcons: [String: String] = [
    "mp3": "music", "wav": "music", "m4a": "music", "aac": "music",
    "ogg": "music", "opus": "music", "flac": "music",
    "zip": "file-archive", "tar": "file-archive", "gz": "file-archive",
    "tgz": "file-archive", "7z": "file-archive", "rar": "file-archive",
    "csv": "table", "tsv": "table", "xls": "table", "xlsx": "table",
    "numbers": "table", "ods": "table",
    "ppt": "presentation", "pptx": "presentation", "key": "presentation", "odp": "presentation",
    "swift": "code", "ts": "code", "tsx": "code", "js": "code", "jsx": "code",
    "py": "code", "rs": "code", "go": "code", "kt": "code", "json": "code",
    "html": "code", "css": "code", "yaml": "code", "yml": "code", "xml": "code",
    "sh": "code", "sql": "code",
    "pdf": "file-text", "md": "file-text", "markdown": "file-text", "txt": "file-text",
    "doc": "file-text", "docx": "file-text", "rtf": "file-text", "pages": "file-text"
  ]

  fileprivate var isVisualMedia: Bool {
    contentType.hasPrefix("image/") || contentType.hasPrefix("video/")
  }

  fileprivate var iconName: String {
    let ext = (filename as NSString).pathExtension.lowercased()
    if let mapped = Self.extensionIcons[ext] { return mapped }
    let type = contentType.lowercased()
    if type.hasPrefix("video/") { return "video" }
    if type.hasPrefix("audio/") { return "music" }
    if type.hasPrefix("image/") { return "image" }
    if type.contains("zip") || type.contains("archive") { return "file-archive" }
    if type.contains("spreadsheet") { return "table" }
    if type.contains("presentation") { return "presentation" }
    if type.contains("pdf") || type.hasPrefix("text/") { return "file-text" }
    return "file"
  }
}

extension ChatAttachmentChips where Leading == EmptyView {
  init(
    items: [ComposerAttachment], importingCount: Int = 0, isDisabled: Bool,
    remove: @escaping (UUID) -> Void, retry: ((UUID) -> Void)? = nil
  ) {
    self.init(
      items: items, importingCount: importingCount, isDisabled: isDisabled, remove: remove,
      retry: retry
    ) { EmptyView() }
  }
}
