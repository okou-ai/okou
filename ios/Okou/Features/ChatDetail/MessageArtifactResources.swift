import CCState
import ChatData
import ChatDomain
import Foundation
import OSLog

/// One detail visit owns its metadata and keyed card reads, including cached failures.
@MainActor
final class MessageArtifactResources {
  private struct Key: Hashable {
    let artifact: ChatArtifact
    let size: ChatArtifacts.ThumbnailSize?
  }

  /// The workspace session's Store, which keeps this visit's artifact reads.
  let store: CCState.Store
  fileprivate let lifetime = CCState.State(true)
  private let service: ChatArtifacts
  private let webURL: URL
  private let appLinkHost =
    Bundle.main.object(forInfoDictionaryKey: "ConnectorCallbackHost") as? String
  private let didFail: @MainActor (Error) -> Void
  // Only idle retention is bounded. Mounted rows, active previews and unfinished reads own
  // their identities independently. The byte budget counts encoded thumbnail data, not RSS.
  private let cards = ArtifactReadCache<Key, MessageArtifactCardRead>(
    limit: 32, byteLimit: 16 * 1024 * 1024)
  private let details = ArtifactReadCache<ChatArtifact.Source, MessageArtifactDetailRead>(limit: 64)
  private var galleryLookups: [ChatArtifact: Task<ChatArtifactResolution, Error>] = [:]
  private var closed = false

  init(
    service: ChatArtifacts, webURL: URL, graph: CCState.Store,
    didFail: @escaping @MainActor (Error) -> Void
  ) {
    store = graph
    self.service = service
    self.webURL = webURL
    self.didFail = didFail
  }

  func detail(_ artifact: ChatArtifact) -> MessageArtifactDetailRead {
    if let read = details.lookup(artifact.id) { return read }
    let read = MessageArtifactDetailRead(artifact: artifact, service: service, owner: self)
    if !closed { details.insert(read, for: artifact.id) }
    return read
  }

  /// Remounted rows share a live read even after its idle cache entry was evicted.
  func card(_ artifact: ChatArtifact, thumbnail: Bool) -> MessageArtifactCardRead {
    card(artifact, size: thumbnail ? .standard : nil)
  }

  func card(
    _ artifact: ChatArtifact, size: ChatArtifacts.ThumbnailSize?
  ) -> MessageArtifactCardRead {
    let key = Key(artifact: artifact, size: size)
    if let existing = cards.lookup(key) { return existing }
    let read = MessageArtifactCardRead(owner: self, artifact: artifact, size: size)
    if !closed { cards.insert(read, for: key) }
    return read
  }

  fileprivate func charge(_ read: MessageArtifactCardRead, bytes: Int) {
    cards.charge(read, bytes: bytes)
  }

  // A lazy pager may not mount the next page until the drag starts. Start its
  // shared read here so that mounting it joins the same task, including errors.
  func prefetch(_ frames: some Sequence<MessageArtifactCardRead>) {
    guard !closed else { return }
    for frame in frames {
      do { _ = try store.get(frame.value) } catch { didFail(error) }
    }
  }

  func reduceMemory() {
    cards.releaseIdle()
    details.releaseIdle()
  }

  func retry(_ read: MessageArtifactCardRead) {
    guard !closed else { return }
    do { try read.retry(in: store) } catch { didFail(error) }
  }

  func refreshDetail(_ artifact: ChatArtifact) throws {
    guard !closed else { throw CancellationError() }
    try detail(artifact).refresh(in: store)
  }

  func prepareMetadata(_ artifact: ChatArtifact) async throws -> ChatArtifact {
    guard !closed else { throw CancellationError() }
    let read = detail(artifact)
    try await read.prepare(in: store)
    try Task.checkCancellation()
    guard !closed else { throw CancellationError() }
    // A memory warning may have evicted this read while it was in flight.
    return metadata(artifact, confirmed: read.confirmed)
  }

  func metadata(_ artifact: ChatArtifact) -> ChatArtifact {
    metadata(artifact, confirmed: details.lookup(artifact.id)?.confirmed)
  }

  private func metadata(_ artifact: ChatArtifact, confirmed: ChatArtifact?) -> ChatArtifact {
    guard let value = confirmed else { return artifact }
    return ChatArtifact(
      source: artifact.source, filename: value.filename, contentType: value.contentType,
      size: value.size, artifactKind: value.artifactKind, previewKind: value.previewKind,
      previewImageURL: value.previewImageURL, title: value.title ?? artifact.title)
  }

  /// The visit owns the lookup. A frame and strip may stop waiting independently.
  private func galleryLookup(_ artifact: ChatArtifact) -> Task<ChatArtifactResolution, Error> {
    if let pending = galleryLookups[artifact] { return pending }
    let lookup = Task { @MainActor [weak self, service] in
      defer { self?.galleryLookups[artifact] = nil }
      try Task.checkCancellation()
      return try await service.resolve(artifact)
    }
    galleryLookups[artifact] = lookup
    return lookup
  }

