import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

@MainActor
final class FixtureRequestContractTests: XCTestCase {
  /// Exercise the URLProtocol entry, including reporting, without letting a rejected request reach the handler.
  private func reject(
    _ fixture: ChatHTTPFixture, method: String = "GET", _ target: String, body: Data? = nil,
    file: StaticString = #filePath, line: UInt = #line
  ) async throws {
    let url = try XCTUnwrap(URL(string: target, relativeTo: fixture.baseURL)?.absoluteURL)
    var request = URLRequest(url: url)
    request.httpMethod = method
    request.httpBody = body
    do {
      _ = try await fixture.session.data(for: request)
      XCTFail("Unexpected response to \(method) \(target)", file: file, line: line)
    } catch let error as URLError {
      XCTAssertEqual(error.code, .unsupportedURL, file: file, line: line)
    }
  }

  func testRegisteredOperationsRejectWrongMethodsFieldsAndListCursorsBeforeDispatch() async throws {
    let observed = Mutex<[String]>([])
    let reported = Mutex(0)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { _ in reported.withLock { $0 += 1 } },
      handler: { request in
        let url = try XCTUnwrap(request.url)
        observed.withLock { $0.append(url.path) }
        return ChatHTTPResponse(body: "ok")
      })
    let invalid = [
      ("GET", "/api/chat/search?keyword=+++"), ("GET", "/api/unknown-operation"),
      ("PATCH", "/api/chat-threads/snapshot"),
      ("GET", "/api/projects/events?sinceSeqId=-1"),
      ("GET", "/api/projects/events?sinceSeqId=invalid"),
      ("GET", "/api/chat-threads/events?sinceSeqId=0"),
      ("GET", "/api/chat-threads/events?sinceSeqId=invalid"),
      ("GET", "/api/chat-threads/events?sinceSeqId=1&sinceSeqId=1"),
      ("GET", "/api/chat-threads/events?unrelated=1"),
      ("GET", "/api/web/file-url"),
      ("GET", "/api/connector-permissions?kind=custom&connectorSlug=gmail")
    ]
    for (method, path) in invalid { try await reject(fixture, method: method, path) }
    try await reject(
      fixture, method: "POST", "/api/workflows/recent/use",
      body: Data(#"{"workflowId":"wrong key"}"#.utf8))
    XCTAssertEqual(reported.withLock { $0 }, invalid.count + 1)
    XCTAssertTrue(observed.withLock { $0.isEmpty })

    let accepted = [
      "/api/projects/events?sinceSeqId=0", "/api/chat-threads/events",
      "/api/chat-threads/events?sinceSeqId=2", "/api/chat/search?keyword=%2B"
    ]
    for path in accepted {
      let url = try XCTUnwrap(URL(string: path, relativeTo: fixture.baseURL)?.absoluteURL)
      let (data, _) = try await fixture.session.data(from: url)
      XCTAssertEqual(data, Data("ok".utf8))
    }
    let dispatched = accepted.compactMap { URLComponents(string: $0)?.path }
    XCTAssertEqual(observed.withLock { $0 }, dispatched)
  }

  func testRegisteredWireTypesAndNestedInputAreValidatedBeforeDispatch() async throws {
    let observed = Mutex(0)
    let rejected = Mutex(0)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { _ in rejected.withLock { $0 += 1 } },
      handler: { request in
        observed.withLock { $0 += 1 }
        return ChatHTTPResponse(
          body: try XCTUnwrap(String(bytes: chatRequestBody(request), encoding: .utf8)))
      })
    let path = "/api/workflows/recent/use"
    let id = UUID().uuidString.lowercased()
    for body in [#"{"workflowIds":true}"#, #"{"workflowIds":[1]}"#, #"{"workflowIds":["wrong"]}"#] {
      try await reject(fixture, method: "POST", path, body: Data(body.utf8))
    }
    try await reject(fixture, "/api/chat-threads/not-a-uuid")
    try await reject(fixture, "/api/artifacts/catalog?limit=201")
    try await reject(fixture, "/api/artifacts/catalog?limit=1.5")
    try await reject(
      fixture, method: "POST", "/api/voice-io/polish/segments", body: Data(#"{"segments":[]}"#.utf8)
    )
    try await reject(
      fixture, method: "PATCH", "/api/projects/\(id)", body: Data(#"{"eventId":"\#(id)"}"#.utf8))
    try await reject(
      fixture, method: "POST", "/api/chat-threads/\(id)/usage", body: Data("{}".utf8))
    try await reject(fixture, method: "POST", path, body: Data("not JSON".utf8))
    XCTAssertEqual(rejected.withLock { $0 }, 10)
    XCTAssertEqual(observed.withLock { $0 }, 0)
    var valid = URLRequest(url: fixture.baseURL.appending(path: "api/workflows/recent/use"))
    let body = Data(#"{"workflowIds":["\#(id)"]}"#.utf8)
    valid.httpMethod = "POST"
    valid.httpBody = body
    let (echo, _) = try await fixture.session.data(for: valid)
    XCTAssertEqual(echo, body)
    XCTAssertEqual(observed.withLock { $0 }, 1)
  }

  func testHistoryUsesSeededRowIdentityRequestedLimitAndLastDeliveredCursor() throws {
    let first = UUID().uuidString.lowercased()
    let second = UUID().uuidString.lowercased()
    let rows = [
      #"{"id":"\#(first)","seqId":3,"chatThreadId":"owned"}"#,
      #"{"id":"\#(second)","seqId":7,"chatThreadId":"owned"}"#
    ]
    struct Page: Decodable {
      struct Row: Decodable { let id: String }
      struct Cursor: Decodable {
        let lastSeqId: Int
        let lastEventId: String?
      }
      let rows: [Row]
      let cursor: Cursor
      let hasMore: Bool
    }
    func page(_ query: String) throws -> Page {
      let url = try XCTUnwrap(
        URL(string: "https://history.invalid/api/chat-threads/owned/event-rows?" + query))
      let response = try chatEventRowsResponse(URLRequest(url: url), threadID: "owned", rows: rows)
      return try JSONDecoder().decode(Page.self, from: Data(response.body.utf8))
    }
    let start = try page("sinceSeqId=0&limit=1")
    XCTAssertEqual(start.rows.map(\.id), [first])
    XCTAssertEqual(start.cursor.lastSeqId, 3)
    XCTAssertEqual(start.cursor.lastEventId, first)
    XCTAssertTrue(start.hasMore)
    let end = try page("sinceSeqId=3&sinceEventId=\(first)&limit=1")
    XCTAssertEqual(end.rows.map(\.id), [second])
    XCTAssertEqual(end.cursor.lastSeqId, 7)
    XCTAssertEqual(end.cursor.lastEventId, second)
    XCTAssertFalse(end.hasMore)
    let caughtUp = try page("sinceSeqId=7&sinceEventId=\(second)")
    XCTAssertFalse(caughtUp.hasMore)
    XCTAssertTrue(caughtUp.rows.isEmpty)
    XCTAssertEqual(caughtUp.cursor.lastSeqId, 7)
    XCTAssertEqual(caughtUp.cursor.lastEventId, second)
    for invalid in [
      "sinceSeqId=3", "sinceSeqId=3&sinceEventId=\(second)", "sinceSeqId=4&sinceEventId=\(first)",
      "sinceSeqId=0&sinceEventId=\(first)", "sinceSeqId=0&limit=0", "sinceSeqId=0&limit=51"
    ] {
      XCTAssertThrowsError(try page(invalid), invalid) {
        XCTAssertEqual(($0 as? URLError)?.code, .unsupportedURL)
      }
    }
  }

  func testChatWritesRejectAnOtherwiseValidSiblingBeforeRecording() async throws {
    let owner = "63000000-0000-4000-8000-000000000001"
    let sibling = "63000000-0000-4000-8000-000000000002"
    let run = "63000000-0000-4000-8000-000000000003"
    let receipts = Mutex<[Data]>([])
    let rejected = Mutex(0)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { _ in rejected.withLock { $0 += 1 } },
      onHandledRequest: { request in receipts.withLock { $0.append(chatRequestBody(request)) } },
      handler: { request in
        try requireChatEventTarget(request, threadID: owner)
        return try ChatHTTPResponse(status: 201, json: ["threadId": owner])
      })
    let path = "/api/chat/events"
    func body(for thread: String) throws -> Data {
      try JSONEncoder().encode(["threadId": thread, "interruptsRunId": run])
    }
    try await reject(fixture, method: "POST", path, body: body(for: sibling))
    XCTAssertEqual(rejected.withLock { $0 }, 1)
    XCTAssertTrue(receipts.withLock { $0.isEmpty })
    var valid = URLRequest(url: fixture.baseURL.appending(path: "api/chat/events"))
    valid.httpMethod = "POST"
    valid.httpBody = try body(for: owner)
    let (data, _) = try await fixture.session.data(for: valid)
    XCTAssertEqual(try JSONDecoder().decode([String: String].self, from: data), ["threadId": owner])
    XCTAssertEqual(receipts.withLock { $0 }, [try XCTUnwrap(valid.httpBody)])
  }

  func testPermissionContinuationsValidateTheOwnedPromptBeforeObserversAndWrites() async throws {
    let seen = Mutex<[String]>([])
    let reported = Mutex(0)
    let before: @Sendable (URLRequest) async -> Void = { request in
      seen.withLock { $0.append(request.url?.path ?? "") }
    }
    let report: @Sendable (String) -> Void = { _ in reported.withLock { $0 += 1 } }
    let single = PermissionHTTPFixture(onUnhandledRequest: report, beforeRequest: before)
    let batch = PermissionBatchHTTPFixture(onUnhandledRequest: report, beforeRequest: before)
    let event = "63000000-0000-4000-8000-000000000011"
    let next = "63000000-0000-4000-8000-000000000012"
    let prompt = "Continue and keep this reference: " + next
    let valid: [String: Any] = [
      "threadId": PermissionHTTPFixture.threadID, "clientEventId": event,
      "chatThreadSortEventId": event,
      "prompt": prompt, "hasTextContent": true,
      "userMessage": ["version": 1, "parts": [["type": "text", "text": prompt]]]
    ]
    let probes: [(String, Any?)] = [
      ("threadId", "63000000-0000-4000-8000-000000000099"), ("clientEventId", nil),
      ("clientEventId", "malformed"), ("chatThreadSortEventId", nil), ("hasTextContent", false),
      ("prompt", ""), ("userMessage", nil),
      ("userMessage", ["version": 1, "parts": [["type": "text", "text": "Wrong"]]])
    ]
    for http in [single.http, batch.http] {
      for (key, value) in probes {
        var body = valid
        body[key] = value
        try await reject(
          http, method: "POST", "/api/chat/events",
          body: JSONSerialization.data(withJSONObject: body))
      }
    }
    XCTAssertEqual(reported.withLock { $0 }, probes.count * 2)
    XCTAssertTrue(seen.withLock { $0.isEmpty })
    XCTAssertTrue(single.state.withLock { $0.requests.isEmpty && $0.events.isEmpty })
    XCTAssertTrue(batch.state.withLock { $0.requests.isEmpty && $0.events.isEmpty })
    for http in [single.http, batch.http] {
      var request = URLRequest(url: http.baseURL.appending(path: "api/chat/events"))
      request.httpMethod = "POST"
      request.httpBody = try JSONSerialization.data(withJSONObject: valid)
      let (data, _) = try await http.session.data(for: request)
      XCTAssertEqual(
        try JSONDecoder().decode([String: String].self, from: data),
        ["threadId": PermissionHTTPFixture.threadID])
      _ = try await http.session.data(for: request)
      var second = valid
      second["clientEventId"] = next
      request.httpBody = try JSONSerialization.data(withJSONObject: second)
      _ = try await http.session.data(for: request)
    }
    XCTAssertEqual(seen.withLock { $0 }, Array(repeating: "/api/chat/events", count: 6))
    struct Recorded: Decodable { let id: String }
    for events in [single.state.withLock({ $0.events }), batch.state.withLock({ $0.events })] {
      XCTAssertEqual(
        try events.map { try JSONDecoder().decode(Recorded.self, from: Data($0.utf8)).id },
        [event, next])
    }
  }

  func testOnlyReviewedBuiltinPatchGrantsCanAdvanceTheBatch() async throws {
    let seen = Mutex(0)
    let rejected = Mutex(0)
    let fixture = PermissionBatchHTTPFixture(
      onUnhandledRequest: { _ in rejected.withLock { $0 += 1 } },
      beforeRequest: { _ in seen.withLock { $0 += 1 } })
    let path = "/api/connector-permissions"
    let grant = ["permission": "mail.send", "action": "allow", "expiresIn": "1h"]
    let valid: [String: Any] = [
      "mode": "patch", "target": ["kind": "builtin", "connectorSlug": "gmail"], "grants": [grant]
    ]
    let probes: [(String, Any)] = [
      ("mode", "replace"), ("mode", "bogus"),
      ("target", ["kind": "custom", "connectorSlug": "gmail"]),
      ("target", ["kind": "builtin", "connectorSlug": "other"]), ("grants", [grant, grant]),
      ("grants", [grant.merging(["permission": "files.read"]) { _, new in new }]),
      ("grants", [grant.merging(["expiresIn": "soon"]) { _, new in new }]),
      ("grants", [grant.merging(["action": "deny"]) { _, new in new }]),
      ("grants", [["permission": "mail.send", "action": "deny"]]), ("grants", [[String: String]]()),
      ("target", ["kind": "custom", "customConnectorId": "53000000-0000-4000-8000-000000000019"])
    ]
    for (key, value) in probes {
      var body = valid
      body[key] = value
      try await reject(
        fixture.http, method: "PUT", path, body: JSONSerialization.data(withJSONObject: body))
    }
    try await reject(fixture.http, path + "?kind=builtin&connectorSlug=other")
    try await reject(fixture.http, path + "?kind=custom&connectorSlug=gmail")
    XCTAssertEqual(rejected.withLock { $0 }, probes.count + 2)
    XCTAssertEqual(seen.withLock { $0 }, 0)
    XCTAssertTrue(fixture.state.withLock { $0.grants.isEmpty && $0.requests.isEmpty })
    var write = URLRequest(url: fixture.http.baseURL.appending(path: "api/connector-permissions"))
    write.httpMethod = "PUT"
    write.httpBody = try JSONSerialization.data(withJSONObject: valid)
    _ = try await fixture.http.session.data(for: write)
    let read = try XCTUnwrap(
      URL(string: path + "?kind=builtin&connectorSlug=gmail", relativeTo: fixture.http.baseURL)?
        .absoluteURL)
    let (data, _) = try await fixture.http.session.data(from: read)
    struct Receipt: Decodable {
      struct Grant: Decodable {
        let permission: String
        let action: String
      }
      let grants: [Grant]
    }
    let saved = try JSONDecoder().decode(Receipt.self, from: data).grants
    XCTAssertEqual(saved.map(\.permission), ["mail.send"])
    XCTAssertEqual(saved.map(\.action), ["allow"])
    XCTAssertEqual(seen.withLock { $0 }, 2)
    var keepExpiry = valid
    keepExpiry["grants"] = [["permission": "mail.send", "action": "allow"]]
    write.httpBody = try JSONSerialization.data(withJSONObject: keepExpiry)
    _ = try await fixture.http.session.data(for: write)
    XCTAssertEqual(fixture.state.withLock { $0.grants.first?.expiresAt }, "2099-01-01T00:00:00Z")
  }
}
