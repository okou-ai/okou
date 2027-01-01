import CCState
import ChatData
import ChatDomain
import Foundation
import SwiftUI

/// One composer owns device persistence, canonical draft hydration and a serialized save loop.
/// Like the web composer, its draft, upload and voice state live in one CCState graph: SwiftUI
/// reads `presentation` through CCStateSwiftUI, and actions use the synchronous accessors.
@MainActor
final class ComposerDraftStore {
  private static let liveInterval = Duration.milliseconds(150)
  private static let saveInterval = Duration.milliseconds(500)
  private let lifecycleTasks: LifecycleTasks

  var text: String {
    get { document.text }
    set {
      guard !closed, newValue != document.text else { return }
      document.replaceText(newValue)
      changed()
    }
  }
  typealias EditorBlock = ComposerEditorBlock

  struct EditorFocusRequest: Equatable {
    let id = UUID()
    let blockID: UUID
  }

  /// The workspace session's Store, which keeps this composer's graph values.
  let store: CCState.Store
  let signals: ComposerDraftSignals
  let mentionSearch: ComposerMentionSearch

  private func resetEditors(with document: ChatDraftDocument) {
    editor.dismissMentions()
    editor.workflows.dismiss()
    signals.resetEditors(with: document)
  }

  @discardableResult func addFeedback(_ selection: ChatFeedbackSelection) -> UUID? {
    guard let id = signals.addFeedback(selection) else { return nil }
    changed()
    return id
  }

  func editBlock(_ id: UUID, text: String) {
    guard !closed, let block = editorBlocks.first(where: { $0.id == id }),
      block.content.text != text
    else { return }
    var content = block.content
    content.replaceText(text)
    editBlock(id, document: content)
  }

  func editBlock(_ id: UUID, document content: ChatDraftDocument) {
    if signals.editBlock(id, document: content) { changed() }
  }

  func removeFeedback(_ id: UUID) {
    guard !closed, editorBlocks.contains(where: { $0.id == id }) else { return }
    let focusedID = editor.prepareForFeedbackRemoval(id)
    if signals.removeFeedback(id, focusedID: focusedID, keepingNote: preservesFeedbackNotes) {
      changed()
    }
  }

  private(set) var document: ChatDraftDocument {
    get { signals.snapshot.document }
    set { signals.replaceDocument(newValue) }
  }
  let attachments: AttachmentDraftStore
  let editor: ComposerEditor
  let voice: ComposerVoiceInputStore?
  let voicePlayback: VoiceClipPlayback
  private var consumedVoiceID: UUID?
  var canEditVoice: Bool { canEditDocument }
  private var canEditDocument: Bool {
    ComposerDraftRules.canEditDocument(signals.snapshot, signals.statusSnapshot)
  }

  var error: String? { localError ?? syncError }
  var hasLocalFailure: Bool { localError != nil }
  var canRetryLocalSave: Bool { !localReadFailed }
  func retryLocalSave() { persist() }
  private var localReadFailed: Bool {
    get { signals.statusSnapshot.localReadFailed }
    set { signals.updateStatus { $0.localReadFailed = newValue } }
  }
  private var localError: String? {
    get { signals.statusSnapshot.localError }
    set { signals.updateStatus { $0.localError = newValue } }
  }
  private var syncError: String? {
    get { signals.statusSnapshot.syncError }
    set { signals.updateStatus { $0.syncError = newValue } }
  }
  private let syncSleep: @Sendable (Duration) async throws -> Void
  private(set) var conflictingRemote: ComposerDraft? {
    get { signals.statusSnapshot.conflictingRemote }
    set { signals.updateStatus { $0.conflictingRemote = newValue } }
  }
  var isDurable: Bool {
    ComposerDraftRules.isDurable(
      persistent: storage != nil, signals.statusSnapshot, attachments.snapshot)
  }
  func loadIfNeeded() {
    guard syncTask == nil, signals.statusSnapshot.syncIssue == nil,
      !reads.canReuse(baseline?.sync)
    else { return }
    requestSync()
  }

