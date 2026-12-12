import ChatDataTestSupport
import Foundation
import Network
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class SnapshotHTTPTests: XCTestCase {
  func testUnhandledSnapshotRequestReportsItsMethodAndURLBeforeTransportFailure() async throws {
    let reports = Mutex<[String]>([])
    let server = try SnapshotLoopbackServer { message in
      reports.withLock { $0.append(message) }
    }
    defer { server.stop() }
    let origin = try await server.start()
    let session = URLSession(configuration: .ephemeral)
    defer { session.invalidateAndCancel() }
    let client = APIClient(baseURL: origin, clientVersion: "4.5.6", session: session) {
      "fixture-session"
    }
    for (method, path) in [("POST", "/api/unexpected"), ("PATCH", "/api/chat-threads/snapshot")] {
      do {
        _ = try await client.data(path, method: method)
        XCTFail("An unhandled request must fail its transport")
      } catch is URLError {}
      let messages = reports.withLock { value in
        defer { value.removeAll() }
        return value
      }
      XCTAssertFalse(messages.isEmpty)
      let expected = "Unhandled snapshot fixture request: \(method) \(origin)\(path)"
      XCTAssertTrue(messages.allSatisfy { $0 == expected })
    }
    XCTAssertTrue(server.requests.isEmpty)
  }

  func testGzipChatThreadArchiveReplaysEventsWithoutForwardingBearer() async throws {
    let server = try SnapshotLoopbackServer()
    defer { server.stop() }
    let baseURL = try await server.start()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.timeoutIntervalForRequest = 5
    configuration.timeoutIntervalForResource = 10
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let client = APIClient(baseURL: baseURL, clientVersion: "4.5.6", session: session) {
      "local-gzip-test-session"
    }

    let threads = try await ChatSync(client: client).threads()

    XCTAssertEqual(threads.map(\.title), ["Updated chat"])
    XCTAssertEqual(threads.first?.indicator, .unread)
    XCTAssertEqual(
      server.requests.map(\.path),
      [
        "/api/chat-threads/snapshot", "/thread-snapshot.json.gz",
        "/api/chat-threads/events", "/api/indicators"
      ])
    let archiveRequest = try XCTUnwrap(
      server.requests.first { $0.path == "/thread-snapshot.json.gz" })
    XCTAssertNil(archiveRequest.authorization)
    XCTAssertEqual(archiveRequest.clientHeaders, [:])
    XCTAssertTrue(archiveRequest.acceptEncoding?.contains("gzip") == true)
    XCTAssertEqual(
      server.requests.first { $0.path == "/api/chat-threads/events" }?.query,
      "sinceSeqId=2")
    let apiRequests = server.requests.filter { $0.path.hasPrefix("/api/") }
    XCTAssertTrue(apiRequests.allSatisfy { $0.authorization == "Bearer local-gzip-test-session" })
    let sessionID = try XCTUnwrap(apiRequests.first?.clientHeaders["x-client-session-id"])
    for request in apiRequests {
      XCTAssertEqual(request.clientHeaders["x-client-type"], "iOS")
      XCTAssertEqual(request.clientHeaders["x-client-version"], "4.5.6")
      XCTAssertEqual(request.clientHeaders["x-client-session-id"], sessionID)
      XCTAssertNotNil(request.clientHeaders["x-client-request-id"])
    }
  }

  func testRealHTTPGzipSnapshotDecodesThroughChatService() async throws {
    let server = try SnapshotLoopbackServer()
    defer { server.stop() }
    let baseURL = try await server.start()
    let configuration = URLSessionConfiguration.ephemeral
    configuration.timeoutIntervalForRequest = 5
    configuration.timeoutIntervalForResource = 10
    let session = URLSession(configuration: configuration)
    defer { session.invalidateAndCancel() }
    let client = APIClient(baseURL: baseURL, clientVersion: "4.5.6", session: session) {
      "local-gzip-test-session"
    }

    let history = try await ChatSync(client: client).eventHistory(
      threadID: SnapshotLoopbackServer.threadID)

    XCTAssertEqual(history.messages.map(\.text), ["Gzip history works."])
    XCTAssertEqual(history.messages.first?.role, .assistant)
    XCTAssertEqual(history.executionState, .completed)
    XCTAssertEqual(history.persistedEventIDs.count, 2)
    let snapshotRequest = try XCTUnwrap(server.requests.first { $0.path == "/snapshot.ndjson" })
    XCTAssertNil(snapshotRequest.authorization)
    XCTAssertEqual(snapshotRequest.clientHeaders, [:])
    XCTAssertTrue(snapshotRequest.acceptEncoding?.contains("gzip") == true)
    XCTAssertTrue(
      server.requests.filter { $0.path.hasPrefix("/api/") }.allSatisfy {
        $0.authorization == "Bearer local-gzip-test-session"
      })
  }
}

