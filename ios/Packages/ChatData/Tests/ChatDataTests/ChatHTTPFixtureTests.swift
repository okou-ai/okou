import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@MainActor
final class ChatHTTPFixtureTests: XCTestCase {
  func testOnlyAnOwnedFileQueryCanAdvanceTheFixture() async throws {
    let served = Mutex(0)
    let rejected = Mutex(0)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { _ in rejected.withLock { $0 += 1 } },
      handler: { request in
        guard
          matchesChatRequest(
            request, method: "GET", path: "/api/web/file-url", query: ["file_id": "owned"])
        else { throw URLError(.unsupportedURL) }
        served.withLock { $0 += 1 }
        return ChatHTTPResponse(body: "owned file")
      })
    let path = "/api/web/file-url?file_id=owned"
    let invalid = [
      ("POST", path), ("GET", "/other?file_id=owned"),
      ("GET", "/api/web/file-url?file_id=sibling"), ("GET", path + "&file_id=owned")
    ]
    for (method, target) in invalid {
      let url = try XCTUnwrap(URL(string: target, relativeTo: fixture.baseURL)?.absoluteURL)
      var request = URLRequest(url: url)
      request.httpMethod = method
      do {
        _ = try await fixture.session.data(for: request)
        XCTFail("Unexpected response to \(method) \(target)")
      } catch let error as URLError { XCTAssertEqual(error.code, .unsupportedURL) }
    }
    XCTAssertEqual(rejected.withLock { $0 }, invalid.count)
    XCTAssertEqual(served.withLock { $0 }, 0)
    let url = try XCTUnwrap(URL(string: path, relativeTo: fixture.baseURL)?.absoluteURL)
    let (data, _) = try await fixture.session.data(from: url)
    XCTAssertEqual(data, Data("owned file".utf8))
    XCTAssertEqual(served.withLock { $0 }, 1)
  }

  func testPermissionHistoryRejectsAnUnpairedCursorBeforeRecordingTheRequest() async throws {
    let rejected = Mutex(0)
    let observed = Mutex(0)
    let fixture = PermissionBatchHTTPFixture(
      onUnhandledRequest: { _ in rejected.withLock { $0 += 1 } },
      beforeRequest: { _ in observed.withLock { $0 += 1 } })
    let path = "/api/chat-threads/\(PermissionBatchHTTPFixture.threadID)/event-rows"
    let invalid = try XCTUnwrap(
      URL(string: path + "?sinceSeqId=1&limit=50", relativeTo: fixture.http.baseURL)?.absoluteURL)
    do {
      _ = try await fixture.http.session.data(from: invalid)
      XCTFail("Accepted a continuation without its event ID")
    } catch let error as URLError {
      XCTAssertEqual(error.code, .unsupportedURL)
    }
    XCTAssertEqual(rejected.withLock { $0 }, 1)
    XCTAssertEqual(observed.withLock { $0 }, 0)
    XCTAssertTrue(fixture.state.withLock { $0.requests.isEmpty })

    let coldStart = try XCTUnwrap(
      URL(string: path + "?sinceSeqId=0", relativeTo: fixture.http.baseURL)?.absoluteURL)
    let (data, _) = try await fixture.http.session.data(from: coldStart)
    struct Page: Decodable {
      struct Cursor: Decodable { let lastEventId: String }
      let cursor: Cursor
    }
    XCTAssertEqual(
      try JSONDecoder().decode(Page.self, from: data).cursor.lastEventId,
      PermissionHTTPFixture.messageID)
    XCTAssertEqual(observed.withLock { $0 }, 1)
    XCTAssertEqual(fixture.state.withLock { $0.requests.map(\.url) }, [coldStart])
  }

  func testRunUsageFixtureRejectsAnotherThreadOrRun() throws {
    let base = try XCTUnwrap(URL(string: "https://fixture.example.invalid"))
    var request = URLRequest(url: base.appending(path: "api/chat-threads/owned/usage"))
    request.httpMethod = "POST"
    request.httpBody = Data(#"{"chatEventIds":["first"]}"#.utf8)
    try requireRunUsageRequest(request, threadID: "owned", runIDs: ["first"])
    for (thread, run) in [("other", "first"), ("owned", "second")] {
      XCTAssertThrowsError(try requireRunUsageRequest(request, threadID: thread, runIDs: [run])) {
        XCTAssertEqual(($0 as? URLError)?.code, .unsupportedURL)
      }
    }
  }

  func testUsageBatchesRequireCanonicalOwnedIDsBeforeReturningAReceipt() throws {
    var request = URLRequest(
      url: try XCTUnwrap(
        URL(string: "https://fixture.example.invalid/api/chat-threads/owned/usage")))
    request.httpMethod = "POST"
    let ids = (0..<100).map { String(format: "run-%03d", $0) }
    // Keep both boundary probes inside the allowed set so ownership cannot reject them first.
    let owned = Set(ids + ["run-100", ""])
    request.httpBody = try JSONEncoder().encode(["chatEventIds": ids])
    XCTAssertEqual(try runUsageRequestIDs(request, threadID: "owned", allowedIDs: owned), ids)
    let invalid: [[String: [String]]] = [
      [:], ["chatEventIds": []], ["chatEventIds": [""]], ["chatEventIds": ids + ["run-100"]],
      ["chatEventIds": [ids[0], ids[0]]], ["chatEventIds": [ids[1], ids[0]]],
      ["chatEventIds": ["outside"]], ["chatEventIds": [ids[0]], "extra": []]
    ]
    for body in invalid {
      request.httpBody = try JSONEncoder().encode(body)
      XCTAssertThrowsError(try runUsageRequestIDs(request, threadID: "owned", allowedIDs: owned)) {
        XCTAssertEqual(($0 as? URLError)?.code, .unsupportedURL)
      }
    }
  }

  func testReturnedClientKeepsItsExternalFixtureAliveForRequests() async throws {
    func makeClient() -> APIClient {
      ChatHTTPFixture { request in
        guard matchesChatRequest(request, method: "GET", path: "/api/indicators") else {
          throw URLError(.unsupportedURL)
        }
        return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
      }.client
    }
    let client = makeClient()
    let result: [String: [String: String]] = try await client.request("/api/indicators")
    XCTAssertEqual(result, ["threads": [:], "unreadAt": [:]])
  }

  func testUnknownOriginIsRejectedByTheFixtureWithoutDNSFallback() async throws {
    let reports = Mutex<[String]>([])
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { message in
        reports.withLock { $0.append(message) }
      },
      handler: { _ in
        XCTFail("An unknown origin must not reach a different fixture's handler")
        return ChatHTTPResponse(body: "{}")
      })
    for scheme in ["https", "http"] {
      let url = try XCTUnwrap(
        URL(string: "\(scheme)://unregistered-\(UUID().uuidString).example.invalid/api/me"))
      do {
        _ = try await fixture.session.data(from: url)
        XCTFail("An unregistered HTTP origin must be rejected")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .unsupportedURL)
        XCTAssertTrue(error.localizedDescription.contains(url.absoluteString))
        XCTAssertTrue(reports.withLock { $0.contains { $0.contains("GET \(url.absoluteString)") } })
      }
    }
  }

  func testClosingFixtureCancelsItsRequestWithoutContaminatingAnotherFixture() async throws {
    let reports = Mutex<[String]>([])
    let started = expectation(description: "Retiring fixture request started")
    let (responses, continuation) = AsyncStream<Void>.makeStream()
    defer { continuation.finish() }
    var retiring: ChatHTTPFixture? = ChatHTTPFixture(
      onUnhandledRequest: { message in reports.withLock { $0.append(message) } },
      handler: { _ in
        started.fulfill()
        for await _ in responses { break }
        return ChatHTTPResponse(body: "{}")
      })
    let session = try XCTUnwrap(retiring).session
    let url = try XCTUnwrap(retiring).baseURL.appending(path: "retiring")
    let request = Task { try await session.data(from: url) }
    defer { request.cancel() }
    await fulfillment(of: [started], timeout: 3)

    let active = ChatHTTPFixture(
      onUnhandledRequest: { message in reports.withLock { $0.append(message) } },
      handler: { _ in ChatHTTPResponse(body: "Active fixture") })
    retiring = nil
    do {
      _ = try await request.value
      XCTFail("Closing the fixture must cancel its outstanding request")
    } catch let error as URLError {
      XCTAssertEqual(error.code, .cancelled)
    }
    let (data, _) = try await active.session.data(from: active.baseURL)
    XCTAssertEqual(data, Data("Active fixture".utf8))
    XCTAssertTrue(reports.withLock { $0.isEmpty })
  }

  func testFixtureSessionCanReadFilesFromItsLoopbackServer() async throws {
    let body = Data("Fixture-owned file".utf8)
    let server = try ChatFileHTTPServer { _ in .init(body: body) }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let fixture = ChatHTTPFixture { _ in
      XCTFail("Loopback file requests belong to the real fixture server")
      return ChatHTTPResponse(body: "{}")
    }
    let (data, response) = try await fixture.session.data(from: origin)
    XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200)
    XCTAssertEqual(data, body)
  }

  func testFileServerAcceptsOnlyOwnedPathsAndIssuedSignaturesBeforeServingBytes() async throws {
    let reads = Mutex(0)
    let server = try ChatFileHTTPServer(paths: ["/icon"]) { _ in
      reads.withLock { $0 += 1 }
      return .init(body: Data("owned".utf8))
    }
    addTeardownBlock { await server.stop() }
    let origin = try await server.start()
    let fixture = ChatHTTPFixture { _ in throw URLError(.unsupportedURL) }
    let session = fixture.session
    let signed = origin.appending(path: "file").appending(queryItems: [
      .init(name: "signature", value: "issued")
    ])
    server.registerDownload(signed)
    for (method, path, status) in [
      ("GET", "/missing", 404), ("POST", "/icon", 405), ("GET", "/icon?extra=1", 404),
      ("GET", "/file", 404), ("GET", "/file?signature=other", 404)
    ] {
      let url = try XCTUnwrap(URL(string: path, relativeTo: origin)?.absoluteURL)
      var request = URLRequest(url: url)
      request.httpMethod = method
      let (_, response) = try await session.data(for: request)
      XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, status)
    }
    XCTAssertEqual(reads.withLock { $0 }, 0)
    for url in [origin.appending(path: "icon"), signed] {
      let (data, response) = try await session.data(from: url)
      XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200)
      XCTAssertEqual(data, Data("owned".utf8))
    }
    XCTAssertEqual(reads.withLock { $0 }, 2)
  }

  func testStoppingTheFileServerWaitsForItsCancelledHandlerToFinish() async throws {
    let gate = FileServerResponseGate()
    let started = expectation(description: "The owned file handler started")
    let cancelled = expectation(description: "Server shutdown cancelled its handler")
    let finished = Mutex(false)
    let server = try ChatFileHTTPServer { _ in
      await withTaskCancellationHandler {
        started.fulfill()
        await gate.wait()
      } onCancel: {
        cancelled.fulfill()
      }
      finished.withLock { $0 = true }
      return .init(body: Data("Completed handler".utf8))
    }
    addTeardownBlock {
      await gate.release()
      await server.stop()
    }
    let origin = try await server.start()
    let fixture = ChatHTTPFixture { _ in
      throw URLError(.unsupportedURL)
    }
    let request = Task { try await fixture.session.data(from: origin) }
    addTeardownBlock {
      request.cancel()
      await gate.release()
      _ = await request.result
    }
    await fulfillment(of: [started], timeout: 3)
    let stopping = Task {
      await server.stop()
      return finished.withLock { $0 }
    }
    addTeardownBlock {
      await gate.release()
      stopping.cancel()
      _ = await stopping.result
    }
    await fulfillment(of: [cancelled], timeout: 3)
    await gate.release()
    let handlerFinishedAtShutdown = await stopping.value
    XCTAssertTrue(handlerFinishedAtShutdown)
    _ = await request.result
  }

  func testRetiringStartedRequestsCannotReportToAnotherLiveFixture() async throws {
    let reports = Mutex<[String]>([])
    let active = ChatHTTPFixture(
      onUnhandledRequest: { message in reports.withLock { $0.append(message) } },
      handler: { _ in ChatHTTPResponse(body: "Active fixture") })
    try await withThrowingTaskGroup(of: Void.self) { group in
      for _ in 0..<40 {
        group.addTask {
          var retiring: ChatHTTPFixture? = ChatHTTPFixture(
            onUnhandledRequest: { message in reports.withLock { $0.append(message) } },
            handler: { _ in ChatHTTPResponse(body: "Retiring fixture") })
          let session = try XCTUnwrap(retiring).session
          let url = try XCTUnwrap(retiring).baseURL.appending(path: "retiring-started")
          do {
            let data: Data = try await withCheckedThrowingContinuation { continuation in
              let request = session.dataTask(with: url) { data, _, error in
                if let error {
                  continuation.resume(throwing: error)
                } else if let data {
                  continuation.resume(returning: data)
                } else {
                  continuation.resume(throwing: URLError(.badServerResponse))
                }
              }
              request.resume()
              // Construct and start the SDK task while its fixture is still live.
              retiring = nil
            }
            XCTAssertEqual(data, Data("Retiring fixture".utf8))
          } catch let error as URLError {
            XCTAssertEqual(error.code, .cancelled, error.localizedDescription)
          }
        }
      }
      try await group.waitForAll()
    }
    let (data, _) = try await active.session.data(from: active.baseURL)
    XCTAssertEqual(data, Data("Active fixture".utf8))
    XCTAssertEqual(reports.withLock { $0 }, [])
  }
}

private actor FileServerResponseGate {
  private var open = false
  private var response: CheckedContinuation<Void, Never>?

  func wait() async {
    guard !open else { return }
    await withCheckedContinuation { response = $0 }
  }

  func release() {
    open = true
    response?.resume()
    response = nil
  }
}
