import ChatDomain
import Foundation

/// Temporary, authorized addresses; never encoded into chat history or the durable cache.
public struct ChatArtifactResolution: Sendable {
  public let artifact: ChatArtifact
  public let contentURL: URL
  public let downloadURL: URL
  public let previewImageURL: URL?
  public let expiresAt: Date?
  /// Canonical identity supplied by the authority, including files reached through a reference.
  public var fileID: String?
  public internal(set) var voiceDurationSeconds: TimeInterval?
  public internal(set) var downloadAllowed = true
}

/// Read-only artifact access through the existing API and credential-free storage transport.
public struct ChatArtifacts: Sendable {
  private let client: APIClient
  private let files = ChatFileCache()
  public var apiURL: URL { client.baseURL }
  init(client: APIClient) { self.client = client }

  public struct Mention: Decodable, Sendable {
    public struct Source: Decodable, Sendable {
      public let title: String?
    }
    public let id: String
    public let title: String
    public let sourceChatThread: Source
  }

  /// The thread authorizes the project on the server. A move during a read must not leak
  /// the destination project's candidates into the still-visible source menu.
  public func mentions(threadID: String, projectID: String, keyword: String) async throws
    -> [Mention]
  {
    struct Response: Decodable, Sendable {
      let projectId: String?
      let artifacts: [Mention]
    }
    guard keyword.utf16.count <= 500 else { return [] }
    let query = keyword.isEmpty ? [] : [URLQueryItem(name: "keyword", value: keyword)]
    let result: Response = try await client.request(
      "/api/chat-threads/\(threadID)/artifact-mention-candidates", query: query)
    try Task.checkCancellation()
    guard result.projectId == projectID else { return [] }
    return result.artifacts
  }

  /// Read the resource named in the message, preserving the clicked fragment for navigation.
  public func detail(_ artifact: ChatArtifact) async throws -> ChatArtifact {
    let link: String
    switch artifact.source {
    case .reference(let reference, _): link = "/artifacts/\(reference)"
    case .file(let id):
      guard
        var components = URLComponents(
          url: apiURL.appending(path: "api/web/file-url"), resolvingAgainstBaseURL: false)
      else { throw APIClientError.invalidURL }
      components.queryItems = [URLQueryItem(name: "file_id", value: id)]
      guard let url = components.string else { throw APIClientError.invalidURL }
      link = url
    case .hostedSite(let url), .publishedSite(let url), .published(let url):
      link = url.absoluteString
    }
    do {
      let response: Detail = try await client.request(
        "/api/artifacts/by-url", query: [URLQueryItem(name: "url", value: link)])
      let kind = response.preview.kind
      let hosted = kind == "website" || kind == "presentation-html"
      return ChatArtifact(
        source: artifact.source, filename: response.filename, contentType: response.contentType,
        size: response.size,
        artifactKind: kind == "website" ? "hosted-site" : (hosted ? kind : nil),
        previewKind: hosted ? .html : ChatArtifact.Kind(rawValue: kind),
        previewImageURL: response.preview.imageURL)
    } catch let error as APIClientError where error.statusCode == 404 {
      // A published link can have no owned catalog entry; its content reader still decides access.
      return artifact
    }
  }

