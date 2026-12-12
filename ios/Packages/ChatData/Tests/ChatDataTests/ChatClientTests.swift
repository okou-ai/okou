import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatClientTests: XCTestCase {

  func testPaymentRequiredResponsesShowTheLimitForTheRequestedAction() async throws {
    let cases = [
      (
        "/api/chat/events", "INSUFFICIENT_CREDITS",
        "Insufficient credits. Add credits or connect a personal Codex or Claude subscription to continue.",
        "Out of credits"
      ),
      (
        "/api/chat/events", "PRO_REQUIRED", "This model requires a paid plan.",
        "This action is unavailable on your current plan."
      ),
      (
        "/api/voice-io/polish/segments", "AUDIO_INPUT_QUOTA_EXCEEDED",
        "Audio input quota exceeded. Upgrade to Pro or Team for unlimited audio input.",
        "Your voice input limit has been reached."
      )
    ]
    for (path, code, message, expected) in cases {
      let fixture = ChatHTTPFixture { request in
        guard request.httpMethod == "POST", request.url?.path == path else {
          throw URLError(.unsupportedURL)
        }
        return try ChatHTTPResponse(
          status: 402, json: ["error": ["code": code, "message": message]])
      }
      do {
        let body =
          path == "/api/chat/events"
          ? #"{"threadId":"\#(fixtureThread)","interruptsRunId":"\#(fixtureRun)"}"#
          : #"{"segments":["Hello"]}"#
        _ = try await fixture.client.data(path, method: "POST", body: Data(body.utf8))
        XCTFail("Expected the request to be rejected")
      } catch let error as APIClientError {
        XCTAssertEqual(error.serverCode, code)
        XCTAssertEqual(error.localizedDescription, expected)
      }
    }
  }

  func testUpgradeRequiredBlocksHistory() async throws {
    let fixture = ChatHTTPFixture { request in
      guard
        matchesChatRequest(
          request, method: "GET", path: "/api/chat-threads/\(fixtureThread)/event-snapshot")
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(
        status: 426, body: "{\"error\":{\"message\":\"Client update required\"}}")
    }
    do {
      _ = try await ChatSync(client: fixture.client).eventHistory(threadID: fixtureThread)
      XCTFail("Expected upgrade-required response")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 426)
      XCTAssertEqual(error.errorDescription, "Update Okou to continue.")
    }
  }

  func testFirstPartyRequestsSendTheInstallationChannel() async throws {
    for channel in ClientDistribution.allCases {
      let fixture = ChatHTTPFixture { request in
        guard request.httpMethod == "GET", request.url?.path == "/api/feature-switches/enabled"
        else { throw URLError(.unsupportedURL) }
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Client-Distribution"), channel.rawValue)
        return ChatHTTPResponse(body: "{}")
      }
      let client = APIClient(
        baseURL: fixture.baseURL, clientVersion: "1.0.0", session: fixture.session,
        distribution: { channel }, bearerToken: { "test-token" }
      )
      _ = try await client.data("/api/feature-switches/enabled")
    }
  }

  func testListReplaysRenameDeletionAndNewThreadAfterSnapshot() async throws {
    let fixture = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[\(threadJSON(id: fixtureThread, date: "2026-09-17T10:00:00.123456")),\(threadJSON(id: deletedThread, date: "2026-09-17T10:00:00"))],"latestEventId":"\(eventIdentity(10))","latestSeqId":10}
            """)
      case "/api/chat-threads/events":
        return try listEventsResponse(
          request, path: "/api/chat-threads/events",
          events: [
            threadEventJSON(seq: 11, kind: "renamed", thread: fixtureThread, title: "Latest title"),
            threadEventJSON(seq: 12, kind: "deleted", thread: deletedThread),
            threadEventJSON(seq: 13, kind: "created", thread: newThread)
          ])
      case "/api/indicators":
        return ChatHTTPResponse(
          body: "{\"unreadAt\":{},\"threads\":{\"\(fixtureThread)\":\"unread\"}}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let threads = try await ChatSync(client: fixture.client).threads()
    XCTAssertEqual(Set(threads.map(\.id)), [fixtureThread, newThread])
    XCTAssertEqual(threads.first(where: { $0.id == fixtureThread })?.title, "Latest title")
    XCTAssertEqual(threads.first(where: { $0.id == fixtureThread })?.indicator, .unread)
    let snapshotThread = try XCTUnwrap(threads.first(where: { $0.id == fixtureThread }))
    XCTAssertEqual(
      snapshotThread.createdAt.timeIntervalSince1970, 1_789_639_200.123456, accuracy: 0.000001)
  }

  func testServerTimestampsKeepTheirUTCInstantsAndPrecisionAcrossOfflineRestart() async throws {
    let directory = CacheTestDirectory(owner: self)
    let dates: [(value: String, seconds: TimeInterval)] = [
      ("2026-09-17T10:00:00.123Z", 1_789_639_200.123),
      ("2026-09-17T10:00:00Z", 1_789_639_200),
      ("2026-09-17T10:00:00.123456", 1_789_639_200.123456),
      ("2026-09-17T10:00:01", 1_789_639_201),
      ("2026-09-17T18:00:00.123+08:00", 1_789_639_200.123),
      ("2026-09-17T05:00:02-05:00", 1_789_639_202)
    ]
    let snapshot = dates.enumerated().map { index, date in
      threadJSON(id: eventIdentity(index + 1), date: date.value)
    }.joined(separator: ",")
    let fixture = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        return ChatHTTPResponse(
          body: "{\"chatThreads\":[\(snapshot)],\"latestEventId\":null,\"latestSeqId\":null}")
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
      case "/api/indicators":
        return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
      default: throw URLError(.unsupportedURL)
      }
    }
    addTeardownBlock { fixture.session.invalidateAndCancel() }
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "timestamp-user", workspaceID: "timestamp-workspace")
    let cache = directory.cache(scope: scope)
    let service = ChatSync(client: fixture.client, cache: cache)
    let online = try await service.threads()
    await cache.close()
    fixture.session.invalidateAndCancel()
    let reopened = directory.cache(scope: scope)
    let restored = await ChatSync(client: fixture.client, cache: reopened).cachedThreads()
    for threads in [online, try XCTUnwrap(restored)] {
      XCTAssertEqual(threads.count, dates.count)
      for (index, date) in dates.enumerated() {
        let thread = try XCTUnwrap(threads.first { $0.id == eventIdentity(index + 1) })
        XCTAssertEqual(thread.createdAt.timeIntervalSince1970, date.seconds, accuracy: 0.000001)
        XCTAssertEqual(thread.updatedAt.timeIntervalSince1970, date.seconds, accuracy: 0.000001)
        XCTAssertEqual(thread.sortAt.timeIntervalSince1970, date.seconds, accuracy: 0.000001)
      }
    }
  }

  func testListKeepsArchivedSnapshotAndReplaysUnarchive() async throws {
    let archivedThread = threadJSON(id: fixtureThread)
      .replacingOccurrences(of: "\"renamedAt\":null", with: "\"archived\":true,\"renamedAt\":null")
    let snapshotOnly = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        return ChatHTTPResponse(
          body: "{\"chatThreads\":[\(archivedThread)],\"latestSeqId\":null}")
      case "/api/chat-threads/events":
        return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
      case "/api/indicators":
        return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let archived = try await ChatSync(client: snapshotOnly.client).threads()
    XCTAssertEqual(archived.first?.isArchived, true)

    let unarchivedEvent = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        return ChatHTTPResponse(
          body: "{\"chatThreads\":[\(archivedThread)],\"latestSeqId\":10}")
      case "/api/chat-threads/events":
        return try listEventsResponse(
          request, path: "/api/chat-threads/events",
          events: [threadEventJSON(seq: 11, kind: "unarchived", thread: fixtureThread)])
      case "/api/indicators":
        return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let unarchived = try await ChatSync(client: unarchivedEvent.client).threads()
    XCTAssertEqual(unarchived.first?.isArchived, false)
  }

  func testRestartReadsCachedListAndHistoryBeforeIncrementalCatchUp() async throws {
    let directory = try temporaryChatCacheDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let requests = Mutex<[String]>([])
    let fixture = ChatHTTPFixture(
      onHandledRequest: { request in
        let since = chatQueryValue("sinceSeqId", in: request)
        requests.withLock { $0.append("\(request.url!.path)?\(since ?? "")") }
      },
      handler: { request in
        let path = request.url?.path ?? ""
        if path == "/api/chat-threads/snapshot" { try requireListSnapshotRead(request) }
        switch path {
        case "/api/chat-threads/snapshot":
          return ChatHTTPResponse(
            body: """
              {"url":"https://\(request.url!.host!)/list-snapshot","latestEventId":"\(eventIdentity(10))","latestSeqId":10}
              """)
        case "/list-snapshot" where request.httpMethod == "GET" && request.url?.query == nil:
          return ChatHTTPResponse(body: "{\"chatThreads\":[\(threadJSON(id: fixtureThread))]}")
        case "/api/chat-threads/events":
          return try listEventsResponse(
            request, path: "/api/chat-threads/events",
            events: [
              threadEventJSON(
                seq: 11, kind: "renamed", thread: fixtureThread, title: "Synced title")
            ])
        case "/api/indicators":
          return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
        case "/api/chat-threads/\(fixtureThread)/event-snapshot":
          return ChatHTTPResponse(
            body: """
              {"url":"https://\(request.url!.host!)/history-snapshot","lastEventId":"\(eventIdentity(1))","lastSeqId":1}
              """)
        case "/history-snapshot" where request.httpMethod == "GET" && request.url?.query == nil:
          return ChatHTTPResponse(
            body: eventJSON(seq: 1, type: "input.prompt", payload: userPayload("Hello")) + "\n")
        case "/api/chat-threads/\(fixtureThread)/event-rows":
          return try chatEventRowsResponse(
            request, threadID: fixtureThread,
            rows: [
              eventJSON(seq: 2, type: "output.message", payload: #"{"content":"Answer"}"#),
              eventJSON(seq: 3, type: "run.completed")
            ], snapshot: (1, eventIdentity(1)))
        default: throw URLError(.unsupportedURL)
        }
      })
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "warm-cache-user", workspaceID: "warm-cache-workspace")
    let first = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let firstThreads = try await first.threads()
    let firstHistory = try await first.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(firstThreads.first?.title, "Synced title")
    XCTAssertEqual(firstHistory.messages.map(\.text), ["Hello", "Answer"])

    let requestsBeforeRestart = requests.withLock { $0.count }
    let restarted = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let cachedThreads = await restarted.cachedThreads()
    let cachedHistory = await restarted.cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(cachedThreads?.first?.title, "Synced title")
    XCTAssertEqual(cachedHistory?.messages.map(\.text), ["Hello", "Answer"])
    XCTAssertEqual(requests.withLock { $0.count }, requestsBeforeRestart)
    let unchanged = await restarted.cachedThreadList(newerThan: 11)
    XCTAssertNil(unchanged)
    let afterSnapshot = await restarted.cachedThreadList(newerThan: 10)
    XCTAssertEqual(afterSnapshot?.threads.first?.title, "Synced title")
    XCTAssertEqual(afterSnapshot?.cursor.seqID, 11)

    let restartedThreads = try await restarted.threads()
    let restartedHistory = try await restarted.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(restartedThreads.first?.title, "Synced title")
    XCTAssertEqual(restartedHistory.messages.map(\.text), ["Hello", "Answer"])
    let paths = requests.withLock { $0 }
    XCTAssertEqual(paths.filter { $0 == "/api/chat-threads/snapshot?" }.count, 1)
    XCTAssertEqual(paths.filter { $0 == "/list-snapshot?" }.count, 1)
    XCTAssertEqual(
      paths.filter { $0 == "/api/chat-threads/\(fixtureThread)/event-snapshot?" }.count, 1)
    XCTAssertEqual(paths.filter { $0 == "/history-snapshot?" }.count, 1)
    XCTAssertTrue(paths.contains("/api/chat-threads/events?11"))
    XCTAssertTrue(paths.contains("/api/chat-threads/\(fixtureThread)/event-rows?3"))
  }

  func testThreadListRetainsObservedEventIdentitiesAcrossSnapshotCompaction() async throws {
    let directory = try temporaryChatCacheDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let compact = Mutex(false)
    let fixture = ChatHTTPFixture { request in
      let current = compact.withLock { $0 }
      switch request.url?.path {
      case "/api/chat-threads/snapshot":
        try requireListSnapshotRead(request)
        let thread = threadJSON(id: fixtureThread)
          .replacingOccurrences(
            of: "Original title", with: current ? "Compacted title" : "Original title")
        let cursor = current ? "\"\(eventIdentity(101))\"" : "null"
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[\(thread)],"latestEventId":\(cursor),"latestSeqId":\(current ? "101" : "null")}
            """)
      case "/api/chat-threads/events":
        let events =
          current
          ? (1...101).map {
            $0 == 101
              ? threadEventJSON(seq: $0, kind: "deleted", thread: deletedThread)
              : threadEventJSON(
                seq: $0, kind: "renamed", thread: fixtureThread, title: "Event \($0)")
          } : []
        return try listEventsResponse(request, path: "/api/chat-threads/events", events: events)
      case "/api/indicators":
        return ChatHTTPResponse(body: "{\"threads\":{},\"unreadAt\":{}}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let sync = ChatSync(
      client: fixture.client,
      cache: ChatCache(
        scope: ChatCacheScope(
          apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace"),
        directory: directory))
    _ = try await sync.threads()
    compact.withLock { $0 = true }
    let result = try await sync.threadsWithIndicators()
    XCTAssertEqual(result.threads.first?.title, "Compacted title")
    XCTAssertEqual(result.eventIDs, Set((1...101).map(eventIdentity)))
    // A notification extension can commit this snapshot before the app ever sees the deletion.
    let cached = await sync.cachedThreadList()
    XCTAssertEqual(cached?.deletedThreadIDs, [deletedThread])
    XCTAssertEqual(cached?.removalsToAcknowledge, [deletedThread])
    await sync.acknowledgeRemovedThreads([deletedThread])
    let acknowledged = await sync.cachedThreadList()
    XCTAssertEqual(acknowledged?.deletedThreadIDs, [])
  }

}

