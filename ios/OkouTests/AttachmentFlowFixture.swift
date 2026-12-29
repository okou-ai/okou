import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import UIKit
import XCTest

@testable import Okou

final class AttachmentFlowFixture: Sendable {
  static let fileID = "42000000-0000-4000-8000-000000000001"
  static let threadID = "42000000-0000-4000-8000-000000000003"
  struct State: Sendable {
    var uploads = 0
    var firstThreadID: String?
    var statusReads = 0
    var creations = 0
    var preparations: [Data] = []
    var replacement: ChatAttachment?
    var messages: [Data] = []
    var accepted: [(message: PersistedMessage, body: Data)] = []
    var draft = ComposerDraft()
    var draftReceipts: [DraftSnapshot] = []
    var replacements: [DraftSnapshot] = []
    var edits: [DraftSnapshot] = []
    var composerDrafts: [String: ComposerDraft] = [:]
  }
  let state = AttachmentFlowState()
  let http: ChatHTTPFixture

  init(
    failUpload: Bool = false, failSend: Bool = false, acceptBeforeFailure: Bool = false,
    storage: @escaping @Sendable () async -> Void = {},
    creation: @escaping @Sendable () async -> Bool = { true },
    creationResponse: ChatHTTPFixture.Handler? = nil,
    sending: @escaping @Sendable () async -> Void = {},
    draftRead: @escaping @Sendable () async -> Void = {},
    draftCommit: @escaping @Sendable () async -> Void = {},
    workflows: ChatHTTPFixture.Handler? = nil,
    projectSkills: ChatHTTPFixture.Handler? = nil,
    voiceInput: ChatHTTPFixture.Handler? = nil,
    attachment: ChatAttachment? = nil,
    fileChecks: [String: HTTPResponseGate] = [:],
    threadList: ChatHTTPFixture.Handler? = nil,
    feed: ChatHTTPFixture.Handler? = nil,
    computerDirectory: ChatHTTPFixture.Handler? = nil
  ) {
    let state = self.state
    http = ChatHTTPFixture.api { request in
      let path = request.url?.path ?? ""
      let id = state.value.withLock { $0.firstThreadID } ?? Self.threadID
      if request.httpMethod == "GET", path.hasPrefix("/api/chat-threads/\(id)/inputs/") {
        return try Self.statusResponse(request, state: state, id: id)
      }
      if path == "/api/chat-drafts/composer" {
        return try Self.composerDraftResponse(request, path: path, state: state)
      }
      if request.httpMethod == "GET",
        let response = try await Self.supportResponse(
          request, id: id, computerDirectory: computerDirectory,
          projectSkills: projectSkills)
      {
        return response
      }
      switch path {
      case "/api/voice-io/quota", "/api/voice-io/transcribe/segment",
        "/api/voice-io/polish/segments":
        guard let voiceInput else { throw URLError(.unsupportedURL) }
        return try await voiceInput(request)
      case "/api/chat-threads/snapshot", "/api/chat-threads/events", "/api/indicators":
        return try await Self.navigationResponse(
          request, path: path, threadList: threadList, state: state)
      case "/api/workflows/for-composer" where request.httpMethod == "GET":
        guard request.url?.query == nil, let workflows else { throw URLError(.unsupportedURL) }
        return try await workflows(request)
      case "/api/chat-threads/\(id)/composer-draft":
        return try await Self.threadDraftResponse(
          request, state: state, draftRead: draftRead, draftCommit: draftCommit)
      case "/api/web/file-url":
        return try await Self.fileURLResponse(
          request, attachment: attachment, replacement: state.value.withLock { $0.replacement },
          fileChecks: fileChecks)
      case "/api/uploads/prepare", "/storage/object", "/api/uploads/complete":
        return try await Self.uploadResponse(
          request, attachment: state.value.withLock { $0.replacement } ?? attachment,
          state: state, failUpload: failUpload, storage: storage)
      case "/api/chat-threads" where request.httpMethod == "POST":
        state.value.withLock { $0.creations += 1 }
        if let creationResponse { return try await creationResponse(request) }
        guard await creation() else {
          throw URLError(.cannotConnectToHost)
        }
        return try ChatHTTPResponse.createdThread(
          id: Self.threadID, createdAt: "2026-10-19T10:00:00Z")
      case "/api/chat-threads/\(id)/event-snapshot"
      where request.httpMethod == "GET" && request.url?.query == nil:
        return missingHistorySnapshot()
      case "/api/chat-threads/\(id)/event-rows":
        return try Self.historyResponse(request, state: state)
      case "/api/chat-threads/\(id)" where request.httpMethod == "GET":
        return ChatHTTPResponse.noReadMarker
      case "/api/chat/events":
        return try await Self.sendResponse(
          request, state: state, failSend: failSend,
          acceptBeforeFailure: acceptBeforeFailure, sending: sending, creation: creation)
      default:
        guard path.hasPrefix("/api/feed/"), let feed else { throw URLError(.unsupportedURL) }
        return try await feed(request)
      }
    }
  }

