import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import ChatData

@MainActor
final class ChatFollowupSyncTests: XCTestCase {
  private let thread = "10000000-0000-4000-8000-000000000001"
  private let input = "10000000-0000-4000-8000-000000000003"

  func testSnapshotLateTailCacheRestartAndNewTurnAgreeOnTheFollowupKey() async throws {
    let directory = CacheTestDirectory(owner: self)
    let tail = Mutex<[String]>([])
    let initial = [
      try row(1, type: "input.prompt", content: "Summarize"),
      try row(2, type: "output.message", content: "Answer"), try row(3, type: "run.completed")
    ]
    let fixture = ChatHTTPFixture.api { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/chat-threads/\(fixtureThread)/event-snapshot":
        return ChatHTTPResponse(
          body: """
            {"url":"https://\(request.url!.host!)/snapshot","expiresInSeconds":60,"lastEventId":"\(followupEventID(3))","lastSeqId":3}
            """)
      case "/snapshot" where request.httpMethod == "GET" && request.url?.query == nil:
        return ChatHTTPResponse(body: initial.joined(separator: "\n") + "\n")
      case "/api/chat-threads/\(fixtureThread)/event-rows":
        return try chatEventRowsResponse(
          request, threadID: fixtureThread, rows: initial + tail.withLock { $0 })
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace")
    let cache = directory.cache(scope: scope)
    let sync = ChatSync(client: fixture.client, cache: cache)
    let first = try await sync.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(first.latestCompletedUserEventID, followupEventID(1))

    await cache.close()
    let restartedCache = directory.cache(scope: scope)
    let restarted = ChatSync(client: fixture.client, cache: restartedCache)
    let cached = await restarted.cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(cached, first)
    tail.withLock {
      $0 += [
        try! row(4, type: "input.prompt", content: "Shorter", run: "next"),
        try! row(5, type: "output.message", content: "New answer", run: "next")
      ]
    }
    let running = try await restarted.eventHistory(threadID: fixtureThread)
    XCTAssertNil(running.latestCompletedUserEventID)
    tail.withLock { $0.append(try! row(6, type: "run.completed", run: "next")) }
    let newer = try await restarted.eventHistory(threadID: fixtureThread)
    XCTAssertEqual(newer.latestCompletedUserEventID, followupEventID(4))
    await restartedCache.close()
    let refreshed = ChatSync(client: fixture.client, cache: directory.cache(scope: scope))
    let restoredNewer = await refreshed.cachedHistory(threadID: fixtureThread)
    XCTAssertEqual(restoredNewer, newer)
  }
}

private func followupEventID(_ sequence: Int) -> String {
  String(format: "42000000-0000-4000-8000-%012d", sequence)
}

private func row(_ seq: Int, type: String, content: String? = nil, run: String = "run") throws
  -> String
{
  let payload: [String: Any]
  if type == "input.prompt" {
    payload = ["userMessage": ["version": 1, "parts": [["type": "text", "text": content ?? ""]]]]
  } else {
    payload = content.map { ["content": $0] } ?? [:]
  }
  let data = try JSONSerialization.data(withJSONObject: [
    "id": followupEventID(seq), "chatThreadId": fixtureThread, "seqId": seq, "runId": run,
    "createdAt": "2026-10-20T00:00:00Z", "eventType": type, "payload": payload
  ])
  return String(data: data, encoding: .utf8)!
}
