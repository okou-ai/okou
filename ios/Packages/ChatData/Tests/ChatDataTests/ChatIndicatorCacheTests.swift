import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatIndicatorCacheTests: XCTestCase {
  func testNewerReadWinsAcrossAppAndExtensionAndOnlyUnreadSurvivesRestart() async throws {
    let started = expectation(description: "First device read reached the server")
    let gate = HTTPResponseGate()
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "GET", path: "/api/indicators") else {
        return try indicatorMetadata(request)
      }
      let first = reads.withLock {
        $0 += 1
        return $0 == 1
      }
      if first {
        started.fulfill()
        await gate.wait()
      }
      return unreadResponse(later: !first, running: true)
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = indicatorScope(fixture)
    func open(_ identity: ChatCacheScope) -> ChatSync {
      ChatSync(client: fixture.client, cache: directory.cache(scope: identity))
    }
    let app = open(scope)
    try await app.prefetchThreadList()
    let slow = Task { try await app.indicators() }
    defer {
      gate.open()
      slow.cancel()
      _ = await slow.result
    }
    await fulfillment(of: [started], timeout: 2)
    let current = try await open(scope).indicators()
    XCTAssertEqual(current.threads[indicatorOtherThread], .active)
    XCTAssertEqual(current.unreadAt[indicatorThread], indicatorLaterDate)
    gate.open()
    let late = try await slow.value
    XCTAssertEqual(late.unreadAt[indicatorThread], indicatorLaterDate)
    let saved = await open(scope).cachedIndicators()
    XCTAssertEqual(saved?.indicators.threads, [indicatorThread: .unread])
    XCTAssertEqual(saved?.unreadAt[indicatorThread], indicatorLaterDate)
    let other = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "another-user", workspaceID: scope.workspaceID)
    let foreign = await open(other).cachedIndicators()
    XCTAssertNil(foreign)
    XCTAssertEqual(reads.withLock { $0 }, 2)
  }

  func testLateExtensionResponseCannotRestoreAConfirmedReadAndANewerReplyCan() async throws {
    let started = expectation(description: "Old extension unread response held")
    let gate = HTTPResponseGate()
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/indicators"):
        let count = reads.withLock {
          $0 += 1
          return $0
        }
        if count == 2 {
          started.fulfill()
          await gate.wait()
        }
        return unreadResponse(later: count > 2)
      case ("POST", "/api/chat-threads/\(indicatorThread)/mark-read"):
        XCTAssertNil(request.url?.query)
        return ChatHTTPResponse(body: #"{"lastReadAt":"2026-11-09T00:00:00Z"}"#)
      default: return try indicatorMetadata(request)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = indicatorScope(fixture)
    let app = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    try await app.prefetchThreadList()
    _ = try await app.indicators()
    let nse = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let stale = Task { try await nse.indicators() }
    addTeardownBlock {
      stale.cancel()
      gate.open()
      _ = await stale.result
    }
    await fulfillment(of: [started], timeout: 2)
    let commands = ChatCommands(client: fixture.client, sync: app)
    _ = try await commands.markRead(threadID: indicatorThread)
    gate.open()
    let staleResult = try await stale.value
    XCTAssertTrue(staleResult.unreadAt.isEmpty)
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let read = await reopened.cachedIndicators()
    XCTAssertTrue(read?.unreadAt.isEmpty == true)

    let reply = try await reopened.indicators()
    XCTAssertEqual(reply.unreadAt[indicatorThread], indicatorLaterDate)
    let savedReply = await app.cachedIndicators()
    XCTAssertEqual(savedReply?.unreadAt[indicatorThread], indicatorLaterDate)
  }

  func testBulkReadRetainsAReplyNewerThanItsStartingSnapshot() async throws {
    let started = expectation(description: "Bulk read is in flight")
    let gate = HTTPResponseGate()
    let later = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/indicators"): return unreadResponse(later: later.withLock { $0 })
      case ("POST", "/api/chat-thread-unreads/mark-read"):
        guard
          let body = try? JSONDecoder().decode(
            [String: String].self, from: chatRequestBody(request)),
          body.isEmpty
        else { throw URLError(.unsupportedURL) }
        started.fulfill()
        await gate.wait()
        return ChatHTTPResponse(status: 204, body: "")
      default: return try indicatorMetadata(request)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = indicatorScope(fixture)
    let app = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    try await app.prefetchThreadList()
    _ = try await app.indicators()
    let commands = ChatCommands(client: fixture.client, sync: app)
    let marking = Task { try await commands.markAllRead() }
    addTeardownBlock {
      marking.cancel()
      gate.open()
      _ = await marking.result
    }
    await fulfillment(of: [started], timeout: 2)
    later.withLock { $0 = true }
    let nse = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    _ = try await nse.indicators()
    gate.open()
    try await marking.value
    let saved = await app.cachedIndicators()
    XCTAssertEqual(saved?.unreadAt[indicatorThread], indicatorLaterDate)
  }

  func testWiderReceiptCannotClearANewerCachedDelivery() async throws {
    let terminal = ChatEvent(
      id: UUID().uuidString, runId: UUID().uuidString, createdAt: indicatorDate,
      eventType: .runCompleted)
    let boundary = try XCTUnwrap(ChatEventProjection.history(rows: [terminal]).readBoundary)
    let fixture = ChatHTTPFixture.api { request in
      if matchesChatRequest(request, method: "GET", path: "/api/indicators") {
        return unreadResponse(later: true)
      }
      guard
        matchesChatRequest(
          request, method: "POST", path: "/api/chat-threads/\(indicatorThread)/mark-read",
          query: ["throughEventId": terminal.id])
      else { return try indicatorMetadata(request) }
      return ChatHTTPResponse(body: #"{"lastReadAt":"2026-11-09T00:01:00Z"}"#)
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = indicatorScope(fixture)
    let sync = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    try await sync.prefetchThreadList()
    _ = try await sync.indicators()
    let confirmed = try await ChatCommands(client: fixture.client, sync: sync)
      .markRead(threadID: indicatorThread, through: boundary)
    XCTAssertEqual(confirmed, indicatorDate)
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let saved = await reopened.cachedIndicators()
    XCTAssertEqual(saved?.unreadAt[indicatorThread], indicatorLaterDate)
  }

  func testManualUnreadRejectsAnEarlierEmptyResponse() async throws {
    let started = expectation(description: "Old read response is in flight")
    let gate = HTTPResponseGate()
    let reads = Mutex(0)
    let fixture = ChatHTTPFixture.api { request in
      switch (request.httpMethod, request.url?.path) {
      case ("GET", "/api/indicators"):
        let first = reads.withLock {
          $0 += 1
          return $0 == 1
        }
        if first {
          started.fulfill()
          await gate.wait()
          return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
        }
        return unreadResponse()
      case ("POST", "/api/chat-threads/\(indicatorThread)/mark-unread"):
        return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
      default: return try indicatorMetadata(request)
      }
    }
    let directory = CacheTestDirectory(owner: self)
    let scope = indicatorScope(fixture)
    let app = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let nse = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let old = Task { try await nse.indicators() }
    addTeardownBlock {
      old.cancel()
      gate.open()
      _ = await old.result
    }
    await fulfillment(of: [started], timeout: 2)
    try await ChatCommands(client: fixture.client, sync: app).markUnread(threadID: indicatorThread)
    _ = try await app.indicators()
    gate.open()
    let result = try await old.value
    XCTAssertEqual(result.threads[indicatorThread], .unread)
    let saved = await app.cachedIndicators()
    XCTAssertEqual(saved?.unreadAt[indicatorThread], indicatorDate)
  }
}

private let indicatorThread = "66000000-0000-4000-8000-000000000001"
private let indicatorOtherThread = "66000000-0000-4000-8000-000000000002"
private let indicatorDate = Date(timeIntervalSince1970: 1_794_182_400)
private let indicatorLaterDate = indicatorDate.addingTimeInterval(60)

private func indicatorScope(_ fixture: ChatHTTPFixture) -> ChatCacheScope {
  ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace")
}

private func unreadResponse(later: Bool = false, running: Bool = false) -> ChatHTTPResponse {
  let timestamp = later ? "2026-11-09T00:01:00Z" : "2026-11-09T00:00:00Z"
  let activeThread = running ? ",\"\(indicatorOtherThread)\":\"active\"" : ""
  return ChatHTTPResponse(
    body: """
      {"threads":{"\(indicatorThread)":"unread"\(activeThread)},"unreadAt":{"\(indicatorThread)":"\(timestamp)"}}
      """)
}

private func indicatorMetadata(_ request: URLRequest) throws -> ChatHTTPResponse {
  switch request.url?.path {
  case "/api/chat-threads/snapshot":
    try requireListSnapshotRead(request)
    return ChatHTTPResponse.threadSnapshot(
      archive: """
        {"chatThreads":[{"id":"\(indicatorThread)","title":"Unread","createdAt":"2026-11-09T00:00:00Z","updatedAt":"2026-11-09T00:00:00Z","sortAt":"2026-11-09T00:00:00Z","pinnedAt":null,"renamedAt":null,"archived":false}]}
        """)
  case "/api/chat-threads/events":
    return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
  default: throw URLError(.unsupportedURL)
  }
}
