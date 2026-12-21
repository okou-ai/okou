import ChatData
import Foundation

/// A file's native composer presentation, shared by workspace and extension drafts.
struct ComposerAttachment: Identifiable, Equatable {
  enum UploadState: Equatable {
    case selected
    case waiting
    case uploading(Double)
    case ready(ChatAttachment)
    case checking(ChatAttachment)
    case failed(String)
  }

  let id: UUID
  let file: ImportedAttachmentFile
  var state: UploadState

  init(id: UUID = UUID(), file: ImportedAttachmentFile, state: UploadState = .waiting) {
    self.id = id
    self.file = file
    self.state = state
  }
}
