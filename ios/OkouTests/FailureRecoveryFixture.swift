import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

@testable import Okou

final class FailureRecoveryFixture: Sendable {
  struct State {
    var rows: [String]
    var lastID = FailureRecoveryFixture.failureID
    var model = "codex-model"
    var modelResponses: [String: ChatHTTPResponse] = [:]
    var metadataStatus = 200
    var metadataGate: ModelResponseGate?
    var metadataRequested: (@Sendable () -> Void)?
    var modelSaveStatus = 204
    var modelSaveGate: ModelResponseGate?
    var modelSaveRequested: (@Sendable () -> Void)?
    var threadEvents: [String] = []
    var threadEventsGate: ModelResponseGate?
    var threadEventsRequested: (@Sendable () -> Void)?
    var failNextSend = false
    var markReadStatus = 200
    var markReadGate: ModelResponseGate?
    var markReadRequested: (@Sendable () -> Void)?
    var accounts = ModelHTTPFixtures.subscriptions.replacingOccurrences(
      of: "\"remainingPercent\":80", with: "\"remainingPercent\":0"
    )
    .replacingOccurrences(of: "\"usedPercent\":20", with: "\"usedPercent\":100")
    var sends: [Data] = []
    var stopWrites = 0
    var sendStatus = 200
    var persistSend = true
    var resetOutcome = "reset"
    var resetKeys: [String] = []
    var resetGate: ModelResponseGate?
    var resetRequested: (@Sendable () -> Void)?
    var accountGate: ModelResponseGate?
    var accountRequested: (@Sendable () -> Void)?
    var accountStatus = 200
    var accountStatusAfterReset: Int?
    var billingStatus = 200
    var billingGate: ModelResponseGate?
    var billingRequested: (@Sendable () -> Void)?
    var billingCancelled: (@Sendable () -> Void)?
    var billingAdmin = true
    var canBuyCredits = true
    var credits = 0
    var draft = ComposerDraft()
  }
  let state: FailureRecoveryState
  let http: ChatHTTPFixture
  static let runID = "99000000-0000-4000-8000-000000000090"
  static let failureID = "99000000-0000-4000-8000-000000000003"

