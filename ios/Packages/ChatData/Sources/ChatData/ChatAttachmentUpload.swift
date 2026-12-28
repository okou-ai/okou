import ChatDomain
import Foundation
import Synchronization

public struct ChatAttachment: Codable, Equatable, Sendable {
  public static let maximumSize = 1024 * 1024 * 1024
  /// Artifact downloads keep `maximumSize`; chat attachment uploads use this smaller cap.
  public static let maximumUploadSize = 512 * 1024 * 1024
  public let id: String
  public let filename: String
  public let contentType: String
  public let size: Int
  public let url: String?

  public init(id: String, filename: String, contentType: String, size: Int, url: String? = nil) {
    self.id = id
    self.filename = filename
    self.contentType = contentType
    self.size = size
    self.url = url
  }
}

struct ChatAttachmentUpload {
  let client: APIClient
  // The last retry starts with fresh storage URLs and sends every part once.
  private struct RestartUpload: Error { let delay: Duration }
  private static let retryDelays = [500, 1_000, 1_500, 2_500]

  func upload(
    file: URL, filename: String, contentType: String, requirePrivate: Bool = false,
    progress: @escaping @Sendable (Double) -> Void
  ) async throws -> ChatAttachment {
    let values = try file.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
    guard values.isRegularFile == true, let size = values.fileSize else {
      throw ChatError.invalidContract("The selected file could not be read. Select it again.")
    }
    guard size <= ChatAttachment.maximumUploadSize else {
      throw ChatError.invalidContract("File too large (max 512 MB).")
    }
    let request = PrepareBody(
      filename: filename, contentType: contentType, size: size,
      requirePrivateArtifact: requirePrivate ? true : nil,
      multipart: size >= 5 * 1024 * 1024 ? true : nil)
    do {
      return try await transfer(file, request, restart: false, progress: progress)
    } catch let restart as RestartUpload {
      try await Task.sleep(for: restart.delay)
      try Task.checkCancellation()
      progress(0)
      return try await transfer(file, request, restart: true, progress: progress)
    }
  }

  private func transfer(
    _ file: URL, _ request: PrepareBody, restart: Bool,
    progress: @escaping @Sendable (Double) -> Void
  ) async throws -> ChatAttachment {
    try Task.checkCancellation()
    let size = request.size
    let body = try JSONEncoder().encode(request)
    let prepared: PreparedUpload
    if request.requirePrivateArtifact == true {
      prepared = try await client.request(
        "/api/uploads/prepare/private", method: "POST", body: body)
    } else {
      prepared = try await client.request("/api/uploads/prepare", method: "POST", body: body)
    }
    if let multipart = prepared.multipart {
      do {
        try await uploadParts(
          multipart, source: (file, size), contentType: prepared.contentType, restart: restart,
          progress: progress)
        try Task.checkCancellation()
      } catch {
        // Cancellation must not prevent cleanup of an allocated multipart upload.
        let body = try JSONEncoder().encode(
          AbortMultipart(id: prepared.id, filename: prepared.filename, uploadId: multipart.uploadId)
        )
        _ = await Task {
          try? await client.data(
            "/api/uploads/multipart/abort", method: "POST", body: body)
        }.value
        throw error
      }
      // A lost completion response can still mean that storage committed the file.
      let completed: CompletedMultipart = try await client.request(
        "/api/uploads/multipart/complete", method: "POST",
        body: JSONEncoder().encode(
          CompleteMultipart(
            id: prepared.id, filename: prepared.filename,
            uploadId: multipart.uploadId, partCount: multipart.parts.count)))
      return ChatAttachment(
        id: completed.id, filename: prepared.filename,
        contentType: prepared.contentType, size: size, url: completed.url)
    }
    guard let url = prepared.uploadUrl, let headers = prepared.uploadHeaders else {
      throw APIClientError.incompatibleData
    }
    guard size < 5 * 1024 * 1024 else { throw APIClientError.incompatibleData }
    let data = try Data(contentsOf: file)
    guard data.count == size else {
      throw ChatError.invalidContract("The selected file could not be read. Select it again.")
    }
    try await uploadPart(
      data, to: url,
      headers: headers.merging(["Content-Type": prepared.contentType]) { signed, _ in signed },
      restart: restart, progress: progress)
    try Task.checkCancellation()
    let completed: CompletedUpload = try await client.request(
      "/api/uploads/complete", method: "POST",
      body: JSONEncoder().encode(["id": prepared.id]))
    return ChatAttachment(
      id: completed.id, filename: completed.filename,
      contentType: completed.contentType, size: completed.size, url: completed.url)
  }