  func requestSync() { startSync(autosave: false) }

  func setScenePhase(_ phase: ScenePhase) {
    guard !closed else { return }
    let active = phase == .active
    if !active {
      voicePlayback.stop()
      let pendingStart = voice?.isWaitingToStartCapture == true
      if pendingStart ? phase == .background : isForeground { voice?.suspend() }
    }
    guard isForeground != active else { return }
    isForeground = active
    if active {
      voice?.resumePendingStart()
      // Resume pending writes, including clears owned by a different cached composer.
      if dirty || submitted?.accepted == true || reads.requiresRead { requestSync() }
    } else {
      persist()
      debounceTask?.cancel()
      debounceTask = nil
      // A cancelled task can finish after the next foreground sync has started.
      syncGeneration = UUID()
      if syncTask != nil { reads.invalidate() }
      syncTask?.cancel()
      syncTask = nil
    }
  }
  private let target: ChatDraftTarget
  private let preservesFeedbackNotes: Bool
  private let repository: ChatDraftRepository?
  private let storage: ChatDraftStorage?
  private let didFail: @MainActor (Error) -> Void
  private var metadata: [ComposerDraft.DraftAttachment] = []
  private var baseline: ComposerDraft?
  // A submission owns the signed baseline until it is cleared or replaced. While dirty,
  // the editor holds independent input, never an edit of that submitted document.
  private var submitted: SubmittedDraft?
  var hasLiveDraft: Bool { baseline?.sync != nil }
  private var dirty = false {
    didSet {
      if !dirty, signals.statusSnapshot.hasPendingSyncIssue {
        signals.updateStatus { $0.syncIssue = nil }
      }
    }
  }
  private var reads = ComposerDraftReads()
  private var readDuration = Duration.zero
  private var sendingDraft = false

  private var cleared = false
  private var revision = 0
  private var applying = false
  private var closed: Bool { signals.snapshot.closed }
  private(set) var isForeground: Bool {
    get { signals.statusSnapshot.isForeground }
    set { signals.updateStatus { $0.isForeground = newValue } }
  }
  private var syncGeneration = UUID()
  private var debounceTask: Task<Void, Never>?
  private var syncTask: Task<Void, Never>?

  init(
    target: ChatDraftTarget, commands: ChatCommands, graph: CCState.Store,
    repository: ChatDraftRepository? = nil,
    storage: ChatDraftStorage? = nil, localDraft: LocalRead? = nil,
    voiceStorage: VoiceDraftStorage? = nil,
    didFail: @escaping @MainActor (Error) -> Void,
    voiceCapture: (any VoiceAudioCapture)? = nil,
    syncSleep: @escaping @Sendable (Duration) async throws -> Void = {
      try await Task.sleep(for: $0)
    },
    lifecycleTasks: LifecycleTasks? = nil, preservesFeedbackNotes: Bool = false
  ) {
    let lifecycleTasks = lifecycleTasks ?? LifecycleTasks()
    self.lifecycleTasks = lifecycleTasks
    self.syncSleep = syncSleep
    self.target = target
    self.preservesFeedbackNotes = preservesFeedbackNotes
    self.repository = repository
    self.storage = storage
    self.didFail = didFail
    let store = graph
    self.store = store
    mentionSearch = ComposerMentionSearch(store: store, commands: commands)
    editor = ComposerEditor(graph: store)
    voicePlayback = VoiceClipPlayback(artifacts: commands.artifacts)
    let resolvedVoiceStorage =
      voiceStorage ?? (target == .unassigned ? nil : storage?.voiceDraft(for: target))
    let voice = resolvedVoiceStorage.map {
      ComposerVoiceInputStore(
        client: commands.voiceInput, storage: $0,
        capture: voiceCapture ?? NativeVoiceAudioCapture(), store: store,
        lifecycleTasks: lifecycleTasks, didRequireUpgrade: didFail)
    }
    self.voice = voice
    let attachments = AttachmentDraftStore(commands: commands, store: store, didFail: didFail)
    self.attachments = attachments
    signals = ComposerDraftSignals(store: store, uploads: attachments.value, voice: voice?.value)
    do {
      // A successful read with no file is final, just like a decoded record or a read error.
      let restored = localDraft ?? LocalRead { try storage?.load(target.key, as: LocalRecord.self) }
      if let saved = try restored.get() {
        resetEditors(with: saved.value.draftUserMessage ?? ChatDraftDocument())
        if let options = saved.creation { signals.setCreation(options) }
        metadata = saved.value.draftAttachments ?? []
        baseline = saved.baseline
        submitted = saved.submitted
        dirty = saved.dirty
        cleared = saved.cleared
        consumedVoiceID = saved.consumedVoiceID
        attachments.restore(saved.files)
      }
    } catch {
      localReadFailed = true
      localError =
        "Cannot restore the device draft. Clear it explicitly to start again. "
        + error.localizedDescription
      didFail(error)
    }
    voice?.composer = self
    attachments.didChange = { [weak self] in self?.changed() }
    attachments.replaceReference = { [weak self] fileID, replacement in
      guard let self else { return }
      document.parts = document.parts.compactMap { part in
        guard part["type"]?.string == "file", part["fileId"]?.string == fileID else { return part }
        return replacement.map(ComposerDraft.filePart)
      }
      metadata.removeAll { $0.id == fileID }
    }
  }

