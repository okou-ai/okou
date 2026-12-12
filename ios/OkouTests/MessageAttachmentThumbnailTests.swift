import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import UIKit
import XCTest

@testable import Okou

@MainActor
final class MessageAttachmentThumbnailTests: XCTestCase {
  func testCachedOriginalCannotBeOpenedAfterAccessIsRevoked() async throws {
    let bytes = imageData()
    let server = try ChatFileHTTPServer(paths: ["/image", "/download"]) { _ in .init(body: bytes) }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let denied = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/web/file-url", query: ["file_id": "image"])
      else { throw URLError(.unsupportedURL) }
      if denied.withLock({ $0 }) {
        return ChatHTTPResponse(status: 403, body: "{\"error\":{\"message\":\"Forbidden\"}}")
      }
      return ChatHTTPResponse(
        body: "{\"url\":\"\(origin)/image\",\"downloadUrl\":\"\(origin)/download\"}")
    }
    let viewer = makeViewer(fixture)
    defer { viewer.close() }
    let image = ChatMessageAttachment(id: "image", filename: "image.png", contentType: "image/png")
    let thumbnail = try await readThumbnail(image, viewer: viewer)
    XCTAssertNotNil(thumbnail)
    denied.withLock { $0 = true }
    viewer.open(image)
    let preview = try XCTUnwrap(viewer.preview)
    do {
      _ = try await preview.store.get(preview.file).value
      XCTFail("A cached original must not bypass revoked authorization")
    } catch {
      XCTAssertEqual((error as? APIClientError)?.statusCode, 403)
      XCTAssertEqual(
        MessageAttachmentStore.message(for: error),
        "You do not have permission to view this attachment.")
      XCTAssertFalse(ChatRequestFailure.canRetry(error))
    }
  }

  private func previewFile(in viewer: MessageAttachmentStore) async throws -> ChatAttachmentFile {
    let preview = try XCTUnwrap(viewer.preview)
    let result = try await preview.store.get(preview.file).value
    return try XCTUnwrap(result)
  }

  private func readThumbnail(_ attachment: ChatMessageAttachment, viewer: MessageAttachmentStore)
    async throws -> UIImage?
  {
    let reads = viewer.reads
    let read = reads.thumbnail(attachment)
    reads.retryIfNeeded(read)
    return try await reads.store.get(read.value).value.image
  }

  private func makeViewer(_ fixture: ChatHTTPFixture) -> MessageAttachmentStore {
    let commands = ChatCommands(client: fixture.client, sync: ChatSync(client: fixture.client))
    addTeardownBlock { commands.closeFileCache() }
    return MessageAttachmentStore(
      commands: commands, graph: makeTestWorkspaceGraph(), didFail: { _ in })
  }

  private func imageData(color: UIColor = .systemTeal) -> Data {
    UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8)).pngData { context in
      color.setFill()
      context.fill(CGRect(x: 0, y: 0, width: 8, height: 8))
    }
  }
}