  public func resolve(_ artifact: ChatArtifact) async throws -> ChatArtifactResolution {
    switch artifact.source {
    case .reference(let reference, let fragment):
      let response: ReferenceResponse = try await client.request(
        "/api/artifact-references/\(reference)")
      var components = URLComponents(url: response.url, resolvingAgainstBaseURL: false)
      if !fragment.isEmpty { components?.fragment = fragment }
      guard let contentURL = components?.url else { throw APIClientError.invalidURL }
      return ChatArtifactResolution(
        artifact: ChatArtifact(
          source: artifact.source, filename: response.filename, contentType: response.contentType,
          size: artifact.size, artifactKind: artifact.artifactKind,
          previewKind: artifact.previewKind, previewImageURL: artifact.previewImageURL),
        contentURL: contentURL, downloadURL: response.downloadUrl,
        previewImageURL: response.previewImageUrl, expiresAt: response.expiresAt,
        fileID: response.target?.kind == "file" ? response.target?.id : nil,
        downloadAllowed: response.downloadAllowed ?? true)
    case .file(let id):
      let response: FileResponse = try await client.request(
        "/api/web/file-url", query: [URLQueryItem(name: "file_id", value: id)])
      return ChatArtifactResolution(
        artifact: artifact, contentURL: response.url, downloadURL: response.downloadUrl,
        previewImageURL: response.previewImageUrl, expiresAt: response.expiresAt, fileID: id,
        voiceDurationSeconds: response.voiceDurationSeconds)
    case .hostedSite(let url):
      guard let hostname = url.host, let slug = hostname.split(separator: ".").first,
        let source = URLComponents(url: url, resolvingAgainstBaseURL: false)
      else { throw APIClientError.invalidURL }
      let response: SitePreviewResponse = try await client.request(
        "/api/host/sites/\(slug)/preview", query: [URLQueryItem(name: "hostname", value: hostname)])
      var contentURL = url
      if response.expiresAt != nil {
        guard var preview = URLComponents(url: response.url, resolvingAgainstBaseURL: false) else {
          throw APIClientError.invalidURL
        }
        preview.percentEncodedPath = source.percentEncodedPath
        preview.percentEncodedQuery = source.percentEncodedQuery
        preview.percentEncodedFragment = source.percentEncodedFragment
        guard let resolved = preview.url else { throw APIClientError.invalidURL }
        contentURL = resolved
      }
      return ChatArtifactResolution(
        artifact: artifact, contentURL: contentURL, downloadURL: contentURL,
        previewImageURL: response.previewImageUrl, expiresAt: response.expiresAt)
    case .publishedSite(let url), .published(let url):
      return ChatArtifactResolution(
        artifact: artifact, contentURL: url, downloadURL: url, previewImageURL: nil, expiresAt: nil)
    }
  }

  public func download(_ artifact: ChatArtifact, maximumSize: Int = ChatAttachment.maximumSize)
    async throws -> (ChatArtifact, ChatAttachmentFile)
  {
    try Task.checkCancellation()
    if let file = files.file(for: artifact.id, uploadedOnly: true) {
      try checkSize(file, maximumSize: maximumSize)
      return (artifact, file)
    }
    let resolved = try await resolve(artifact)
    return try await download(resolved, maximumSize: maximumSize)
  }

  /// Consume the authorization already obtained by the preview; renew only on a rejected signature.
  public func download(
    _ resolution: ChatArtifactResolution, maximumSize: Int = ChatAttachment.maximumSize
  ) async throws -> (ChatArtifact, ChatAttachmentFile) {
    let (resolved, file) = try await readFile(
      resolution, maximumSize: maximumSize, allowPreviewOnly: false)
    guard let file else { throw URLError(.dataLengthExceedsMaximum) }
    return (resolved.artifact, file)
  }

  /// A refreshed signature can change the grant. The viewer must use the returned permission.
  /// A nil file means the preview exceeded its size limit, even after a signature refresh.
  public func previewFile(_ resolution: ChatArtifactResolution, maximumSize: Int) async throws
    -> (ChatArtifactResolution, ChatAttachmentFile?)
  {
    try await readFile(resolution, maximumSize: maximumSize, allowPreviewOnly: true)
  }