  var value: ComposerDraft {
    ComposerDraft(
      persisting: document, files: attachments.savedItems.compactMap(\.uploaded), metadata: metadata
    )
  }

  private func changed() {
    guard !closed, !applying else { return }
    revision += 1
    dirty = true
    if hasContent { cleared = false }
    persist()
    guard isForeground, !sendingDraft else { return }
    let live = baseline?.sync != nil
    if live, debounceTask != nil || syncTask != nil { return }
    debounceTask?.cancel()
    debounceTask = Task { [weak self] in
      do { try await Task.sleep(for: live ? Self.liveInterval : Self.saveInterval) } catch {
        return
      }
      guard let self, !Task.isCancelled else { return }
      debounceTask = nil
      if dirty { startSync(autosave: true) }
    }
    if let debounceTask { lifecycleTasks.track(debounceTask) }
  }

  /// The task and its settings stay on this device; only the template syncs with the draft.
  func setCreation(_ options: ChatCreationOptions) {
    guard canEditDocument, options != signals.snapshot.creation else { return }
    signals.setCreation(options)
    persist()
  }

  /// One template at a time, chosen together with the task it belongs to.
  func setTemplate(_ template: MessageJSON?, creation: ChatCreationOptions) {
    guard canEditDocument else { return }
    editor.commitComposition()
    signals.replaceTemplates(with: template, creation: creation)
    changed()
  }

  private func persist() {
    guard !closed, !localReadFailed else { return }
    do {
      try storage?.save(
        LocalRecord(
          value: value, files: attachments.savedItems,
          baseline: baseline, dirty: dirty, cleared: cleared,
          consumedVoiceID: consumedVoiceID, submitted: submitted,
          creation: signals.snapshot.creation), key: target.key)
      localError = nil
    } catch {
      localError = "Cannot save this draft on the device. " + error.localizedDescription
      didFail(error)
    }
  }

  func prependSuggestion(_ suggestion: ComposerDraft) async throws {
    await synchronize()
    try Task.checkCancellation()
    guard canEditDocument, signals.statusSnapshot.syncIssue == nil, error == nil else {
      throw ChatError.composerUnavailable
    }
    resetEditors(with: try prepending(suggestion))
    changed()
  }

