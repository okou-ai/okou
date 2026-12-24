import CCState
import ChatData
import ChatDomain
import Foundation

/// A presentation owns its original preview and independent, explicitly requested share read.
@MainActor
final class MessageArtifactPreviewRead: Identifiable {
  struct Content: Sendable {
    let artifact: ChatArtifact
    let images: [ChatArtifact]
    var file: ChatAttachmentFile?
    var contentURL: URL?
    var htmlExpiresAt: Date?
    var text: ArtifactTextContent?
    var zipArchive: ArtifactZipArchive?
    var zipLimit: ArtifactZipLimit?
    var downloadAllowed = true

    func image(_ direction: Int) -> ChatArtifact? {
      guard let index = images.firstIndex(where: { $0.id == artifact.id }),
        images.indices.contains(index + direction)
      else { return nil }
      return images[index + direction]
    }
  }

  let id = UUID()
  let galleryID: UUID
  let artifact: ChatArtifact
  let images: [ChatArtifact]
  let group: MessageArtifactGroup?
  let thumbnail: Data?
  let loadsMetadata: Bool
  let renewedHTMLSignature: Bool
  let store: CCState.Store
  let reads: MessageArtifactResources
  let detail: MessageArtifactDetailRead
  private let service: ChatArtifacts
  private let markdown: MessageMarkdownCache
  private let uploadedFile: ChatAttachmentFile?
  private let webURL: URL
  private let didFail: @MainActor (Error) -> Void
  private let lifetime = CCState.State(true)
  private let downloadRevision = CCState.State(0)
  private let requestDownload: Command<Void, Void>
  private var previewTask: Task<Content, Error>?
  private var downloadTask: Task<ChatAttachmentFile?, Error>?
  private var closed = false

  init(
    galleryID: UUID, artifact: ChatArtifact, images: [ChatArtifact], group: MessageArtifactGroup?,
    thumbnail: Data?,
    renewedHTMLSignature: Bool, reads: MessageArtifactResources, service: ChatArtifacts,
    markdown: MessageMarkdownCache, webURL: URL, didFail: @escaping @MainActor (Error) -> Void
  ) {
    self.galleryID = galleryID
    self.artifact = artifact
    self.images = images
    self.group = group
    self.thumbnail = thumbnail
    self.renewedHTMLSignature = renewedHTMLSignature
    self.reads = reads
    detail = reads.detail(artifact)
    self.service = service
    self.markdown = markdown
    self.webURL = webURL
    self.didFail = didFail
    store = reads.store
    uploadedFile = service.uploadedFile(artifact)
    if case .file = artifact.source, artifact.kind == .video {
      // The attachment already identifies the player. Only its playback grant is needed.
      loadsMetadata = false
    } else {
      loadsMetadata = uploadedFile == nil || artifact.kind != .image || group != nil
    }
    let downloadRevision = downloadRevision
    requestDownload = Command { context in
      try context.set(downloadRevision, update: { $0 + 1 })
    }
  }

  lazy var value = makeValue()
  lazy var download = makeDownload()