  private func readFile(
    _ resolution: ChatArtifactResolution, maximumSize: Int, allowPreviewOnly: Bool
  ) async throws -> (ChatArtifactResolution, ChatAttachmentFile?) {
    var resolved = resolution
    for attempt in 0...1 {
      try Task.checkCancellation()
      guard resolved.downloadAllowed || allowPreviewOnly else {
        throw APIClientError.downloadFailed(status: 403)
      }
      let key: ChatArtifact.Source?
      switch resolved.artifact.source {
      case .hostedSite: key = nil  // A website can be republished at the same address.
      default: key = resolved.fileID.map(ChatArtifact.Source.file) ?? resolved.artifact.id
      }
      do {
        if resolved.downloadAllowed, let key, let cached = files.file(for: key) {
          try checkSize(cached, maximumSize: maximumSize)
          return (resolved, cached)
        }
        // A preview grant never populates the workspace's shareable file cache.
        if !resolved.downloadAllowed {
          let file = try await download(
            resolved.contentURL, filename: resolved.artifact.filename, maximumSize: maximumSize)
          return (resolved, file)
        }
        let file = try await download(
          resolved.downloadURL, filename: resolved.artifact.filename, maximumSize: maximumSize,
          attachmentID: resolved.fileID)
        try Task.checkCancellation()
        if let key { files.insert(file, for: key) }
        return (resolved, file)
      } catch let error as URLError where error.code == .dataLengthExceedsMaximum {
        return (resolved, nil)
      } catch let error as APIClientError {
        guard case .downloadFailed(let status) = error,
          attempt == 0, [401, 403].contains(status), resolved.artifact.source.requiresAuthorization
        else { throw error }
        // Renew once through the authority, rather than reusing an expired storage signature.
        resolved = try await resolve(resolved.artifact)
      }
    }
    throw APIClientError.invalidResponse
  }

  public enum ThumbnailSize: Hashable, Sendable {
    case standard, galleryStrip, galleryFrame
    case galleryPage(width: Int)

    public static func frame(for ratio: CGFloat?) -> Self {
      guard let ratio, ratio > 0, ratio < 640.0 / 2048 else { return .galleryFrame }
      return .galleryPage(width: max(1, min(640, Int(8192 * ratio))))
    }

    public var maximumWidth: Int? {
      switch self {
      case .galleryStrip: 128
      case .galleryPage(let width): width
      case .standard, .galleryFrame: nil
      }
    }

    public var maximumPixelSize: Int {
      switch self {
      case .standard: 800
      case .galleryPage: 8192
      case .galleryFrame, .galleryStrip: 2048
      }
    }
  }

  public func thumbnail(
    _ artifact: ChatArtifact, webURL: URL, size: ThumbnailSize = .standard
  ) async throws -> (ChatArtifact, ChatAttachmentFile?) {
    try Task.checkCancellation()
    if let file = uploadedFile(artifact) { return (artifact, file) }
    return try await thumbnail(resolve(artifact), webURL: webURL, size: size)
  }

  /// Share only the initial authorization. Each rendition downloads and renews independently.
  public func thumbnail(
    _ resolution: ChatArtifactResolution, webURL: URL, size: ThumbnailSize,
    appLinkHost: String? = nil
  ) async throws -> (ChatArtifact, ChatAttachmentFile?) {
    var resolved = resolution
    for attempt in 0...1 {
      try Task.checkCancellation()
      let artifact = resolved.artifact
      let key = resolved.fileID.map(ChatArtifact.Source.file) ?? artifact.id
      if resolved.downloadAllowed, artifact.kind == .image, let cached = files.file(for: key) {
        return (artifact, cached)
      }
      let url: URL
      var cover = resolved.previewImageURL ?? artifact.previewImageURL
      if size != .standard, let preview = cover,
        ChatArtifactReference.isImageSelfReference(
          preview, artifact: artifact, webURL: webURL, appLinkHost: appLinkHost)
      {
        cover = nil
      }
      if let preview = cover {
        if let source = ChatArtifactReference.parse(
          preview.absoluteString, webURL: webURL, apiURL: apiURL)
        {
          url = try await resolve(source).contentURL
        } else {
          // This URL came from the authenticated authority, not from message markup.
          url = preview
        }
      } else if artifact.kind == .image {
        url = resolved.contentURL
      } else {
        return (artifact, nil)
      }
      do {
        let previewURL = ChatArtifactReference.galleryImageURL(
          url, contentType: cover == nil ? artifact.contentType : nil,
          webURL: webURL, size: size)
        // A transformed response must never satisfy a later request for the original.
        let isOriginal =
          resolved.downloadAllowed && cover == nil && artifact.kind == .image && previewURL == url
        let file = try await download(
          previewURL, filename: isOriginal ? artifact.filename : "thumbnail",
          maximumSize: 20 * 1024 * 1024, attachmentID: isOriginal ? resolved.fileID : nil)
        try Task.checkCancellation()
        if isOriginal { files.insert(file, for: key) }
        return (artifact, file)
      } catch let error as APIClientError {
        guard case .downloadFailed(let status) = error,
          attempt == 0, [401, 403].contains(status), artifact.source.requiresAuthorization
        else { throw error }
        try Task.checkCancellation()
        resolved = try await resolve(artifact)
      }
    }
    throw APIClientError.invalidResponse
  }