  private func prepending(_ draft: ComposerDraft) throws -> ChatDraftDocument {
    guard let incoming = draft.draftUserMessage, incoming.isSupported else {
      throw ChatError.composerUnavailable
    }
    let existing = value
    let files = existing.draftAttachments ?? []
    let existingIDs = Set(files.map(\.id))
    let added = (draft.draftAttachments ?? []).filter { !existingIDs.contains($0.id) }
    let referenced = Set(
      incoming.parts.compactMap { $0["type"]?.string == "file" ? $0["fileId"]?.string : nil })
    guard referenced.isSubset(of: Set((files + added).map(\.id))) else {
      throw ChatError.composerUnavailable
    }
    let merged = try (existing.draftUserMessage ?? ChatDraftDocument()).prependingSuggestion(
      incoming)
    try attachments.appendRemoteFiles(added)
    metadata = files + added
    return merged
  }

  /// The competing draft becomes the next editing base. Keep the local input below it.
  private func joinIndependentInput(to remote: ComposerDraft) throws {
    guard remote.draftUserMessage != nil else { return }
    let combined = try prepending(remote)
    if combined.parts.allSatisfy({ $0["type"]?.string == "text" }) {
      document = combined
    } else {
      resetEditors(with: combined)
    }
  }

  private static func feedbackHeaders(in document: ChatDraftDocument) -> [MessageJSON] {
    document.parts.compactMap { part in
      guard part["type"]?.string == "feedback", case .object(var header) = part else { return nil }
      header.removeValue(forKey: "note")
      return .object(header)
    }
  }

  /// Applies a live remote snapshot while preserving mounted editors, focus and
  /// already-validated attachments whenever quote boundaries stay the same.
  private func applyLiveRemote(_ remote: ComposerDraft) {
    let newDocument = remote.draftUserMessage ?? ChatDraftDocument()
    let keepEditors =
      document.isSupported == newDocument.isSupported
      && Self.feedbackHeaders(in: document) == Self.feedbackHeaders(in: newDocument)
    applying = true
    metadata = remote.draftAttachments ?? []
    if keepEditors {
      document = newDocument
    } else {
      resetEditors(with: newDocument)
    }
    cleared = false
    attachments.reconcileRemote(remote)
    applying = false
  }

  private func apply(_ remote: ComposerDraft) {
    applying = true
    metadata = remote.draftAttachments ?? []
    resetEditors(with: remote.draftUserMessage ?? ChatDraftDocument())
    cleared = false
    attachments.restoreRemote(remote)
    applying = false
  }

  func useRemote() {
    guard let remote = conflictingRemote else { return }
    revision += 1
    apply(remote)
    baseline = remote
    submitted = nil
    dirty = false
    conflictingRemote = nil
    syncError = nil
    persist()
  }

  func keepLocal() {
    guard let remote = conflictingRemote else { return }
    baseline = remote
    submitted = nil
    conflictingRemote = nil
    syncError = nil
    changed()
  }

  func clear(submitting eventID: String? = nil) {
    guard !closed else { return }
    if let voice, voice.phase != .idle {
      voice.suspend()
      let task = Task { await voice.discard() }
      lifecycleTasks.track(task)
    }
    // Native focus callbacks must finish while their editor generation is still current.
    editor.dismissKeyboard()
    localReadFailed = false
    cleared = true
    applying = true
    signals.setCreation(ChatCreationOptions())
    resetEditors(with: ChatDraftDocument())
    metadata = []
    attachments.reset()
    applying = false
    if let conflictingRemote {
      baseline = conflictingRemote
      submitted = nil
    }
    conflictingRemote = nil
    if let eventID, case .thread = target, hasLiveDraft || baseline == nil {
      // The pending bubble owns the input. An empty editor is not an autosave.
      revision += 1
      dirty = false
      submitted = hasLiveDraft ? SubmittedDraft(eventID: eventID) : nil
      persist()
      return
    }
    changed()
  }

  func move(to destination: ComposerDraftStore) {
    destination.applying = true
    destination.signals.setCreation(signals.snapshot.creation)
    destination.metadata = value.draftAttachments ?? []
    destination.resetEditors(with: value.draftUserMessage ?? ChatDraftDocument())
    attachments.moveReadyFiles(to: destination.attachments)
    destination.applying = false
    destination.changed()
    clear()
  }

