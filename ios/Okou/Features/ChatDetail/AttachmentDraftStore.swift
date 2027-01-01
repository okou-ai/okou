import CCState
import ChatData
import ChatDomain
import Foundation
import Photos
import PhotosUI
import SwiftUI

/// Upload state lives in the owning composer's graph, so its send rules and views read one source.
@MainActor
final class AttachmentDraftStore {
  typealias Item = ComposerAttachment
  typealias UploadState = ComposerAttachment.UploadState

  struct SavedItem: Codable, Equatable {
    let file: ImportedAttachmentFile
    let uploaded: ChatAttachment?
  }
  /// What views and the composer's derivations read.
  struct Content: Equatable {
    var inputID = UUID()
    var items: [Item] = []
    var importingCount = 0
    var error: String?

    var uploadError: String? {
      for item in items {
        if case .failed(let message?, .upload) = item.state { return message }
      }
      return nil
    }

    var hasAttachments: Bool { !items.isEmpty || importingCount > 0 }
    var isReady: Bool {
      importingCount == 0
        && items.allSatisfy {
          if case .ready = $0.state { return true }
          return false
        }
    }
    var uploaded: [ChatAttachment] {
      items.compactMap { if case .ready(let file) = $0.state { file } else { nil } }
    }
  }

  var replaceReference: (@MainActor (String, ChatAttachment?) -> Void)?
  var didChange: (@MainActor () -> Void)?
  private(set) var inputID: UUID {
    get { snapshot.inputID }
    set { update { $0.inputID = newValue } }
  }
  private(set) var items: [Item] {
    get { snapshot.items }
    set { update { $0.items = newValue } }
  }
  var savedItems: [SavedItem] {
    items.map { item in
      let uploaded: ChatAttachment?
      switch item.state {
      case .ready(let file), .checking(let file): uploaded = file
      default: uploaded = remoteFiles[item.id]
      }
      return SavedItem(file: item.file, uploaded: uploaded)
    }
  }

  func restore(_ saved: [SavedItem]) {
    for task in uploads.values { task.cancel() }
    uploads.removeAll()
    remoteFiles.removeAll()
    items = saved.map { saved in
      let item = Item(
        file: saved.file,
        state: saved.uploaded.map(UploadState.checking)
          ?? .failed("Upload interrupted. Retry, or remove this file and select it again."))
      if let uploaded = saved.uploaded { remoteFiles[item.id] = uploaded }
      return item
    }
    for item in items { validateRemote(item) }
  }

  func restoreRemote(_ draft: ComposerDraft) {
    let parts = draft.draftUserMessage?.parts ?? []
    let ids = Set(parts.compactMap { $0["type"]?.string == "file" ? $0["fileId"]?.string : nil })
    let metadata = draft.draftAttachments ?? []
    let saved = Self.remoteFiles(metadata.filter { ids.contains($0.id) })
    reset()
    restore(saved)
    if !ids.isSubset(of: Set(saved.compactMap { $0.uploaded?.id })) {
      error = "Some draft files have no recoverable metadata. Open this draft on the web."
    }
  }

