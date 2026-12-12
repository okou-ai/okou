import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ProjectIncrementalSyncTests: XCTestCase {
  func testSnapshotArchiveUsesCredentialFreeTransportAndChecksItsFrontier() async throws {
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot":
        let url = try XCTUnwrap(URL(string: "/archive.json", relativeTo: request.url)?.absoluteURL)
        return ChatHTTPResponse(
          body: """
            {"url":"\(url.absoluteString)","latestEventId":"\(projectID(1))","latestSeqId":1}
            """)
      case "/archive.json" where request.httpMethod == "GET" && request.url?.query == nil:
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(request.value(forHTTPHeaderField: "X-Client-Session-Id"))
        return projectBaseline()
      case "/api/projects/events":
        guard try listEventsCursor(request, path: "/api/projects/events") == 1 else {
          throw URLError(.unsupportedURL)
        }
        return projectPage([projectEvent(2, name: "Archive catch-up")])
      default: throw URLError(.unsupportedURL)
      }
    }
    let result = try await ChatSync(client: fixture.client).projectList()
    XCTAssertEqual(result.first?.name, "Archive catch-up")
  }

  func testExpiredPersistedCursorRebuildsOnceAndKeepsLaterChanges() async throws {
    let expired = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot":
        return projectBaseline(sequence: expired.withLock { $0 } ? 5 : 1)
      case "/api/projects/events":
        let cursor = try listEventsCursor(request, path: "/api/projects/events")
        if expired.withLock({ $0 }), cursor == 1 {
          return ChatHTTPResponse(status: 410, body: #"{"error":{"message":"Snapshot required"}}"#)
        }
        return projectPage(cursor == 5 ? [projectEvent(6, name: "Recovered")] : [])
      default: throw URLError(.unsupportedURL)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let sync = ChatSync(
      client: fixture.client, cache: directory.cache(scope: projectScope(fixture)))
    let initial = try await sync.projectList()
    XCTAssertEqual(initial.first?.name, "Launch")
    expired.withLock { $0 = true }
    let recovered = try await sync.projectList()
    XCTAssertEqual(recovered.first?.name, "Recovered")
  }

  func testAPartialTailFailureDoesNotAdvanceTheDurableCursor() async throws {
    let phase = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot": return projectBaseline()
      case "/api/projects/events":
        let cursor = try listEventsCursor(request, path: "/api/projects/events")
        let current = phase.withLock { $0 }
        if cursor == 2, current == 1 {
          return ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Try again"}}"#)
        }
        let events = [
          projectEvent(2, name: "Renamed"),
          projectEvent(3, kind: "created", project: 2, name: "Other")
        ]
        return try listEventsResponse(
          request, path: "/api/projects/events", events: current == 0 ? [] : events, pageSize: 1)
      default: throw URLError(.unsupportedURL)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = projectScope(fixture)
    let first = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    _ = try await first.projectList()
    phase.withLock { $0 = 1 }
    do {
      _ = try await first.projectList()
      XCTFail("A failed page must remain a failed read")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 503) }
    phase.withLock { $0 = 2 }
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let recovered = try await reopened.projectList()
    XCTAssertEqual(recovered.map(\.name), ["Renamed", "Other"])
  }

  func testCancellationLeavesTheSavedFrontierAvailableToTheNextOwner() async throws {
    let hold = Mutex(false)
    let gate = ProjectEventResponseGate()
    let started = expectation(description: "The request reached the event endpoint")
    let returned = expectation(description: "The held HTTP handler returned")
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot": return projectBaseline()
      case "/api/projects/events":
        guard try listEventsCursor(request, path: "/api/projects/events") == 1 else {
          throw URLError(.unsupportedURL)
        }
        if hold.withLock({ $0 }) {
          started.fulfill()
          await gate.wait()
          returned.fulfill()
        }
        return projectPage([])
      default: throw URLError(.unsupportedURL)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = projectScope(fixture)
    let sync = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    _ = try await sync.projectList()
    hold.withLock { $0 = true }
    let reading = Task { try await sync.projectList() }
    addTeardownBlock {
      reading.cancel()
      gate.open()
      _ = await reading.result
    }
    await fulfillment(of: [started], timeout: 3)
    reading.cancel()
    gate.open()
    await fulfillment(of: [returned], timeout: 3)
    do {
      _ = try await reading.value
      XCTFail("A cancelled read must not publish")
    } catch {
      XCTAssertTrue(error is CancellationError || (error as? URLError)?.code == .cancelled)
    }
    hold.withLock { $0 = false }
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let result = try await reopened.projectList()
    XCTAssertEqual(result.first?.name, "Launch")
  }
}

private func projectID(_ value: Int) -> String {
  String(format: "30000000-0000-4000-8000-%012d", value)
}

private func projectScope(_ fixture: ChatHTTPFixture) -> ChatCacheScope {
  ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "project-reader", workspaceID: "scope")
}

private func projectBaseline(sequence: Int = 1) -> ChatHTTPResponse {
  ChatHTTPResponse(
    body: """
      {"projects":[{"id":"\(projectID(101))","name":"Launch",
      "createdAt":"2026-11-13T00:00:00Z","updatedAt":"2026-11-13T00:00:00Z"}],
      "latestEventId":"\(projectID(sequence))","latestSeqId":\(sequence)}
      """)
}

private func projectEvent(
  _ sequence: Int, kind: String = "renamed", project: Int = 1, name: String?
) -> String {
  let encodedName = name.map { "\"\($0)\"" } ?? "null"
  return """
    {"id":"\(projectID(sequence))","seqId":\(sequence),"projectId":"\(projectID(100 + project))",
    "kind":"\(kind)","name":\(encodedName),"createdAt":"2026-11-13T01:00:00Z"}
    """
}

private func projectPage(_ events: [String], more: Bool = false) -> ChatHTTPResponse {
  ChatHTTPResponse(body: "{\"events\":[\(events.joined(separator: ","))],\"hasMore\":\(more)}")
}

private final class ProjectEventResponseGate: Sendable {
  private let stream: AsyncStream<Void>
  private let continuation: AsyncStream<Void>.Continuation

  init() {
    let pair = AsyncStream<Void>.makeStream()
    stream = pair.stream
    continuation = pair.continuation
  }

  func wait() async { for await _ in stream { return } }
  func open() { continuation.finish() }
}