  private static func fileURLResponse(
    _ request: URLRequest, attachment: ChatAttachment?, replacement: ChatAttachment?,
    fileChecks: [String: HTTPResponseGate]
  ) async throws -> ChatHTTPResponse {
    let path = "/api/web/file-url"
    if replacement != nil,
      matchesChatRequest(request, method: "GET", path: path, query: ["file_id": Self.fileID])
    {
      return ChatHTTPResponse(status: 404, errorCode: "NOT_FOUND", message: "File not found")
    }
    let id =
      fileChecks.keys.first {
        matchesChatRequest(request, method: "GET", path: path, query: ["file_id": $0])
      } ?? replacement?.id ?? attachment?.id ?? Self.fileID
    await fileChecks[id]?.wait()
    let objectURL = try XCTUnwrap(URL(string: "/storage/object", relativeTo: request.url))
      .absoluteURL
    return try fixtureFileURLResponse(request, id: id, url: objectURL)
  }

  private static func uploadResponse(
    _ request: URLRequest, attachment: ChatAttachment?, state: AttachmentFlowState,
    failUpload: Bool, storage: @Sendable () async -> Void
  ) async throws -> ChatHTTPResponse {
    guard let url = request.url, url.query == nil else { throw URLError(.unsupportedURL) }
    let file =
      attachment
      ?? ChatAttachment(
        id: fileID, filename: "notes.txt", contentType: "text/plain", size: 5,
        url: "artifact://\(fileID)")
    switch (request.httpMethod, url.path) {
    case ("POST", "/api/uploads/prepare"):
      struct Preparation: Decodable {
        let filename: String
        let contentType: String
        let size: Int
      }
      let data = chatRequestBody(request)
      guard let body = try? JSONDecoder().decode(Preparation.self, from: data),
        !body.filename.isEmpty, !body.contentType.isEmpty, body.size >= 0, let host = url.host
      else { throw URLError(.unsupportedURL) }
      let metadata = try JSONEncoder().encodeString(file)
      state.value.withLock { $0.preparations.append(data) }
      return ChatHTTPResponse(
        body: String(metadata.dropLast())
          + ",\"uploadUrl\":\"https://\(host)/storage/object\",\"uploadHeaders\":{}}")
    case ("PUT", "/storage/object"):
      await storage()
      let count = state.value.withLock {
        $0.uploads += 1
        return $0.uploads
      }
      return ChatHTTPResponse(status: failUpload && count == 1 ? 403 : 200, body: "")
    case ("POST", "/api/uploads/complete"):
      let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      guard body == ["id": file.id] else { throw URLError(.unsupportedURL) }
      return try ChatHTTPResponse(json: file)
    default: throw URLError(.unsupportedURL)
    }
  }

