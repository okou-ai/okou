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
    var preparations: [Data] = []
    var messages: [Data] = []
    var accepted: [(message: PersistedMessage, body: Data)] = []
    var draft = ComposerDraft()
    var composerDrafts: [String: ComposerDraft] = [:]
    /// The member's server Workflow history; `nil` until a use or import initializes it.
    var recentWorkflowIDs: [String]?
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
    workflows: (@Sendable (URLRequest) async throws -> ChatHTTPResponse)? = nil,
    // `nil` answers from the fixture's member history.
    recentWorkflows: @escaping @Sendable (URLRequest) async throws -> ChatHTTPResponse? = { _ in
      nil
    },
    voiceInput: ChatHTTPFixture.Handler? = nil,
    attachment: ChatAttachment? = nil,
    fileChecks: [String: HTTPResponseGate] = [:],
    threadList: ChatHTTPFixture.Handler? = nil,
    feed: ChatHTTPFixture.Handler? = nil
  ) {
    let state = self.state
    http = ChatHTTPFixture.api { request in
      let path = request.url?.path ?? ""
      if path == "/api/chat-drafts/composer" {
        return try Self.composerDraftResponse(request, path: path, state: state)
      }
      if request.httpMethod == "GET", let response = Self.supportResponse(path: path) {
        return response
      }
      switch path {
      case "/api/voice-io/quota", "/api/voice-io/transcribe/segment",
        "/api/voice-io/polish/segments":
        guard let voiceInput else { throw URLError(.unsupportedURL) }
        return try await voiceInput(request)
      case "/api/chat-threads/snapshot", "/api/chat-threads/events", "/api/indicators":
        return try await Self.navigationResponse(request, path: path, threadList: threadList)
      case "/api/workflows/for-composer", "/api/workflows/recent", "/api/workflows/recent/use",
        "/api/workflows/recent/import":
        return try await Self.workflowResponse(
          request, path: path, state: state, workflows: workflows, recent: recentWorkflows)
      case "/api/chat-threads/\(Self.threadID)/composer-draft":
        return try await Self.threadDraftResponse(request, state: state, draftRead: draftRead)
      case "/api/web/file-url":
        let id =
          fileChecks.keys.first {
            matchesChatRequest(request, method: "GET", path: path, query: ["file_id": $0])
          } ?? attachment?.id ?? Self.fileID
        await fileChecks[id]?.wait()
        let objectURL = try XCTUnwrap(URL(string: "/storage/object", relativeTo: request.url))
          .absoluteURL
        return try fixtureFileURLResponse(request, id: id, url: objectURL)
      case "/api/uploads/prepare", "/storage/object", "/api/uploads/complete":
        return try await Self.uploadResponse(
          request, attachment: attachment, state: state, failUpload: failUpload, storage: storage)
      case "/api/chat-threads" where request.httpMethod == "POST":
        if let creationResponse { return try await creationResponse(request) }
        guard await creation() else {
          return ChatHTTPResponse(
            status: 503, body: "{\"error\":{\"message\":\"Creation failed\"}}")
        }
        return ChatHTTPResponse(
          status: 201, body: "{\"id\":\"\(Self.threadID)\",\"createdAt\":\"2026-10-19T10:00:00Z\"}")
      case "/api/chat-threads/\(Self.threadID)/event-snapshot"
      where request.httpMethod == "GET" && request.url?.query == nil:
        return missingHistorySnapshot()
      case "/api/chat-threads/\(Self.threadID)/event-rows":
        return try Self.historyResponse(request, state: state)
      case "/api/chat-threads/\(Self.threadID)" where request.httpMethod == "GET":
        return ChatHTTPResponse(body: "{\"lastReadAt\":null}")
      case "/api/chat/events":
        return try await Self.sendResponse(
          request, state: state, failSend: failSend,
          acceptBeforeFailure: acceptBeforeFailure, sending: sending)
      default:
        guard path.hasPrefix("/api/feed/"), let feed else { throw URLError(.unsupportedURL) }
        return try await feed(request)
      }
    }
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
      return ChatHTTPResponse(status: failUpload && count == 1 ? 500 : 200, body: "")
    case ("POST", "/api/uploads/complete"):
      let body = try? JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      guard body == ["id": file.id] else { throw URLError(.unsupportedURL) }
      return try ChatHTTPResponse(json: file)
    default: throw URLError(.unsupportedURL)
    }
  }

  /// Recency mirrors the API's member history: a use moves its Workflows to the front, and an
  /// import initializes only a history that was never initialized.
  private static func workflowResponse(
    _ request: URLRequest, path: String, state: AttachmentFlowState,
    workflows: ChatHTTPFixture.Handler?,
    recent: @Sendable (URLRequest) async throws -> ChatHTTPResponse?
  ) async throws -> ChatHTTPResponse {
    switch (request.httpMethod, path) {
    case ("GET", "/api/workflows/for-composer"):
      guard request.url?.query == nil else { throw URLError(.unsupportedURL) }
      guard let workflows else { throw URLError(.unsupportedURL) }
      return try await workflows(request)
    case ("GET", "/api/workflows/recent"), ("POST", "/api/workflows/recent/use"),
      ("POST", "/api/workflows/recent/import"):
      break
    default: throw URLError(.unsupportedURL)
    }
    if let response = try await recent(request) { return response }
    struct History: Decodable { let workflowIds: [String] }
    var ids = state.value.withLock { $0.recentWorkflowIDs }
    if request.httpMethod == "POST" {
      let used = try JSONDecoder().decode(History.self, from: chatRequestBody(request)).workflowIds
      ids = state.value.withLock { value in
        if path == "/api/workflows/recent/use" {
          var seen = Set<String>()
          value.recentWorkflowIDs = (used + (value.recentWorkflowIDs ?? [])).filter {
            seen.insert($0).inserted
          }
        } else if value.recentWorkflowIDs == nil {
          value.recentWorkflowIDs = used
        }
        return value.recentWorkflowIDs
      }
    }
    let json = try ids.map { try JSONEncoder().encodeString($0) } ?? "null"
    return ChatHTTPResponse(body: #"{"workflowIds":"# + json + "}")
  }

  private static func navigationResponse(
    _ request: URLRequest, path: String, threadList: ChatHTTPFixture.Handler?
  ) async throws -> ChatHTTPResponse {
    guard request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
    if path == "/api/chat-threads/snapshot" { try requireListSnapshotRead(request) }
    if let threadList { return try await threadList(request) }
    switch path {
    case "/api/chat-threads/snapshot":
      return ChatHTTPResponse(
        body: #"{"chatThreads":[],"latestEventId":null,"latestSeqId":null}"#)
    case "/api/chat-threads/events":
      return ChatHTTPResponse(body: #"{"events":[],"hasMore":false}"#)
    default:
      return ChatHTTPResponse(body: #"{"threads":{},"unreadAt":{}}"#)
    }
  }

  /// Shared navigation/metadata responses, independent of uploads, drafts and delivery.
  private static func supportResponse(path: String) -> ChatHTTPResponse? {
    switch path {
    case "/api/chat-thread-drafts":
      return ChatHTTPResponse(body: #"{"draftThreadIds":[]}"#)
    case "/api/remotes/overview":
      return ChatHTTPResponse(
        body:
          #"{"computerUseHosts":[],"cloudBrowserAvailable":true,"cloudBrowserEnabledByDefault":false,"sshHosts":[],"vncHosts":[]}"#
      )
    case "/api/feature-switches/enabled": return ChatHTTPResponse(body: #"{"enabled":[]}"#)
    case "/api/v2/models": return userModelsResponse()
    case "/api/chat-threads/\(Self.threadID)/metadata":
      return ChatHTTPResponse(
        body:
          "{\"id\":\"\(Self.threadID)\",\"computerUseHostId\":null,\"cloudBrowserEnabled\":false}"
      )
    default: return nil
    }
  }

  private static func threadDraftResponse(
    _ request: URLRequest, state: AttachmentFlowState, draftRead: @Sendable () async -> Void
  ) async throws -> ChatHTTPResponse {
    guard request.url?.query == nil else { throw URLError(.unsupportedURL) }
    switch request.httpMethod {
    case "GET":
      await draftRead()
      return try ChatHTTPResponse(json: state.value.withLock { $0.draft })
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

  private static func historyResponse(
    _ request: URLRequest, state: AttachmentFlowState
  ) throws -> ChatHTTPResponse {
    let messages = state.value.withLock { $0.accepted.map(\.message) }
    let (after, limit) = try requireChatEventRowsRequest(request, threadID: threadID) { sequence in
      guard messages.indices.contains(sequence - 1) else { return nil }
      return messages[sequence - 1].clientEventId.uuidString
    }
    let end = min(after + limit, messages.count)
    let rows = try (after..<end).map { index in
      let message = messages[index]
      let document = try JSONEncoder().encodeString(message.userMessage)
      return """
        {"id":"\(message.clientEventId.uuidString.lowercased())","chatThreadId":"\(threadID)","seqId":\(index + 1),"eventType":"input.prompt","createdAt":"2026-10-19T10:00:00Z","payload":{"userMessage":\(document)}}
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
    acceptBeforeFailure: Bool, sending: @Sendable () async -> Void
  ) async throws -> ChatHTTPResponse {
    let body = chatRequestBody(request)
    guard matchesChatRequest(request, method: "POST", path: "/api/chat/events"),
      let message = try? JSONDecoder().decode(PersistedMessage.self, from: body),
      message.threadId == threadID
    else { throw URLError(.unsupportedURL) }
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
    return ChatHTTPResponse(
      status: failed ? 503 : 201,
      body: failed
        ? "{\"error\":{\"message\":\"Unknown delivery\"}}"
        : "{\"threadId\":\"\(Self.threadID)\"}")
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
    let threadId: String
    let clientEventId: UUID
    let userMessage: ChatDraftDocument
  }

  func sentMessages() throws -> [Message] {
    try state.value.withLock { $0.messages }.map {
      try JSONDecoder().decode(Message.self, from: $0)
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
