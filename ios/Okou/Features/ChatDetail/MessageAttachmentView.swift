import CCStateSwiftUI
import ChatData
import ChatDomain
import SwiftUI

/// Every non-image attachment is a boundary, including a voice clip rendered in its own player.
struct MessageAttachmentsView: View {
  let attachments: [ChatMessageAttachment]
  let viewer: MessageAttachmentStore
  let loadsThumbnail: Bool
  var omitsVoiceRecordings = false

  var body: some View {
    StoreProvider(viewer.graph) { MessageAttachmentRows(list: self) }
  }

  fileprivate var runs: [ArraySlice<ChatMessageAttachment>] {
    var result: [ArraySlice<ChatMessageAttachment>] = []
    var index = attachments.startIndex
    while index < attachments.endIndex {
      let start = index
      index += 1
      if attachments[start].isStackImage {
        while index < attachments.endIndex && attachments[index].isStackImage { index += 1 }
      }
      if !omitsVoiceRecordings || !attachments[start].isVoiceRecording {
        result.append(attachments[start..<index])
      }
    }
    return result
  }
}

extension ChatMessageAttachment {
  var isStackImage: Bool { !isVoiceRecording && contentType.lowercased().hasPrefix("image/") }

  /// Choose the same viewer for the tile, the presentation and the original file.
  var previewArtifact: ChatArtifact {
    ChatArtifact(
      source: .file(downloadID), filename: filename, contentType: contentType, size: size)
  }
}

private struct MessageAttachmentRows: View {
  let list: MessageAttachmentsView
  @ResolvedValue private var resolvedReads: MessageAttachmentResources?

  init(list: MessageAttachmentsView) {
    self.list = list
    _resolvedReads = ResolvedValue(list.viewer.readsValue, equals: { $0 === $1 })
  }

  var body: some View {
    let reads = resolvedReads ?? list.viewer.reads
    ForEach(list.runs, id: \.startIndex) { files in
      let first = files[files.startIndex]
      if files.count > 1 {
        Button {
          list.viewer.open(Array(files))
        } label: {
          OkouImageStack(count: files.count) { offset in
            thumbnail(for: files[files.startIndex + offset], reads: reads) { value in
              OkouResultTile(state: value.tileState)
            }
          }
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(files.count) images")
        .accessibilityIdentifier("message-image-stack-\(first.id)")
      } else {
        thumbnail(for: first, reads: reads) { value in
          MessageAttachmentContent(attachment: first, viewer: list.viewer, value: value)
        }
      }
    }
    .id(ObjectIdentifier(reads))
  }

  @ViewBuilder
  private func thumbnail<Content: View>(
    for attachment: ChatMessageAttachment, reads: MessageAttachmentResources,
    @ViewBuilder content: @escaping (Loadable<MessageAttachmentThumbnail>) -> Content
  ) -> some View {
    if list.loadsThumbnail, attachment.isStackImage || attachment.contentType.hasPrefix("video/") {
      MessageAttachmentValue(read: reads.thumbnail(attachment), reads: reads, content: content)
        .id(attachment.downloadID)
    } else {
      content(.loading)
    }
  }
}

private struct MessageAttachmentValue<Content: View>: View {
  private let read: MessageAttachmentThumbnailRead
  private let reads: MessageAttachmentResources
  @ViewBuilder let content: (Loadable<MessageAttachmentThumbnail>) -> Content
  @LoadableValue private var value: Loadable<MessageAttachmentThumbnail>

  init(
    read: MessageAttachmentThumbnailRead, reads: MessageAttachmentResources,
    @ViewBuilder content: @escaping (Loadable<MessageAttachmentThumbnail>) -> Content
  ) {
    self.read = read
    self.reads = reads
    self.content = content
    _value = LoadableValue(task: read.value)
  }

  var body: some View {
    content(value).onAppear { reads.retryIfNeeded(read) }
  }
}

@MainActor
extension Loadable<MessageAttachmentThumbnail> {
  fileprivate var tileState: OkouPreviewState {
    if let image = data?.image { return .image(image) }
    if error != nil || state == .hasData { return .placeholder(icon: "circle-arrow-down") }
    return .loading
  }
}

private struct MessageAttachmentContent: View {
  let attachment: ChatMessageAttachment
  let viewer: MessageAttachmentStore
  let value: Loadable<MessageAttachmentThumbnail>

  private var thumbnailMessage: String? {
    if let error = value.error {
      return ChatRequestFailure.isTransient(error)
        ? String(localized: "Tap to download preview") : MessageAttachmentStore.message(for: error)
    }
    return value.state == .hasData && value.data?.image == nil ? "Tap to download preview" : nil
  }

  private var isMedia: Bool {
    attachment.isStackImage || attachment.contentType.hasPrefix("video/")
  }

  /// The attachment in a result's terms, so a file reads the same whether the user or Okou
  /// added it ("Slides · PPTX · 2 MB").
  private var result: ChatArtifact { attachment.previewArtifact }

  var body: some View {
    // The same shapes as a result in the transcript: a picture is a fixed tile, a file is the
    // result card's header.
    Button {
      viewer.open(attachment)
    } label: {
      if isMedia {
        OkouResultTile(state: value.tileState, isVideo: attachment.contentType.hasPrefix("video/"))
      } else {
        OkouResultCard(title: attachment.filename, detail: result.subtitle, icon: result.symbol)
      }
    }
    .buttonStyle(.plain)
    .accessibilityLabel("Preview \(attachment.filename)")
    .accessibilityHint(thumbnailMessage ?? result.subtitle)
    .accessibilityIdentifier("message-attachment-\(attachment.id)")
  }
}