  func close(discardingDraft: Bool = false) {
    guard !closed else { return }
    voice?.suspend()
    voicePlayback.stop()
    if !discardingDraft { persist() }
    editor.dismissKeyboard()
    if discardingDraft {
      document = ChatDraftDocument()
      metadata = []
      baseline = nil
      conflictingRemote = nil
      if let voice {
        let task = Task { await voice.discard() }
        lifecycleTasks.track(task)
      }
    }
    mentionSearch.close()
    signals.close()
    debounceTask?.cancel()
    syncTask?.cancel()
    attachments.close(preserveFiles: storage != nil && !discardingDraft)
  }

  private func report(_ failure: Error) {
    didFail(failure)
    if (failure as? URLError)?.code == .cancelled { return }
    let status = (failure as? APIClientError)?.statusCode
    guard status != 401, status != 426 else { return }
    let pending = dirty
    signals.updateStatus {
      if $0.syncIssue != .dismissed { $0.syncIssue = pending ? .unsaved : .refresh }
    }
  }
}

extension ComposerDraftStore {
  func insertVoiceClip(_ fileID: String, recordingID: UUID) {
    guard consumedVoiceID != recordingID else { return }
    consumedVoiceID = recordingID
    document.appendVoiceClip(fileID)
    changed()
  }

  func removeVoiceClips() {
    guard !closed, !document.voiceClipIDs.isEmpty else { return }
    voicePlayback.stop()
    document.removeVoiceClips()
    changed()
  }
}

extension ComposerDraftStore {
  func confirmSubmission(in eventIDs: Set<String>) {
    guard !closed, !dirty, let submitted, !submitted.accepted, eventIDs.contains(submitted.eventID)
    else { return }
    self.submitted?.accepted = true
    persist()
    startSync(autosave: true)
  }

  private func clearSubmittedDraft(
    _ repository: ChatDraftRepository, threadID: String, base: DraftSnapshot, eventID: String
  ) async throws {
    let result = try await repository.clearSubmittedDraft(threadID: threadID, base: base)
    try Task.checkCancellation()
    guard !closed else { return }
    if submitted?.eventID == eventID, !dirty || !result.refresh { submitted = nil }
    if result.refresh {
      reads.invalidate()
    } else {
      var empty = ComposerDraft()
      empty.sync = result.sync
      baseline = empty
      reads.confirm(result.sync)
    }
    persist()
  }

  func remoteDraftChanged(_ version: DraftVersion?) {
    reads.invalidate(version)
    if reads.requiresRead, syncTask == nil { requestSync() }
  }

  func recoverDraftSubscription() {
    // Offline edits (including clears) may predate the first successful GET.
    if dirty || baseline != nil || submitted?.accepted == true
      || signals.statusSnapshot.syncIssue != nil
    {
      remoteDraftChanged(nil)
    }
  }

  func beginDraftSubmission() {
    if let baseline, baseline.sync == nil { return }
    sendingDraft = true
    reads = ComposerDraftReads()
    debounceTask?.cancel()
    debounceTask = nil
  }

