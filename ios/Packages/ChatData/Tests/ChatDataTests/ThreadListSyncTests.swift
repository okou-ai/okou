import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@MainActor
final class ThreadListSyncTests: XCTestCase {
  func testRefreshAppliesListChangesAndChecksAbsencesEvenWithAnEmptyTail() async throws {
    let hidden = "10000000-0000-4000-8000-000000000006"
    let project = "30000000-0000-4000-8000-000000000001"
    let initial = [fixtureThread, newThread, deletedThread, hidden].enumerated().map {
      threadEventJSON(seq: $0.offset + 1, kind: "created", thread: $0.element)
    }
    let changes = try [
      threadEventJSON(seq: 5, kind: "renamed", thread: fixtureThread, title: "Moved"),
      listChange(6, "project_updated", fixtureThread, ["projectId": project]),
      listChange(7, "pinned", newThread, ["pinOrder": "a1"]),
      listChange(8, "pinned", fixtureThread, ["pinOrder": "a0"]),
      listChange(9, "sort_touched", hidden, ["hidden": true]),
      threadEventJSON(seq: 10, kind: "deleted", thread: deletedThread)
    ]
    let cursors = Mutex<[Int]>([])
    let fixture = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/chat-threads/snapshot" { return try emptySnapshot(request) }
      let since = try listEventsCursor(request, path: eventsPath)
      cursors.withLock { $0.append(since) }
      return try listEventsResponse(
        request, path: eventsPath, events: since == 0 ? initial : changes)
    }
    let directory = CacheTestDirectory(owner: self)
    let app = ChatSync(client: fixture.client, cache: directory.cache(scope: listScope(fixture)))
    try await app.prefetchThreadList()
    let updated = try await app.threadList()
    XCTAssertEqual(updated.threads.map(\.id), [fixtureThread, newThread])
    XCTAssertEqual(updated.threads.map(\.pinOrder), ["a0", "a1"])
    XCTAssertEqual(updated.threads.first?.title, "Moved")
    XCTAssertEqual(updated.threads.first?.projectId, project)
    XCTAssertEqual(updated.removedThreadIDs, [hidden, deletedThread])
    XCTAssertEqual(updated.deletedThreadIDs, [deletedThread])
    XCTAssertEqual(updated.eventIDs, Set((1...10).map(eventIdentity)))
    XCTAssertEqual(updated.cursor, ChatCacheCursor(eventID: eventIdentity(10), seqID: 10))