  private func makeValue() -> Computed<Task<Content, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(lifetime) else { throw CancellationError() }
      let signal = options.signal
      let task = Task { @MainActor [self] in
        let content = try await load()
        try Task.checkCancellation()
        try signal.checkCancellation()
        guard !closed else { throw CancellationError() }
        return content
      }
      previewTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  private func makeDownload() -> Computed<Task<ChatAttachmentFile?, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed, try get(lifetime) else { throw CancellationError() }
      let requested = try get(downloadRevision) > 0
      let signal = options.signal
      let task = Task.immediate { @MainActor [self] in
        do {
          try Task.checkCancellation()
          guard requested else { return nil as ChatAttachmentFile? }
          // Preview rejection (including its 2 MiB text limit) never gates full-file sharing.
          let (_, file) = try await service.download(reads.metadata(artifact))
          try Task.checkCancellation()
          try signal.checkCancellation()
          guard !closed else { throw CancellationError() }
          return file
        } catch {
          if !closed, !Task.isCancelled, !signal.isCancelled { reportAccessFailure(error) }
          throw error
        }
      }
      downloadTask = task
      signal.onCancel { task.cancel() }
      return task
    }
  }

  private func load() async throws -> Content {
    try Task.checkCancellation()
    if !loadsMetadata, let uploadedFile {
      return Content(
        artifact: artifact, images: knownImages, file: uploadedFile,
        contentURL: artifact.kind == .video ? uploadedFile.url : nil)
    }
    let prepared = loadsMetadata ? try await reads.prepareMetadata(artifact) : artifact
    try Task.checkCancellation()
    do {
      return try await loadAuthorizedContent(prepared)
    } catch {
      // Metadata reports its own access failures; report only this presentation's content I/O.
      if !closed, !Task.isCancelled { reportAccessFailure(error) }
      throw error
    }
  }

  private var knownImages: [ChatArtifact] {
    images.map(reads.metadata).filter { $0.kind == .image }
  }

  /// Keep the pager mounted while the next original loads. A transcript only has an
  /// ordered set of pages after its first authorized read has resolved the sources.
  var pendingImageStack: Content? {
    guard let group, artifact.kind == .image else { return nil }
    if case .transcript(_, let sources) = group, !sources.isEmpty { return nil }
    return Content(artifact: artifact, images: knownImages)
  }

  private func loadAuthorizedContent(_ prepared: ChatArtifact) async throws -> Content {
    let resolved = try await service.resolve(prepared)
    try Task.checkCancellation()
    var group = knownImages
    if resolved.artifact.kind == .image, case .transcript(_, let sources)? = self.group,
      !sources.isEmpty
    {
      group = []
      var seen = Set<ChatArtifact.Source>()
      for source in sources {
        let content = await markdown.content(for: source)
        try Task.checkCancellation()
        let resources = MessageArtifactBody.resources(content) {
          ChatArtifactReference.parse($0, webURL: webURL, apiURL: service.apiURL)
        }
        for resource in resources where seen.insert(resource.id).inserted {
          var candidate = reads.metadata(resource)
          if candidate.kind == .file {
            candidate = try await reads.prepareMetadata(resource)
            try Task.checkCancellation()
          }
          if candidate.kind == .image { group.append(candidate) }
        }
      }
    }
    if resolved.artifact.kind == .html {
      return Content(
        artifact: resolved.artifact, images: group, contentURL: resolved.contentURL,
        htmlExpiresAt: resolved.expiresAt)
    }
    if resolved.artifact.kind == .video {
      let file = service.cachedVideo(resolved)
      return Content(
        artifact: resolved.artifact, images: group, file: file,
        contentURL: file?.url ?? resolved.contentURL, downloadAllowed: resolved.downloadAllowed)
    }
    let kind = resolved.artifact.kind
    if kind == .zip {
      return try await loadArchive(resolved, images: group)
    }
    let isText = [.markdown, .text, .json, .csv].contains(kind)
    let (downloaded, file) = try await service.download(
      resolved, maximumSize: isText ? 2 * 1024 * 1024 : ChatAttachment.maximumSize)
    let text = isText ? try await ArtifactTextReader.shared.read(file, kind: kind) : nil
    try Task.checkCancellation()
    return Content(artifact: downloaded, images: group, file: file, text: text)
  }

  private func loadArchive(_ resolved: ChatArtifactResolution, images: [ChatArtifact]) async throws
    -> Content
  {
    let limit = ArtifactZipReader.maximumBytes
    var content = Content(
      artifact: resolved.artifact, images: images, downloadAllowed: resolved.downloadAllowed)
    do {
      if let size = resolved.artifact.size, size > limit { throw ArtifactZipLimit.archiveTooLarge }
      let (access, file) = try await service.previewArchive(resolved, maximumSize: limit)
      content = Content(
        artifact: access.artifact, images: images, downloadAllowed: access.downloadAllowed)
      var archive = try await ArtifactZipReader.shared.readArchive(at: file.url)
      archive.previewFile = file
      content.zipArchive = archive
      if access.downloadAllowed { content.file = file }
    } catch let reason as ArtifactZipLimit {
      content.zipLimit = reason
    } catch let error as URLError where error.code == .dataLengthExceedsMaximum {
      content.zipLimit = .archiveTooLarge
    }
    return content
  }

  func start() throws {
    guard !closed else { throw CancellationError() }
    _ = try store.get(value)
  }

  func downloadForSharing(retry: Bool = false) throws {
    guard !closed else { throw CancellationError() }
    if try store.get(downloadRevision) == 0 || retry {
      downloadTask?.cancel()
      try store.set(requestDownload)
    }
    _ = try store.get(download)
  }

  private func reportAccessFailure(_ error: Error) {
    if let status = (error as? APIClientError)?.statusCode, [401, 426].contains(status) {
      didFail(error)
    }
  }

  func close() {
    guard !closed else { return }
    closed = true
    previewTask?.cancel()
    downloadTask?.cancel()
    previewTask = nil
    downloadTask = nil
    do { try store.set(lifetime, false) } catch { didFail(error) }
  }

  isolated deinit {
    previewTask?.cancel()
    downloadTask?.cancel()
  }
}
