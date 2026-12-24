import ChatData
import ChatDataTestSupport
import ChatDomain
import Synchronization
import XCTest

private func fileLink(_ request: URLRequest, to url: URL) throws -> ChatHTTPResponse {
  try request.require("GET", "/api/web/file-url", query: ["file_id": fixtureRun])
  return try .init(json: ["url": url.absoluteString, "downloadUrl": url.absoluteString])
}

@MainActor
final class AuthorizedDownloadTests: XCTestCase {
  private let document = ChatArtifact(
    source: .file(fixtureRun), filename: "../../report.txt", contentType: "text/plain")
  private func storage(
    _ handler: @escaping @Sendable (URLRequest) async -> ChatFileHTTPServer.Response
  ) async throws -> URL {
    let server = try ChatFileHTTPServer(paths: ["/old", "/current"], handler: handler)
    addTeardownBlock { await server.stop() }
    return try await server.start()
  }

  func testExportKeepsTheFileInsideItsOwnDirectoryAndTheTokenOffStorage() async throws {
    let bytes = Data("paper".utf8)
    let host = try await storage { req in
      XCTAssertNil(req.value(forHTTPHeaderField: "Authorization"))
      XCTAssertNil(req.value(forHTTPHeaderField: "X-Client-Session-Id"))
      XCTAssertNil(req.value(forHTTPHeaderField: "Cookie"))
      return .init(body: bytes)
    }
    let api = ChatHTTPFixture.api { req in
      try fileLink(req, to: host.appendingPathComponent("current"))
    }
    let commands = api.commands
    defer { commands.closeFileCache() }
    let (_, file) = try await commands.artifacts.download(document)
    XCTAssertEqual(file.url.lastPathComponent, "report.txt")
    XCTAssertNotNil(UUID(uuidString: file.url.deletingLastPathComponent().lastPathComponent))
    XCTAssertEqual(file.originalAttachmentID, fixtureRun)
    XCTAssertEqual(try Data(contentsOf: file.url), bytes)
  }

  func testOneExpiredSignatureCanBeReplacedByTheFileAuthority() async throws {
    let trace = RequestEvidence()
    let requested = Mutex<[String]>([])
    let host = try await storage { req in
      let path = req.url?.path ?? ""
      requested.withLock { $0.append(path) }
      return path == "/old" ? .init(status: 403) : .init(body: Data("new".utf8))
    }
    let api = trace.server { req in
      try fileLink(req, to: host.appendingPathComponent(trace.all.count == 1 ? "old" : "current"))
    }
    let commands = api.commands
    defer { commands.closeFileCache() }
    let (_, file) = try await commands.artifacts.download(document)
    XCTAssertEqual(try Data(contentsOf: file.url), Data("new".utf8))
    XCTAssertEqual(requested.withLock { $0 }, ["/old", "/current"])
    XCTAssertEqual(trace.all.count, 2)
  }

  func testARevokedUserCannotReopenPreviouslyCachedContent() async throws {
    let trace = RequestEvidence()
    let host = try await storage { _ in .init(body: Data("scoped".utf8)) }
    let api = trace.server { req in
      let authorized = try fileLink(req, to: host.appendingPathComponent("current"))
      return trace.all.count == 1
        ? authorized : .init(status: 403, errorCode: "FORBIDDEN", message: "Revoked")
    }
    let commands = api.commands
    defer { commands.closeFileCache() }
    let (_, old) = try await commands.artifacts.download(document)
    XCTAssertEqual(old.size, 6)
    do {
      _ = try await commands.artifacts.download(document)
      XCTFail("Cache bypassed authorization")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 403) }
    XCTAssertEqual(trace.all.count, 2)
  }

  func testSizeLimitIsAppliedToTheActualDownloadedContent() async throws {
    let host = try await storage { _ in .init(body: Data(count: 4096)) }
    let api = ChatHTTPFixture.api { req in
      try fileLink(req, to: host.appendingPathComponent("current"))
    }
    let commands = api.commands
    defer { commands.closeFileCache() }
    do {
      _ = try await commands.artifacts.download(document, maximumSize: 128)
      XCTFail("Over-limit file exported")
    } catch { XCTAssertEqual((error as? URLError)?.code, .dataLengthExceedsMaximum) }
    let (_, file) = try await commands.artifacts.download(document, maximumSize: 4096)
    XCTAssertEqual(file.size, 4096)
  }

  func testStorageOutageDoesNotConsumeAnotherAuthorization() async throws {
    let trace = RequestEvidence()
    let host = try await storage { _ in .init(status: 503, body: Data("offline".utf8)) }
    let api = trace.server { req in try fileLink(req, to: host.appendingPathComponent("current")) }
    let commands = api.commands
    defer { commands.closeFileCache() }
    do {
      _ = try await commands.artifacts.download(document)
      XCTFail("Storage error rendered as content")
    } catch APIClientError.downloadFailed(let status) { XCTAssertEqual(status, 503) }
    XCTAssertEqual(trace.all.count, 1)
  }
}