  /// Reconciles remote attachments in place without replacing `inputID` or re-validating
  /// unchanged files, keeping mounted editors and ready attachment chips stable.
  func reconcileRemote(_ draft: ComposerDraft) {
    let parts = draft.draftUserMessage?.parts ?? []
    let ids = Set(parts.compactMap { $0["type"]?.string == "file" ? $0["fileId"]?.string : nil })
    let metadata = draft.draftAttachments ?? []
    let saved = Self.remoteFiles(metadata.filter { ids.contains($0.id) })
    var reusable: [String: [Item]] = [:]
    for item in items {
      let fileID: String?
      switch item.state {
      case .ready(let file), .checking(let file): fileID = file.id
      default: fileID = remoteFiles[item.id]?.id
      }
      if let fileID { reusable[fileID, default: []].append(item) }
    }
    var nextItems: [Item] = []
    var keptIDs: Set<UUID> = []
    var addedItems: [Item] = []
    for entry in saved {
      guard let uploaded = entry.uploaded else { continue }
      if var group = reusable[uploaded.id], !group.isEmpty {
        let existing = group.removeFirst()
        reusable[uploaded.id] = group
        nextItems.append(existing)
        keptIDs.insert(existing.id)
      } else {
        let item = Item(file: entry.file, state: .checking(uploaded))
        nextItems.append(item)
        addedItems.append(item)
        remoteFiles[item.id] = uploaded
      }
    }
    for item in items where !keptIDs.contains(item.id) {
      uploads.removeValue(forKey: item.id)?.cancel()
      remoteFiles.removeValue(forKey: item.id)
      item.file.remove()
    }
    for task in imports.values { task.cancel() }
    imports.removeAll()
    let nextError: String? =
      ids.isSubset(of: Set(saved.compactMap { $0.uploaded?.id }))
      ? nil
      : "Some draft files have no recoverable metadata. Open this draft on the web."
    if nextItems != items || importingCount != 0 || error != nextError {
      update { content in
        content.items = nextItems
        content.importingCount = 0
        content.error = nextError
      }
    }
    for item in addedItems { validateRemote(item) }
  }

  private static func remoteFiles(_ files: [ComposerDraft.DraftAttachment]) -> [SavedItem] {
    files.compactMap { file in
      guard let url = URL(string: file.url), !url.isFileURL else { return nil }
      return SavedItem(
        file: ImportedAttachmentFile(
          url: url, filename: file.filename, contentType: file.contentType, size: file.size,
          thumbnail: nil),
        uploaded: file.attachment)
    }
  }

  /// New suggestion files can be validated alongside the user's ongoing imports.
  func appendRemoteFiles(_ files: [ComposerDraft.DraftAttachment]) throws {
    let saved = Self.remoteFiles(files)
    guard saved.count == files.count else { throw ChatError.composerUnavailable }
    for entry in saved {
      guard let file = entry.uploaded else { continue }
      let item = Item(file: entry.file, state: .checking(file))
      items.append(item)
      remoteFiles[item.id] = file
      validateRemote(item)
    }
  }

  private func validateRemote(_ item: Item) {
    guard uploads[item.id] == nil else { return }
    let file: ChatAttachment
    switch item.state {
    case .ready(let value), .checking(let value): file = value
    default: return
    }
    uploads[item.id] = Task { [weak self] in
      guard let self else { return }
      defer { finishAttachmentTask(item.id) }
      do {
        try await commands.validateAttachment(file.id)
        try Task.checkCancellation()
        guard !closed else { return }
        update(item.id, .ready(file))
      } catch {
        guard !closed, !Task.isCancelled else { return }
        if (error as? APIClientError)?.statusCode == 404 {
          let local = await AttachmentFileImporter.shared.canUpload(item.file)
          guard !closed, !Task.isCancelled else { return }
          update(
            item.id,
            local
              ? .failed(
                String(
                  localized: "File unavailable. Retry to upload it again.",
                  table: "AttachmentRecovery"))
              : .unavailable)
          return
        }
        let message =
          "Cannot restore \(item.file.filename). " + ChatRequestFailure.message(for: error)
        update(item.id, .failed(message, recovery: .validate))
        didFail(error)
      }
    }
  }
  private(set) var importingCount: Int {
    get { snapshot.importingCount }
    set { update { $0.importingCount = newValue } }
  }
  var error: String? {
    get { snapshot.error }
    set { update { $0.error = newValue } }
  }
  private let commands: ChatCommands
  private let didFail: @MainActor (Error) -> Void
  private var uploads: [UUID: Task<Void, Never>] = [:]
  private var imports: [UUID: Task<Void, Never>] = [:]
  private var closed = false
  private var remoteFiles: [UUID: ChatAttachment] = [:]
  private let store: CCState.Store
  private let content: CCState.State<Content>
  /// Upload state for the composer's derivations and SwiftUI readers.
  let value: Computed<Content>

