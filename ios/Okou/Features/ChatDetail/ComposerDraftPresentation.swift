import CCState
import ChatData
import ChatDomain
import Foundation

/// Synchronization and device-storage outcomes shown beside a composer draft.
struct ComposerDraftStatus: Equatable {
  var localReadFailed = false
  var localError: String?
  var syncError: String?
  // A failed refresh still blocks edits that require a confirmed remote base.
  enum SyncIssue { case refresh, unsaved, dismissed }
  var syncIssue: SyncIssue?
  var syncWarning: String? {
    guard syncIssue == .unsaved, localError == nil, syncError == nil else { return nil }
    return String(localized: "Draft not synced.")
  }
  var hasPendingSyncIssue: Bool { syncIssue == .unsaved || syncIssue == .dismissed }
  var conflictingRemote: ComposerDraft?
  var isForeground = true
}

/// What the composer UI reads in one render: the draft, its uploads and its voice input.
struct ComposerDraftPresentation: Equatable {
  let draft: ComposerDraftSignals.Content
  let editorBlocks: [ComposerEditorBlock]
  let status: ComposerDraftStatus
  let attachments: AttachmentDraftStore.Content
  let voicePhase: ComposerVoiceInputStore.Phase?
  let audioUpload: ComposerVoiceInputStore.AudioUpload?
  let voiceHasError: Bool
  let showsMicrophone: Bool
  let hasContent: Bool
  let canSend: Bool
  let canEditVoice: Bool

  var text: String { draft.document.text }
  /// The recording tray already shows the newly appended clip during upload cleanup.
  var voiceClipIDs: [String] {
    let clips = draft.document.voiceClipIDs
    guard case .uploaded(let fileID) = audioUpload, clips.last == fileID else { return clips }
    return Array(clips.dropLast())
  }
  var error: String? { status.localError ?? status.syncError }
  var hasLocalFailure: Bool { status.localError != nil }
  var canRetryLocalSave: Bool { !status.localReadFailed }

  enum Notice: Equatable {
    case draft(String)
    case unsupported, voice
    case delivery(String)
    case attachment(String)
    case sync(String)
  }

  /// A decision needed to protect local data takes precedence over a retryable action.
  func notice(deliveryError: String?) -> Notice? {
    if let error, hasLocalFailure || status.conflictingRemote != nil { return .draft(error) }
    guard draft.document.isSupported else { return .unsupported }
    if let error { return .draft(error) }
    if voiceHasError { return .voice }
    if let deliveryError { return .delivery(deliveryError) }
    if let message = attachments.error { return .attachment(message) }
    return status.syncWarning.map(Notice.sync)
  }

  /// The send action inserts its clip before it finishes. Keep that clip in the voice tray.
  var containsOnlyFinishingRecording: Bool {
    guard case .uploaded(let fileID) = audioUpload, !attachments.hasAttachments else {
      return false
    }
    let parts = draft.document.trimmingWhitespace().parts
    guard parts.count == 1, let part = parts.first, part["type"]?.string == "voice",
      case .array(let clips) = part["clips"], clips.count == 1
    else { return false }
    return clips.first?["fileId"]?.string == fileID
  }
}

/// Rules derived from one draft's content, sync status, uploads and voice input. The composer
/// graph and its owner's synchronous accessors apply the same rules.
enum ComposerDraftRules {
  static func hasContent(
    _ draft: ComposerDraftSignals.Content, _ uploads: AttachmentDraftStore.Content
  ) -> Bool {
    hasContent(draft.document) || uploads.hasAttachments
  }

  static func hasContent(_ document: ChatDraftDocument) -> Bool {
    !document.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      || document.parts.contains { $0["type"]?.string != "text" }
  }

  static func canSend(
    _ draft: ComposerDraftSignals.Content, _ status: ComposerDraftStatus,
    _ uploads: AttachmentDraftStore.Content, _ voice: ComposerVoiceInputStore.Content?
  ) -> Bool {
    let document = draft.document
    let ids = Set(
      document.parts.compactMap { $0["type"]?.string == "file" ? $0["fileId"]?.string : nil })
    return document.isSupported && !status.localReadFailed && status.conflictingRemote == nil
      && (voice == nil || voice?.phase == .idle)
      && ids.isSubset(of: Set(uploads.uploaded.map(\.id)))
  }

  static func isDurable(
    persistent: Bool, _ status: ComposerDraftStatus, _ uploads: AttachmentDraftStore.Content
  ) -> Bool {
    persistent && status.localError == nil && uploads.importingCount == 0
      && !uploads.items.contains { if case .uploading = $0.state { true } else { false } }
  }

  static func canEditDocument(
    _ draft: ComposerDraftSignals.Content, _ status: ComposerDraftStatus
  ) -> Bool {
    !draft.closed && status.isForeground && draft.document.isSupported
      && !status.localReadFailed && status.conflictingRemote == nil
  }
}

/// One native editor's slice of the canonical draft: a text gap or a quoted feedback note.
struct ComposerEditorBlock: Identifiable, Equatable {
  let id: UUID
  let indices: Range<Int>
  let quote: String?
  let content: ChatDraftDocument
  var isFeedback: Bool { quote != nil }
  var hasParagraph: Bool {
    content.parts.contains(where: ComposerAttributedDocument.isInline)
  }
  var searchableRanges: [NSRange] {
    var result: [NSRange] = []
    var offset = 0
    var continuesText = false
    for part in content.parts {
      guard part["type"]?.string == "text", let text = part["text"]?.string else {
        continuesText = false
        if ComposerAttributedDocument.isInline(part) { offset += 1 }
        continue
      }
      let length = text.utf16.count
      if continuesText {
        result[result.count - 1].length += length
      } else {
        result.append(NSRange(location: offset, length: length))
      }
      offset += length
      continuesText = true
    }
    return result
  }
}

/// What the composer reads from the draft's graph.
extension ComposerDraftStore {
  var syncWarning: String? { signals.statusSnapshot.syncWarning }
  func dismissSyncWarning() {
    if syncWarning != nil { signals.updateStatus { $0.syncIssue = .dismissed } }
  }

  /// Dismiss the current failure episode together, leaving all unsent content intact.
  func dismissWriteNotice() {
    voice?.dismissError()
    if attachments.error != nil { attachments.error = nil }
    dismissSyncWarning()
  }

  var presentation: Computed<ComposerDraftPresentation> { signals.presentation }
  var currentPresentation: ComposerDraftPresentation { signals.currentPresentation }
  var unsentContent: Computed<Bool> { signals.unsentContent }
  var focusRequest: EditorFocusRequest? { signals.snapshot.focusRequest }
  var editorGeneration: UUID { signals.snapshot.generation }
  var editorBlocks: [EditorBlock] { signals.editorBlocks }
  var contextLabels: [String] { document.contextLabels }
  var hasContent: Bool { ComposerDraftRules.hasContent(signals.snapshot, attachments.snapshot) }
  var canSend: Bool {
    ComposerDraftRules.canSend(
      signals.snapshot, signals.statusSnapshot, attachments.snapshot, voice?.snapshot)
  }

  func requestEditorFocus(_ id: UUID) { signals.requestFocus(id) }

  func consumeFocusRequest(_ request: EditorFocusRequest) { signals.consumeFocus(request) }
}