  init(
    reason: String? = "execution_timeout", error: String = "Time limit reached",
    draft: ComposerDraft = ComposerDraft()
  ) {
    let payload = try! JSONSerialization.data(withJSONObject: ["error": error])
    let rows = [
      Self.row(
        1, type: "input.prompt",
        payload:
          #"{"userMessage":{"version":1,"parts":[{"type":"text","text":"Original question"}]}}"#),
      Self.row(2, type: "output.message", payload: #"{"content":"Already generated content."}"#),
      Self.row(
        3, type: "run.failed", payload: String(data: payload, encoding: .utf8)!,
        failureReason: reason)
    ]
    var initial = State(rows: rows)
    initial.draft = draft
    let state = FailureRecoveryState(initial)
    self.state = state
    http = ChatHTTPFixture { request in
      let path = request.url!.path
      let threadID = ModelHTTPFixtures.threadID
      let threadPath = "/api/chat-threads/\(threadID)"
      let routesWithQuery = [
        "/api/chat-threads/events", threadPath + "/event-rows", "/api/web/file-url"
      ]
      guard request.url?.query == nil || routesWithQuery.contains(path) else {
        throw URLError(.unsupportedURL)
      }
      if let response = try Self.staticResponse(request, threadPath: threadPath, draft: draft) {
        return response
      }
      switch (request.httpMethod, path) {
      case ("GET", "/api/chat-threads/snapshot"):
        try requireListSnapshotRead(request)
        return ChatHTTPResponse(
          body: """
            {"chatThreads":[{"id":"\(ModelHTTPFixtures.threadID)","title":"Failure recovery","selectedModel":"codex-model","modelSettings":{"codex-model":{"effort":"max"}},"createdAt":"2026-10-20T00:00:00Z","updatedAt":"2026-10-20T00:00:00Z","sortAt":"2026-10-20T00:00:00Z"}],"latestEventId":null,"latestSeqId":0}
            """)
      case ("GET", "/api/chat-threads/events"):
        return try await Self.threadEventsResponse(request, state: state)
      case ("GET", threadPath + "/event-rows"):
        return try state.value.withLock { value in
          let page = try requireChatEventRowsRequest(request, threadID: threadID) { seq in
            guard seq <= value.rows.count else { return nil }
            struct Row: Decodable { let id: String }
            return try JSONDecoder().decode(Row.self, from: Data(value.rows[seq - 1].utf8)).id
          }
          let last = value.rows.count
          let id = value.lastID
          return ChatHTTPResponse(
            body:
              "{\"rows\":[\(value.rows.dropFirst(page.after).joined(separator: ","))],\"cursor\":{\"lastEventId\":\"\(id)\",\"lastSeqId\":\(last)},\"hasMore\":false}"
          )
        }
      case ("PATCH", threadPath + "/composer-draft"):
        let draft = try JSONDecoder().decode(ComposerDraft.self, from: chatRequestBody(request))
        state.value.withLock { $0.draft = draft }
        return ChatHTTPResponse(status: 204, body: "")
      case ("GET", threadPath + "/composer-draft"):
        return try ChatHTTPResponse(json: state.value.withLock { $0.draft })
      case ("POST", threadPath + "/mark-read"):
        return await Self.readReceiptResponse(state: state)
      case ("GET", threadPath + "/metadata"):
        return await Self.metadataResponse(state: state)
      case ("POST", threadPath + "/model-selection"):
        return try await Self.modelSelectionResponse(request, state: state)
      case ("POST", "/api/chat/events"):
        return try Self.sendResponse(request, state: state)
      case ("GET", "/api/me/3rd-party-subscriptions"):
        return await Self.accountsResponse(state: state)
      case ("GET", "/api/billing/status"):
        return await Self.billingResponse(state: state)
      case ("GET", "/api/org"):
        return state.value.withLock {
          ChatHTTPResponse(body: "{\"role\":\"\($0.billingAdmin ? "admin" : "member")\"}")
        }
      case (
        "POST", "/api/me/model-provider-accounts/\(ModelHTTPFixtures.accountID)/subscription-reset"
      ):
        return try await Self.resetResponse(request, state: state)
      default:
        let response = try ModelHTTPFixtures.response(request)
        return state.value.withLock { $0.modelResponses[path] } ?? response
      }
    }
  }

  private static func staticResponse(
    _ request: URLRequest, threadPath: String, draft: ComposerDraft
  ) throws -> ChatHTTPResponse? {
    switch (request.httpMethod, request.url?.path) {
    case ("GET", "/api/indicators"):
      return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
    case ("GET", threadPath + "/event-snapshot"):
      return ChatHTTPResponse(
        status: 404,
        body: #"{"error":{"code":"CHAT_EVENT_SNAPSHOT_NOT_FOUND","message":"No snapshot"}}"#)
    case ("GET", threadPath):
      return ChatHTTPResponse(body: #"{"lastReadAt":null}"#)
    case ("GET", "/api/web/file-url"):
      guard
        let file = draft.draftAttachments?.first(where: {
          matchesChatRequest(
            request, method: "GET", path: "/api/web/file-url", query: ["file_id": $0.id])
        })
      else { throw URLError(.unsupportedURL) }
      return try ChatHTTPResponse(json: ["url": file.url])
    case ("POST", "/api/uploads/prepare"):
      struct Upload: Decodable {
        let filename: String
        let contentType: String
        let size: Int
      }
      guard let upload = try? JSONDecoder().decode(Upload.self, from: chatRequestBody(request)),
        !upload.filename.isEmpty, !upload.contentType.isEmpty, upload.size >= 0
      else { throw URLError(.unsupportedURL) }
      return ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Upload unavailable"}}"#)
    case ("POST", threadPath + "/usage"):
      try requireRunUsageRequest(request, threadID: ModelHTTPFixtures.threadID, runIDs: [runID])
      return ChatHTTPResponse(body: #"{"runs":[]}"#)
    case ("GET", threadPath + "/connector-selections"):
      return ChatHTTPResponse(body: #"{"selections":[]}"#)
    default:
      return nil
    }
  }

  private static func resetResponse(
    _ request: URLRequest, state: FailureRecoveryState
  ) async throws -> ChatHTTPResponse {
    guard
      let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request)),
      body.count == 1, let key = body["idempotencyKey"], UUID(uuidString: key) != nil
    else { throw URLError(.unsupportedURL) }
    let (gate, requested) = state.value.withLock { value in
      value.resetKeys.append(key)
      return (value.resetGate, value.resetRequested)
    }
    requested?()
    if let gate { await gate.wait() }
    return state.value.withLock { value in
      if let status = value.accountStatusAfterReset { value.accountStatus = status }
      return value.resetOutcome == "failure"
        ? ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Reset unavailable"}}"#)
        : ChatHTTPResponse(body: "{\"outcome\":\"\(value.resetOutcome)\"}")
    }
  }

  private static func threadEventsResponse(
    _ request: URLRequest, state: FailureRecoveryState
  ) async throws -> ChatHTTPResponse {
    let path = "/api/chat-threads/events"
    let since: Int
    if matchesChatRequest(request, method: "GET", path: path) {
      since = 0
    } else {
      guard let url = request.url,
        let raw = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first?.value,
        let seq = Int(raw), seq > 0,
        matchesChatRequest(request, method: "GET", path: path, query: ["sinceSeqId": String(seq)])
      else { throw URLError(.unsupportedURL) }
      since = seq
    }
    let (response, gate, requested) = try state.value.withLock { value in
      guard since <= value.threadEvents.count else { throw URLError(.unsupportedURL) }
      let response = ChatHTTPResponse(
        body:
          "{\"events\":[\(value.threadEvents.dropFirst(since).joined(separator: ","))],\"hasMore\":false}"
      )
      let gate = value.threadEventsGate
      let requested = value.threadEventsRequested
      value.threadEventsGate = nil
      value.threadEventsRequested = nil
      return (response, gate, requested)
    }
    requested?()
    if let gate { await gate.wait() }
    return response
  }

  private static func readReceiptResponse(
    state: FailureRecoveryState
  ) async -> ChatHTTPResponse {
    let (gate, requested) = state.value.withLock { value in
      let gate = value.markReadGate
      let requested = value.markReadRequested
      value.markReadGate = nil
      value.markReadRequested = nil
      return (gate, requested)
    }
    requested?()
    if let gate { await gate.wait() }
    let status = state.value.withLock { $0.markReadStatus }
    return ChatHTTPResponse(
      status: status,
      body: status == 200
        ? #"{"lastReadAt":"2030-01-01T00:00:00Z"}"#
        : #"{"error":{"message":"Read receipt unavailable"}}"#)
  }

  private static func metadataResponse(
    state: FailureRecoveryState
  ) async -> ChatHTTPResponse {
    let (response, gate, requested) = state.value.withLock { value in
      let response =
        value.metadataStatus == 200
        ? ChatHTTPResponse(
          body: ModelHTTPFixtures.metadata.replacingOccurrences(
            of: "codex-model", with: value.model))
        : ChatHTTPResponse(
          status: value.metadataStatus,
          body: #"{"error":{"message":"Model selection unavailable"}}"#)
      let gate = value.metadataGate
      let requested = value.metadataRequested
      value.metadataGate = nil
      value.metadataRequested = nil
      return (response, gate, requested)
    }
    requested?()
    if let gate { await gate.wait() }
    return response
  }

  private static func modelSelectionResponse(
    _ request: URLRequest, state: FailureRecoveryState
  ) async throws -> ChatHTTPResponse {
    let body = try XCTUnwrap(
      JSONSerialization.jsonObject(with: chatRequestBody(request)) as? [String: Any])
    let (status, gate, requested) = state.value.withLock { value in
      value.model = body["model"] as? String ?? "auto"
      return (value.modelSaveStatus, value.modelSaveGate, value.modelSaveRequested)
    }
    requested?()
    if let gate { await gate.wait() }
    return ChatHTTPResponse(
      status: status,
      body: status == 204 ? "" : #"{"error":{"message":"Save response unavailable"}}"#)
  }

  private static func sendResponse(
    _ request: URLRequest, state: FailureRecoveryState
  ) throws -> ChatHTTPResponse {
    let data = chatRequestBody(request)
    guard let body = try JSONSerialization.jsonObject(with: data) as? [String: Any],
      body["threadId"] as? String == ModelHTTPFixtures.threadID,
      let id = body["clientEventId"] as? String, UUID(uuidString: id) != nil
    else { throw URLError(.unsupportedURL) }
    let stopping = body["interruptsRunId"] != nil || body["revokesEventId"] != nil
    guard stopping || body["userMessage"] is [String: Any] else { throw URLError(.unsupportedURL) }
    return state.value.withLock { value in
      if stopping {
        value.stopWrites += 1
        return ChatHTTPResponse(
          status: 503, body: #"{"error":{"message":"Stop response unavailable"}}"#)
      }
      value.sends.append(data)
      if value.persistSend {
        let document = try! JSONSerialization.data(withJSONObject: [
          "userMessage": body["userMessage"]!
        ])
        value.rows.append(
          Self.row(
            value.rows.count + 1, type: "input.prompt",
            payload: String(data: document, encoding: .utf8)!, id: id))
        value.lastID = id
        if value.failNextSend {
          value.failNextSend = false
          let seq = value.rows.count + 1
          value.rows.append(
            Self.row(
              seq, type: "run.failed",
              payload: #"{"error":"Unavailable"}"#, failureReason: "provider_server_error"))
          value.lastID = Self.id(seq)
        }
      }
      return value.sendStatus == 200
        ? ChatHTTPResponse(body: "{\"threadId\":\"\(ModelHTTPFixtures.threadID)\"}")
        : ChatHTTPResponse(
          status: value.sendStatus, body: #"{"error":{"message":"Response lost"}}"#)
    }
  }

  private static func accountsResponse(
    state: FailureRecoveryState
  ) async -> ChatHTTPResponse {
    let (response, gate, requested) = state.value.withLock { value in
      let response =
        value.accountStatus == 200
        ? ChatHTTPResponse(body: value.accounts)
        : ChatHTTPResponse(
          status: value.accountStatus, body: #"{"error":{"message":"Accounts unavailable"}}"#)
      let gate = value.accountGate
      let requested = value.accountRequested
      value.accountGate = nil
      value.accountRequested = nil
      return (response, gate, requested)
    }
    requested?()
    if let gate { await gate.wait() }
    return response
  }

  private static func billingResponse(
    state: FailureRecoveryState
  ) async -> ChatHTTPResponse {
    let (response, gate, requested, cancelled) = state.value.withLock { value in
      let response =
        value.billingStatus == 200
        ? ChatHTTPResponse(
          body: "{\"canBuyCredits\":\(value.canBuyCredits),\"credits\":\(value.credits)}")
        : ChatHTTPResponse(
          status: value.billingStatus, body: #"{"error":{"message":"Billing unavailable"}}"#)
      let gate = value.billingGate
      let requested = value.billingRequested
      let cancelled = value.billingCancelled
      value.billingGate = nil
      value.billingRequested = nil
      value.billingCancelled = nil
      return (response, gate, requested, cancelled)
    }
    requested?()
    return await withTaskCancellationHandler {
      if let gate { await gate.wait() }
      return response
    } onCancel: {
      cancelled?()
    }
  }

  @MainActor func conversation(
    cache: ChatCache? = nil, draftStorage: ChatDraftStorage? = nil,
    isVisible: @escaping @MainActor () -> Bool = { false }
  ) async -> (ConversationStore, ChatModelStore) {
    let resource = ChatModelStore(
      client: http.client, webURL: http.baseURL, readRetrySleep: { _ in }, didFail: { _ in })
    let thread = ChatThread(
      id: ModelHTTPFixtures.threadID,
      title: "Failure recovery", selectedModel: "codex-model", createdAt: .now, updatedAt: .now,
      sortAt: .now)
    let selection = ChatModelSelectionStore(models: resource, thread: thread)
    await selection.open()
    let sync = ChatSync(client: http.client, cache: cache)
    let conversation = ConversationStore(
      thread: thread, sync: sync, commands: ChatCommands(client: http.client, sync: sync),
      graph: makeTestWorkspaceGraph(),
      webURL: http.baseURL, messageMarkdown: MessageMarkdownCache(baseURL: http.baseURL),
      isVisible: isVisible, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {},
      modelSelection: selection,
      draftRepository: ChatDraftRepository(client: http.client), draftStorage: draftStorage)
    await conversation.refresh()
    await conversation.composer.synchronize()
    await conversation.refreshFailureAccounts()
    return (conversation, resource)
  }

  static func id(_ seq: Int) -> String { String(format: "99000000-0000-4000-8000-%012d", seq) }
  static func threadEvent(_ seq: Int, kind: String, fields: String) -> String {
    "{\"id\":\"\(id(1000 + seq))\",\"seqId\":\(seq),\"kind\":\"\(kind)\",\"chatThreadId\":\"\(ModelHTTPFixtures.threadID)\",\"createdAt\":\"2026-10-20T00:00:01Z\",\(fields)}"
  }

  static func row(
    _ seq: Int, type: String, payload: String, id: String? = nil, failureReason: String? = nil
  ) -> String {
    let reason = failureReason.map { ",\"failureReason\":\"\($0)\"" } ?? ""
    return """
      {"id":"\(id ?? Self.id(seq))","chatThreadId":"\(ModelHTTPFixtures.threadID)","runId":"\(runID)",
      "seqId":\(seq),"createdAt":"2026-10-20T00:00:00Z","eventType":"\(type)","payload":\(payload)\(reason)}
      """
  }
}

final class FailureRecoveryState: Sendable {
  let value: Mutex<FailureRecoveryFixture.State>
  init(_ state: FailureRecoveryFixture.State) { value = Mutex(state) }
}