  func finishDraftSubmission(accepted: Bool) async {
    guard sendingDraft else { return }
    defer {
      sendingDraft = false
      requestSync()
    }
    await syncTask?.value
    guard !closed, let repository else { return }
    do {
      let previous: ComposerDraft
      if let baseline { previous = baseline } else { previous = try await repository.load(target) }
      try Task.checkCancellation()
      guard !closed, let base = previous.sync else { return }
      if accepted {
        if !hasContent { dirty = false }
        let result = try await repository.commit(
          ComposerDraft(), to: target, base: base, sent: true)
        try Task.checkCancellation()
        guard !closed else { return }
        if !result.refresh {
          var empty = ComposerDraft()
          empty.sync = result.sync
          baseline = empty
        }
      }
      persist()
    } catch {
      report(error)
    }
  }
  /// Reconciles a confirmed read without replacing concurrent local edits or imports.
  private func reconcileRemote(_ remote: ComposerDraft, startedRevision: Int) -> Bool {
    if remote.sync != nil {
      if dirty, ComposerDraftReads.needsChoice(base: baseline, remote: remote, local: value) {
        conflictingRemote = remote
        syncError = "This draft changed on another device. Choose which draft to keep."
        persist()
        return false
      }
      conflictingRemote = nil
      if !dirty && startedRevision == revision {
        guard editor.view?.markedTextRange == nil, attachments.importingCount == 0,
          !attachments.savedItems.contains(where: { $0.uploaded == nil })
        else { return false }
        var content = remote
        content.sync = nil
        if content != value {
          applyLiveRemote(content)
        }
      }
      return true
    }
    if dirty {
      // The API has no conditional writes. Refuse a known changed snapshot on reconnect;
      // overlapping writes after this read still follow the API's last-writer semantics.
      let changedElsewhere = baseline.map { $0 != remote } ?? (remote != ComposerDraft())
      if changedElsewhere && remote != value
        && (baseline != nil || startedRevision == revision)
      {
        conflictingRemote = remote
        syncError = "This draft changed on another device. Choose which draft to keep."
        persist()
        return false
      }
    } else if startedRevision == revision {
      if cleared && remote != value {
        conflictingRemote = remote
        syncError =
          "A draft appeared after this device cleared it. Choose which draft to keep."
        persist()
        return false
      }
      // Providers can still be preparing their file. Preserve that action
      // through the same conflict path as interrupted local attachments.
      if revision == 0 && attachments.importingCount == 0
        && !attachments.savedItems.contains(where: { $0.uploaded == nil })
      {
        if remote != value { apply(remote) }
      } else if remote != baseline && remote != value {
        conflictingRemote = remote
        syncError = "This draft changed on another device. Choose which draft to keep."
        persist()
        return false
      }
    }
    return true
  }

  func synchronize() async { await startSync(autosave: false)?.value }

  @discardableResult
  private func startSync(autosave: Bool) -> Task<Void, Never>? {
    guard !sendingDraft, !closed, !Task.isCancelled, !localReadFailed, let repository else {
      return nil
    }
    guard isForeground else {
      reads.invalidate()
      return nil
    }
    debounceTask?.cancel()
    debounceTask = nil
    if let syncTask {
      // An explicit refresh during a direct write must still reach the server.
      if !autosave, reads.canReuse(baseline?.sync) { reads.invalidate() }
      return syncTask
    }
    let generation = syncGeneration
    let task = Task { [weak self] in
      guard let self else { return }
      defer {
        if syncGeneration == generation {
          syncTask = nil
          if reads.requiresRead && !sendingDraft { requestSync() }
        }
      }
      guard !Task.isCancelled, !closed, !sendingDraft else { return }
      await runSync(repository, autosave: autosave)
    }
    lifecycleTasks.track(task)
    syncTask = task
    return task
  }

  private var canReuseSnapshot: Bool {
    // Keep read-before-write on links slower than the regular draft save interval.
    reads.canReuse(baseline?.sync) && readDuration <= Self.saveInterval
      && editor.view?.markedTextRange == nil && attachments.importingCount == 0
      && !attachments.savedItems.contains(where: { $0.uploaded == nil })
  }