/// Binds an ephemeral TCP port on loopback and serves one actual gzip HTTP response.
/// Network.framework owns sockets; Mutex protects callback-observed test state.
private final class SnapshotLoopbackServer: Sendable {
  static let threadID = "30000000-0000-4000-8000-000000000001"
  private static let lastEventID = "30000000-0000-4000-8000-000000000004"
  // Two history rows, gzip-compressed once with mtime=0.
  private static let compressedSnapshot = Data(
    base64Encoded:
      "H4sIAAAAAAAC/91QsW7CMBDd+YrIM4mcgCiwMVQVCwuZurnJiUQktrHPgTTKv3MmrUBMESMn66Sz33v3/DpW5mzNZnyo8Nbmvi3/x7+asSnLCoFpYUDk25GsmFjGybHwxMOhUUewnw1I9DzpqopWK4lwwbTV8HR1x9CiG2sPJwcyg52rf8A8v97xFk5+iEmK/oSQb5BsJjxZhHwVxh9pzNfcn4isfZM18PzBAlMOtcOoBmvFAehRi7ZSgvS6wZn0Yl+/pQ6K0qIybXBW5mgj1veTbnTs87eNPXkpdpKLMlXrCoj4mLrX7idXS9t9i9ACAAA="
  )!
  // A compacted { chatThreads: [...] } archive with the same gzip metadata as R2.
  private static let compressedThreadArchive = Data(
    base64Encoded:
      "H4sIAAAAAAAC/41RwU7DMAz9FZTzitJuDOgNpEnbAXFY4YI4hMRbI6VJ5bjjUPXfcbpVlBOzIkvPfi/PcXqha0VVjaBMFOVHL6wRpVjKc2RjWqX0MMFL5GIh1BE87a4UFCwgSw6YvqeAYG6SN1djQHoiLheyWGfyMcvvq1yWMp3bvFiu7tbM0jwjgfmf2LXmOmJrvT/zfOfciF/RAE5Yoa7tCfh9B+UiLASCV81cEcGBZq+XYMBNxSaBPRBZf+Sd9kPi4clqqOzv5To0bUeAbxG2IY5bvDRc6Mwzhm8Wbbz6crMBJr93ayD8MZ06u4Y/ZdYZPocf5UjxaOQBAAA="
  )!

  struct Request: Sendable {
    let path: String
    let query: String?
    let authorization: String?
    let acceptEncoding: String?
    let clientHeaders: [String: String]
  }

  private let listener: NWListener
  private let onUnhandledRequest: @Sendable (String) -> Void
  private let queue = DispatchQueue(label: "io.okou.tests.snapshot-http")
  private let observedRequests = Mutex<[Request]>([])
  private let connections = Mutex<[NWConnection]>([])
  private let startup = Mutex<CheckedContinuation<URL, Error>?>(nil)

  var requests: [Request] { observedRequests.withLock { $0 } }

  init(onUnhandledRequest: @escaping @Sendable (String) -> Void = { XCTFail($0) }) throws {
    self.onUnhandledRequest = onUnhandledRequest
    let parameters = NWParameters.tcp
    parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
    listener = try NWListener(using: parameters)
  }

