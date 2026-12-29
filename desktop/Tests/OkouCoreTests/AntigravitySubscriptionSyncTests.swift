import Foundation
import Security
import XCTest

@testable import OkouCore

private final class SyncHTTPBoundary: @unchecked Sendable {
  private let lock = NSLock()
  private var requests: [URLRequest] = []
  private var bodies: [JSONValue] = []
  private var handler: (@Sendable (SyncURLProtocol) -> Void)?

  func set(_ handler: @escaping @Sendable (SyncURLProtocol) -> Void) {
    lock.withLock {
      self.handler = handler
      requests = []
      bodies = []
    }
  }

  func serve(_ connection: SyncURLProtocol) {
    let body = connection.decodedBody
    let handler = lock.withLock {
      requests.append(connection.request)
      bodies.append(body)
      return self.handler
    }
    handler?(connection)
  }

  var capturedRequests: [URLRequest] { lock.withLock { requests } }
  var capturedBodies: [JSONValue] { lock.withLock { bodies } }
}

private final class SyncURLProtocol: URLProtocol, @unchecked Sendable {
  static let boundary = SyncHTTPBoundary()
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func startLoading() { Self.boundary.serve(self) }
  override func stopLoading() {}

  var decodedBody: JSONValue {
    if let data = request.httpBody, !data.isEmpty {
      return (try? JSONDecoder().decode(JSONValue.self, from: data)) ?? .null
    }
    guard let stream = request.httpBodyStream else { return .null }
    stream.open()
    defer { stream.close() }
    var bytes = [UInt8](repeating: 0, count: 4096)
    var data = Data()
    while stream.hasBytesAvailable {
      let count = stream.read(&bytes, maxLength: bytes.count)
      if count <= 0 { break }
      data.append(contentsOf: bytes.prefix(count))
    }
    return data.isEmpty ? .null : ((try? JSONDecoder().decode(JSONValue.self, from: data)) ?? .null)
  }

  func reply(_ body: JSONValue, status: Int = 200) {
    let data = try! JSONEncoder().encode(body)
    let response = HTTPURLResponse(
      url: request.url!, statusCode: status, httpVersion: "HTTP/1.1",
      headerFields: ["Content-Type": "application/json"])!
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    client?.urlProtocol(self, didLoad: data)
    client?.urlProtocolDidFinishLoading(self)
  }
}

private func syncTestAPI() -> (APIClient, URLSession) {
  let configuration = URLSessionConfiguration.ephemeral
  configuration.protocolClasses = [SyncURLProtocol.self]
  let session = URLSession(configuration: configuration)
  return (
    APIClient(
      baseURL: URL(string: "https://api.example.test")!, version: "0.52.2", session: session),
    session
  )
}

private final class SyncTokenCounter: @unchecked Sendable {
  private let lock = NSLock()
  private var forcedRefreshCalls = 0

  func record(forceRefresh: Bool) {
    lock.withLock {
      if forceRefresh { forcedRefreshCalls += 1 }
    }
  }

  var forcedRefreshes: Int { lock.withLock { forcedRefreshCalls } }
}

final class AntigravitySubscriptionSyncTests: XCTestCase, @unchecked Sendable {
  private func makeTempDirectory() throws -> URL {
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("okou-antigravity-sync-\(UUID().uuidString)")
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
  }