  init(
    commands: ChatCommands, store: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.commands = commands
    self.didFail = didFail
    self.store = store
    let content = CCState.State(Content())
    self.content = content
    value = Computed { get in try get(content) }
  }

  var snapshot: Content {
    do { return try store.get(content) } catch {
      preconditionFailure("Cannot read the attachment graph: \(error)")
    }
  }
  var hasAttachments: Bool { snapshot.hasAttachments }
  var isReady: Bool { snapshot.isReady }
  var uploaded: [ChatAttachment] { snapshot.uploaded }

  func importFiles(_ urls: [URL], fromInbox inbox: ShareInbox? = nil) {
    startImport {
      for url in urls {
        try Task.checkCancellation()
        do {
          let file = try await AttachmentFileImporter.shared.copy(url)
          if let inbox, !Task.isCancelled, !self.closed {
            do { try inbox.discard(url) } catch { self.report(error) }
          }
          self.add(file)
        } catch { self.report(error) }
      }
    }
  }

  func importPhotos(_ photos: [PhotosPickerItem]) {
    startImport {
      for photo in photos {
        try Task.checkCancellation()
        do {
          guard let file = try await photo.loadTransferable(type: ImportedAttachmentFile.self)
          else {
            throw ChatError.invalidContract(
              "This photo or video could not be loaded. Select it again.")
          }
          self.add(file)
        } catch { self.report(error) }
      }
    }
  }

  /// Photos and videos picked from the "Add to chat" strip, in the order they were picked.
  func importLibraryAssets(_ assets: [PHAsset]) {
    startImport {
      for asset in assets {
        try Task.checkCancellation()
        do {
          let file = try await RecentPhotoLibrary.attachment(for: asset)
          self.add(file)
        } catch { self.report(error) }
      }
    }
  }

  func importPastedImages(_ providers: [NSItemProvider]) {
    startImport {
      for provider in providers {
        try Task.checkCancellation()
        do {
          let file = try await AttachmentFileImporter.image(from: provider)
          self.add(file)
        } catch { self.report(error) }
      }
    }
  }

  private func startImport(_ operation: @escaping @MainActor () async throws -> Void) {
    guard !closed else { return }
    let id = UUID()
    importingCount += 1
    imports[id] = Task { [weak self] in
      guard let self else { return }
      defer {
        if imports.removeValue(forKey: id) != nil { importingCount -= 1 }
      }
      do { try await operation() } catch { report(error) }
    }
  }

  private func add(_ file: ImportedAttachmentFile) {
    guard !closed, !Task.isCancelled else {
      file.remove()
      return
    }
    items.append(Item(file: file))
    didChange?()
    startUploads()
  }

  private func finishAttachmentTask(_ id: UUID) {
    guard uploads.removeValue(forKey: id) != nil else { return }
    startUploads()
  }

  private func startUploads() {
    guard !closed else { return }
    for item in items where uploads.count < 3 {
      guard uploads[item.id] == nil else { continue }
      guard case .waiting = item.state else { continue }
      guard item.file.url.isFileURL else { continue }
      update(item.id, .uploading(0))
      uploads[item.id] = Task { [weak self] in
        guard let self else { return }
        defer { finishAttachmentTask(item.id) }
        do {
          let readable = await AttachmentFileImporter.shared.canUpload(item.file)
          guard !closed, !Task.isCancelled else { return }
          guard readable else {
            update(item.id, .unavailable)
            return
          }
          let uploaded = try await commands.uploadAttachment(
            file: item.file.url, filename: item.file.filename, contentType: item.file.contentType
          ) { [weak self] fraction in
            Task { @MainActor [weak self] in
              guard let self, let current = items.first(where: { $0.id == item.id }),
                case .uploading = current.state
              else { return }
              update(item.id, .uploading(fraction))
            }
          }
          try Task.checkCancellation()
          if let old = remoteFiles.removeValue(forKey: item.id) {
            replaceReference?(old.id, uploaded)
          }
          update(item.id, .ready(uploaded))
        } catch {
          guard !Task.isCancelled, !closed else { return }
          let readable = await AttachmentFileImporter.shared.canUpload(item.file)
          guard !Task.isCancelled, !closed else { return }
          let message =
            error is URLError
            ? String(localized: "Couldn’t upload attachment.")
            : ChatRequestFailure.message(for: error)
          update(item.id, readable ? .failed(message) : .unavailable)
          didFail(error)
        }
      }
    }
  }