    let initial = await app.restoreThreadList()
    let restored = try XCTUnwrap(initial)
    XCTAssertEqual(restored.list.threads, updated.threads)
    let other = ChatSync(client: fixture.client, cache: directory.cache(scope: listScope(fixture)))
    try await other.markThreadUnavailable(newThread)
    try await other.markThreadUnavailable(deletedThread)
    let refreshed = try await app.threadList(reusing: restored.seed)
    XCTAssertEqual(refreshed.threads.map(\.id), [fixtureThread])
    XCTAssertEqual(refreshed.cursor, updated.cursor)
    XCTAssertEqual(refreshed.eventIDs, updated.eventIDs)
    XCTAssertEqual(refreshed.deletedThreadIDs, [newThread, deletedThread])
    XCTAssertTrue(refreshed.removedThreadIDs.isEmpty)
    XCTAssertEqual(refreshed.removalsToAcknowledge, [deletedThread])
    XCTAssertTrue(refreshed.isPersisted)
    XCTAssertEqual(cursors.withLock { $0 }, [0, 4, 10])
  }

  func testStartupChecksTheSharedSnapshotBeforeApplyingTheServerTail() async throws {
    let fixture = ChatHTTPFixture.api { request in
      guard try listEventsCursor(request, path: eventsPath) == 1 else {
        throw URLError(.unsupportedURL)
      }
      return try listEventsResponse(
        request, path: eventsPath,
        events: [threadEventJSON(seq: 2, kind: "renamed", thread: newThread, title: "Updated")])
    }
    let directory = CacheTestDirectory(owner: self)
    let app = ChatSync(client: fixture.client, cache: directory.cache(scope: listScope(fixture)))
    let writer = directory.cache(scope: listScope(fixture))
    try await replaceSnapshot(in: writer, thread: fixtureThread)
    let initial = await app.restoreThreadList()
    let restored = try XCTUnwrap(initial)
    XCTAssertEqual(restored.list.threads.map(\.id), [fixtureThread])

    try await replaceSnapshot(in: writer, thread: newThread)
    let refreshed = try await app.threadList(reusing: restored.seed)
    XCTAssertEqual(refreshed.threads.map(\.id), [newThread])
    XCTAssertEqual(refreshed.threads.first?.title, "Updated")
    XCTAssertTrue(refreshed.removedThreadIDs.isEmpty)
    XCTAssertEqual(refreshed.cursor, ChatCacheCursor(eventID: eventIdentity(2), seqID: 2))
  }

  func testStartupAdoptsASameCursorReplacementDuringAnEmptyRead() async throws {
    let started = expectation(description: "Startup catch-up reached the server")
    let gate = HTTPResponseGate()
    let fixture = ChatHTTPFixture.api { request in
      guard try listEventsCursor(request, path: eventsPath) == 1 else {
        throw URLError(.unsupportedURL)
      }
      started.fulfill()
      await gate.wait()
      return try listEventsResponse(request, path: eventsPath, events: [])
    }
    let directory = CacheTestDirectory(owner: self)
    let app = ChatSync(client: fixture.client, cache: directory.cache(scope: listScope(fixture)))
    let writer = directory.cache(scope: listScope(fixture))
    try await replaceSnapshot(in: writer, thread: fixtureThread)
    let initial = await app.restoreThreadList()
    let restored = try XCTUnwrap(initial)
    XCTAssertEqual(restored.list.threads.map(\.id), [fixtureThread])
    let refresh = Task { try await app.threadList(reusing: restored.seed) }
    addTeardownBlock {
      gate.open()
      refresh.cancel()
      _ = await refresh.result
    }
    await fulfillment(of: [started], timeout: 2)
    try await replaceSnapshot(in: writer, thread: newThread)
    gate.open()
    let list = try await refresh.value
    XCTAssertEqual(list.cursor, restored.list.cursor)
    XCTAssertEqual(list.threads.map(\.id), [newThread])
    XCTAssertEqual(list.removedThreadIDs, [fixtureThread])
  }

  func testEmptyResponseAdoptsTheExtensionCommitMadeDuringTheRequest() async throws {
    let started = expectation(description: "Foreground list read is in flight")
    let gate = HTTPResponseGate()
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/chat-threads/snapshot" { return try emptySnapshot(request) }
      let since = try listEventsCursor(request, path: eventsPath)
      if since == 0 {
        return try listEventsResponse(
          request, path: eventsPath,
          events: [
            threadEventJSON(seq: 1, kind: "created", thread: fixtureThread),
            threadEventJSON(seq: 2, kind: "created", thread: deletedThread)
          ])
      }
      guard since == 2 else { throw URLError(.unsupportedURL) }
      let foreground = reads.withLock {
        $0 += 1
        return $0 == 1
      }
      if foreground {
        started.fulfill()
        await gate.wait()
        return try listEventsResponse(request, path: eventsPath, events: [])
      }
      return try listEventsResponse(
        request, path: eventsPath,
        events: [
          threadEventJSON(seq: 3, kind: "renamed", thread: fixtureThread, title: "From push"),
          threadEventJSON(seq: 4, kind: "deleted", thread: deletedThread)
        ])
    }
    let directory = CacheTestDirectory(owner: self)
    func open() -> ChatSync {
      ChatSync(client: fixture.client, cache: directory.cache(scope: listScope(fixture)))
    }
    let app = open()
    try await app.prefetchThreadList()
    let refresh = Task { try await app.threadList() }
    addTeardownBlock {
      gate.open()
      refresh.cancel()
      _ = await refresh.result
    }
    await fulfillment(of: [started], timeout: 2)
    try await open().prefetchThreadList()
    gate.open()
    let list = try await refresh.value
    XCTAssertEqual(list.threads.map(\.id), [fixtureThread])
    XCTAssertEqual(list.threads.first?.title, "From push")
    XCTAssertEqual(list.cursor, ChatCacheCursor(eventID: eventIdentity(4), seqID: 4))
    XCTAssertEqual(list.eventIDs, Set((1...4).map(eventIdentity)))
    XCTAssertEqual(list.removedThreadIDs, [deletedThread])
    XCTAssertEqual(list.deletedThreadIDs, [deletedThread])
    XCTAssertTrue(list.isPersisted)
    let reopened = await open().cachedThreadList()
    XCTAssertEqual(reopened?.threads, list.threads)
    XCTAssertEqual(reopened?.cursor, list.cursor)
  }

  func testCompactionWithEmptyTailsKeepsObservedEventsAndDistinguishesMissingRows() async throws {
    let events =
      [
        threadEventJSON(seq: 1, kind: "created", thread: fixtureThread),
        threadEventJSON(seq: 2, kind: "created", thread: deletedThread),
        threadEventJSON(seq: 3, kind: "created", thread: newThread)
      ]
      + (4...100).map {
        threadEventJSON(seq: $0, kind: "renamed", thread: fixtureThread, title: "Title \($0)")
      } + [threadEventJSON(seq: 101, kind: "deleted", thread: deletedThread)]
    let snapshots = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/chat-threads/snapshot" {
        try requireListSnapshotRead(request)
        let first = snapshots.withLock {
          $0 += 1
          return $0 == 1
        }
        if first { return try emptySnapshot(request) }
        let host = try XCTUnwrap(request.url?.host)
        return ChatHTTPResponse(
          body: """
            {"url":"https://\(host)/list","expiresInSeconds":60,"latestEventId":"\(eventIdentity(102))","latestSeqId":102}
            """)
      }
      if matchesChatRequest(request, method: "GET", path: "/list") {
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[{"id":"\(fixtureThread)","title":"Title 100","createdAt":"\(fixtureDate)","updatedAt":"\(fixtureDate)","sortAt":"\(fixtureDate)","pinnedAt":null,"renamedAt":"\(fixtureDate)","archived":false}]}
            """)
      }
      return try listEventsResponse(request, path: eventsPath, events: events, pageSize: 50)
    }
    let directory = CacheTestDirectory(owner: self)
    let sync = ChatSync(client: fixture.client, cache: directory.cache(scope: listScope(fixture)))
    try await sync.prefetchThreadList()
    let compacted = try await sync.threadList()
    XCTAssertEqual(compacted.threads.map(\.id), [fixtureThread])
    XCTAssertEqual(compacted.cursor, ChatCacheCursor(eventID: eventIdentity(102), seqID: 102))
    XCTAssertEqual(compacted.eventIDs, Set((1...101).map(eventIdentity)))
    XCTAssertEqual(compacted.removedThreadIDs, [newThread])
    XCTAssertEqual(compacted.deletedThreadIDs, [deletedThread])
    XCTAssertEqual(compacted.removalsToAcknowledge, [deletedThread])
    XCTAssertTrue(compacted.isPersisted)
    let pending = await sync.pendingThreadAbsences()
    XCTAssertEqual(pending, [newThread])
  }

  func testEmptyListWithoutStorageCannotSatisfyRequiredPersistence() async throws {
    let fixture = ChatHTTPFixture.api { request in
      if request.url?.path == "/api/chat-threads/snapshot" { return try emptySnapshot(request) }
      return try listEventsResponse(request, path: eventsPath, events: [])
    }
    let sync = ChatSync(client: fixture.client)
    let list = try await sync.threadList()
    XCTAssertTrue(list.threads.isEmpty)
    XCTAssertFalse(list.isPersisted)
    do {
      try await sync.prefetchThreadList()
      XCTFail("Prefetch must confirm a durable list")
    } catch ChatCacheError.unavailable {}
  }
}

private let eventsPath = "/api/chat-threads/events"

private func replaceSnapshot(in cache: ChatCache, thread: String) async throws {
  let snapshot = #"{"cacheFormat":"projectEvents","chatThreads":[\#(threadJSON(id: thread))]}"#
  let cursor = ChatCacheCursor(eventID: eventIdentity(1), seqID: 1)
  let saved = try await cache.replaceThreadList(
    snapshot: Data(snapshot.utf8), cursor: cursor, events: [])
  XCTAssertTrue(saved)
}

private func listScope(_ fixture: ChatHTTPFixture) -> ChatCacheScope {
  ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace")
}

private func emptySnapshot(_ request: URLRequest) throws -> ChatHTTPResponse {
  try requireListSnapshotRead(request)
  return ChatHTTPResponse(body: #"{"chatThreads":[],"latestEventId":null,"latestSeqId":null}"#)
}

private func listChange(_ seq: Int, _ kind: String, _ thread: String, _ fields: [String: Any])
  throws -> String
{
  var event = fields
  event["id"] = eventIdentity(seq)
  event["seqId"] = seq
  event["kind"] = kind
  event["chatThreadId"] = thread
  event["title"] = NSNull()
  event["createdAt"] = fixtureDate
  return try JSONSerialization.string(withJSONObject: event)
}
