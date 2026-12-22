import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatSyncTests: XCTestCase {
  func testStructuredRunAndOrdinaryErrorsSurviveHTTPAndOfflineCache() async throws {
    for payload in [
      "null", #"{"error":"private diagnostic"}"#, #"{"error":"Timeout","extra":"future metadata"}"#
    ] {
      try await assertCanonicalFailureSurvivesHTTPAndOfflineCache(payload: payload)
    }
  }

  private func assertCanonicalFailureSurvivesHTTPAndOfflineCache(payload: String) async throws {
    let directory = CacheTestDirectory(owner: self)
    let offline = Mutex(false)
    let row = """
      {"id":"\(syncEventID(3))","chatThreadId":"\(syncThreadID)","runId":"\(syncRunID)","seqId":3,"createdAt":"2026-10-20T00:00:00Z","eventType":"run.failed","failureReason":"execution_timeout","payload":\(payload)}
      """
    let rejection = """
      {"id":"\(syncEventID(1))","chatThreadId":"\(syncThreadID)","runId":"\(syncRunID)","seqId":1,"createdAt":"2026-10-20T00:00:00Z","eventType":"input.rejected","payload":{"error":"Input rejected","userMessage":{"version":1,"parts":[{"type":"text","text":"Question"}]}}}
      """
    let outputError = """
      {"id":"\(syncEventID(2))","chatThreadId":"\(syncThreadID)","runId":"\(syncRunID)","seqId":2,"createdAt":"2026-10-20T00:00:00Z","eventType":"output.error","payload":{"error":"Ordinary output error"}}
      """
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET", let path = request.url?.path,
        [syncPath + "/event-snapshot", syncPath + "/event-rows"].contains(path)
      else { throw URLError(.unsupportedURL) }
      if offline.withLock({ $0 }) { throw URLError(.notConnectedToInternet) }
      switch path {
      case syncPath + "/event-snapshot": return syncMissingSnapshot()
      case syncPath + "/event-rows":
        return try chatEventRowsResponse(
          request, threadID: syncThreadID, rows: [rejection, outputError, row])
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let service = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let history = try await service.eventHistory(threadID: syncThreadID)
    XCTAssertEqual(history.latestFailureID, syncEventID(3))
    XCTAssertEqual(history.messages.first?.inputError, "Input rejected")
    XCTAssertEqual(history.messages[1].failure?.outputError, "Ordinary output error")
    XCTAssertEqual(history.messages.last?.failure?.reason, "execution_timeout")
    XCTAssertEqual(history.messages.last?.failure?.recovery(personalFramework: nil).kind, .timeout)
    offline.withLock { $0 = true }
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let cached = await reopened.cachedHistory(threadID: syncThreadID)
    XCTAssertEqual(cached?.latestFailureID, history.latestFailureID)
    XCTAssertEqual(cached?.messages.last?.failure?.reason, "execution_timeout")
    XCTAssertEqual(cached, history)
    let stored = try await directory.cache(scope: scope).loadHistory(threadID: syncThreadID)
    let retained = try XCTUnwrap(stored?.rows.last?.data)
    XCTAssertEqual(
      try JSONSerialization.jsonObject(with: retained) as? NSDictionary,
      try JSONSerialization.jsonObject(with: Data(row.utf8)) as? NSDictionary)
  }

  func testExtensionTailBecomesVisibleToAResidentReaderBeforeAnyForegroundRequest() async throws {
    let directory = CacheTestDirectory(owner: self)
    let later = Mutex(false)
    let offline = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      if offline.withLock({ $0 }) { throw URLError(.notConnectedToInternet) }
      switch request.url?.path {
      case syncPath + "/event-snapshot": return syncMissingSnapshot()
      case syncPath + "/event-rows":
        var rows = [syncRow(1, text: "First answer"), syncRow(2)]
        if later.withLock({ $0 }) {
          rows += syncSecondAnswer("New answer")
        }
        return try chatEventRowsResponse(request, threadID: syncThreadID, rows: rows)
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let app = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    _ = try await app.eventHistory(threadID: syncThreadID)
    later.withLock { $0 = true }
    let nse = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    try await nse.prefetchHistoryTail(threadID: syncThreadID)
    offline.withLock { $0 = true }
    let cached = await app.cachedHistory(threadID: syncThreadID)
    XCTAssertEqual(cached?.messages.map(\.text), ["First answer", "New answer"])
  }

  func testPreviousSchemaCacheRebuildsFromHeaderFreeSnapshotAndTail() async throws {
    let directory = CacheTestDirectory(owner: self)
    let requests = Mutex<[URLRequest]>([])
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case syncPath + "/event-snapshot":
        requests.withLock { $0.append(request) }
        return ChatHTTPResponse(
          body: """
            {"url":"https://\(request.url!.host!)/snapshot","expiresInSeconds":60,"lastEventId":"\(syncEventID(1))","lastSeqId":1}
            """)
      case "/snapshot" where request.httpMethod == "GET" && request.url?.query == nil:
        requests.withLock { $0.append(request) }
        return ChatHTTPResponse(body: syncRow(1, text: "Current snapshot") + "\n")
      case syncPath + "/event-rows":
        let page = try chatEventRowsResponse(
          request, threadID: syncThreadID, rows: [syncRow(2)], snapshot: (1, syncEventID(1)))
        requests.withLock { $0.append(request) }
        return page
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let cache = directory.cache(scope: scope)
    try await cache.replaceHistory(
      threadID: syncThreadID,
      rows: [
        ChatCacheEvent(
          id: syncEventID(1), seqID: 1, data: Data(syncRow(1, text: "Old cached output").utf8))
      ],
      cursor: ChatCacheCursor(eventID: syncEventID(1), seqID: 1), schemaVersion: 8)
    let service = ChatSync(
      client: fixture.client, cache: directory.cache(scope: scope))

    let previousSchemaHistory = await service.cachedHistory(threadID: syncThreadID)
    XCTAssertNil(previousSchemaHistory)
    let history = try await service.eventHistory(threadID: syncThreadID)
    XCTAssertEqual(history.messages.map(\.text), ["Current snapshot"])
    XCTAssertEqual(history.executionState, .completed)
    XCTAssertEqual(history.persistedEventIDs, Set([syncEventID(1), syncEventID(2)]))
    let observed = requests.withLock { $0 }
    XCTAssertTrue(observed.contains { $0.url?.path == syncPath + "/event-snapshot" })
    XCTAssertTrue(observed.contains { $0.url?.path == syncPath + "/event-rows" })
    XCTAssertTrue(
      observed.allSatisfy { $0.value(forHTTPHeaderField: "X-Chat-Event-Schema-Version") == nil })

    let restarted = ChatSync(
      client: fixture.client, cache: directory.cache(scope: scope))
    let restored = await restarted.cachedHistory(threadID: syncThreadID)
    XCTAssertEqual(restored?.messages.map(\.text), ["Current snapshot"])
    XCTAssertEqual(restored?.executionState, .completed)
    let durable = try await cache.loadHistory(threadID: syncThreadID)
    XCTAssertEqual(durable?.schemaVersion, 9)
  }

  func testUnavailableCacheRetainsDirtyRowsUntilLaterPersistenceSucceeds() async throws {
    let directory = CacheTestDirectory(owner: self)
    try FileManager.default.createDirectory(at: directory.url, withIntermediateDirectories: true)
    let blocker = directory.url.appendingPathComponent("ChatCache")
    try Data("A file prevents creating the cache directory".utf8).write(to: blocker)
    let hasNewTail = Mutex(false)
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case syncPath + "/event-snapshot": return syncMissingSnapshot()
      case syncPath + "/event-rows":
        var rows = [syncRow(1, text: "Initial answer"), syncRow(2)]
        if hasNewTail.withLock({ $0 }) {
          rows += syncSecondAnswer("Later answer")
        }
        return try chatEventRowsResponse(request, threadID: syncThreadID, rows: rows)
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let service = ChatSync(
      client: fixture.client, cache: directory.cache(scope: scope))
    let first = try await service.eventHistory(threadID: syncThreadID)
    _ = await service.releaseHistory(threadID: syncThreadID)
    let retained = await service.cachedHistory(threadID: syncThreadID)
    XCTAssertEqual(retained?.messages.map(\.text), ["Initial answer"])

    XCTAssertEqual(first.messages.map(\.text), ["Initial answer"])

    try FileManager.default.removeItem(at: blocker)
    hasNewTail.withLock { $0 = true }
    let latest = try await service.eventHistory(threadID: syncThreadID)
    XCTAssertEqual(latest.messages.map(\.text), ["Initial answer", "Later answer"])

    let restarted = ChatSync(
      client: fixture.client, cache: directory.cache(scope: scope))
    let restored = await restarted.cachedHistory(threadID: syncThreadID)
    XCTAssertEqual(restored?.messages.map(\.text), ["Initial answer", "Later answer"])
    XCTAssertEqual(restored?.executionState, .completed)
    XCTAssertEqual(restored?.persistedEventIDs, Set((1...4).map(syncEventID)))
  }

  func testOverlappingHistoryReadsCatchUpFromPriorCommittedCursor() async throws {
    let directory = CacheTestDirectory(owner: self)
    let firstTailStarted = expectation(description: "First history tail is in flight")
    let secondReadStarted = expectation(description: "Second history read is submitted")
    let releaseFirstTail = HTTPResponseGate()
    defer { releaseFirstTail.open() }
    let requests = Mutex<[URLRequest]>([])
    let startReads = Mutex(0)
    let tailReads = Mutex(0)
    let initialRows = [syncRow(1, text: "Initial answer"), syncRow(2)]
    let laterRows = syncSecondAnswer("Latest answer")
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case syncPath + "/event-snapshot":
        requests.withLock { $0.append(request) }
        return syncMissingSnapshot()
      case syncPath + "/event-rows":
        let cursor = try requireChatEventRowsRequest(request, threadID: syncThreadID) {
          (1...4).contains($0) ? syncEventID($0) : nil
        }
        requests.withLock { $0.append(request) }
        var rows = initialRows
        if cursor.after == 0 {
          let first = startReads.withLock {
            $0 += 1
            return $0 == 1
          }
          if first {
            firstTailStarted.fulfill()
            await releaseFirstTail.wait()
          } else {
            rows += laterRows
          }
        } else if cursor.after >= 2 {
          let firstConfirmation =
            cursor.after == 2
            && tailReads.withLock {
              $0 += 1
              return $0 == 1
            }
          if !firstConfirmation { rows += laterRows }
        }
        return try chatEventRowsResponse(request, threadID: syncThreadID, rows: rows)
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let service = ChatSync(
      client: fixture.client, cache: directory.cache(scope: scope))
    let firstRead = Task { try await service.eventHistory(threadID: syncThreadID) }
    addTeardownBlock {
      firstRead.cancel()
      releaseFirstTail.open()
      _ = await firstRead.result
    }
    await fulfillment(of: [firstTailStarted], timeout: 2)
    let prefetchStarted = expectation(description: "Notification prefetch started")
    let prefetchCancelled = expectation(
      description: "Prefetch cancels before the foreground response")
    let prefetch = Task {
      prefetchStarted.fulfill()
      do {
        try await service.prefetchHistory(threadID: syncThreadID)
        XCTFail("Cancelled prefetch must not complete a history read")
      } catch is CancellationError {
      } catch { XCTFail("Unexpected prefetch failure: \(error)") }
      prefetchCancelled.fulfill()
    }
    addTeardownBlock {
      prefetch.cancel()
      releaseFirstTail.open()
      await prefetch.value
    }
    await fulfillment(of: [prefetchStarted], timeout: 2)
    prefetch.cancel()
    await fulfillment(of: [prefetchCancelled], timeout: 2)
    let secondRead = Task {
      secondReadStarted.fulfill()
      return try await service.eventHistory(threadID: syncThreadID)
    }
    addTeardownBlock {
      secondRead.cancel()
      releaseFirstTail.open()
      _ = await secondRead.result
    }
    await fulfillment(of: [secondReadStarted], timeout: 2)
    releaseFirstTail.open()
    await prefetch.value
    let first = try await firstRead.value
    let second = try await secondRead.value

    XCTAssertEqual(first.messages.map(\.text), ["Initial answer"])
    XCTAssertEqual(second.messages.map(\.text), ["Initial answer", "Latest answer"])
    assertOverlappingHistoryRequests(requests.withLock { $0 })
    let cache = directory.cache(scope: scope)
    let durable = try await cache.loadHistory(threadID: syncThreadID)
    XCTAssertEqual(durable?.cursor, ChatCacheCursor(eventID: syncEventID(4), seqID: 4))
    let restarted = ChatSync(
      client: fixture.client, cache: directory.cache(scope: scope))
    let restored = await restarted.cachedHistory(threadID: syncThreadID)
    XCTAssertEqual(restored?.messages.map(\.text), ["Initial answer", "Latest answer"])
  }

  private func assertOverlappingHistoryRequests(_ observed: [URLRequest]) {
    XCTAssertEqual(
      observed.filter { $0.url?.path == syncPath + "/event-snapshot" }.count, 1)
    XCTAssertEqual(
      observed.filter { $0.url?.path == syncPath + "/event-rows" }.compactMap(syncSequence),
      [0, 2, 2])
  }

  func testWarmingSendsOneOrderedBatchFromResidentAndCompatibleDiskHistory() async throws {
    let directory = CacheTestDirectory(owner: self)
    let ids = (1...102).map { String(format: "62000000-0000-4000-8000-%012d", $0) }
    let old = ids[0]
    let lastStored = ids[100]
    let all = [syncThreadID] + ids
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case syncPath + "/event-snapshot": return syncMissingSnapshot()
      case syncPath + "/event-rows":
        return try chatEventRowsResponse(
          request, threadID: syncThreadID, rows: [syncRow(1, text: "Resident"), syncRow(2)])
      case "/api/chat/events/catch-up":
        let expected: [[Any]] =
          [[syncThreadID, 2]]
          + ids.enumerated().map { index, id in
            [id, (1...100).contains(index) ? index + 10 : 0]
          }
        guard matchesChatRequest(request, method: "POST", path: "/api/chat/events/catch-up"),
          let batch = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSArray,
          batch.isEqual(to: expected)
        else { throw URLError(.unsupportedURL) }
        let events = all.map { id in
          let row: String
          switch id {
          case old: row = syncRow(3, text: "Rebuilt", threadID: id)
          case lastStored:
            row = syncRow(111, text: "New tail", runID: syncSecondRunID, threadID: id)
          default: row = ""
          }
          return "\"\(id)\":[\(row)]"
        }
        return ChatHTTPResponse(
          body: """
            {"events":{\(events.joined(separator: ","))},"notFoundThreads":[]}
            """)
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let cache = directory.cache(scope: scope)
    let service = ChatSync(client: fixture.client, cache: cache)
    _ = try await service.eventHistory(threadID: syncThreadID)
    // The resident cursor must still win after its durable copy disappears.
    try await cache.deleteHistory(threadID: syncThreadID)
    for (index, id) in ids.dropLast().enumerated() {
      let sequence = index + 10
      let row = syncRow(sequence, text: "Stored", threadID: id)
      let cursor = ChatCacheCursor(eventID: syncEventID(sequence), seqID: sequence)
      try await cache.replaceHistory(
        threadID: id,
        rows: [ChatCacheEvent(id: syncEventID(sequence), seqID: sequence, data: Data(row.utf8))],
        cursor: cursor, schemaVersion: id == old ? 8 : 9)
    }
    try await service.warmHistories(threadIDs: [lastStored] + all.reversed() + [syncThreadID])

    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let rebuilt = await reopened.cachedHistory(threadID: old)
    let updated = await reopened.cachedHistory(threadID: lastStored)
    XCTAssertEqual(rebuilt?.messages.map(\.text), ["Rebuilt"])
    XCTAssertEqual(updated?.messages.map(\.text), ["Stored", "New tail"])
  }

  func testWarmingPersistsReturnedMessagesWhileAnotherSnapshotIsPending() async throws {
    let directory = CacheTestDirectory(owner: self)
    let readyID = "62000000-0000-4000-8000-000000000001"
    let started = expectation(description: "Snapshot request started")
    let release = HTTPResponseGate()
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/chat/events/catch-up":
        guard matchesChatRequest(request, method: "POST", path: "/api/chat/events/catch-up"),
          let batch = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSArray,
          batch.isEqual(to: [[syncThreadID, 0], [readyID, 0]])
        else { throw URLError(.unsupportedURL) }
        let row = syncRow(1, text: "Available offline", threadID: readyID)
        return ChatHTTPResponse(
          body: """
            {"events":{"\(readyID)":[\(row)]},"notFoundThreads":["\(syncThreadID)"]}
            """)
      case syncPath + "/event-snapshot":
        started.fulfill()
        await release.wait()
        throw URLError(.timedOut)
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let service = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let warming = Task { try await service.warmHistories(threadIDs: [syncThreadID, readyID]) }
    addTeardownBlock {
      warming.cancel()
      release.open()
      _ = await warming.result
    }
    await fulfillment(of: [started], timeout: 2)
    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let cached = await reopened.cachedHistory(threadID: readyID)
    XCTAssertEqual(cached?.messages.map(\.text), ["Available offline"])
    release.open()
    do {
      try await warming.value
      XCTFail("The snapshot timeout must reach the caller")
    } catch let error as URLError {
      XCTAssertEqual(error.code, .timedOut)
    }
  }

  func testForegroundCanOvertakeWarmingWhileAnotherChatRebuildsFromSnapshot() async throws {
    let directory = CacheTestDirectory(owner: self)
    let other = "62000000-0000-4000-8000-000000000001"
    let otherPath = "/api/chat-threads/" + other
    let started = expectation(description: "Background catch-up is in flight")
    let release = HTTPResponseGate()
    defer { release.open() }
    let initial = [syncRow(1, text: "First"), syncRow(2)]
    let fixture = ChatHTTPFixture.api { request in
      switch request.url?.path {
      case "/api/chat/events/catch-up":
        guard matchesChatRequest(request, method: "POST", path: "/api/chat/events/catch-up"),
          let batch = try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? NSArray
        else { throw URLError(.unsupportedURL) }
        if batch.isEqual(to: [[syncThreadID, 4], [other, 5]]) {
          return ChatHTTPResponse(
            body: """
              {"events":{"\(syncThreadID)":[],"\(other)":[]},"notFoundThreads":[]}
              """)
        }
        guard batch.isEqual(to: [[syncThreadID, 0], [other, 0]]) else {
          throw URLError(.unsupportedURL)
        }
        started.fulfill()
        await release.wait()
        return ChatHTTPResponse(
          body: """
            {"events":{"\(syncThreadID)":[\(initial.joined(separator: ","))]},"notFoundThreads":["\(other)"]}
            """)
      case syncPath + "/event-snapshot": return syncMissingSnapshot()
      case syncPath + "/event-rows":
        return try chatEventRowsResponse(
          request, threadID: syncThreadID, rows: initial + syncSecondAnswer("Latest"))
      case otherPath + "/event-snapshot":
        let host = try XCTUnwrap(request.url?.host)
        return ChatHTTPResponse(
          body: """
            {"url":"https://\(host)/snapshot","expiresInSeconds":60,"lastEventId":"\(syncEventID(5))","lastSeqId":5}
            """)
      case "/snapshot" where matchesChatRequest(request, method: "GET", path: "/snapshot"):
        return ChatHTTPResponse(body: syncRow(5, text: "Snapshot", threadID: other) + "\n")
      case otherPath + "/event-rows":
        return try chatEventRowsResponse(
          request, threadID: other, rows: [], snapshot: (5, syncEventID(5)))
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = syncScope(fixture)
    let service = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let ids = [syncThreadID, other]
    let warming = Task { try await service.warmHistories(threadIDs: ids) }
    addTeardownBlock {
      warming.cancel()
      release.open()
      _ = await warming.result
    }
    await fulfillment(of: [started], timeout: 2)
    let opened = expectation(description: "Foreground completes before warming")
    let foreground = Task {
      defer { opened.fulfill() }
      return try await service.eventHistory(threadID: syncThreadID)
    }
    addTeardownBlock {
      foreground.cancel()
      release.open()
      _ = await foreground.result
    }
    await fulfillment(of: [opened], timeout: 2)
    release.open()
    let latest = try await foreground.value
    XCTAssertEqual(latest.messages.map(\.text), ["First", "Latest"])
    try await warming.value
    try await service.warmHistories(threadIDs: ids)

    let reopened = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let retained = await reopened.cachedHistory(threadID: syncThreadID)
    let rebuilt = await reopened.cachedHistory(threadID: other)
    XCTAssertEqual(retained, latest)
    XCTAssertEqual(rebuilt?.messages.map(\.text), ["Snapshot"])
  }

  func testWarmingRejectsAnIncompleteBatchWithoutPublishingHistory() async throws {
    let directory = CacheTestDirectory(owner: self)
    let fixture = ChatHTTPFixture.api { request in
      guard matchesChatRequest(request, method: "POST", path: "/api/chat/events/catch-up") else {
        throw URLError(.unsupportedURL)
      }
      guard
        let batch = try? JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [[Any]],
        batch.count == 1, batch[0].count == 2,
        batch[0][0] as? String == syncThreadID, batch[0][1] as? Int == 0
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(body: "{\"events\":{},\"notFoundThreads\":[]}")
    }
    let service = ChatSync(
      client: fixture.client, cache: directory.cache(scope: syncScope(fixture)))
    do {
      try await service.warmHistories(threadIDs: [syncThreadID])
      XCTFail("An incomplete response must not become an empty cached conversation")
    } catch is ChatError {}
    let restored = await service.cachedHistory(threadID: syncThreadID)
    XCTAssertNil(restored)
  }
}

private let syncThreadID = "60000000-0000-4000-8000-000000000001"
private let syncRunID = "60000000-0000-4000-8000-000000000002"
private let syncSecondRunID = "60000000-0000-4000-8000-000000000003"
private let syncPath = "/api/chat-threads/" + syncThreadID

private func syncEventID(_ sequence: Int) -> String {
  String(format: "61000000-0000-4000-8000-%012d", sequence)
}

private func syncRow(
  _ sequence: Int, text: String? = nil, runID: String = syncRunID, threadID: String = syncThreadID
) -> String {
  let eventType = text == nil ? "run.completed" : "output.message"
  let payload = text.map { "{\"content\":\"\($0)\"}" } ?? "null"
  return """
    {"id":"\(syncEventID(sequence))","chatThreadId":"\(threadID)","runId":"\(runID)","revokesEventId":null,"contextType":null,"contextId":null,"runEventSequenceNumber":null,"runEventId":null,"seqId":\(sequence),"createdAt":"2026-10-03T00:00:00.000Z","eventType":"\(eventType)","payload":\(payload)}
    """
}

private func syncSequence(_ request: URLRequest) -> Int? {
  guard let url = request.url,
    let value = URLComponents(url: url, resolvingAgainstBaseURL: false)?
      .queryItems?.first(where: { $0.name == "sinceSeqId" })?.value
  else { return nil }
  return Int(value)
}

private func syncSecondAnswer(_ text: String) -> [String] {
  [syncRow(3, text: text, runID: syncSecondRunID), syncRow(4, runID: syncSecondRunID)]
}

private func syncScope(_ fixture: ChatHTTPFixture) -> ChatCacheScope {
  ChatCacheScope(apiBaseURL: fixture.baseURL, userID: "sync-user", workspaceID: "sync-workspace")
}

private func syncMissingSnapshot() -> ChatHTTPResponse {
  ChatHTTPResponse(
    status: 404,
    body: "{\"error\":{\"code\":\"CHAT_EVENT_SNAPSHOT_NOT_FOUND\",\"message\":\"No snapshot\"}}")
}