  private func readDraft(_ repository: ChatDraftRepository) async throws -> Bool {
    let startedRevision = revision
    reads = ComposerDraftReads()
    let started = ContinuousClock.now
    let remote = try await ChatRead.perform("composer draft") { try await repository.load(target) }
    try Task.checkCancellation()
    guard !closed, !sendingDraft else { return false }
    readDuration = started.duration(to: .now)
    // A successful preflight GET does not confirm the pending write.
    if signals.statusSnapshot.syncIssue == .refresh { signals.updateStatus { $0.syncIssue = nil } }
    if submitted != nil, let sync = remote.sync {
      if sync.signature == baseline?.sync?.signature {
        reads.confirm(sync)
        return true
      }
      if dirty {
        guard editor.view?.markedTextRange == nil else { return false }
        do {
          try joinIndependentInput(to: remote)
        } catch {
          conflictingRemote = remote
          syncError = "This draft changed on another device. Choose which draft to keep."
          return false
        }
        baseline = remote
        submitted = nil
        reads.confirm(sync)
        persist()
        return true
      }
    }
    // A different version belongs to the editor, even when its text is identical.
    let editorRevision = submitted == nil ? startedRevision : revision
    submitted = nil
    guard reconcileRemote(remote, startedRevision: editorRevision) else { return false }
    // A live editor's edits must be computed against the document it actually displayed.
    if !dirty || baseline?.sync == nil || remote.sync == nil { baseline = remote }
    if !dirty, let snapshot = remote.sync { reads.confirm(snapshot) }
    return true
  }

  private func runSync(_ repository: ChatDraftRepository, autosave: Bool) async {
    var readFirst = !autosave
    repeat {
      do {
        if readFirst || !canReuseSnapshot {
          guard try await readDraft(repository) else { return }
          try Task.checkCancellation()
        }
        readFirst = false
        guard !closed, !sendingDraft else { return }
        if !dirty, let submitted, submitted.accepted, let base = baseline?.sync,
          case .thread(let id) = target
        {
          try await clearSubmittedDraft(
            repository, threadID: id, base: base, eventID: submitted.eventID)
          try Task.checkCancellation()
          continue
        }
        guard document.isSupported else {
          syncError = "This draft contains content this app cannot edit. Open it on the web."
          persist()
          return
        }
        guard dirty else {
          syncError = nil
          persist()
          return
        }
        try await saveCurrentDraft(repository)
        try Task.checkCancellation()
        guard !closed, !sendingDraft else { return }
        if dirty && canReuseSnapshot {
          // Replacing the preflight GET must not turn a burst of typing into back-to-back
          // writes. Coalesce new edits for the last read's round trip, at least one input tick.
          try await syncSleep(max(Self.liveInterval, readDuration))
          try Task.checkCancellation()
          guard !closed, !sendingDraft else { return }
        }
      } catch is CancellationError { return } catch let missing as UnavailableChatThread {
        guard !closed, !Task.isCancelled else { return }
        reads.forgetConfirmation()
        didFail(missing)
        return
      } catch {
        guard !closed, !Task.isCancelled else { return }
        reads.forgetConfirmation()
        persist()
        report(error)
        return
      }
    } while dirty || reads.requiresRead || submitted?.accepted == true
  }

  private func saveCurrentDraft(_ repository: ChatDraftRepository) async throws {
    let sentRevision = revision
    var sent = value
    if let base = baseline?.sync {
      let replacement = submitted?.eventID
      let result: DraftReceipt
      if replacement != nil, case .thread(let id) = target {
        result = try await repository.replaceSubmittedDraft(sent, threadID: id, base: base)
      } else {
        result = try await repository.commit(sent, to: target, base: base, sent: false)
      }
      try Task.checkCancellation()
      guard !closed else { return }
      if let replacement {
        // A stale conditional write committed nothing. Keep the local edit and its base.
        if result.refresh {
          reads.invalidate()
          return
        }
        if submitted?.eventID == replacement { submitted = nil }
      }
      guard result.sync.epoch == base.epoch else {
        // This PUT was rejected. Only a GET can pair the next epoch with its content.
        reads.invalidate()
        if sentRevision == revision { dirty = false }
        persist()
        return
      }
      sent.sync = result.sync
      if result.refresh { reads.invalidate() } else { reads.confirm(result.sync) }
    } else {
      try await repository.save(sent, to: target)
    }
    try Task.checkCancellation()
    guard !closed else { return }
    baseline = sent
    if sentRevision == revision { dirty = false }
    conflictingRemote = nil
    syncError = nil
    persist()
  }
}
