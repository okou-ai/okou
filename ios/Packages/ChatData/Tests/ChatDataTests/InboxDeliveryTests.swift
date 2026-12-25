import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

private func inbox(
  _ request: URLRequest, changes: [String] = [], rows: [String] = [threadJSON(id: fixtureThread)]
) throws -> ChatHTTPResponse {
  if request.url?.path == "/api/chat-threads/snapshot" {
    try requireListSnapshotRead(request)
    return .threadSnapshot(
      archive: "{\"chatThreads\":[\(rows.joined(separator: ","))]}", cursor: (eventIdentity(2), 2))
  }
  return try listEventsResponse(request, path: listPath, events: changes, pageSize: 1)
}

private func unread(_ request: URLRequest, date: String = fixtureDate) throws -> ChatHTTPResponse {
  try request.require("GET", "/api/indicators")
  return .init(
    body: """
      {"threads":{"\(fixtureThread)":"unread","\(newThread)":"active"},"unreadAt":{"\(fixtureThread)":"\(date)","\(newThread)":"\(date)"}}
      """)
}

@MainActor
final class InboxDeliveryTests: XCTestCase {
  func testReopeningTheInboxReplaysSparseChangesAcrossPagesBeforePublishing() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      try inbox(
        req,
        changes: [
          threadEventJSON(seq: 7, kind: "created", thread: newThread),
          threadEventJSON(seq: 9, kind: "renamed", thread: newThread, title: "Q4"),
          threadEventJSON(seq: 16, kind: "deleted", thread: fixtureThread)
        ])
    }
    let result = try await files.open(api).threadList()
    XCTAssertEqual(result.threads.map(\.id), [newThread])
    XCTAssertEqual(result.deletedThreadIDs, [fixtureThread])
    XCTAssertEqual(trace.all.compactMap { chatQueryValue("sinceSeqId", in: $0) }, ["2", "7", "9"])
    let saved = await files.open(api).cachedThreadList()
    XCTAssertEqual(saved?.threads.first?.title, "Q4")
    XCTAssertEqual(saved?.cursor.seqID, 16)
  }

  func testReloadingAnUnchangedCursorDoesNotPublishAnExtraUpdate() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { try inbox($0) }
    let first = try await files.open(api).threadList()
    let next = files.open(api)
    let duplicate = await next.cachedThreadList(excluding: first.cursor)
    XCTAssertNil(duplicate)
    let refresh = try await next.threadList()
    XCTAssertEqual(refresh.threads.map(\.id), [fixtureThread])
    XCTAssertEqual(
      trace.all.compactMap { $0.url?.lastPathComponent }, ["snapshot", "events", "events"])
  }

  func testAlreadyConfirmedRemovalWinsOverAnOlderSnapshotAfterRestart() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { try inbox($0) }
    let app = files.open(api)
    try await app.prefetchThreadList()
    try await app.markThreadUnavailable(fixtureThread)
    let restored = await files.open(api).cachedThreadList()
    XCTAssertEqual(restored?.threads.count, 0)
    XCTAssertEqual(restored?.deletedThreadIDs, [fixtureThread])
  }

  func testACursorGapHidesNoDraftUntilTheServerConfirmsRemoval() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      if trace.all.count < 3 { return try inbox(req) }
      if trace.all.count == 3 {
        try req.require("GET", listPath, query: ["sinceSeqId": "2"])
        return .init(status: 410, errorCode: "EXPIRED", message: "List compacted")
      }
      if req.url?.path == listPath { return try .emptyThreadChanges(req) }
      try requireListSnapshotRead(req)
      return .threadSnapshot(archive: #"{"chatThreads":[]}"#, cursor: (eventIdentity(7), 7))
    }
    let app = files.open(api)
    try await app.prefetchThreadList()
    let updated = try await app.threadList()
    XCTAssertTrue(updated.threads.isEmpty)
    XCTAssertFalse(updated.deletedThreadIDs.contains(fixtureThread))
    let waiting = await files.open(api).pendingThreadAbsences()
    XCTAssertEqual(waiting, [fixtureThread])
    await app.resolveThreadAbsences(dismissing: [fixtureThread], unavailable: [])
    let resolved = await files.open(api).pendingThreadAbsences()
    XCTAssertTrue(resolved.isEmpty)
  }

  func testARepeatedListEventCannotReplaceTheLastGoodProjection() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      if trace.all.count < 3 { return try inbox(req) }
      try req.require("GET", listPath, query: ["sinceSeqId": "2"])
      let stale = threadEventJSON(seq: 2, kind: "deleted", thread: fixtureThread)
      return .init(body: "{\"events\":[\(stale)],\"hasMore\":false}")
    }
    let app = files.open(api)
    try await app.prefetchThreadList()
    do {
      _ = try await app.threadList()
      XCTFail("A stale deletion was applied")
    } catch ChatError.invalidContract(let reason) { XCTAssertTrue(reason.contains("order")) }
    let saved = await files.open(api).cachedThreads()
    XCTAssertEqual(saved?.map(\.id), [fixtureThread])
  }

  func testTheSameUserOnAnotherApiOriginCannotResumeAProductionInbox() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { try inbox($0) }
    try await files.open(api).prefetchThreadList()
    let test = ChatHTTPFixture.api { try inbox($0, rows: []) }
    let foreign = await files.open(test).cachedThreads()
    let local = await files.open(api).cachedThreads()
    XCTAssertNil(foreign)
    XCTAssertEqual(local?.first?.id, fixtureThread)
  }

  func testBadgeServiceOutageStillLetsPeopleOpenTheirConversations() async throws {
    let api = ChatHTTPFixture.api { req in
      if req.url?.path != "/api/indicators" { return try inbox(req) }
      try req.require("GET", "/api/indicators")
      return .init(status: 503, errorCode: "UNAVAILABLE", message: "Offline")
    }
    let result = try await ChatSync(client: api.client).threadsWithIndicators()
    XCTAssertEqual(result.threads.map(\.id), [fixtureThread])
    XCTAssertNil(result.indicators)
  }

  func testASessionRevokedDuringBadgeRefreshBlocksTheWholeRead() async throws {
    let api = ChatHTTPFixture.api { req in
      guard req.url?.path == "/api/indicators" else { return try inbox(req) }
      try req.require("GET", "/api/indicators")
      return .init(status: 401, errorCode: "UNAUTHORIZED", message: "Revoked")
    }
    do {
      _ = try await ChatSync(client: api.client).threads()
      XCTFail("Revoked session showed a list")
    } catch let error as APIClientError { XCTAssertEqual(error.statusCode, 401) }
  }

  func testOfflineBadgesRestoreUnreadDeliveriesWithoutPhantomRunningTasks() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { try unread($0) }
    let presented = try await files.open(api).indicators()
    XCTAssertEqual(presented.threads[newThread], .active)
    let reopened = await files.open(api).cachedIndicators()
    XCTAssertEqual(reopened?.indicators.threads, [fixtureThread: .unread])
    XCTAssertEqual(reopened?.unreadAt[fixtureThread], presented.unreadAt[fixtureThread])
  }

  func testAnOldMarkReadReceiptLeavesTheNewerNotificationUnread() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { req in
      if req.httpMethod == "GET" { return try unread(req) }
      try req.require("POST", "/api/chat-threads/\(fixtureThread)/mark-read")
      return .init(body: #"{"lastReadAt":"2026-09-17T09:59:59.000Z"}"#)
    }
    let sync = files.open(api)
    let before = try await sync.indicators()
    try await ChatCommands(client: api.client, sync: sync).markRead(threadID: fixtureThread)
    let saved = await files.open(api).cachedIndicators()
    XCTAssertEqual(saved?.unreadAt[fixtureThread], try XCTUnwrap(before.unreadAt[fixtureThread]))
  }

  func testALatePushRefreshCannotResurrectAnAcknowledgedBadge() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let started = HTTPResponseGate()
    let release = HTTPResponseGate()
    let api = trace.server { req in
      if req.httpMethod == "POST" {
        try req.require("POST", "/api/chat-threads/\(fixtureThread)/mark-read")
        return try .init(json: ["lastReadAt": fixtureDate])
      }
      if trace.all.count == 2 {
        started.open()
        await release.wait()
      }
      return try unread(req)
    }
    let app = files.open(api)
    _ = try await app.indicators()
    let other = files.open(api)
    async let pending = other.indicators()
    await started.wait()
    defer { release.open() }
    try await ChatCommands(client: api.client, sync: app).markRead(threadID: fixtureThread)
    release.open()
    let result = try await pending
    XCTAssertNil(result.threads[fixtureThread])
    let restored = await files.open(api).cachedIndicators()
    XCTAssertEqual(restored?.unreadAt.count, 0)
  }

  func testAnOlderForegroundReadCannotTreatAPushSnapshotAsLiveRunState() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let started = HTTPResponseGate()
    let release = HTTPResponseGate()
    let api = trace.server { req in
      if trace.all.count == 1 {
        started.open()
        await release.wait()
      }
      return try unread(req)
    }
    let app = files.open(api)
    async let pending = app.liveIndicators()
    await started.wait()
    defer { release.open() }
    _ = try await files.open(api).indicators()
    release.open()
    let superseded = try await pending
    XCTAssertNil(superseded)
    let restored = await app.cachedIndicators()
    XCTAssertEqual(restored?.indicators.threads, [fixtureThread: .unread])
    let fresh = try await app.liveIndicators()
    XCTAssertEqual(fresh?.threads[newThread], .active)
  }

  func testMarkAllReadIsBoundToTheVisibleListAndLeavesMutedChatsAlone() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { req in
      if req.httpMethod == "POST" {
        try req.require("POST", "/api/chat-thread-unreads/mark-read")
        return .init(status: 204, body: "")
      }
      if req.url?.path == "/api/indicators" {
        try req.require("GET", "/api/indicators")
        return .init(
          body: """
            {"threads":{"\(fixtureThread)":"unread","\(newThread)":"unread"},"unreadAt":{"\(fixtureThread)":"\(fixtureDate)","\(newThread)":"\(fixtureDate)"}}
            """)
      }
      let muted = threadJSON(id: newThread).replacingOccurrences(
        of: "\"archived\":false", with: "\"archived\":false,\"muted\":true")
      return try inbox(req, rows: [threadJSON(id: fixtureThread), muted])
    }
    let sync = files.open(api)
    let before = try await sync.threads()
    XCTAssertEqual(before.filter { $0.indicator == .unread }.map(\.id), [fixtureThread])
    try await ChatCommands(client: api.client, sync: sync).markAllRead()
    let saved = await files.open(api).cachedIndicators()
    XCTAssertEqual(saved?.indicators.threads, [newThread: .unread])
  }
}
