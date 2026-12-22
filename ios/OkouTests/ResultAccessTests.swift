import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ResultAccessTests: XCTestCase {
  func testSiteRenewalRevalidatesAccessAndRetiresOldPreviewIDs() async throws {
    let link = "https://court.okou.app/lessons?week=2#serve"
    for revoked in [true, false] {
      let grants = Mutex(0)
      let fixture = ChatHTTPFixture.api { request in
        if matchesChatRequest(
          request, method: "GET", path: "/api/artifacts/by-url", query: ["url": link])
        {
          return ChatHTTPResponse(status: 404, errorCode: "NOT_FOUND", message: "No detail")
        }
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/host/sites/court/preview",
            query: ["hostname": "court.okou.app"])
        else { throw URLError(.unsupportedURL) }
        let attempt = grants.withLock {
          $0 += 1
          return $0
        }
        if attempt > 1 && revoked {
          return ChatHTTPResponse(status: 403, errorCode: "FORBIDDEN", message: "Access denied")
        }
        let expiry = attempt == 1 ? "2000-01-01T00:00:00Z" : "2099-01-01T00:00:00Z"
        return try ChatHTTPResponse(json: [
          "url": "https://preview-\(attempt).example.invalid/", "expiresAt": expiry
        ])
      }
      let client = fixture.client
      let commands = ChatCommands(client: client, sync: ChatSync(client: client))
      let viewer = MessageArtifactStore(
        service: commands.artifacts, webURL: URL(string: "https://app.okou.ai")!,
        markdown: MessageMarkdownCache(baseURL: fixture.baseURL), graph: makeTestWorkspaceGraph(),
        didFail: { _ in XCTFail("A site denial cannot sign a user out") })
      defer { viewer.close() }
      let resource = try XCTUnwrap(viewer.resource(link))
      viewer.open(resource)
      let first = try await artifactPreviewTask(viewer).value
      let oldID = try XCTUnwrap(viewer.preview?.id)
      XCTAssertEqual(
        first.contentURL?.absoluteString, "https://preview-1.example.invalid/lessons?week=2#serve")
      XCTAssertTrue(viewer.renewHTMLSignature(status: 404, content: first, previewID: oldID))
      let renewal = try artifactPreviewTask(viewer)
      if revoked {
        let result = await renewal.result
        XCTAssertThrowsError(try result.get()) { error in
          XCTAssertEqual(
            MessageArtifactStore.message(for: error),
            "You do not have permission to view this result.")
        }
        XCTAssertEqual(grants.withLock { $0 }, 2)
        continue
      }
      let second = try await renewal.value
      XCTAssertEqual(second.artifact.source, resource.source)
      XCTAssertEqual(
        second.contentURL?.absoluteString, "https://preview-2.example.invalid/lessons?week=2#serve")
      let renewed = try XCTUnwrap(viewer.preview?.id)
      XCTAssertFalse(viewer.renewHTMLSignature(status: 403, content: second, previewID: renewed))
      viewer.retry()
      let latest = try await artifactPreviewTask(viewer).value
      let current = try XCTUnwrap(viewer.preview?.id)
      XCTAssertEqual(latest.contentURL?.host, "preview-3.example.invalid")
      XCTAssertFalse(viewer.renewHTMLSignature(status: 403, content: first, previewID: oldID))
      XCTAssertFalse(viewer.renewHTMLSignature(status: 404, content: latest, previewID: current))
      XCTAssertEqual(grants.withLock { $0 }, 3)
    }
  }

  func testArchiveOnlyExposesSafeExtractableFiles() async throws {
    // Stored ZIP containing two documents, a parent traversal and a macOS metadata entry.
    let bytes = try XCTUnwrap(
      Data(
        base64Encoded:
          "UEsDBBQAAAAAAAAAIQCdVqCNCQAAAAkAAAAOAAAAZG9jcy9SRUFETUUubWQjIFJlYWQgbWVQSwMEFAAAAAAAAAAhAK3ihI4JAAAACQAAAA0AAAAuLi9lc2NhcGUudHh0dW50cnVzdGVkUEsDBBQAAAAAAAAAIQDi1ogNBgAAAAYAAAAUAAAAX19NQUNPU1gvLl9SRUFETUUubWRpZ25vcmVQSwMEFAAAAAAAAAAhAHsHlwoIAAAACAAAAA0AAABkYXRhL2luZm8uY3N2YSxiCjEsMgpQSwECFAMUAAAAAAAAACEAnVagjQkAAAAJAAAADgAAAAAAAAAAAAAAgAEAAAAAZG9jcy9SRUFETUUubWRQSwECFAMUAAAAAAAAACEAreKEjgkAAAAJAAAADQAAAAAAAAAAAAAAgAE1AAAALi4vZXNjYXBlLnR4dFBLAQIUAxQAAAAAAAAAIQDi1ogNBgAAAAYAAAAUAAAAAAAAAAAAAACAAWkAAABfX01BQ09TWC8uX1JFQURNRS5tZFBLAQIUAxQAAAAAAAAAIQB7B5cKCAAAAAgAAAANAAAAAAAAAAAAAACAAaEAAABkYXRhL2luZm8uY3N2UEsFBgAAAAAEAAQA9AAAANQAAAAAAA=="
      ))
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(
      UUID().uuidString + ".zip")
    defer { try? FileManager.default.removeItem(at: url) }
    try bytes.write(to: url)
    let archive = try await ArtifactZipReader.shared.readArchive(at: url)
    let files = ["data/info.csv": "a,b\n1,2\n", "docs/README.md": "# Read me"]
    XCTAssertEqual(archive.entries.map(\.path), files.keys.sorted())
    for entry in archive.entries {
      let expected = try XCTUnwrap(files[entry.path])
      let contents = try await ArtifactZipReader.shared.extract(entry, from: archive)
      XCTAssertEqual(contents, Data(expected.utf8))
      if entry.path.hasSuffix(".md") { XCTAssertTrue(entry.isPreviewable) }
    }
  }
}