@MainActor
final class ChatCursorRecoveryTests: XCTestCase {

  func testMissingThreadSnapshotDoesNotBecomeEmptyHistory() async throws {
    let tailReads = Mutex(0)
    let fixture = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/\(fixtureThread)/event-snapshot":
        return ChatHTTPResponse(
          status: 404,
          body: "{\"error\":{\"code\":\"CHAT_THREAD_NOT_FOUND\",\"message\":\"Chat not found\"}}")
      case "/api/chat-threads/\(fixtureThread)/event-rows":
        tailReads.withLock { $0 += 1 }
        throw URLError(.unsupportedURL)
      default: throw URLError(.unsupportedURL)
      }
    }

    do {
      _ = try await ChatSync(client: fixture.client).eventHistory(threadID: fixtureThread)
      XCTFail("A missing thread must not render as empty history")
    } catch let error as APIClientError {
      XCTAssertEqual(error.statusCode, 404)
    }
    XCTAssertEqual(tailReads.withLock { $0 }, 0)
  }

  func testExpiredListAndHistoryCursorsReplacePersistedCacheAfterRestart() async throws {
    let directory = try temporaryChatCacheDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let generation = Mutex(1)
    let requests = Mutex<[String]>([])
    let fixture = ChatHTTPFixture(
      onHandledRequest: { request in
        let since = chatQueryValue("sinceSeqId", in: request)
        requests.withLock { $0.append("\(request.url!.path)?\(since ?? "")") }
      },
      handler: { request in
        let path = request.url?.path ?? ""
        if path == "/api/chat-threads/snapshot" { try requireListSnapshotRead(request) }
        let since = chatQueryValue("sinceSeqId", in: request)
        let current = generation.withLock { $0 }
        if path == "/api/chat-threads/\(fixtureThread)/event-rows" {
          _ = try requireChatEventRowsRequest(request, threadID: fixtureThread) {
            [1, 3, 4].contains($0) ? eventIdentity($0) : nil
          }
        }
        switch path {
        case "/api/chat-threads/snapshot":
          let sequence = current == 1 ? 10 : 20
          return ChatHTTPResponse(
            body: """
              {"url":"https://\(request.url!.host!)/list-snapshot","latestEventId":"\(eventIdentity(sequence))","latestSeqId":\(sequence)}
              """)
        case "/list-snapshot" where request.httpMethod == "GET" && request.url?.query == nil:
          let title = current == 1 ? "Old title" : "Rebased title"
          let thread = threadJSON(id: fixtureThread)
            .replacingOccurrences(of: "Original title", with: title)
          return ChatHTTPResponse(body: "{\"chatThreads\":[\(thread)]}")
        case "/api/chat-threads/events":
          if current == 2 && since == "10" {
            return ChatHTTPResponse(status: 410, body: "{\"error\":{\"message\":\"Expired\"}}")
          }
          if current == 2 && since == "20" {
            return ChatHTTPResponse(
              body:
                "{\"events\":[\(threadEventJSON(seq: 21, kind: "renamed", thread: fixtureThread, title: "Current title"))],\"hasMore\":false}"
            )
          }
          return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
        case "/api/indicators":
          return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
        case "/api/chat-threads/\(fixtureThread)/event-snapshot":
          let sequence = current == 1 ? 1 : 3
          return ChatHTTPResponse(
            body: """
              {"url":"https://\(request.url!.host!)/history-snapshot","lastEventId":"\(eventIdentity(sequence))","lastSeqId":\(sequence)}
              """)
        case "/history-snapshot" where request.httpMethod == "GET" && request.url?.query == nil:
          return Self.historySnapshot(generation: current)
        case "/api/chat-threads/\(fixtureThread)/event-rows":
          if current == 2 && since == "1" {
            return ChatHTTPResponse(status: 410, body: #"{"error":{"message":"Expired"}}"#)
          }
          let sequence = current == 1 ? 1 : 3
          let rows = current == 1 ? [] : [eventJSON(seq: 4, type: "run.completed")]
          return try chatEventRowsResponse(
            request, threadID: fixtureThread, rows: rows,
            snapshot: (sequence, eventIdentity(sequence)))
        default: throw URLError(.unsupportedURL)
        }
      })
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "rebase-user", workspaceID: "rebase-workspace")
    let first = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let firstThreads = try await first.threads()
    let firstHistory = try await first.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(firstThreads.first?.title, "Old title")
    XCTAssertEqual(firstHistory.messages.map(\.text), ["Old question"])

    generation.withLock { $0 = 2 }
    let restarted = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let oldThreads = await restarted.cachedThreads()
    let oldHistory = await restarted.cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(oldThreads?.first?.title, "Old title")
    XCTAssertEqual(oldHistory?.messages.map(\.text), ["Old question"])
    let rebuiltThreads = try await restarted.threads()
    let rebuiltHistory = try await restarted.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(rebuiltThreads.first?.title, "Current title")
    XCTAssertEqual(rebuiltHistory.messages.map(\.text), ["New question", "New answer"])
    let rebuiltCachedThreads = await restarted.cachedThreads()
    let rebuiltCachedHistory = await restarted.cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(rebuiltCachedThreads?.first?.title, "Current title")
    XCTAssertEqual(rebuiltCachedHistory?.messages.map(\.text), ["New question", "New answer"])
    let paths = requests.withLock { $0 }
    XCTAssertEqual(paths.filter { $0 == "/api/chat-threads/snapshot?" }.count, 2)
    XCTAssertEqual(paths.filter { $0 == "/list-snapshot?" }.count, 2)
    XCTAssertEqual(
      paths.filter { $0 == "/api/chat-threads/\(fixtureThread)/event-snapshot?" }.count, 2)
    XCTAssertTrue(paths.contains("/api/chat-threads/events?10"))
    XCTAssertTrue(paths.contains("/api/chat-threads/events?20"))
    XCTAssertTrue(paths.contains("/api/chat-threads/\(fixtureThread)/event-rows?1"))
    XCTAssertTrue(paths.contains("/api/chat-threads/\(fixtureThread)/event-rows?3"))
  }

  func testExpiredSecondListPageRebasesWithoutSavingAbandonedTail() async throws {
    let directory = try temporaryChatCacheDirectory()
    defer { try? FileManager.default.removeItem(at: directory) }
    let requests = Mutex<[String]>([])
    let snapshotReads = Mutex(0)
    let fixture = ChatHTTPFixture(
      onHandledRequest: { request in
        let since = chatQueryValue("sinceSeqId", in: request)
        requests.withLock { $0.append("\(request.url!.path)?\(since ?? "")") }
      },
      handler: { request in
        let path = request.url?.path ?? ""
        if path == "/api/chat-threads/snapshot" { try requireListSnapshotRead(request) }
        let since = chatQueryValue("sinceSeqId", in: request)
        switch path {
        case "/api/chat-threads/snapshot":
          let count = snapshotReads.withLock {
            $0 += 1
            return $0
          }
          guard count <= 2 else { throw URLError(.badServerResponse) }
          let sequence = count == 1 ? 10 : 20
          return ChatHTTPResponse(
            body: """
              {"url":"https://\(request.url!.host!)/list-snapshot-\(count)","latestEventId":"\(eventIdentity(sequence))","latestSeqId":\(sequence)}
              """)
        case "/list-snapshot-1" where request.httpMethod == "GET" && request.url?.query == nil:
          return ChatHTTPResponse(body: "{\"chatThreads\":[\(threadJSON(id: fixtureThread))]}")
        case "/list-snapshot-2" where request.httpMethod == "GET" && request.url?.query == nil:
          let thread = threadJSON(id: fixtureThread)
            .replacingOccurrences(of: "Original title", with: "Rebased title")
          return ChatHTTPResponse(body: "{\"chatThreads\":[\(thread)]}")
        case "/api/chat-threads/events":
          switch since {
          case "10":
            return ChatHTTPResponse(
              body:
                "{\"events\":[\(threadEventJSON(seq: 11, kind: "renamed", thread: fixtureThread, title: "Abandoned title"))],\"hasMore\":true}"
            )
          case "11":
            return ChatHTTPResponse(status: 410, body: "{\"error\":{\"message\":\"Expired\"}}")
          case "20":
            return ChatHTTPResponse(
              body:
                "{\"events\":[\(threadEventJSON(seq: 21, kind: "renamed", thread: fixtureThread, title: "Final title"))],\"hasMore\":false}"
            )
          case "21":
            return ChatHTTPResponse(body: "{\"events\":[],\"hasMore\":false}")
          default: throw URLError(.badServerResponse)
          }
        case "/api/indicators":
          return ChatHTTPResponse(body: "{\"unreadAt\":{},\"threads\":{}}")
        default: throw URLError(.unsupportedURL)
        }
      })
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "paged-rebase-user",
      workspaceID: "paged-rebase-workspace")
    let first = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let resolved = try await first.threads()
    XCTAssertEqual(resolved.map(\.title), ["Final title"])
    let cached = await first.cachedThreads()
    XCTAssertEqual(cached?.map(\.title), ["Final title"])

    let restarted = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let restored = await restarted.cachedThreads()
    XCTAssertEqual(restored?.map(\.title), ["Final title"])
    let caughtUp = try await restarted.threads()
    XCTAssertEqual(caughtUp.map(\.title), ["Final title"])
    XCTAssertEqual(snapshotReads.withLock { $0 }, 2)
    let paths = requests.withLock { $0 }
    XCTAssertEqual(paths.filter { $0 == "/api/chat-threads/events?10" }.count, 1)
    XCTAssertEqual(paths.filter { $0 == "/api/chat-threads/events?11" }.count, 1)
    XCTAssertEqual(paths.filter { $0 == "/api/chat-threads/events?20" }.count, 1)
    XCTAssertEqual(paths.filter { $0 == "/api/chat-threads/events?21" }.count, 1)
    XCTAssertEqual(paths.filter { $0 == "/list-snapshot-1?" }.count, 1)
    XCTAssertEqual(paths.filter { $0 == "/list-snapshot-2?" }.count, 1)
  }

  func testHistoryRecoversExpiredCursorAndNeverSendsBearerToSnapshot() async throws {
    struct State: Sendable {
      var snapshotCount = 0
      var tailCount = 0
      var snapshotAuthorization: String?
    }
    let state = Mutex(State())
    let fixture = ChatHTTPFixture { request in
      switch request.url?.path {
      case "/api/chat-threads/\(fixtureThread)/event-snapshot":
        let count = state.withLock {
          $0.snapshotCount += 1
          return $0.snapshotCount
        }
        let sequence = count == 1 ? 2 : 4
        return ChatHTTPResponse(
          body: """
            {"url":"https://\(request.url!.host!)/snapshot","expiresInSeconds":60,"lastEventId":"\(eventIdentity(sequence))","lastSeqId":\(sequence)}
            """)
      case "/snapshot" where request.httpMethod == "GET" && request.url?.query == nil:
        let count = state.withLock {
          $0.snapshotAuthorization = request.value(forHTTPHeaderField: "Authorization")
          return $0.snapshotCount
        }
        let rows =
          count == 1
          ? [
            eventJSON(seq: 1, type: "input.prompt", payload: userPayload("Hello")),
            eventJSON(seq: 2, type: "output.message", payload: "{\"content\":\"First answer\"}")
          ]
          : [
            eventJSON(seq: 1, type: "input.prompt", payload: userPayload("Hello")),
            eventJSON(seq: 2, type: "output.message", payload: "{\"content\":\"First answer\"}"),
            eventJSON(seq: 4, type: "run.completed")
          ]
        return ChatHTTPResponse(body: rows.joined(separator: "\n") + "\n")
      case "/api/chat-threads/\(fixtureThread)/event-rows":
        let expected = state.withLock { $0.snapshotCount == 1 ? 2 : 4 }
        guard
          try requireChatEventRowsRequest(
            request, threadID: fixtureThread,
            eventIDAt: {
              $0 == expected ? eventIdentity(expected) : nil
            }
          ).after == expected
        else { throw URLError(.unsupportedURL) }
        let count = state.withLock {
          $0.tailCount += 1
          return $0.tailCount
        }
        if count == 3 {
          return ChatHTTPResponse(status: 410, body: "{\"error\":{\"message\":\"Expired\"}}")
        }
        let sequence = count <= 3 ? 2 : 4
        return ChatHTTPResponse(
          body:
            "{\"rows\":[],\"cursor\":{\"lastEventId\":\"\(eventIdentity(sequence))\",\"lastSeqId\":\(sequence)},\"hasMore\":false}"
        )
      default: throw URLError(.unsupportedURL)
      }
    }
    let service = ChatSync(client: fixture.client)
    let first = try await service.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(first.messages.map(\.text), ["Hello", "First answer"])
    XCTAssertEqual(first.executionState, .running)
    let second = try await service.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(second.messages.map(\.text), ["Hello", "First answer"])
    XCTAssertEqual(second.executionState, .completed)
    XCTAssertEqual(state.withLock { $0.snapshotCount }, 2)
    XCTAssertNil(state.withLock { $0.snapshotAuthorization })
  }

}

@MainActor
extension XCTestCase {

  nonisolated fileprivate static func historySnapshot(generation current: Int) -> ChatHTTPResponse {
    if current == 1 {
      return ChatHTTPResponse(
        body: eventJSON(seq: 1, type: "input.prompt", payload: userPayload("Old question"))
          + "\n")
    }
    return ChatHTTPResponse(
      body: [
        eventJSON(seq: 1, type: "input.prompt", payload: userPayload("New question")),
        eventJSON(seq: 3, type: "output.message", payload: "{\"content\":\"New answer\"}")
      ].joined(separator: "\n") + "\n")
  }
}
