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

  func testCompletedInputRequestsTheFollowupForItsKey() async throws {
    let fixture = ChatHTTPFixture { [thread, input] request in
      XCTAssertEqual(request.httpMethod, "POST")
      XCTAssertEqual(request.url?.path, "/api/chat-threads/\(thread)/followup")
      XCTAssertEqual(
        request.value(forHTTPHeaderField: "Authorization"), "Bearer local-test-session")
      let body =
        try JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: String]
      XCTAssertEqual(body, ["userEventId": input])
      return ChatHTTPResponse(
        body: """
          {"userEventId":"\(input)","followup":{"prompt":"Turn this into slides","kind":"generate","generationType":"presentation"},"status":"available"}
          """)
    }
    let followup = try await fixture.client.recommendedFollowup(
      threadID: thread, userEventID: input)
    XCTAssertEqual(
      followup,
      ChatRecommendedFollowup(
        prompt: "Turn this into slides", kind: .generate, generationType: .presentation))
  }

  func testAnIneligibleInputOrAnUnreadableChatHasNoFollowup() async throws {
    let responses = [
      ChatHTTPResponse(
        body: """
          {"userEventId":"\(input)","followup":null,"status":"ineligible"}
          """),
      ChatHTTPResponse(
        status: 404, body: "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"Chat not found\"}}")
    ]
    for response in responses {
      let fixture = ChatHTTPFixture { [thread, input] request in
        guard try followupRequestEventID(request, threadID: thread) == input else {
          throw URLError(.unsupportedURL)
        }
        return response
      }
      let followup = try await fixture.client.recommendedFollowup(
        threadID: thread, userEventID: input)
      XCTAssertNil(followup)
    }
  }

  func testPermissionFixtureReportsWrongVerbAndMalformedFollowupDemand() async throws {
    let reports = Mutex<[String]>([])
    let fixture = PermissionHTTPFixture(onUnhandledRequest: { message in
      reports.withLock { $0.append(message) }
    })
    let url = fixture.http.baseURL.appending(
      path: "api/chat-threads/\(PermissionHTTPFixture.threadID)/followup")
    for (method, body) in [
      ("PUT", ["userEventId": input]), ("POST", [:]), ("POST", ["userEventId": "invalid"]),
      ("POST", ["userEventId": input, "unexpected": "field"])
    ] {
      var request = URLRequest(url: url)
      request.httpMethod = method
      request.setValue("Bearer local-test-session", forHTTPHeaderField: "Authorization")
      request.httpBody = try JSONEncoder().encode(body)
      do {
        _ = try await fixture.http.session.data(for: request)
        XCTFail("The fixture accepted \(method) \(body)")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .unsupportedURL)
      }
      XCTAssertTrue(
        reports.withLock { messages in
          let reported = messages.contains { $0.contains("\(method) \(url.absoluteString)") }
          messages.removeAll()
          return reported
        })
    }
    let followup = try await fixture.http.client.recommendedFollowup(
      threadID: PermissionHTTPFixture.threadID, userEventID: input)
    XCTAssertNil(followup)
    XCTAssertTrue(reports.withLock { $0.isEmpty })
  }

  func testSnapshotLateTailCacheRestartAndNewTurnAgreeOnTheFollowupKey() async throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let tail = Mutex<[String]>([])
    let initial = [
      try row(1, type: "input.prompt", content: "Summarize"),
      try row(2, type: "output.message", content: "Answer"), try row(3, type: "run.completed")
    ]
    let fixture = ChatHTTPFixture { request in
      guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
      switch request.url?.path {
      case "/api/chat-threads/thread/event-snapshot":
        return ChatHTTPResponse(
          body: """
            {"url":"https://\(request.url!.host!)/snapshot","expiresInSeconds":60,"lastEventId":"\(Self.id(3))","lastSeqId":3}
            """)
      case "/snapshot": return ChatHTTPResponse(body: initial.joined(separator: "\n") + "\n")
      case "/api/chat-threads/thread/event-rows":
        let after =
          URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems?.first {
            $0.name == "sinceSeqId"
          }?.value.flatMap(Int.init) ?? 0
        return tail.withLock { tail in
          let all = initial + tail
          let rows = all.dropFirst(after)
          return ChatHTTPResponse(
            body: """
              {"rows":[\(rows.joined(separator: ","))],"cursor":{"lastEventId":"\(Self.id(all.count))","lastSeqId":\(all.count)},"hasMore":false}
              """)
        }
      case "/api/chat-threads/thread":
        return ChatHTTPResponse(body: "{\"cancellationRecoveryPending\":false}")
      default: throw URLError(.unsupportedURL)
      }
    }
    let scope = ChatCacheScope(
      apiBaseURL: fixture.baseURL, userID: "user", workspaceID: "workspace")
    let sync = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let first = try await sync.history(threadID: "thread")
    XCTAssertEqual(first.latestCompletedUserEventID, Self.id(1))
    // An old recommendations row still decodes without becoming a message or a new key.
    let content =
      "{\"version\":1,\"followups\":[{\"prompt\":\"Make slides\",\"kind\":\"generate\",\"generationType\":\"presentation\"}]}"
    tail.withLock { $0.append(try! row(4, type: "output.followups", content: content)) }
    let late = try await sync.history(threadID: "thread")
    XCTAssertEqual(late.latestCompletedUserEventID, Self.id(1))
    XCTAssertEqual(late.messages, first.messages)

    let restarted = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let cached = await restarted.cachedHistory(threadID: "thread")
    XCTAssertEqual(cached, late)
    tail.withLock {
      $0 += [
        try! row(5, type: "input.prompt", content: "Shorter", run: "next"),
        try! row(6, type: "output.message", content: "New answer", run: "next")
      ]
    }
    let running = try await restarted.history(threadID: "thread")
    XCTAssertNil(running.latestCompletedUserEventID)
    tail.withLock { $0.append(try! row(7, type: "run.completed", run: "next")) }
    let newer = try await restarted.history(threadID: "thread")
    XCTAssertEqual(newer.latestCompletedUserEventID, Self.id(5))
    let refreshed = ChatSync(
      client: fixture.client, cache: ChatCache(scope: scope, directory: directory))
    let restoredNewer = await refreshed.cachedHistory(threadID: "thread")
    XCTAssertEqual(restoredNewer, newer)
  }

  nonisolated private static func id(_ seq: Int) -> String { "followup-\(seq)" }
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
    "id": "followup-\(seq)", "chatThreadId": "thread", "seqId": seq, "runId": run,
    "createdAt": "2026-10-20T00:00:00Z", "eventType": type, "payload": payload
  ])
  return String(data: data, encoding: .utf8)!
}