  func start() async throws -> URL {
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { continuation in
        startup.withLock { $0 = continuation }
        listener.stateUpdateHandler = { [weak self] state in
          guard let self else { return }
          switch state {
          case .ready:
            guard let port = self.listener.port,
              let url = URL(string: "http://127.0.0.1:\(port.rawValue)")
            else {
              self.finishStarting(.failure(URLError(.cannotConnectToHost)))
              return
            }
            self.finishStarting(.success(url))
          case .failed(let error), .waiting(let error): self.finishStarting(.failure(error))
          case .cancelled: self.finishStarting(.failure(CancellationError()))
          default: break
          }
        }
        listener.newConnectionHandler = { [weak self] connection in
          guard let self else {
            connection.cancel()
            return
          }
          self.connections.withLock { $0.append(connection) }
          connection.start(queue: self.queue)
          self.receive(connection, buffer: Data())
        }
        listener.start(queue: queue)
      }
    } onCancel: {
      self.stop()
    }
  }

  func stop() {
    finishStarting(.failure(CancellationError()))
    listener.cancel()
    let active = connections.withLock { connections in
      let active = connections
      connections.removeAll()
      return active
    }
    for connection in active { connection.cancel() }
  }

  private func finishStarting(_ result: Result<URL, Error>) {
    let continuation = startup.withLock { continuation in
      let pending = continuation
      continuation = nil
      return pending
    }
    continuation?.resume(with: result)
  }

  private func receive(_ connection: NWConnection, buffer: Data) {
    connection.receive(
      minimumIncompleteLength: 1, maximumLength: 16_384
    ) { [weak self] data, _, complete, error in
      guard let self else {
        connection.cancel()
        return
      }
      var bytes = buffer
      if let data { bytes.append(data) }
      guard bytes.count < 65_536, error == nil else {
        self.close(connection)
        return
      }
      if let text = String(data: bytes, encoding: .utf8), text.contains("\r\n\r\n") {
        self.respond(to: text, on: connection)
      } else if complete {
        self.close(connection)
      } else {
        self.receive(connection, buffer: bytes)
      }
    }
  }

  private func respond(to request: String, on connection: NWConnection) {
    let lines = request.components(separatedBy: "\r\n")
    guard let method = lines.first?.split(separator: " ").first,
      let target = lines.first?.split(separator: " ").dropFirst().first,
      let requestURL = URL(string: "http://127.0.0.1" + target),
      let port = listener.port
    else {
      close(connection)
      return
    }
    var incoming = URLRequest(url: requestURL)
    incoming.httpMethod = String(method)
    guard method == "GET", (try? validatedFixtureAPIRequest(incoming)) != nil else {
      onUnhandledRequest(
        "Unhandled snapshot fixture request: \(method) http://127.0.0.1:\(port.rawValue)\(target)")
      close(connection)
      return
    }
    let body: Data
    let contentHeaders: String
    switch requestURL.path {
    case "/api/chat-threads/snapshot" where method == "GET" && requestURL.query == nil:
      body = Data(
        """
        {"url":"http://127.0.0.1:\(port.rawValue)/thread-snapshot.json.gz","expiresInSeconds":60,"latestEventId":"\(Self.lastEventID)","latestSeqId":2}
        """.utf8)
      contentHeaders = "Content-Type: application/json\r\n"
    case "/thread-snapshot.json.gz" where requestURL.query == nil:
      body = Self.compressedThreadArchive
      contentHeaders = "Content-Type: application/json\r\nContent-Encoding: gzip\r\n"
    case "/api/chat-threads/events":
      let event = """
        {"id":"30000000-0000-4000-8000-000000000005","seqId":3,"kind":"renamed","chatThreadId":"\(Self.threadID)","title":"Updated chat","selectedModel":null,"pinOrder":null,"createdAt":"2026-09-17T10:00:01.000Z"}
        """
      guard let page = try? listEventsResponse(incoming, path: requestURL.path, events: [event])
      else {
        close(connection)
        return
      }
      body = Data(page.body.utf8)
      contentHeaders = "Content-Type: application/json\r\n"
    case "/api/indicators":
      body = Data(
        "{\"unreadAt\":{},\"threads\":{\"\(Self.threadID)\":\"unread\"}}"
          .utf8)
      contentHeaders = "Content-Type: application/json\r\n"
    case "/api/chat-threads/\(Self.threadID)/event-snapshot":
      body = Data(
        """
        {"url":"http://127.0.0.1:\(port.rawValue)/snapshot.ndjson","expiresInSeconds":60,"lastEventId":"\(Self.lastEventID)","lastSeqId":2}
        """.utf8)
      contentHeaders = "Content-Type: application/json\r\n"
    case "/snapshot.ndjson" where requestURL.query == nil:
      body = Self.compressedSnapshot
      contentHeaders = "Content-Type: application/x-ndjson\r\nContent-Encoding: gzip\r\n"
    case "/api/chat-threads/\(Self.threadID)/event-rows"
    where
      (try? requireChatEventRowsRequest(incoming, threadID: Self.threadID) {
        $0 == 2 ? Self.lastEventID : nil
      }.after) == 2:
      body = Data(
        """
        {"rows":[],"cursor":{"lastEventId":"\(Self.lastEventID)","lastSeqId":2},"hasMore":false}
        """.utf8)
      contentHeaders = "Content-Type: application/json\r\n"
    default:
      onUnhandledRequest(
        "Unhandled snapshot fixture request: \(method) http://127.0.0.1:\(port.rawValue)\(target)")
      close(connection)
      return
    }
    var headers: [String: String] = [:]
    for line in lines.dropFirst() {
      guard let colon = line.firstIndex(of: ":") else { continue }
      headers[String(line[..<colon]).lowercased()] = line[line.index(after: colon)...]
        .trimmingCharacters(in: .whitespaces)
    }
    observedRequests.withLock {
      $0.append(
        Request(
          path: requestURL.path, query: requestURL.query,
          authorization: headers["authorization"],
          acceptEncoding: headers["accept-encoding"],
          clientHeaders: headers.filter { $0.key.hasPrefix("x-client-") }))
    }
    var response = Data(
      "HTTP/1.1 200 OK\r\n\(contentHeaders)Content-Length: \(body.count)\r\nConnection: close\r\n\r\n"
        .utf8)
    response.append(body)
    connection.send(
      content: response, contentContext: .finalMessage, isComplete: true,
      completion: .contentProcessed { [weak self] _ in
        if let self { self.close(connection) } else { connection.cancel() }
      })
  }

  private func close(_ connection: NWConnection) {
    connection.cancel()
    connections.withLock { $0.removeAll { $0 === connection } }
  }
}
