import Foundation
import Synchronization

struct ThreadSnapshotCursor: Sendable {
  let eventID: String?
  let sequence: Int?
}

extension ChatHTTPResponse {
  /// Serve a populated thread list through a separate, fixture-owned download.
  public static func threadSnapshot(archive: String, cursor: (String, Int)? = nil) -> Self {
    var response = Self(body: archive)
    response.threadCursor = ThreadSnapshotCursor(eventID: cursor?.0, sequence: cursor?.1)
    return response
  }
}

extension ChatHTTPFixture {
  static func servingThreadSnapshots(version: String, handler: @escaping Handler) -> Handler {
    let archives = Mutex<[URL: String]>([:])
    let prefix = "/fixture-thread-archives/"
    let download = scopedAPI(version: version) { request in
      guard request.httpMethod == "GET", let url = request.url,
        let archive = archives.withLock({ $0[url] })
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(body: archive)
    }
    return { request in
      guard let url = request.url else { throw URLError(.unsupportedURL) }
      if url.path.hasPrefix(prefix) { return try await download(request) }
      let response = try await handler(request)
      guard let cursor = response.threadCursor else { return response }
      try requireListSnapshotRead(request)
      // Concurrent list reads must each download the exact projection returned to that read.
      guard
        let location = URL(string: prefix + UUID().uuidString + ".json", relativeTo: url)?
          .absoluteURL
      else { throw URLError(.badURL) }
      archives.withLock { $0[location] = response.body }
      return ChatHTTPResponse(
        body: try JSONSerialization.string(withJSONObject: [
          "url": location.absoluteString, "expiresInSeconds": 60,
          "latestEventId": cursor.eventID as Any? ?? NSNull(),
          "latestSeqId": cursor.sequence as Any? ?? NSNull()
        ]))
    }
  }
}