  func dismissNotice() {
    guard error != nil || snapshot.uploadError != nil else { return }
    update { content in
      content.error = nil
      for index in content.items.indices {
        if case .failed(_, .upload) = content.items[index].state {
          content.items[index].state = .failed(nil)
        }
      }
    }
  }

  func retry(_ id: UUID) {
    guard uploads[id] == nil, let item = items.first(where: { $0.id == id }),
      case .failed(_, let recovery) = item.state, recovery != .chooseAgain
    else { return }
    if recovery == .validate, let file = remoteFiles[id] {
      update(id, .checking(file))
      validateRemote(Item(id: item.id, file: item.file, state: .checking(file)))
      return
    }
    update(id, .waiting)
    startUploads()
  }

  func remove(_ id: UUID) {
    let fileID: String? = items.first(where: { $0.id == id }).flatMap {
      switch $0.state {
      case .ready(let file), .checking(let file): return file.id
      default: break
      }
      return remoteFiles[id]?.id
    }
    remoteFiles[id] = nil
    uploads.removeValue(forKey: id)?.cancel()
    items.first(where: { $0.id == id })?.file.remove()
    items.removeAll { $0.id == id }
    if let fileID { replaceReference?(fileID, nil) }
    didChange?()
    startUploads()
  }

  func moveReadyFiles(to destination: AttachmentDraftStore) {
    guard isReady, !closed else { return }
    destination.items.append(contentsOf: items)
    destination.remoteFiles.merge(remoteFiles) { current, _ in current }
    items.removeAll()
    remoteFiles.removeAll()
    destination.didChange?()
    didChange?()
  }

  func reset() {
    // A native text paste can finish asynchronously too. Replacing the input
    // detaches its binding when this draft is reset after sending or switching drafts.
    inputID = UUID()
    for task in imports.values { task.cancel() }
    for task in uploads.values { task.cancel() }
    imports.removeAll()
    uploads.removeAll()
    remoteFiles.removeAll()
    importingCount = 0
    for item in items { item.file.remove() }
    items.removeAll()
    error = nil
    didChange?()
  }

  func close(preserveFiles: Bool = false) {
    closed = true
    if preserveFiles {
      for task in imports.values { task.cancel() }
      for task in uploads.values { task.cancel() }
      imports.removeAll()
      uploads.removeAll()
      importingCount = 0
      items.removeAll()
    } else {
      reset()
    }
  }

  func report(_ failure: Error) {
    guard !closed, !Task.isCancelled, (failure as? CocoaError)?.code != .userCancelled else {
      return
    }
    error = ChatRequestFailure.message(for: failure)
    didFail(failure)
  }

  private func update(_ id: UUID, _ state: UploadState) {
    guard !closed, let index = items.firstIndex(where: { $0.id == id }) else { return }
    let previous = savedItems
    items[index].state = state
    if previous != savedItems { didChange?() }
  }

  private func update(_ mutation: (inout Content) -> Void) {
    do {
      try store.set(
        content,
        update: { previous in
          var next = previous
          mutation(&next)
          return next
        })
    } catch { preconditionFailure("Cannot update the attachment graph: \(error)") }
  }
}