  private func thumbnail(_ artifact: ChatArtifact, size: ChatArtifacts.ThumbnailSize)
    async throws -> (ChatArtifact, Data?)
  {
    let resolved: ChatArtifact
    let file: ChatAttachmentFile?
    let contentURL: URL
    if let upload = service.uploadedFile(artifact) {
      resolved = artifact
      file = upload
      contentURL = upload.url
    } else {
      let resolution: ChatArtifactResolution
      if size != .standard, artifact.kind == .image || artifact.kind == .video {
        resolution = try await galleryLookup(artifact).value
      } else {
        resolution = try await service.resolve(artifact)
      }
      (resolved, file) = try await service.thumbnail(
        resolution, webURL: webURL, size: size, appLinkHost: appLinkHost)
      contentURL = resolution.contentURL
    }
    if let file,
      let image = await AttachmentFileImporter.shared.thumbnail(
        file.url, maximumPixelSize: size.maximumPixelSize, maximumWidth: size.maximumWidth)
    {
      return (resolved, image)
    }
    guard resolved.kind == .video, size != .galleryStrip else { return (resolved, nil) }
    // Frame extraction can reuse this card's grant. Opening the player still checks access afresh.
    try Task.checkCancellation()
    do {
      return (resolved, try await ArtifactVideoPoster.shared.thumbnail(contentURL))
    } catch {
      try Task.checkCancellation()
      if error is CancellationError { throw error }
      let failure = error as NSError
      Logger(subsystem: "ai.okou.ios", category: "Video")
        .warning(
          "event=video.poster.failed error_domain=\(failure.domain, privacy: .public) error_code=\(failure.code)"
        )
      return (resolved, nil)
    }
  }

  fileprivate func loadCard(_ resource: ChatArtifact, size: ChatArtifacts.ThumbnailSize?)
    async throws
    -> MessageArtifactStore.Card
  {
    // Refreshing file details must not download
    // every already displayed cover again. Each card has its own explicit retry.
    let artifact = try await prepareMetadata(resource)
    do {
      guard let size else {
        let resolved = try await service.resolve(artifact)
        return MessageArtifactStore.Card(artifact: resolved.artifact, thumbnail: nil)
      }
      let (resolved, image) = try await thumbnail(artifact, size: size)
      var data = image
      if data == nil, resolved.kind == .html {
        let page = try await service.resolve(resolved)
        let snapshot = await SitePreviewSnapshotter.shared.snapshot(page.contentURL)
        return MessageArtifactStore.Card(
          artifact: resolved, thumbnail: snapshot?.image, title: snapshot?.title)
      }
      if data == nil, resolved.hasCover {
        // A missing/unreadable optional document cover keeps the existing file glyph.
        // Authentication and force-upgrade errors still belong to the workspace gate.
        do {
          let (_, document) = try await service.download(
            resolved, maximumSize: 25 * 1024 * 1024)
          data = await AttachmentFileImporter.shared.documentCover(document.url)
        } catch {
          try Task.checkCancellation()
          if Self.blocksAccess(error) { throw error }
        }
      }
      return MessageArtifactStore.Card(artifact: resolved, thumbnail: data)
    } catch {
      if !closed, !Task.isCancelled { reportAccessFailure(error) }
      throw error
    }
  }

  fileprivate static func blocksAccess(_ error: Error) -> Bool {
    guard let status = (error as? APIClientError)?.statusCode else { return false }
    return status == 401 || status == 426
  }

  fileprivate func reportAccessFailure(_ error: Error) {
    if Self.blocksAccess(error) { didFail(error) }
  }

  func close() {
    guard !closed else { return }
    closed = true
    for lookup in galleryLookups.values { lookup.cancel() }
    galleryLookups.removeAll()
    details.close { $0.cancel() }
    cards.close { $0.cancel() }
    do { try store.set(lifetime, false) } catch { didFail(error) }
  }

}

/// One stable artifact identity shares a metadata request between its header, cover and sheet.
@MainActor
final class MessageArtifactDetailRead {
  private let artifact: ChatArtifact
  private let service: ChatArtifacts
  private weak var owner: MessageArtifactResources?
  private let revision = CCState.State(0)
  private var request: (id: UUID, task: Task<ChatArtifact, Error>)?
  private(set) var confirmed: ChatArtifact?

  fileprivate init(
    artifact: ChatArtifact, service: ChatArtifacts, owner: MessageArtifactResources
  ) {
    self.artifact = artifact
    self.service = service
    self.owner = owner
  }

  lazy var value = makeValue()

