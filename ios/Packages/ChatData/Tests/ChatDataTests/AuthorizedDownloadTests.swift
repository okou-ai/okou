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

  func testPreviewAndExportStaySeparateWhenFilePermissionsChange() async throws {
    let host = try await storage { request in
      .init(body: Data((request.url?.path == "/old" ? "preview" : "original").utf8))
    }
    let allowed = Mutex(false)
    let api = ChatHTTPFixture.api { request in
      try request.require("GET", "/api/artifact-references/abcde12345.csv")
      return .init(
        body: """
          {"url":"\(host)/old","downloadUrl":"\(host)/current","filename":"report.csv",
           "contentType":"text/csv","downloadAllowed":\(allowed.withLock { $0 }),
           "target":{"kind":"file","id":"\(fixtureRun)"}}
          """)
    }
    let commands = api.commands
    defer { commands.closeFileCache() }
    let files = commands.artifacts
    let report = ChatArtifact(
      source: .reference("abcde12345.csv", fragment: ""), filename: "report.csv")
    let (_, preview) = try await files.previewFile(files.resolve(report), maximumSize: 128)
    XCTAssertEqual(try Data(contentsOf: XCTUnwrap(preview).url), Data("preview".utf8))
    allowed.withLock { $0 = true }
    let (_, original) = try await files.download(report)
    XCTAssertEqual(try Data(contentsOf: original.url), Data("original".utf8))
    allowed.withLock { $0 = false }
    let (access, reopened) = try await files.previewFile(files.resolve(report), maximumSize: 128)
    XCTAssertEqual(try Data(contentsOf: XCTUnwrap(reopened).url), Data("preview".utf8))
    do {
      _ = try await files.download(access)
      XCTFail("The previous download outlived its permission")
    } catch APIClientError.downloadFailed(let status) { XCTAssertEqual(status, 403) }
  }

  func testOversizedPreviewKeepsTheDownloadRestrictionFromTheRenewedGrant() async throws {
    let host = try await storage { request in
      request.url?.path == "/old" ? .init(status: 403) : .init(body: Data(count: 256))
    }
    let trace = RequestEvidence()
    let api = trace.server { request in
      try request.require("GET", "/api/artifact-references/abcde12345.txt")
      return .init(
        body: """
          {"url":"\(host)/current","downloadUrl":"\(host)/old","filename":"notes.txt",
           "contentType":"text/plain","downloadAllowed":\(trace.all.count == 1)}
          """)
    }
    let commands = api.commands
    defer { commands.closeFileCache() }
    let files = commands.artifacts
    let notes = ChatArtifact(
      source: .reference("abcde12345.txt", fragment: ""), filename: "notes.txt")
    let (access, file) = try await files.previewFile(files.resolve(notes), maximumSize: 128)
    XCTAssertNil(file)
    XCTAssertFalse(access.downloadAllowed)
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