  /// Only bytes selected on this device may open without another remote authorization lookup.
  public func uploadedFile(_ artifact: ChatArtifact) -> ChatAttachmentFile? {
    files.file(for: artifact.id, uploadedOnly: true)
  }

  /// A previously downloaded original can only be reused after fresh authorization.
  public func cachedVideo(_ resolution: ChatArtifactResolution) -> ChatAttachmentFile? {
    guard resolution.downloadAllowed, let id = resolution.fileID else { return nil }
    return files.file(for: .file(id))
  }

  func retainUpload(_ file: ChatAttachmentFile, attachment: ChatAttachment) {
    let artifact = ChatArtifact(
      source: .file(attachment.id), filename: attachment.filename,
      contentType: attachment.contentType)
    files.insert(file, for: artifact.id, uploadedKind: artifact.kind)
  }

  public func closeFileCache() { files.close() }

  private func checkSize(_ file: ChatAttachmentFile, maximumSize: Int) throws {
    if file.size > maximumSize { throw URLError(.dataLengthExceedsMaximum) }
  }

  private func download(
    _ url: URL, filename: String, maximumSize: Int, attachmentID: String? = nil
  ) async throws
    -> ChatAttachmentFile
  {
    let temporary = try await client.downloadAttachmentBytes(url, maximumSize: maximumSize)
    defer { try? FileManager.default.removeItem(at: temporary) }
    return try ChatAttachmentFile.adopt(
      temporary, filename: filename, originalAttachmentID: attachmentID)
  }

  private struct ReferenceResponse: Decodable, Sendable {
    let url: URL
    let downloadUrl: URL
    let downloadAllowed: Bool?
    let filename: String
    let contentType: String
    let previewImageUrl: URL?
    let expiresAt: Date?
    let target: Target?

    struct Target: Decodable, Sendable {
      let kind: String
      let id: String
    }
  }
  private struct FileResponse: Decodable, Sendable {
    let url: URL
    let downloadUrl: URL
    let voiceDurationSeconds: TimeInterval?
    let previewImageUrl: URL?
    let expiresAt: Date?
  }
  private struct SitePreviewResponse: Decodable, Sendable {
    let url: URL
    let expiresAt: Date?
    let previewImageUrl: URL?
  }
  private struct Detail: Decodable, Sendable {
    let filename: String
    let contentType: String
    let size: Int?
    let preview: Preview
    struct Preview: Decodable, Sendable {
      let kind: String
      let thumbnailUrl: URL?
      let posterUrl: URL?
      let coverUrl: URL?
      var imageURL: URL? {
        switch kind {
        case "image": thumbnailUrl
        case "video": posterUrl
        case "website", "presentation-html", "html": coverUrl
        default: nil
        }
      }
    }
  }
}

extension ChatArtifact.Source {
  fileprivate var requiresAuthorization: Bool {
    switch self {
    case .reference, .file, .hostedSite: true
    case .publishedSite, .published: false
    }
  }
}
