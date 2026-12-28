import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class MessageAttachmentVideoTests: XCTestCase {
  func testUploadedVideoPlaysFromTheRetainedOriginalAfterDraftCleanup() async throws {
    let data = Data("local movie".utf8)
    let source = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try data.write(to: source)
    defer { try? FileManager.default.removeItem(at: source) }
    let movie = ChatAttachment(
      id: UUID().uuidString, filename: "Serve.mov", contentType: "video/quicktime",
      size: data.count, url: "artifact://serve")
    let fixture = AttachmentFlowFixture(attachment: movie)
    let client = fixture.http.client
    let commands = ChatCommands(client: client, sync: ChatSync(client: client))
    let viewer = fixture.http.attachmentViewer(commands: commands)
    defer {
      viewer.close()
      viewer.artifacts.close()
      commands.closeFileCache()
    }
    let sent = try await commands.uploadAttachment(
      file: source, filename: movie.filename, contentType: movie.contentType)
    try FileManager.default.removeItem(at: source)
    viewer.open(.init(id: sent.id, filename: sent.filename, contentType: sent.contentType))
    let content = try await artifactPreviewTask(viewer.artifacts).value
    let url = try XCTUnwrap(content.contentURL)
    XCTAssertTrue(url.isFileURL)
    XCTAssertEqual(try Data(contentsOf: url), data)
    XCTAssertEqual(content.shareableFile?.url, url)
  }

  func testRemoteVideoStreamsUntilSharingAndRechecksAccessBeforeReusingTheDownload() async throws {
    let movie = ChatMessageAttachment(id: "serve", filename: "Serve.mp4", contentType: "video/mp4")
    let bytes = Data("shared original".utf8)
    let sharing = Mutex(false)
    let server = try ChatFileHTTPServer(paths: ["/original"]) { _ in
      XCTAssertTrue(sharing.withLock { $0 }, "Opening a video must not download its original")
      return .init(body: bytes)
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let denied = Mutex(false)
    let grant = Mutex("play")
    let fixture = ChatHTTPFixture.api { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/web/file-url", query: ["file_id": movie.id])
      else { throw URLError(.unsupportedURL) }
      if denied.withLock({ $0 }) {
        return ChatHTTPResponse(status: 403, errorCode: "FORBIDDEN", message: "Access revoked")
      }
      return ChatHTTPResponse(
        body: """
          {"url":"\(origin)/\(grant.withLock { $0 })","downloadUrl":"\(origin)/original",
           "expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}
          """)
    }
    let client = fixture.client
    let commands = ChatCommands(client: client, sync: ChatSync(client: client))
    let viewer = fixture.attachmentViewer(commands: commands)
    defer {
      viewer.close()
      viewer.artifacts.close()
      commands.closeFileCache()
    }
    viewer.open(movie)
    let playback = try await artifactPreviewTask(viewer.artifacts).value
    XCTAssertEqual(playback.contentURL?.absoluteString, "\(origin)/play")
    grant.withLock { $0 = "renewed" }
    viewer.artifacts.retry()
    let renewed = try await artifactPreviewTask(viewer.artifacts).value
    XCTAssertEqual(renewed.contentURL?.absoluteString, "\(origin)/renewed")
    let preview = try XCTUnwrap(viewer.artifacts.preview)
    sharing.withLock { $0 = true }
    viewer.artifacts.downloadForSharing(previewID: preview.id)
    let download = try await preview.store.get(preview.download).value
    let file = try XCTUnwrap(download)
    XCTAssertEqual(try Data(contentsOf: file.url), bytes)
    XCTAssertEqual(file.url.lastPathComponent, movie.filename)
    viewer.artifacts.dismiss()
    sharing.withLock { $0 = false }
    viewer.open(movie)
    let cached = try await artifactPreviewTask(viewer.artifacts).value
    XCTAssertEqual(cached.contentURL, file.url)
    viewer.artifacts.dismiss()
    denied.withLock { $0 = true }
    viewer.open(movie)
    let result = try await artifactPreviewTask(viewer.artifacts).result
    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual((error as? APIClientError)?.statusCode, 403)
    }
  }
}

extension ChatHTTPFixture {
  @MainActor fileprivate func attachmentViewer(commands: ChatCommands) -> MessageAttachmentStore {
    let artifacts = MessageArtifactStore(
      service: commands.artifacts, webURL: baseURL,
      markdown: MessageMarkdownCache(baseURL: baseURL),
      graph: makeTestWorkspaceGraph(), didFail: { _ in })
    return MessageAttachmentStore(commands: commands, artifacts: artifacts, didFail: { _ in })
  }
}

@MainActor
private func artifactPreviewTask(_ viewer: MessageArtifactStore) throws -> Task<
  MessageArtifactPreviewRead.Content, Error
> {
  let preview = try XCTUnwrap(viewer.preview)
  return try preview.store.get(preview.value)
}
