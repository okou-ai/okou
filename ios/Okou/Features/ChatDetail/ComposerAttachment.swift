import ChatData
import Foundation

/// A file's native composer presentation, shared by workspace and extension drafts.
struct ComposerAttachment: Identifiable, Equatable {
  enum Recovery: Equatable {
    case upload, validate, chooseAgain
  }

  enum UploadState: Equatable {
    case selected
    case waiting
    case uploading(Double)
    case ready(ChatAttachment)
    case checking(ChatAttachment)
    /// A dismissed upload keeps its retry action and local file.
    case failed(String?, recovery: Recovery = .upload)

    static var unavailable: Self {
      .failed(
        String(
          localized: "File unavailable. Remove it and choose it again.", table: "AttachmentRecovery"
        ),
        recovery: .chooseAgain)
    }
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
