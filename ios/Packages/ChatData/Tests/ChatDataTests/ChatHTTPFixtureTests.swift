import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@MainActor
final class ChatHTTPFixtureTests: XCTestCase {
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
    for (index, scheme) in ["https", "http"].enumerated() {
      let url = try XCTUnwrap(
        URL(string: "\(scheme)://unregistered-\(UUID().uuidString).example.invalid/api/me"))
      do {
        _ = try await fixture.session.data(from: url)
        XCTFail("An unregistered HTTP origin must be rejected")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .unsupportedURL)
        XCTAssertTrue(error.localizedDescription.contains(url.absoluteString))
        let errors = reports.withLock { $0 }
        XCTAssertEqual(errors.count, index + 1)
        XCTAssertTrue(try XCTUnwrap(errors.last).contains("GET \(url.absoluteString)"))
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
    defer {
      continuation.finish()
      request.cancel()
      _ = await request.result
    }
    await fulfillment(of: [started], timeout: 3)

    let active = ChatHTTPFixture(
      onUnhandledRequest: { message in reports.withLock { $0.append(message) } },
      handler: { _ in ChatHTTPResponse(body: "Active fixture") })
    let (first, _) = try await active.session.data(from: active.baseURL)
    XCTAssertEqual(first, Data("Active fixture".utf8))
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
      ("GET", "/file?signature=issued&extra=1", 404), ("GET", "/file", 404),
      ("GET", "/file?signature=other", 404)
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
    XCTAssertFalse(finished.withLock { $0 })
    await gate.release()
    let handlerFinishedAtShutdown = await stopping.value
    XCTAssertTrue(handlerFinishedAtShutdown)
    _ = await request.result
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
