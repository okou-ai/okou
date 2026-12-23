import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ProjectIncrementalSyncTests: XCTestCase {
  func testProjectFolderSurvivesRenameAndReorderBeforeFileSearch() async throws {
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/projects/snapshot" where request.httpMethod == "GET":
        return projectBaseline()
      case "/api/projects/events":
        guard try listEventsCursor(request, path: "/api/projects/events") == 1 else {
          throw URLError(.unsupportedURL)
        }
        return projectPage([
          """
          {"id":"\(projectID(2))","seqId":2,"projectId":"\(projectID(102))","kind":"created",
          "name":"Notes","connectionId":"\(projectID(8))","path":"/work/src","createdAt":"2026-11-13T01:00:00Z"}
          """,
          projectEvent(3, project: 2, name: "Code"),
          """
          {"id":"\(projectID(4))","seqId":4,"projectId":"\(projectID(102))","kind":"sort_updated",
          "name":null,"sortOrder":"a1","createdAt":"2026-11-13T02:00:00Z"}
          """
        ])
      case "/api/node-tunnel/v3/connect" where request.httpMethod == "POST":
        XCTAssertEqual(request.url?.query, "service=control")
        let fields = try JSONDecoder().decode(MessageJSON.self, from: chatRequestBody(request))
        XCTAssertEqual(fields["connectionId"]?.string, projectID(8))
        return ChatHTTPResponse(body: #"{"ticket":"test-control"}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
    let projects = try await ChatSync(client: fixture.client).projectList()
    let project = try XCTUnwrap(projects.first { $0.name == "Code" })
    XCTAssertEqual(project.path, "/work/src")
    let response = try await ChatRemoteDevices(client: fixture.client).openProjectFiles(project)
    XCTAssertEqual(response, Data(#"{"ticket":"test-control"}"#.utf8))
  }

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
    let reads = Mutex<[String]>([])
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot":
        reads.withLock { $0.append("snapshot") }
        return projectBaseline(sequence: expired.withLock { $0 } ? 5 : 1)
      case "/api/projects/events":
        let cursor = try listEventsCursor(request, path: "/api/projects/events")
        reads.withLock { $0.append("events since \(cursor)") }
        if expired.withLock({ $0 }), cursor == 1 {
          return ChatHTTPResponse(
            status: 410, errorCode: "PROJECT_EVENTS_EXPIRED", message: "Snapshot required")
        }
        return projectPage(cursor == 5 ? [projectEvent(6, name: "Recovered")] : [])
      default: throw URLError(.unsupportedURL)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = projectScope(fixture)
    let sync = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let initial = try await sync.projectList()
    XCTAssertEqual(initial.first?.name, "Launch")
    expired.withLock { $0 = true }
    reads.withLock { $0.removeAll() }
    let recovered = try await sync.projectList()
    XCTAssertEqual(recovered.first?.name, "Recovered")
    // The saved cursor was read and expired once: one rebuild, then the tail after its frontier.
    XCTAssertEqual(reads.withLock { $0 }, ["events since 1", "snapshot", "events since 5"])

    reads.withLock { $0.removeAll() }
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let next = try await reopened.projectList()
    XCTAssertEqual(next.first?.name, "Recovered")
    // The rebuilt frontier was saved, so the next owner continues without another snapshot.
    XCTAssertEqual(reads.withLock { $0 }, ["events since 6"])
  }

  func testAPartialTailFailureDoesNotAdvanceTheDurableCursor() async throws {
    let phase = Mutex(0)
    let reads = Mutex<[String]>([])
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot":
        reads.withLock { $0.append("snapshot") }
        return projectBaseline()
      case "/api/projects/events":
        let cursor = try listEventsCursor(request, path: "/api/projects/events")
        reads.withLock { $0.append("events since \(cursor)") }
        let current = phase.withLock { $0 }
        if cursor == 2, current == 1 {
          return ChatHTTPResponse(status: 409, errorCode: "CONFLICT", message: "Try again")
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
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 409) }
    phase.withLock { $0 = 2 }
    reads.withLock { $0.removeAll() }
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let recovered = try await reopened.projectList()
    XCTAssertEqual(recovered.map(\.name), ["Renamed", "Other"])
    // The next owner resumes at the saved frontier: the failed tail neither moved it past the
    // delivered page nor discarded it for a snapshot rebuild.
    XCTAssertEqual(reads.withLock { $0 }, ["events since 1", "events since 2"])
  }

  func testCancellationLeavesTheSavedFrontierAvailableToTheNextOwner() async throws {
    let hold = Mutex(false)
    let gate = HTTPResponseGate()
    let started = expectation(description: "The request reached the event endpoint")
    let returned = expectation(description: "The held HTTP handler returned")
    let reads = Mutex<[String]>([])
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/projects/snapshot":
        reads.withLock { $0.append("snapshot") }
        return projectBaseline()
      case "/api/projects/events":
        guard try listEventsCursor(request, path: "/api/projects/events") == 1 else {
          throw URLError(.unsupportedURL)
        }
        reads.withLock { $0.append("events since 1") }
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
    reads.withLock { $0.removeAll() }
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let result = try await reopened.projectList()
    XCTAssertEqual(result.first?.name, "Launch")
    // The cancelled read left the saved frontier in place, so the next owner needs no snapshot.
    XCTAssertEqual(reads.withLock { $0 }, ["events since 1"])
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
