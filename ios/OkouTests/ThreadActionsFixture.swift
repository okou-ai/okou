import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

final class ThreadActionsFixture: Sendable {
  static let thread = "78000000-0000-4000-8000-000000000001"
  static let createdThread = "78000000-0000-4000-8000-000000000004"
  static let project = "78000000-0000-4000-8000-000000000071"
  static let otherProject = "78000000-0000-4000-8000-000000000072"
  static let date = "2026-10-21T00:00:00Z"
  struct Write: Sendable {
    let action: String
    let eventID: String?
    let title: String?
  }
  struct State: Sendable {
    var muted = false
    var unread = true
    var archived = false
    var title = "Planning a useful week"
    var parentStatus = 200
    var snapshotIncludesThread = true
    var failNext: [String: Int] = [:]
    var nextGate: HTTPResponseGate?
    var nextWriteRequested: (@Sendable () -> Void)?
    var writes: [Write] = []
    var events: [String] = []
  }
  final class StateBox: Sendable { let value = Mutex(State()) }
  let state: StateBox
  let http: ChatHTTPFixture
  var writes: [Write] { state.value.withLock { $0.writes } }
  @MainActor
  func open(prepareComposer: Bool = false) async -> WorkspaceStore {
    let store = WorkspaceStore(client: http.client, webURL: http.baseURL)
    if prepareComposer { await store.prepareWorkspaceComposer() }
    await store.refresh()
    return store
  }

  func reject(_ action: String, status: Int = 503) {
    state.value.withLock { $0.failNext[action] = status }
  }

  func assertRetried(_ action: String, file: StaticString = #filePath, line: UInt = #line) throws {
    let attempts = writes.filter { $0.action == action }
    let id = try XCTUnwrap(attempts.first?.eventID, file: file, line: line)
    XCTAssertNotNil(UUID(uuidString: id), file: file, line: line)
    XCTAssertEqual(attempts.map(\.eventID), [id, id], file: file, line: line)
  }

  /// Check the visible optimistic result while the production write awaits HTTP confirmation.
  @MainActor
  func intercept<Value: Sendable>(
    in test: XCTestCase, write: @escaping @MainActor () async -> Value,
    whilePending: @MainActor () async -> Void
  ) async -> Value {
    let gate = HTTPResponseGate()
    let sent = test.expectation(description: "Thread mutation reached the server")
    state.value.withLock {
      $0.nextGate = gate
      $0.nextWriteRequested = { sent.fulfill() }
    }
    let task = Task { await write() }
    defer {
      gate.open()
      task.cancel()
      _ = await task.value
    }
    await test.fulfillment(of: [sent], timeout: 3)
    await whilePending()
    gate.open()
    return await task.value
  }

