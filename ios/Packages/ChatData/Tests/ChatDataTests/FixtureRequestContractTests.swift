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

    for path in [
      "/api/projects/events?sinceSeqId=0", "/api/chat-threads/events",
      "/api/chat-threads/events?sinceSeqId=2", "/api/chat/search?keyword=%2B"
    ] {
      let url = try XCTUnwrap(URL(string: path, relativeTo: fixture.baseURL)?.absoluteURL)
      let (data, _) = try await fixture.session.data(from: url)
      XCTAssertEqual(data, Data("ok".utf8))
    }
    XCTAssertEqual(observed.withLock { $0.count }, 4)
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
    let id = "53000000-0000-4000-8000-000000000019"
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
    XCTAssertEqual(rejected.withLock { $0 }, 9)
    XCTAssertEqual(observed.withLock { $0 }, 0)
    var valid = URLRequest(url: fixture.baseURL.appending(path: "api/workflows/recent/use"))
    let body = Data(#"{"workflowIds":["\#(id)"]}"#.utf8)
    valid.httpMethod = "POST"
    valid.httpBody = body
    let (echo, _) = try await fixture.session.data(for: valid)
    XCTAssertEqual(echo, body)
    XCTAssertEqual(observed.withLock { $0 }, 1)
  }

  func testListEventsUseTheSequenceInEachRowAndStopAtTheRequestedPage() throws {
    let path = "/api/projects/events"
    let entries = [#"{"seqId":3}"#, #"{"seqId":8}"#, #"{"seqId":14}"#]
    struct Page: Decodable {
      struct Event: Decodable { let seqId: Int }
      let events: [Event]
      let hasMore: Bool
    }
    func page(_ after: Int) throws -> Page {
      let url = try XCTUnwrap(
        URL(string: "https://fixture.invalid" + path + "?sinceSeqId=\(after)"))
      let response = try listEventsResponse(
        URLRequest(url: url), path: path, events: entries, pageSize: 1)
      return try JSONDecoder().decode(Page.self, from: Data(response.body.utf8))
    }
    let middle = try page(3)
    XCTAssertEqual(middle.events.map(\.seqId), [8])
    XCTAssertTrue(middle.hasMore)
    let tail = try page(8)
    XCTAssertEqual(tail.events.map(\.seqId), [14])
    XCTAssertFalse(tail.hasMore)
    let exhausted = try page(14)
    XCTAssertTrue(exhausted.events.isEmpty)
    XCTAssertFalse(exhausted.hasMore)
  }

  func testHandwrittenHistoryRequiresBoundedRowsAndTheirExactCursor() async throws {
    let thread = "50000000-0000-4000-8000-000000000001"
    let first = "50000000-0000-4000-8000-000000000011"
    let second = "50000000-0000-4000-8000-000000000022"
    func row(_ sequence: Int, _ id: String, threadID: String) -> String {
      #"{"seqId":\#(sequence),"id":"\#(id)","chatThreadId":"\#(threadID)"}"#
    }
    let firstRow = row(1, first, threadID: thread)
    let secondRow = row(2, second, threadID: thread)
    func page(
      _ rows: [String], _ sequence: Int, _ id: String?, more: Bool = false
    ) throws -> String {
      let encodedID = try JSONEncoder().encodeString(id)
      return
        #"{"rows":[\#(rows.joined(separator: ","))],"cursor":{"lastSeqId":\#(sequence),"lastEventId":\#(encodedID)},"hasMore":\#(more)}"#
    }
    let published = Mutex(0)
    let reports = Mutex(0)
    let valid = try page([firstRow], 1, first)
    let reply = Mutex(valid)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { _ in reports.withLock { $0 += 1 } },
      onHandledRequest: { _ in published.withLock { $0 += 1 } },
      handler: { _ in ChatHTTPResponse(body: reply.withLock { $0 }) })
    let path = "/api/chat-threads/\(thread)/event-rows?sinceSeqId=0&limit=1"
    let url = try XCTUnwrap(URL(string: path, relativeTo: fixture.baseURL)?.absoluteURL)
    let invalid = try [
      page([firstRow, secondRow], 2, second), page([firstRow], 2, second),
      page([firstRow], 2, first), page([firstRow], 1, second),
      page([row(0, first, threadID: thread)], 0, first),
      page([row(1, first, threadID: second)], 1, first), page([], 0, nil, more: true)
    ]
    for body in invalid {
      reply.withLock { $0 = body }
      do {
        _ = try await fixture.session.data(from: url)
        XCTFail("An invalid history response reached the client")
      } catch let error as URLError {
        XCTAssertEqual(error.code, .badServerResponse)
      }
    }
    XCTAssertEqual(reports.withLock { $0 }, invalid.count)
    XCTAssertEqual(published.withLock { $0 }, 0)
    reply.withLock { $0 = valid }
    let (data, _) = try await fixture.session.data(from: url)
    XCTAssertEqual(data, Data(valid.utf8))
    XCTAssertEqual(published.withLock { $0 }, 1)
  }

  func testHistoryUsesSeededRowIdentityRequestedLimitAndLastDeliveredCursor() throws {
    let first = "50000000-0000-4000-8000-000000000011"
    let second = "50000000-0000-4000-8000-000000000022"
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
    XCTAssertEqual(end.cursor.lastEventId, second)
    XCTAssertFalse(end.hasMore)
    let caughtUp = try page("sinceSeqId=7&sinceEventId=\(second)")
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
    let receipts = Mutex(0)
    let rejected = Mutex(0)
    let fixture = ChatHTTPFixture(
      onUnhandledRequest: { _ in rejected.withLock { $0 += 1 } },
      onHandledRequest: { _ in receipts.withLock { $0 += 1 } },
      handler: { request in
        try requireChatEventTarget(request, threadID: owner)
        return try ChatHTTPResponse(json: ["threadId": owner])
      })
    let path = "/api/chat/events"
    func body(for thread: String) throws -> Data {
      try JSONEncoder().encode(["threadId": thread, "interruptsRunId": run])
    }
    try await reject(fixture, method: "POST", path, body: body(for: sibling))
    XCTAssertEqual(rejected.withLock { $0 }, 1)
    XCTAssertEqual(receipts.withLock { $0 }, 0)
    var valid = URLRequest(url: fixture.baseURL.appending(path: "api/chat/events"))
    valid.httpMethod = "POST"
    valid.httpBody = try body(for: owner)
    let (data, _) = try await fixture.session.data(for: valid)
    XCTAssertEqual(try JSONDecoder().decode([String: String].self, from: data), ["threadId": owner])
    XCTAssertEqual(receipts.withLock { $0 }, 1)
  }

  func testPermissionContinuationsValidateTheOwnedPromptBeforeObserversAndWrites() async throws {
    let seen = Mutex(0)
    let reported = Mutex(0)
    let before: @Sendable (URLRequest) async -> Void = { _ in seen.withLock { $0 += 1 } }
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
    XCTAssertEqual(seen.withLock { $0 }, 0)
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
    XCTAssertEqual(seen.withLock { $0 }, 6)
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
      struct Grant: Decodable { let permission: String }
      let grants: [Grant]
    }
    XCTAssertEqual(
      try JSONDecoder().decode(Receipt.self, from: data).grants.map(\.permission), ["mail.send"])
    XCTAssertEqual(seen.withLock { $0 }, 2)
    var keepExpiry = valid
    keepExpiry["grants"] = [["permission": "mail.send", "action": "allow"]]
    write.httpBody = try JSONSerialization.data(withJSONObject: keepExpiry)
    _ = try await fixture.http.session.data(for: write)
    XCTAssertEqual(fixture.state.withLock { $0.grants.first?.expiresAt }, "2099-01-01T00:00:00Z")
  }
}
