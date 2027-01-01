import QuickLook
import SwiftUI

/// Everything the next message carries, in one sideways row: its template first, then files.
struct ChatAttachmentChips<Leading: View>: View {
  let items: [ComposerAttachment]
  var importingCount = 0
  let isDisabled: Bool
  let remove: (UUID) -> Void
  var retry: ((UUID) -> Void)?
  @ViewBuilder let leading: Leading
  @ScaledMetric(relativeTo: .subheadline) private var chipWidth: CGFloat = 240
  @State private var previewURL: URL?
  @State private var previewImage: ComposerAttachment?

  var body: some View {
    ScrollView(.horizontal) {
      HStack(spacing: OkouSpace.sm) {
        leading
        ForEach(items) { item in
          chip { attachment(item) }
        }
        if importingCount > 0 {
          chip {
            label(Text("Attachment"), detail: Text("Preparing attachments…"), showsProgress: true)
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

  private func chip<Content: View>(@ViewBuilder _ body: () -> Content) -> some View {
    OkouAttachmentCard(content: body)
      .containerRelativeFrame(.horizontal, alignment: .leading) { availableWidth, _ in
        min(chipWidth, availableWidth)
      }
  }

  private func attachment(_ item: ComposerAttachment) -> some View {
    let status: Text? =
      switch item.state {
      case .waiting: Text("Waiting to upload…")
      case .uploading(let fraction):
        Text("Uploading \(fraction, format: .percent.precision(.fractionLength(0)))")
      case .checking: Text("Checking uploaded file…")
      case .selected, .ready, .failed: nil
      }
    let fileSize = ByteCountFormatter.string(
      fromByteCount: Int64(item.file.size), countStyle: .file)
    let detail = status ?? Text(fileSize)
    return VStack(alignment: .leading, spacing: OkouSpace.six) {
      HStack(spacing: OkouSpace.sm) {
        Button {
          guard item.file.url.isFileURL else { return }
          if item.file.contentType.hasPrefix("image/") {
            previewImage = item
          } else {
            previewURL = item.file.url
          }
        } label: {
          label(
            Text(verbatim: item.file.filename), detail: detail, thumbnail: item.file.thumbnail,
            showsProgress: status != nil
          )
          .contentShape(Rectangle())
        }
        .okouPlainButtonStyle()
        .disabled(!item.file.url.isFileURL)
        .accessibilityLabel("Preview \(item.file.filename)")
        .accessibilityValue(detail)
        OkouAttachmentRemoveButton(name: item.file.filename) { remove(item.id) }
          .disabled(isDisabled)
      }
      if case .failed(let message, let recovery) = item.state {
        if let message, retry == nil || recovery != .upload {
          Text(message).foregroundStyle(OkouColor.destructive).lineLimit(2)
        }
        if let retry, recovery != .chooseAgain {
          Button {
            retry(item.id)
          } label: {
            Text("Retry attachment").font(.okou(.caption).weight(.medium))
              .frame(maxWidth: .infinity, minHeight: OkouControl.minimumTarget, alignment: .leading)
              .contentShape(Rectangle())
          }
          .okouHoverEffect()
          .disabled(isDisabled)
        }
      }
    }
  }

  private func label(
    _ title: Text, detail: Text, thumbnail: Data? = nil, showsProgress: Bool
  ) -> some View {
    OkouAttachmentLabel(title: title, detail: detail) {
      Group {
        if let thumbnail, let image = UIImage(data: thumbnail) {
          Image(uiImage: image).resizable().scaledToFill()
        } else {
          OkouIcon("file", size: OkouIconSize.standard).foregroundStyle(OkouColor.mutedForeground)
        }
      }
      .overlay {
        if showsProgress {
          OkouMediaColor.scrim.opacity(0.55)
            .overlay { ProgressView().controlSize(.small).tint(OkouMediaColor.foreground) }
        }
      }
    }
    .frame(maxWidth: .infinity, alignment: .leading)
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
