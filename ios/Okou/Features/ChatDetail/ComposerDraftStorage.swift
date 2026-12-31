import ChatData
import ChatDomain
import Foundation

extension ComposerDraftStore {
  struct SubmittedDraft: Codable, Sendable {
    let eventID: String
    var accepted = false
  }

  struct LocalRecord: Codable, Sendable {
    var value: ComposerDraft
    var files: [AttachmentDraftStore.SavedItem]
    var baseline: ComposerDraft?
    var dirty: Bool
    var cleared: Bool
    var consumedVoiceID: UUID?
    var submitted: SubmittedDraft?
    var creation: ChatCreationOptions?
  }

  typealias LocalRead = Result<LocalRecord?, Error>

  @concurrent
  nonisolated static func readWorkspaceDraft(from storage: ChatDraftStorage) async -> LocalRead {
    LocalRead {
      try Task.checkCancellation()
      return try storage.load(ChatDraftTarget.workspace.key, as: LocalRecord.self)
    }
  }

  static func removeStoredDraft(_ id: String, from storage: ChatDraftStorage) throws {
    // A released conversation can still own imported files outside its serialized draft.
    let key = ChatDraftTarget.thread(id).key
    if let record = try? storage.load(key, as: LocalRecord.self) {
      for item in record.files { item.file.remove() }
    }
    try storage.removeThreadDraft(id)
  }
}

extension ComposerDraft {
  static func filePart(_ file: ChatAttachment) -> MessageJSON {
    .object([
      "type": .string("file"), "fileId": .string(file.id),
      "filenameSnapshot": .string(file.filename), "contentType": .string(file.contentType)
    ])
  }

  init(
    persisting document: ChatDraftDocument, files: [ChatAttachment], metadata: [DraftAttachment]
  ) {
    var result = document
    let existing = Set(
      result.parts.compactMap { $0["type"]?.string == "file" ? $0["fileId"]?.string : nil })
    for file in files where !existing.contains(file.id) {
      result.parts.append(Self.filePart(file))
    }
    var persisted = metadata
    for file in files {
      guard let url = file.url else { continue }
      persisted.removeAll { $0.id == file.id }
      persisted.append(ComposerDraft.DraftAttachment(attachment: file, url: url))
    }
    let whitespaceOnly = result.parts.allSatisfy {
      guard $0["type"]?.string == "text", let text = $0["text"]?.string else { return false }
      return text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
    self.init(
      document: result.parts.isEmpty || (whitespaceOnly && persisted.isEmpty) ? nil : result,
      attachments: persisted.isEmpty ? nil : persisted)
  }
}