  func testExtractsNestedAndTopLevelRefreshTokens() throws {
    let nested = Data(
      #"""
      {
        "access_token": "acc",
        "refresh_token": "top-level-token",
        "token": { "refresh_token": "  nested-refresh-token  " },
        "auth_method": "consumer"
      }
      """#.utf8)
    XCTAssertEqual(
      try AntigravityCredentialScanner.extractRefreshToken(from: nested),
      "nested-refresh-token")

    let topLevel = Data(#"{"refresh_token":"  top-refresh-token\n"}"#.utf8)
    XCTAssertEqual(
      try AntigravityCredentialScanner.extractRefreshToken(from: topLevel),
      "top-refresh-token")
  }

  func testDecodesGoKeyringBase64KeychainPayload() throws {
    let rawJSON = #"{"token":{"refresh_token":"base64-refresh-token"}}"#
    let encoded = "go-keyring-base64:" + Data(rawJSON.utf8).base64EncodedString()
    let decoded = AntigravityCredentialScanner.decodeKeychainPayload(Data(encoded.utf8))
    XCTAssertEqual(
      try AntigravityCredentialScanner.extractRefreshToken(from: decoded),
      "base64-refresh-token")
  }

  func testRejectsPlaceholderAndMalformedCredentials() {
    let invalidPayloads = [
      #"{"refresh_token":"okou-antigravity-local-refresh-placeholder"}"#,
      #"{"token":{"refresh_token":"   "}}"#,
      #"{"access_token":"only-access"}"#,
      #"not-json"#,
      #"["array"]"#,
    ]
    for payload in invalidPayloads {
      XCTAssertThrowsError(
        try AntigravityCredentialScanner.extractRefreshToken(from: Data(payload.utf8))
      ) { error in
        XCTAssertEqual((error as? DesktopFailure)?.code, "invalid_credential")
      }
    }
  }

  func testScannerPrefersKeychainAndFallsBackToFile() throws {
    let tempDir = try makeTempDirectory()
    defer { try? FileManager.default.removeItem(at: tempDir) }
    let fileURL = tempDir.appendingPathComponent("antigravity-oauth-token")
    try Data(#"{"refresh_token":"file-refresh-token"}"#.utf8).write(to: fileURL)

    let keychainScanner = AntigravityCredentialScanner(
      credentialFileURL: fileURL,
      readKeychain: {
        .found(Data(#"{"token":{"refresh_token":"keychain-refresh-token"}}"#.utf8))
      })
    XCTAssertEqual(
      try keychainScanner.scan(),
      AntigravityLocalCredential(refreshToken: "keychain-refresh-token", source: .keychain))

    let fallbackScanner = AntigravityCredentialScanner(
      credentialFileURL: fileURL,
      readKeychain: { .notFound })
    XCTAssertEqual(
      try fallbackScanner.scan(),
      AntigravityLocalCredential(refreshToken: "file-refresh-token", source: .file))

    let deniedScanner = AntigravityCredentialScanner(
      credentialFileURL: fileURL,
      readKeychain: { .accessDenied(errSecAuthFailed) })
    XCTAssertThrowsError(try deniedScanner.scan()) { error in
      XCTAssertEqual((error as? DesktopFailure)?.code, "keychain_access_denied")
    }

    let missingScanner = AntigravityCredentialScanner(
      credentialFileURL: tempDir.appendingPathComponent("missing"),
      readKeychain: { .notFound })
    XCTAssertThrowsError(try missingScanner.scan()) { error in
      XCTAssertEqual((error as? DesktopFailure)?.code, "not_found")
    }
  }

  func testScannerRejectsSymlinkAndOversizedFiles() throws {
    let tempDir = try makeTempDirectory()
    defer { try? FileManager.default.removeItem(at: tempDir) }

    let target = tempDir.appendingPathComponent("target")
    try Data(#"{"refresh_token":"symlink-token"}"#.utf8).write(to: target)
    let symlink = tempDir.appendingPathComponent("antigravity-oauth-token")
    try FileManager.default.createSymbolicLink(at: symlink, withDestinationURL: target)

    let symlinkScanner = AntigravityCredentialScanner(
      credentialFileURL: symlink,
      readKeychain: { .notFound })
    XCTAssertThrowsError(try symlinkScanner.scan()) { error in
      XCTAssertEqual((error as? DesktopFailure)?.code, "invalid_credential")
    }

    let oversized = tempDir.appendingPathComponent("oversized")
    try Data(repeating: 0x20, count: 70 * 1024).write(to: oversized)
    let oversizedScanner = AntigravityCredentialScanner(
      credentialFileURL: oversized,
      readKeychain: { .notFound })
    XCTAssertThrowsError(try oversizedScanner.scan()) { error in
      XCTAssertEqual((error as? DesktopFailure)?.code, "invalid_credential")
    }
  }

  func testSyncUploadsRefreshTokenAndDecodesCreatedAndUpdatedOutcomes() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    let scanner = AntigravityCredentialScanner(
      credentialFileURL: URL(fileURLWithPath: "/nonexistent/antigravity-oauth-token"),
      readKeychain: {
        .found(Data(#"{"token":{"refresh_token":"local-agy-refresh"}}"#.utf8))
      })

    SyncURLProtocol.boundary.set { connection in
      connection.reply(
        .object([
          "provider": .object([
            "id": .string("00000000-0000-0000-0000-000000000001"),
            "type": .string("antigravity"),
            "accountEmail": .string("member@example.test"),
            "planType": .string("Google AI Pro"),
          ]),
          "created": .bool(true),
        ]),
        status: 201)
    }

    let syncer = AntigravitySubscriptionSyncer(api: api, scanner: scanner) { _ in
      "session-token"
    }
    let created = try await syncer.sync()
    XCTAssertEqual(
      created,
      AntigravitySubscriptionSyncOutcome(
        accountId: "00000000-0000-0000-0000-000000000001",
        accountEmail: "member@example.test",
        planType: "Google AI Pro",
        created: true,
        source: .keychain))
    XCTAssertEqual(SyncURLProtocol.boundary.capturedRequests.count, 1)
    XCTAssertEqual(SyncURLProtocol.boundary.capturedRequests[0].httpMethod, "POST")
    XCTAssertEqual(SyncURLProtocol.boundary.capturedRequests[0].url?.path, "/api/me/model-providers")
    XCTAssertEqual(
      SyncURLProtocol.boundary.capturedRequests[0].value(forHTTPHeaderField: "Authorization"),
      "Bearer session-token")
    XCTAssertEqual(
      SyncURLProtocol.boundary.capturedBodies[0],
      .object([
        "type": .string("antigravity"),
        "secret": .string("local-agy-refresh"),
      ]))

    SyncURLProtocol.boundary.set { connection in
      connection.reply(
        .object([
          "provider": .object([
            "id": .string("00000000-0000-0000-0000-000000000001"),
            "type": .string("antigravity"),
            "accountEmail": .string("member@example.test"),
            "planType": .null,
          ]),
          "created": .bool(false),
        ]),
        status: 200)
    }
    let updated = try await syncer.sync()
    XCTAssertFalse(updated.created)
    XCTAssertNil(updated.planType)
  }

  func testSyncSurfacesApiErrorAndRetriesOnceOnUnauthorized() async throws {
    let (api, session) = syncTestAPI()
    defer { session.invalidateAndCancel() }
    let scanner = AntigravityCredentialScanner(
      credentialFileURL: URL(fileURLWithPath: "/nonexistent/antigravity-oauth-token"),
      readKeychain: {
        .found(Data(#"{"refresh_token":"expired-refresh"}"#.utf8))
      })

    let counter = SyncTokenCounter()
    SyncURLProtocol.boundary.set { connection in
      if connection.request.value(forHTTPHeaderField: "Authorization") == "Bearer stale-token" {
        connection.reply(
          .object(["error": .object(["code": .string("UNAUTHORIZED"), "message": .string("Expired")])]),
          status: 401)
      } else {
        connection.reply(
          .object([
            "error": .object([
              "code": .string("BAD_REQUEST"),
              "message": .string("Google AI refresh token is invalid or expired."),
            ])
          ]),
          status: 400)
      }
    }

    let syncer = AntigravitySubscriptionSyncer(api: api, scanner: scanner) { forceRefresh in
      counter.record(forceRefresh: forceRefresh)
      return forceRefresh ? "fresh-token" : "stale-token"
    }

    do {
      _ = try await syncer.sync()
      XCTFail("Expected 400 error to throw")
    } catch {
      let failure = error as? DesktopFailure
      XCTAssertEqual(failure?.code, "sync_failed")
      XCTAssertEqual(failure?.message, "Google AI refresh token is invalid or expired.")
    }
    XCTAssertEqual(counter.forcedRefreshes, 1)
    XCTAssertEqual(SyncURLProtocol.boundary.capturedRequests.count, 2)
  }
}