  private func uploadParts(
    _ multipart: PreparedUpload.Multipart, source: (file: URL, size: Int), contentType: String,
    restart: Bool,
    progress: @escaping @Sendable (Double) -> Void
  ) async throws {
    let (file, size) = source
    guard multipart.partSize > 0,
      multipart.parts.count == max(1, (size - 1) / multipart.partSize + 1),
      multipart.parts.map(\.partNumber) == Array(1...multipart.parts.count)
    else { throw APIClientError.incompatibleData }

    let handle = try FileHandle(forReadingFrom: file)
    defer { try? handle.close() }
    let transferred = Mutex((perPart: Array(repeating: 0, count: multipart.parts.count), total: 0))
    let report: @Sendable (Int, Int) -> Void = { index, sent in
      transferred.withLock { bytes in
        // Retries report this part from zero again. Count each byte only once.
        guard sent > bytes.perPart[index] else { return }
        bytes.total += sent - bytes.perPart[index]
        bytes.perPart[index] = sent
        progress(Double(bytes.total) / Double(max(size, 1)))
      }
    }
    try await withThrowingTaskGroup(of: Void.self) { group in
      for (index, part) in multipart.parts.enumerated() {
        // Only the parent reads the file, and only when a transfer slot is free.
        if index >= 4 { _ = try await group.next() }
        try Task.checkCancellation()
        let length = min(multipart.partSize, size - index * multipart.partSize)
        guard let data = try handle.read(upToCount: length), data.count == length else {
          throw ChatError.invalidContract("The selected file could not be read. Select it again.")
        }
        group.addTask {
          try await uploadPart(
            data, to: part.uploadUrl, headers: ["Content-Type": contentType],
            restart: restart
          ) { fraction in
            report(index, Int(Double(length) * fraction))
          }
        }
      }
      // Surface a failed part immediately so the group cancels and drains its siblings before abort.
      while !group.isEmpty { _ = try await group.next() }
    }
  }

  private func uploadPart(
    _ data: Data, to url: URL, headers: [String: String], restart: Bool,
    progress: @escaping @Sendable (Double) -> Void
  ) async throws {
    var retries = 0
    while true {
      do {
        try await client.uploadAttachmentBytes(data, to: url, headers: headers, progress: progress)
        return
      } catch {
        try Task.checkCancellation()
        guard !restart, Self.isTransientPartError(error) else { throw error }
        let delay: Duration
        if let seconds = (error as? APIClientError)?.retryAfter {
          guard seconds < Double(Int64.max) else { throw error }
          delay = .seconds(seconds)
        } else {
          delay = .milliseconds(Self.retryDelays[retries])
        }
        retries += 1
        if retries == Self.retryDelays.count { throw RestartUpload(delay: delay) }
        try await Task.sleep(for: delay)
      }
    }
  }

  private static func isTransientPartError(_ error: any Error) -> Bool {
    if case APIClientError.uploadFailed(let status, _) = error {
      return status == 408 || status == 425 || status == 429 || (500..<600).contains(status)
    }
    guard let error = error as? URLError else { return false }
    return [
      .timedOut, .networkConnectionLost, .notConnectedToInternet, .cannotConnectToHost,
      .cannotFindHost, .dnsLookupFailed
    ].contains(error.code)
  }

  private struct PrepareBody: Encodable {
    let filename: String
    let contentType: String
    let size: Int
    let requirePrivateArtifact: Bool?
    let multipart: Bool?
  }
  private struct PreparedUpload: Decodable, Sendable {
    let id: String
    let filename: String
    let contentType: String
    let uploadUrl: URL?
    let uploadHeaders: [String: String]?
    let multipart: Multipart?
    struct Multipart: Decodable, Sendable {
      let uploadId: String
      let partSize: Int
      let parts: [Part]
    }
    struct Part: Decodable, Sendable {
      let partNumber: Int
      let uploadUrl: URL
    }
  }
  private struct CompletedUpload: Decodable, Sendable {
    let id: String
    let filename: String
    let contentType: String
    let size: Int
    let url: String
  }
  private struct CompletedMultipart: Decodable, Sendable {
    let id: String
    let url: String
  }
  private struct CompleteMultipart: Encodable {
    let id: String
    let filename: String
    let uploadId: String
    let partCount: Int
  }
  private struct AbortMultipart: Encodable {
    let id: String
    let filename: String
    let uploadId: String
  }
}
