import ChatData
import ChatDataTestSupport
import ChatDomain
import XCTest

private func question(_ number: Int, _ text: String) -> String {
  eventJSON(seq: number, type: "input.prompt", payload: userPayload(text))
}

private func position(_ number: Int) -> ChatCacheCursor {
  .init(eventID: eventIdentity(number), seqID: number)
}

private func entry(_ number: Int, _ text: String) -> ChatCacheEvent {
  .init(id: eventIdentity(number), seqID: number, data: Data(question(number, text).utf8))
}

@MainActor
final class HistoryContinuityTests: XCTestCase {
  func testOpeningOfflineAfterAColdStartRestoresTheLastCompletedTurn() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      try conversationLog(
        req, rows: [question(11, "departure gate"), eventJSON(seq: 15, type: "run.completed")])
    }
    try await files.open(api).prefetchHistory(threadID: fixtureThread)
    let count = trace.all.count
    let offline = await files.open(api).cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(offline?.messages.map(\.text), ["departure gate"])
    XCTAssertEqual(offline?.readBoundary?.eventID, eventIdentity(15))
    XCTAssertEqual(offline?.executionState, .completed)
    XCTAssertEqual(trace.all.count, count)
  }

  func testFinalReadSeesAnAnswerThatArrivesDuringTheInitialDownload() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      var rows = [question(1, "now?")]
      if chatQueryValue("sinceSeqId", in: req) == "1" {
        rows.append(eventJSON(seq: 5, type: "run.completed"))
      }
      return try conversationLog(req, rows: rows)
    }
    let result = try await ChatSync(client: api.client).eventHistory(threadID: fixtureThread)
    XCTAssertEqual(result.readBoundary?.eventID, eventIdentity(5))
    XCTAssertEqual(
      trace.all.compactMap { chatQueryValue("sinceEventId", in: $0) }, [eventIdentity(1)])
  }

  func testNotificationCatchUpOvertakesAnOpenConversation() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      var rows = [question(1, "lunch")]
      if trace.all.count > 3 { rows.append(question(7, "dinner")) }
      return try conversationLog(req, rows: rows)
    }
    let app = files.open(api)
    let original = try await app.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(original.messages.map(\.text), ["lunch"])
    try await files.open(api).prefetchHistoryTail(threadID: fixtureThread)
    let updated = await app.cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(updated?.messages.map(\.text), ["lunch", "dinner"])
    XCTAssertEqual(trace.all.filter { $0.url?.path == snapshotPath }.count, 1)
    XCTAssertEqual(
      trace.all.last.flatMap { chatQueryValue("sinceEventId", in: $0) }, eventIdentity(1))
  }

  func testExpiredHistoryResumesFromANewSnapshotWithoutMixingGenerations() async throws {
    let files = CacheTestDirectory(owner: self)
    let trace = RequestEvidence()
    let api = trace.server { req in
      if trace.all.count == 4 {
        try req.require(
          "GET", rowPath,
          query: ["sinceSeqId": "3", "sinceEventId": eventIdentity(3), "limit": "50"])
        return .init(status: 410, errorCode: "EXPIRED", message: "Rebuild")
      }
      return try conversationLog(
        req, rows: [trace.all.count < 4 ? question(3, "old") : question(8, "recovered")])
    }
    let app = files.open(api)
    try await app.prefetchHistory(threadID: fixtureThread)
    let rebuilt = try await app.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(rebuilt.messages.map(\.text), ["recovered"])
    let persisted = await files.open(api).cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(persisted?.persistedEventIDs, [eventIdentity(8)])
  }

  func testASecondExpiryCannotTriggerAnInfiniteRebuild() async throws {
    let trace = RequestEvidence()
    let api = trace.server { req in
      if req.url?.path == snapshotPath { return try conversationLog(req, rows: []) }
      try req.require("GET", rowPath, query: ["sinceSeqId": "0", "limit": "50"])
      return .init(status: 410, errorCode: "EXPIRED", message: "Too old")
    }
    do {
      _ = try await ChatSync(client: api.client).eventHistory(threadID: fixtureThread)
      XCTFail("Immediately expired history was shown")
    } catch ChatError.invalidContract(let reason) { XCTAssertTrue(reason.contains("expired")) }
    XCTAssertEqual(trace.all.count, 2)
  }

  func testFailedContinuationNeverPublishesAPartialConversation() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { req in
      if req.url?.path == snapshotPath { return try conversationLog(req, rows: []) }
      if chatQueryValue("sinceSeqId", in: req) == "50" {
        try req.require(
          "GET", rowPath,
          query: ["sinceSeqId": "50", "sinceEventId": eventIdentity(50), "limit": "50"])
        throw URLError(.notConnectedToInternet)
      }
      return try conversationLog(req, rows: (1...51).map { question($0, "item \($0)") })
    }
    do {
      try await files.open(api).prefetchHistory(threadID: fixtureThread)
      XCTFail("Last page was unavailable")
    } catch { XCTAssertEqual((error as? URLError)?.code, .notConnectedToInternet) }
    let restored = await files.open(api).cachedHistory(threadID: fixtureThread)
    XCTAssertNil(restored)
  }

  func testADeletedChatAndAMissingSnapshotHaveDifferentConsequences() async throws {
    let api = ChatHTTPFixture.api { req in
      try req.require("GET", "/api/chat-threads/\(fixtureThread)")
      return .init(status: 404, errorCode: "NOT_FOUND", message: "Removed")
    }
    do {
      try await ChatSync(client: api.client).confirmThreadAvailable(threadID: fixtureThread)
      XCTFail("Unavailable chat was opened")
    } catch let missing as UnavailableChatThread { XCTAssertEqual(missing.id, fixtureThread) }
  }

  func testMissingDataFromAnUnrelatedRouteCannotEvictAnExistingChat() async throws {
    let api = ChatHTTPFixture.api { req in
      try req.require("GET", snapshotPath)
      return .init(status: 404, errorCode: "NOT_FOUND", message: "Proxy")
    }
    do {
      _ = try await ChatSync(client: api.client).eventHistory(threadID: fixtureThread)
      XCTFail("Proxy error was treated as an empty chat")
    } catch let error as APIClientError { XCTAssertEqual(error.serverCode, "NOT_FOUND") }
  }

  func testSwitchingWorkspaceNeverShowsTheSameNamedChatFromTheFirstWorkspace() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { try conversationLog($0, rows: [question(1, "confidential")]) }
    try await files.open(api).prefetchHistory(threadID: fixtureThread)
    let other = ChatCacheScope(
      apiBaseURL: api.baseURL, userID: ChatHTTPFixture.userID, workspaceID: "org_guest")
    let hidden = await files.open(api, scope: other).cachedHistory(threadID: fixtureThread)
    let own = await files.open(api).cachedHistory(threadID: fixtureThread)
    XCTAssertNil(hidden)
    XCTAssertEqual(own?.messages.first?.text, "confidential")
  }

  func testReleasingMemoryLeavesADurableHistoryForNavigationBack() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { try conversationLog($0, rows: [question(42, "map")]) }
    let app = files.open(api)
    try await app.prefetchHistory(threadID: fixtureThread)
    let evicted = await app.releaseHistory(threadID: fixtureThread)
    let restored = await app.cachedHistory(threadID: fixtureThread)
    XCTAssertTrue(evicted)
    XCTAssertEqual(restored?.messages.map(\.text), ["map"])
  }

  func testTwoProcessesCommittingOverlappingPagesKeepTheLongestVerifiedPrefix() async throws {
    let files = CacheTestDirectory(owner: self)
    let api = ChatHTTPFixture.api { _ in throw URLError(.unsupportedURL) }
    let app = files.cache(scope: api.memberScope)
    let push = files.cache(scope: api.memberScope)
    try await app.replaceHistory(
      threadID: fixtureThread, rows: [entry(2, "A")], cursor: position(2), schemaVersion: 1)
    try await push.appendHistory(
      threadID: fixtureThread, rows: [entry(4, "B"), entry(6, "C")], cursor: position(6),
      schemaVersion: 1)
    try await app.appendHistory(
      threadID: fixtureThread, rows: [entry(4, "B")], cursor: position(4), schemaVersion: 1)
    let saved = try await files.cache(scope: api.memberScope).loadHistory(threadID: fixtureThread)
    XCTAssertEqual(saved?.cursor, position(6))
    XCTAssertEqual(saved?.rows.map(\.seqID), [2, 4, 6])
  }

  func testAnOverlappingPageWithAlteredContentIsRejectedAtomically() async throws {
    let api = ChatHTTPFixture.api { _ in throw URLError(.unsupportedURL) }
    let files = CacheTestDirectory(owner: self)
    let cache = files.cache(scope: api.memberScope)
    try await cache.replaceHistory(
      threadID: fixtureThread, rows: [entry(4, "A")], cursor: position(4), schemaVersion: 2)
    do {
      try await cache.appendHistory(
        threadID: fixtureThread, rows: [entry(4, "X"), entry(8, "B")], cursor: position(8),
        schemaVersion: 2)
      XCTFail("Conflicting history accepted")
    } catch ChatCacheError.invalidEventSequence {
      let saved = try await files.cache(scope: api.memberScope).loadHistory(threadID: fixtureThread)
      XCTAssertEqual(saved?.rows, [entry(4, "A")])
      XCTAssertEqual(saved?.cursor, position(4))
    }
  }

  func testAnOldExtensionCannotDowngradeAnUpgradedAppsDatabase() async throws {
    let api = ChatHTTPFixture.api { _ in throw URLError(.unsupportedURL) }
    let files = CacheTestDirectory(owner: self)
    let app = files.cache(scope: api.memberScope)
    try await app.replaceHistory(
      threadID: fixtureThread, rows: [entry(1, "new")], cursor: position(1), schemaVersion: 4)
    do {
      try await files.cache(scope: api.memberScope).replaceHistory(
        threadID: fixtureThread, rows: [entry(8, "unsupported")], cursor: position(8),
        schemaVersion: 3)
      XCTFail("Old extension overwrote the new schema")
    } catch ChatCacheError.incompatibleHistorySchema {
      let saved = try await app.loadHistory(threadID: fixtureThread)
      XCTAssertEqual(saved?.schemaVersion, 4)
      XCTAssertEqual(saved?.rows, [entry(1, "new")])
    }
  }
}
