import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@testable import Okou

@MainActor
final class ChatIndicatorRefreshTests: XCTestCase {
  func testRejectedSnapshotRequestsCannotAdvanceTheReadOrItsCallback() async throws {
    let rejected = Mutex<[String]>([])
    let callbacks = Mutex<[String]>([])
    let fixture = IndicatorListFixture(
      onUnhandledRequest: { message in rejected.withLock { $0.append(message) } },
      beforeRead: { path in callbacks.withLock { $0.append(path) } })
    let path = "/api/chat-threads/snapshot"
    let client = fixture.http.client
    let extra = [URLQueryItem(name: "unexpected", value: "1")]
    for (method, query) in [("PATCH", []), ("GET", extra)] {
      do {
        _ = try await client.data(path, method: method, query: query)
        XCTFail("Expected the fixture to reject \(method) \(path) \(query)")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .unsupportedURL)
      }
    }
    XCTAssertEqual(rejected.withLock { $0.count }, 2)
    XCTAssertTrue(callbacks.withLock { $0.isEmpty })
    XCTAssertEqual(fixture.reads(path), 0)

    _ = try await client.data(path)
    XCTAssertEqual(callbacks.withLock { $0 }, [path])
    XCTAssertEqual(fixture.reads(path), 1)
  }

  func testListChangesKeepIndicatorsUntilTheirOwnInvalidationArrives() async throws {
    let fixture = IndicatorListFixture()
    let workspace = fixture.workspace()
    addTeardownBlock { await workspace.close().value }
    await workspace.refresh()
    XCTAssertEqual(workspace.list.threads.first?.indicator, .active)
    let initialIndicatorReads = fixture.reads("/api/indicators")

    fixture.state.values.withLock { $0.title = "Renamed remotely" }
    await workspace.refresh([.threadList])
    XCTAssertEqual(workspace.list.threads.first?.title, "Renamed remotely")
    XCTAssertEqual(workspace.list.threads.first?.indicator, .active)
    XCTAssertEqual(fixture.reads("/api/indicators"), initialIndicatorReads)
    let listReads = fixture.reads("/api/chat-threads/events")

    fixture.state.values.withLock { $0.indicator = "unread" }
    await workspace.refresh([.indicators])
    XCTAssertTrue(workspace.list.threads.first?.isUnread == true)
    XCTAssertEqual(fixture.reads("/api/indicators"), initialIndicatorReads + 1)
    XCTAssertEqual(fixture.reads("/api/chat-threads/events"), listReads)
  }

  func testSlowIndicatorsDoNotHoldTheFreshChatList() async throws {
    let gate = ModelResponseGate()
    let began = expectation(description: "The indicator response is held")
    let fixture = IndicatorListFixture(beforeRead: { path in
      if path == "/api/indicators" {
        began.fulfill()
        await gate.wait()
      }
    })
    let workspace = fixture.workspace()
    let refresh = Task { await workspace.refresh() }
    addTeardownBlock {
      gate.open()
      refresh.cancel()
      await workspace.close().value
      await refresh.value
    }
    await fulfillment(of: [began], timeout: 3)
    try await waitForBusinessResult(
      watching: workspace.list.threadsValue, in: workspace.graph
    ) { workspace.list.threads.first?.title == "Indicator fixture" }
    gate.open()
    await refresh.value
    XCTAssertEqual(workspace.list.threads.first?.indicator, .active)
  }

  func testIndicatorsArrivingBeforeMetadataStillMarkTheNewChatAsRunning() async throws {
    let gate = ModelResponseGate()
    let began = expectation(description: "The list response is held")
    let fixture = IndicatorListFixture(beforeRead: { path in
      if path == "/api/chat-threads/snapshot" {
        began.fulfill()
        await gate.wait()
      }
    })
    let workspace = fixture.workspace()
    let refresh = Task { await workspace.refresh() }
    addTeardownBlock {
      gate.open()
      refresh.cancel()
      await workspace.close().value
      await refresh.value
    }
    await fulfillment(of: [began], timeout: 3)
    try await waitForBusinessResult(
      watching: workspace.list.activeThreadIDsValue, in: workspace.graph
    ) { workspace.list.activeThreadIDs.contains(fixture.threadID) }
    gate.open()
    await refresh.value
    XCTAssertEqual(workspace.list.threads.first?.id, fixture.threadID)
    XCTAssertEqual(workspace.list.threads.first?.indicator, .active)
  }
}

private final class IndicatorListFixture: Sendable {
  struct Values: Sendable {
    var title = "Indicator fixture"
    var indicator = "active"
    var requests: [String: Int] = [:]
  }
  final class State: Sendable {
    let values = Mutex(Values())
  }
  let state = State()
  let threadID = UUID().uuidString.lowercased()
  let http: ChatHTTPFixture

  init(
    onUnhandledRequest: @escaping @Sendable (String) -> Void = { XCTFail($0) },
    beforeRead: @escaping @Sendable (String) async -> Void = { _ in }
  ) {
    let state = state
    let threadID = threadID
    http = ChatHTTPFixture(onUnhandledRequest: onUnhandledRequest) { request in
      let path = request.url!.path
      if path == "/api/chat-threads/snapshot" { try requireListSnapshotRead(request) }
      let current = state.values.withLock { value in
        value.requests[path, default: 0] += 1
        return (value.title, value.indicator)
      }
      await beforeRead(path)
      switch path {
      case "/api/chat-threads/snapshot":
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[{"id":"\(threadID)",\
            "title":"\(current.0)","createdAt":"2026-11-13T00:00:00Z",\
            "updatedAt":"2026-11-13T00:00:00Z",\
            "sortAt":"2026-11-13T00:00:00Z"}],"latestEventId":null,"latestSeqId":null}
            """)
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/indicators":
        return ChatHTTPResponse(
          body: """
            {"threads":{"\(threadID)":"\(current.1)"},\
            "unreadAt":{"\(threadID)":"2026-11-13T00:00:00Z"}}
            """)
      case "/api/chat/events/catch-up":
        return ChatHTTPResponse(body: #"{"events":{},"notFoundThreads":[],"archivedThreadIds":[]}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
  }

  func reads(_ path: String) -> Int { state.values.withLock { $0.requests[path, default: 0] } }

  @MainActor
  func workspace() -> WorkspaceStore {
    WorkspaceStore(client: http.client, webURL: http.baseURL)
  }
}