  init(muted: Bool = false) {
    let state = StateBox()
    state.value.withLock { $0.muted = muted }
    self.state = state
    http = ChatHTTPFixture.api { request in
      let path = request.url?.path ?? ""
      if request.httpMethod == "PUT", path == "/api/chat-threads/\(Self.thread)/project" {
        struct Membership: Decodable {
          let eventId: String
          let projectId: String?
        }
        let body = try JSONDecoder().decode(Membership.self, from: chatRequestBody(request))
        let (gate, status, requested) = state.value.withLock { state in
          state.writes.append(Write(action: "project", eventID: body.eventId, title: nil))
          let gate = state.nextGate
          let requested = state.nextWriteRequested
          state.nextGate = nil
          state.nextWriteRequested = nil
          return (gate, state.failNext.removeValue(forKey: "project") ?? 200, requested)
        }
        requested?()
        await gate?.wait()
        try Task.checkCancellation()
        if status != 200 {
          return ChatHTTPResponse(
            status: status, body: #"{"error":{"message":"Project move unavailable"}}"#)
        }
        let project = body.projectId.map { "\"\($0)\"" } ?? "null"
        state.value.withLock {
          $0.events.append(
            Self.event(
              kind: "project_updated", id: body.eventId, seq: $0.events.count + 1,
              extra: ",\"projectId\":\(project)"))
        }
        return ChatHTTPResponse(
          body: "{\"threadId\":\"\(Self.thread)\",\"projectId\":\(project)}")
      }
      if path == "/api/v2/models" {
        guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
        return userModelsResponse()
      }
      if request.httpMethod == "POST", path == "/api/chat-threads" {
        let (gate, requested) = state.value.withLock { state in
          state.writes.append(Write(action: "create", eventID: nil, title: nil))
          let gate = state.nextGate
          let requested = state.nextWriteRequested
          state.nextGate = nil
          state.nextWriteRequested = nil
          return (gate, requested)
        }
        requested?()
        await gate?.wait()
        try Task.checkCancellation()
        return ChatHTTPResponse(
          status: 201,
          body:
            "{\"id\":\"\(Self.createdThread)\",\"title\":null,\"createdAt\":\"\(Self.date)\",\"selectedModel\":null}"
        )
      }
      if request.httpMethod == "POST"
        || (request.httpMethod == "DELETE" && path == "/api/chat-threads/\(Self.thread)")
      {
        return try await Self.mutate(request, path: path, state: state)
      }
      return try Self.read(request, path: path, state: state, muted: muted)
    }
  }

  private static func mutate(
    _ request: URLRequest, path: String, state: StateBox
  ) async throws -> ChatHTTPResponse {
    XCTAssertEqual(
      request.value(forHTTPHeaderField: "Authorization"), "Bearer local-test-session")
    XCTAssertEqual(request.value(forHTTPHeaderField: "X-Client-Type"), "iOS")
    let threadID = String(try XCTUnwrap(path.split(separator: "/").dropFirst(2).first))
    let action =
      request.httpMethod == "DELETE" ? "delete" : String(path.split(separator: "/").last ?? "")
    let threadPath = "/api/chat-threads/\(threadID)"
    guard [Self.thread, Self.createdThread].contains(threadID) else {
      throw URLError(.unsupportedURL)
    }
    switch (request.httpMethod, action) {
    case ("DELETE", "delete") where path == threadPath: break
    case ("POST", _)
    where ["mute", "unmute", "archive", "unarchive", "rename", "mark-read"].contains(action)
      && path == "\(threadPath)/\(action)":
      break
    default: throw URLError(.unsupportedURL)
    }
    let renameBody =
      action == "rename"
      ? try JSONDecoder().decode([String: String].self, from: chatRequestBody(request)) : [:]
    let queryEventID = URLComponents(
      url: try XCTUnwrap(request.url), resolvingAgainstBaseURL: false)?.queryItems?.first {
        $0.name == "eventId"
      }?.value
    let eventID = renameBody["eventId"] ?? queryEventID
    let title = renameBody["title"]
    let (gate, status, requested) = state.value.withLock { state in
      state.writes.append(Write(action: action, eventID: eventID, title: title))
      let gate = state.nextGate
      let requested = state.nextWriteRequested
      state.nextGate = nil
      state.nextWriteRequested = nil
      return (gate, state.failNext.removeValue(forKey: action) ?? 204, requested)
    }
    requested?()
    await gate?.wait()
    try Task.checkCancellation()
    if status != 204 {
      return ChatHTTPResponse(
        status: status, body: "{\"error\":{\"message\":\"\(action) unavailable\"}}")
    }
    if action == "mark-read" {
      state.value.withLock { $0.unread = false }
      return ChatHTTPResponse(body: "{\"lastReadAt\":\"2026-10-21T01:00:00Z\"}")
    }
    state.value.withLock { state in
      let kind: String
      var extra = ""
      switch action {
      case "mute", "unmute":
        kind = "sort_touched"
        state.muted = action == "mute"
        extra = ",\"muted\":\(state.muted)"
      case "archive":
        kind = "archived"
        state.archived = true
      case "unarchive":
        kind = "unarchived"
        state.archived = false
      case "delete":
        kind = "deleted"
      case "rename":
        kind = "renamed"
        state.title = title ?? ""
        let encoded = try? JSONEncoder().encodeString(state.title)
        extra = ",\"title\":\(encoded ?? "null")"
      default:
        XCTFail("Unexpected mutation: \(path)")
        return
      }
      state.events.append(
        Self.event(
          kind: kind, id: eventID ?? UUID().uuidString, seq: state.events.count + 1,
          extra: extra, threadID: threadID))
    }
    return ChatHTTPResponse(status: 204, body: "")
  }

  private static func read(
    _ request: URLRequest, path: String, state: StateBox, muted: Bool
  ) throws -> ChatHTTPResponse {
    if request.httpMethod == "PATCH", path == "/api/chat-threads/\(Self.thread)/composer-draft" {
      return composerDraftResponse(request, state: state)
    }
    guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
    switch path {
    case "/api/chat-threads/\(Self.thread)/metadata":
      return ChatHTTPResponse(
        body:
          "{\"id\":\"\(Self.thread)\",\"selectedModel\":null,\"modelSettings\":{},\"serviceTier\":null,\"computerUseHostId\":null,\"cloudBrowserEnabled\":false}"
      )
    case "/api/chat-threads/\(Self.thread)/event-snapshot":
      return state.value.withLock { $0.parentStatus == 404 } ? missingThread : missingSnapshot
    case "/api/chat-threads/\(Self.createdThread)/event-snapshot":
      return missingSnapshot
    case "/api/chat-threads/\(Self.createdThread)/event-rows":
      return try chatEventRowsResponse(request, threadID: Self.createdThread, rows: [])
    case "/api/chat-threads/\(Self.createdThread)":
      return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
    case "/api/chat-threads/\(Self.thread)/event-rows":
      if state.value.withLock({ $0.parentStatus == 404 }) { return missingThread }
      let rows = [
        Self.message(
          1, type: "input.prompt",
          payload:
            #"{"userMessage":{"version":1,"parts":[{"type":"text","text":"Help me make room for focused work this week."}]}}"#
        ),
        Self.message(
          2, type: "output.message",
          payload:
            #"{"content":"Start with the two things that matter most.\n\n- Reserve a quiet morning for the main project.\n- Keep a short list of follow-ups for tomorrow.\n\nYou can keep this conversation close by or mute it while you focus."}"#
        )
      ]
      return try chatEventRowsResponse(request, threadID: Self.thread, rows: rows)
    case "/api/chat-threads/\(Self.thread)/composer-draft":
      return composerDraftResponse(request, state: state)
    case "/api/chat-threads/\(Self.thread)":
      return parentResponse(state: state)
    case "/api/chat-threads/\(Self.thread)/connector-selections":
      return ChatHTTPResponse(body: "{\"selections\":[]}")
    case "/api/feature-switches/enabled":
      return ChatHTTPResponse(body: "{\"enabled\":[]}")
    case "/api/chat-threads/snapshot":
      if !state.value.withLock({ $0.snapshotIncludesThread }) {
        return ChatHTTPResponse(
          body: #"{"chatThreads":[],"latestEventId":null,"latestSeqId":null}"#)
      }
      return ChatHTTPResponse(
        body:
          "{\"chatThreads\":[{\"id\":\"\(Self.thread)\",\"title\":\"Planning a useful week\",\"muted\":\(muted),\"createdAt\":\"\(Self.date)\",\"updatedAt\":\"\(Self.date)\",\"sortAt\":\"\(Self.date)\"}],\"latestEventId\":null,\"latestSeqId\":null}"
      )
    case "/api/chat-threads/events":
      if let status = state.value.withLock({ $0.failNext.removeValue(forKey: "events") }) {
        return ChatHTTPResponse(
          status: status, body: #"{"error":{"message":"List refresh unavailable"}}"#)
      }
      let since = try listEventsCursor(request, path: "/api/chat-threads/events")
      return ChatHTTPResponse(
        body:
          "{\"events\":[\(state.value.withLock { $0.events.dropFirst(since).joined(separator: ",") })],\"hasMore\":false}"
      )
    case "/api/indicators":
      let unread = state.value.withLock { $0.unread }
      let indicator = unread ? "{\"\(Self.thread)\":\"unread\"}" : "{}"
      let unreadAt = unread ? "{\"\(Self.thread)\":\"\(Self.date)\"}" : "{}"
      return ChatHTTPResponse(
        body: "{\"threads\":\(indicator),\"unreadAt\":\(unreadAt)}")
    default: throw URLError(.unsupportedURL)
    }
  }

  private static func composerDraftResponse(_ request: URLRequest, state: StateBox)
    -> ChatHTTPResponse
  {
    if request.httpMethod == "PATCH" {
      let missing = state.value.withLock { state in
        if state.failNext.removeValue(forKey: "draft-save") == 404 { state.parentStatus = 404 }
        return state.parentStatus == 404
      }
      return missing ? missingDraftParent : ChatHTTPResponse(status: 204, body: "")
    }
    if state.value.withLock({ $0.parentStatus == 404 }) { return missingDraftParent }
    return ChatHTTPResponse(body: #"{"draftUserMessage":null,"draftAttachments":null}"#)
  }

  private static var missingDraftParent: ChatHTTPResponse {
    ChatHTTPResponse(
      status: 404,
      body: #"{"error":{"code":"CHAT_THREAD_NOT_FOUND","message":"Chat thread not found"}}"#)
  }

  private static func parentResponse(state: StateBox) -> ChatHTTPResponse {
    let status = state.value.withLock { $0.parentStatus }
    if status == 404 { return missingThread }
    if status != 200 {
      return ChatHTTPResponse(status: status, body: #"{"error":{"message":"Unavailable"}}"#)
    }
    return ChatHTTPResponse(body: "{\"lastReadAt\":null}")
  }

  private static var missingSnapshot: ChatHTTPResponse {
    ChatHTTPResponse(
      status: 404,
      body: #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#)
  }

  private static var missingThread: ChatHTTPResponse {
    ChatHTTPResponse(
      status: 404, body: #"{"error":{"code":"NOT_FOUND","message":"Chat thread not found"}}"#)
  }

  func remote(
    kind: String, extra: String = "", threadID: String = ThreadActionsFixture.thread,
    eventID: String = UUID().uuidString
  ) {
    state.value.withLock {
      if kind == "archived" { $0.archived = true }
      if kind == "unarchived" { $0.archived = false }
      $0.events.append(
        Self.event(
          kind: kind, id: eventID, seq: $0.events.count + 1, extra: extra, threadID: threadID))
    }
  }

  private static func event(
    kind: String, id: String, seq: Int, extra: String,
    threadID: String = ThreadActionsFixture.thread
  ) -> String {
    "{\"id\":\"\(id.lowercased())\",\"seqId\":\(seq),\"kind\":\"\(kind)\",\"chatThreadId\":\"\(threadID)\",\"createdAt\":\"\(date)\"\(extra)}"
  }

  private static func messageID(_ seq: Int) -> String {
    String(format: "78000000-0000-4000-8000-%012d", seq + 10)
  }

  private static func message(_ seq: Int, type: String, payload: String) -> String {
    "{\"id\":\"\(messageID(seq))\",\"chatThreadId\":\"\(thread)\",\"runId\":null,\"revokesEventId\":null,\"contextType\":null,\"contextId\":null,\"runEventSequenceNumber\":null,\"runEventId\":null,\"seqId\":\(seq),\"createdAt\":\"\(date)\",\"eventType\":\"\(type)\",\"payload\":\(payload)}"
  }
}