  private func makeValue() -> Computed<Task<ChatArtifact, Error>> {
    Computed { [weak self] get, options in
      guard let self, let owner, try get(owner.lifetime) else { throw CancellationError() }
      _ = try get(revision)
      let signal = options.signal
      let id = UUID()
      let task = Task { @MainActor [self, artifact, service] in
        do {
          try Task.checkCancellation()
          let result = try await service.detail(artifact)
          try Task.checkCancellation()
          try signal.checkCancellation()
          guard request?.id == id else { throw CancellationError() }
          confirmed = result
          return result
        } catch {
          if request?.id == id, !Task.isCancelled, !signal.isCancelled {
            self.owner?.reportAccessFailure(error)
          }
          throw error
        }
      }
      request = (id, task)
      signal.onCancel { task.cancel() }
      return task
    }
  }

  fileprivate func prepare(in store: CCState.Store) async throws {
    while let owner, try store.get(owner.lifetime) {
      try Task.checkCancellation()
      let task = try store.get(value)
      let id = request?.id
      let result = await task.result
      try Task.checkCancellation()
      guard try store.get(owner.lifetime) else { throw CancellationError() }
      if request?.id != id { continue }
      if case .failure(let error) = result, MessageArtifactResources.blocksAccess(error) {
        throw error
      }
      return
    }
    throw CancellationError()
  }

  fileprivate func refresh(in store: CCState.Store) throws {
    cancel()
    try store.set(reload)
  }

  private lazy var reload: Command<Void, Void> = {
    let revision = revision
    return Command { context in try context.set(revision, update: { $0 + 1 }) }
  }()

  fileprivate func cancel() {
    request?.task.cancel()
    request = nil
    confirmed = nil
  }

  isolated deinit { request?.task.cancel() }
}

/// A shared original Task; releasing one row's waiter does not cancel its other consumers.
@MainActor
final class MessageArtifactCardRead {
  private weak var owner: MessageArtifactResources?
  private let artifact: ChatArtifact
  private let size: ChatArtifacts.ThumbnailSize?
  private let revision = CCState.State(0)
  private let reload: Command<Void, Void>
  private var request: Task<MessageArtifactStore.Card, Error>?

  fileprivate init(
    owner: MessageArtifactResources, artifact: ChatArtifact, size: ChatArtifacts.ThumbnailSize?
  ) {
    self.owner = owner
    self.artifact = artifact
    self.size = size
    let revision = revision
    reload = Command { context in try context.set(revision, update: { $0 + 1 }) }
  }

  lazy var value = makeValue()

  private func makeValue() -> Computed<Task<MessageArtifactStore.Card, Error>> {
    Computed { [weak self] get, options in
      guard let self, let owner, try get(owner.lifetime) else { throw CancellationError() }
      _ = try get(revision)
      let signal = options.signal
      let task = Task { @MainActor [self, owner] in
        try Task.checkCancellation()
        let card = try await owner.loadCard(artifact, size: size)
        try Task.checkCancellation()
        try signal.checkCancellation()
        owner.charge(self, bytes: card.thumbnail?.count ?? 0)
        return card
      }
      request = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  fileprivate func retry(in store: CCState.Store) throws {
    cancel()
    try store.set(reload)
  }

  fileprivate func cancel() { request?.cancel() }
  isolated deinit { request?.cancel() }
}

/// Weak lookup keeps the same graph node discoverable while a consumer still owns it.
/// Only the small recency list keeps inactive results alive.
@MainActor
private final class ArtifactReadCache<Key: Hashable, Read: AnyObject> {
  private final class WeakRead {
    weak var value: Read?
    init(_ value: Read) { self.value = value }
  }

  private let limit: Int
  private let byteLimit: Int
  private var live: [Key: WeakRead] = [:]
  private var recent: [(read: Read, bytes: Int)] = []
  private var bytes = 0

  init(limit: Int, byteLimit: Int = .max) {
    self.limit = limit
    self.byteLimit = byteLimit
  }

  func lookup(_ key: Key) -> Read? {
    guard let read = live[key]?.value else { return nil }
    if let index = recent.firstIndex(where: { $0.read === read }) {
      let hit = recent.remove(at: index)
      recent.append(hit)
    }
    return read
  }

  func insert(_ read: Read, for key: Key) {
    live[key] = WeakRead(read)
    recent.append((read, 0))
    trim()
    if live.count > 2 * limit { live = live.filter { $0.value.value != nil } }
  }

  func charge(_ read: Read, bytes cost: Int) {
    // A read evicted while loading stays available to its consumers without refilling the cache.
    guard let index = recent.firstIndex(where: { $0.read === read }) else { return }
    bytes += cost - recent[index].bytes
    recent[index].bytes = cost
    trim()
  }

  private func trim() {
    while recent.count > limit || bytes > byteLimit {
      bytes -= recent.removeFirst().bytes
    }
  }

  func releaseIdle() {
    recent.removeAll()
    bytes = 0
    live = live.filter { $0.value.value != nil }
  }

  func close(_ cancel: (Read) -> Void) {
    for entry in live.values {
      if let read = entry.value { cancel(read) }
    }
    live.removeAll()
    releaseIdle()
  }
}