  private static func navigationResponse(
    _ request: URLRequest, path: String, threadList: ChatHTTPFixture.Handler?,
    state: AttachmentFlowState
  ) async throws -> ChatHTTPResponse {
    guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
    if path == "/api/chat-threads/snapshot" { try requireListSnapshotRead(request) }
    if let threadList { return try await threadList(request) }
    switch path {
    case "/api/chat-threads/snapshot":
      // A lost acknowledgement does not remove a committed first post from the chat list.
      if let id = state.value.withLock({ $0.accepted.first?.message.clientThreadId }) {
        return threadSnapshot(title: "New chat", threadIDs: [id])
      }
      return ChatHTTPResponse(
        body: #"{"chatThreads":[],"latestEventId":null,"latestSeqId":null}"#)
    case "/api/chat-threads/events":
      return try ChatHTTPResponse.emptyThreadChanges(request)
    default:
      return try ChatHTTPResponse.emptyIndicators(request)
    }
  }

  /// Shared navigation/metadata responses, independent of uploads, drafts and delivery.
  private static func supportResponse(
    _ request: URLRequest, id: String, computerDirectory: ChatHTTPFixture.Handler?,
    projectSkills: ChatHTTPFixture.Handler?
  ) async throws -> ChatHTTPResponse? {
    if let url = request.url, url.path.hasPrefix("/api/projects/"), url.path.hasSuffix("/skills") {
      guard url.query == nil, let projectSkills else { throw URLError(.unsupportedURL) }
      return try await projectSkills(request)
    }
    switch request.url?.path {
    case "/api/remote-devices/directory":
      return try await computerDirectory?(request)
    case "/api/remotes/overview":
      return ChatHTTPResponse(
        body:
          #"{"computerUseHosts":[],"cloudBrowserAvailable":true,"cloudBrowserEnabledByDefault":false,"sshHosts":[],"vncHosts":[]}"#
      )
    case "/api/feature-switches/enabled": return ChatHTTPResponse(body: #"{"enabled":[]}"#)
    case "/api/v2/models": return userModelsResponse()
    case "/api/chat-threads/\(id)/metadata":
      return ChatHTTPResponse.threadMetadata(id: id)
    default: return nil
    }
  }

  private static func commitDraft(_ request: URLRequest, state: AttachmentFlowState) throws
    -> ChatHTTPResponse
  {
    struct Fields: Decodable { let sent: MessageJSON }
    let body = chatRequestBody(request)
    let sent = try JSONDecoder().decode(Fields.self, from: body).sent
    var change = try JSONDecoder().decode(ComposerDraft.self, from: body)
    let base = try XCTUnwrap(change.sync)
    return try state.value.withLock { value in
      let clearing = sent == .string("ifUnchanged")
      if clearing {
        XCTAssertNil(change.draftUserMessage)
        value.draftReceipts.append(base)
      } else if sent == .string("replaceIfUnchanged") {
        value.replacements.append(base)
      } else {
        XCTAssertEqual(sent, .bool(false))
        value.edits.append(base)
      }
      guard base == value.draft.sync else { return try draftReceipt(value.draft, refresh: true) }
      change.sync = try liveDraft(
        "", revision: base.revision + 1, epoch: base.epoch + (clearing ? 1 : 0),
        marker: String((base.revision + 1) % 10)
      ).sync
      value.draft = change
      return try draftReceipt(change)
    }
  }

  private static func threadDraftResponse(
    _ request: URLRequest, state: AttachmentFlowState, draftRead: @Sendable () async -> Void,
    draftCommit: @Sendable () async -> Void
  ) async throws -> ChatHTTPResponse {
    guard request.url?.query == nil else { throw URLError(.unsupportedURL) }
    switch request.httpMethod {
    case "GET":
      await draftRead()
      return try ChatHTTPResponse(json: state.value.withLock { $0.draft })
    case "PUT":
      await draftCommit()
      return try commitDraft(request, state: state)
    case "PATCH":
      let draft = try JSONDecoder().decode(ComposerDraft.self, from: chatRequestBody(request))
      state.value.withLock { $0.draft = draft }
      return ChatHTTPResponse(status: 204, body: "")
    default: throw URLError(.unsupportedURL)
    }
  }

  private static func composerDraftResponse(
    _ request: URLRequest, path: String, state: AttachmentFlowState
  ) throws -> ChatHTTPResponse {
    if request.httpMethod == "PATCH" {
      let draft = try JSONDecoder().decode(ComposerDraft.self, from: chatRequestBody(request))
      state.value.withLock { $0.composerDrafts[path] = draft }
      return ChatHTTPResponse(status: 204, body: "")
    }
    let draft = state.value.withLock { $0.composerDrafts[path] ?? ComposerDraft() }
    return try ChatHTTPResponse(
      json: draft)
  }

  private static func statusResponse(
    _ request: URLRequest, state: AttachmentFlowState, id: String
  ) throws -> ChatHTTPResponse {
    let body = try XCTUnwrap(state.value.withLock { $0.messages.first })
    let message = try JSONDecoder().decode(PersistedMessage.self, from: body)
    let event = message.clientEventId.uuidString.lowercased()
    guard
      matchesChatRequest(
        request, method: "GET", path: "/api/chat-threads/\(id)/inputs/\(event)/status"),
      message.clientThreadId == id
    else { throw URLError(.unsupportedURL) }
    let accepted = state.value.withLock {
      $0.statusReads += 1
      return $0.accepted.contains { $0.message.clientEventId == message.clientEventId }
    }
    guard accepted else {
      return ChatHTTPResponse(status: 404, errorCode: "NOT_FOUND", message: "Not found")
    }
    return ChatHTTPResponse(
      body: """
        {"threadId":"\(id)","eventId":"\(event)","status":"queued","input":{"eventId":"\(event)","seqId":1,"createdAt":"2026-10-19T10:00:00Z"},"replacement":null,"runId":null,"terminal":null}
        """)
  }

  private static func historyResponse(
    _ request: URLRequest, state: AttachmentFlowState
  ) throws -> ChatHTTPResponse {
    let threadID = state.value.withLock { $0.firstThreadID } ?? Self.threadID
    let messages = state.value.withLock {
      $0.accepted.map(\.message).filter { ($0.threadId ?? $0.clientThreadId) == threadID }
    }
    let (after, limit) = try requireChatEventRowsRequest(request, threadID: threadID) { sequence in
      guard messages.indices.contains(sequence - 1) else { return nil }
      return messages[sequence - 1].clientEventId.uuidString
    }
    let end = min(after + limit, messages.count)
    let rows = try (after..<end).map { index in
      let message = messages[index]
      let document = try JSONEncoder().encodeString(message.userMessage)
      return """
        {"id":"\(message.clientEventId.uuidString.lowercased())","chatThreadId":"\(threadID)",
         "seqId":\(index + 1),"eventType":"input.prompt","createdAt":"2026-10-19T10:00:00Z",
         "runId":null,"revokesEventId":null,"contextType":"web","contextId":null,
         "runEventSequenceNumber":null,"runEventId":null,"payload":{"userMessage":\(document)}}
        """
    }
    let lastID =
      messages.prefix(end).last.map { "\"\($0.clientEventId.uuidString.lowercased())\"" } ?? "null"
    return ChatHTTPResponse(
      body: """
        {"rows":[\(rows.joined(separator: ","))],"cursor":{"lastEventId":\(lastID),"lastSeqId":\(end)},"hasMore":\(end < messages.count)}
        """)
  }

  private static func sendResponse(
    _ request: URLRequest, state: AttachmentFlowState, failSend: Bool,
    acceptBeforeFailure: Bool, sending: @Sendable () async -> Void,
    creation: @Sendable () async -> Bool = { true }
  ) async throws -> ChatHTTPResponse {
    let body = chatRequestBody(request)
    guard matchesChatRequest(request, method: "POST", path: "/api/chat/events"),
      let message = try? JSONDecoder().decode(PersistedMessage.self, from: body),
      let id = message.threadId ?? message.clientThreadId,
      message.clientThreadId != nil || id == (state.value.withLock { $0.firstThreadID } ?? threadID)
    else { throw URLError(.unsupportedURL) }
    if let first = message.clientThreadId {
      guard message.threadId == nil, message.destination?["kind"] == "outside",
        UUID(uuidString: first) != nil
      else { throw URLError(.unsupportedURL) }
      guard await creation() else {
        return ChatHTTPResponse(
          status: 503, errorCode: "EVENT_DELIVERY_UNAVAILABLE", message: "Creation failed")
      }
      state.value.withLock { $0.firstThreadID = first }
    }
    await sending()
    let failed = state.value.withLock { value in
      value.messages.append(body)
      let failed = failSend && value.messages.count == 1
      if !failed || acceptBeforeFailure,
        !value.accepted.contains(where: { $0.message.clientEventId == message.clientEventId })
      {
        value.accepted.append((message, body))
      }
      return failed
    }
    if failed {
      if acceptBeforeFailure { throw URLError(.networkConnectionLost) }
      return ChatHTTPResponse(
        status: 503, errorCode: "EVENT_DELIVERY_UNAVAILABLE", message: "Unknown delivery")
    }
    return try ChatHTTPResponse(
      status: 201, json: ["threadId": id, "createdAt": "2026-10-19T10:00:00Z"])
  }

  @MainActor func conversation(
    storage: ChatDraftStorage? = nil, workflowSource: ComposerWorkflowSource? = nil
  ) -> ConversationStore {
    let sync = ChatSync(client: http.client)
    return ConversationStore(
      thread: ChatThread(
        id: Self.threadID, title: "Attachments",
        createdAt: .now, updatedAt: .now, sortAt: .now),
      sync: sync, commands: ChatCommands(client: http.client, sync: sync),
      graph: makeTestWorkspaceGraph(),
      webURL: http.baseURL,
      messageMarkdown: MessageMarkdownCache(baseURL: http.baseURL),
      isVisible: { false }, didMarkRead: { _ in }, didSend: {}, didFail: { _ in }, didSettle: {},
      workflowSource: workflowSource,
      draftRepository: storage.map { _ in ChatDraftRepository(client: http.client) },
      draftStorage: storage)
  }

  struct PersistedMessage: Decodable, Sendable {
    let threadId: String?
    let clientThreadId: String?
    let destination: [String: String]?
    let clientEventId: UUID
    let userMessage: ChatDraftDocument
  }

  func sentMessages() throws -> [Message] {
    try state.value.withLock { $0.messages }.map {
      try JSONDecoder().decode(Message.self, from: $0)
    }
  }

  func sentEvents() throws -> [MessageJSON] {
    try state.value.withLock { $0.messages }.map {
      try JSONDecoder().decode(MessageJSON.self, from: $0)
    }
  }

  struct Message: Codable {
    let clientEventId: String
    let hasTextContent: Bool
    let userMessage: Document
    struct Document: Codable {
      let version: Int
      let parts: [Part]
    }
    struct Part: Codable {
      let type: String
      let text: String?
      let fileId: String?
      let filenameSnapshot: String?
      let contentType: String?
    }
  }
}

final class AttachmentFlowState: Sendable {
  let value = Mutex(AttachmentFlowFixture.State())
}
