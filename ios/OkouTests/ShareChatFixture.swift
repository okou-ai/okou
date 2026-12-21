import ChatData
import ChatDataTestSupport
import ChatDomain
import Foundation
import Synchronization
import XCTest

/// The canonical HTTP contract, with caller-assigned chat/message IDs and provider failures.
final class ShareChatFixture: Sendable {
  struct Message: Decodable, Sendable {
    let threadId: String
    let clientEventId: String
    let chatThreadSortEventId: String
    let prompt: String
    let userMessage: ChatDraftDocument
  }
  struct State: Sendable {
    var preparations: [ChatAttachment] = []
    var uploadBytes: [Data] = []
    var creations: [String] = []
    var messages: [Message] = []
    var accepted: [Message] = []
    var historyReads = 0
  }
  let state = ShareChatFixtureState()
  let http: ChatHTTPFixture

  init(
    failFirstSend: Bool = false, acceptBeforeFailure: Bool = false,
    failCreationResponse: Bool = false, requiresUpgrade: Bool = false,
    uploadFailureStatus: Int? = nil,
    upload: @escaping @Sendable () async -> Void = {}
  ) {
    let state = self.state
    http = ChatHTTPFixture.api { request in
      guard let url = request.url else { throw URLError(.badURL) }
      if url.path == "/api/v2/models", request.httpMethod == "GET" {
        return requiresUpgrade
          ? ChatHTTPResponse(
            status: 426,
            body: #"{"error":{"code":"IOS_UPDATE_REQUIRED","message":"Update required"}}"#)
          : userModelsResponse()
      }
      if url.path.hasPrefix("/api/uploads/") || url.path == "/storage/object" {
        if url.path == "/api/uploads/prepare", let uploadFailureStatus {
          return ChatHTTPResponse(
            status: uploadFailureStatus,
            body: #"{"error":{"message":"Upload denied"}}"#)
        }
        return try await Self.uploadResponse(request, state: state, upload: upload)
      }
      if request.httpMethod == "POST" {
        return try Self.writeResponse(
          request, state: state, failCreationResponse: failCreationResponse,
          failFirstSend: failFirstSend, acceptBeforeFailure: acceptBeforeFailure)
      }
      return try Self.readResponse(request, state: state)
    }
  }

  private static func uploadResponse(
    _ request: URLRequest, state: ShareChatFixtureState, upload: @Sendable () async -> Void
  ) async throws -> ChatHTTPResponse {
    guard let url = request.url else { throw URLError(.badURL) }
    switch (request.httpMethod, url.path) {
    case ("POST", "/api/uploads/prepare"):
      struct Preparation: Decodable {
        let filename: String
        let contentType: String
        let size: Int
      }
      let body = try JSONDecoder().decode(Preparation.self, from: chatRequestBody(request))
      let file = ChatAttachment(
        id: UUID().uuidString.lowercased(), filename: body.filename,
        contentType: body.contentType, size: body.size,
        url: url.deletingLastPathComponent().appending(path: "file").absoluteString)
      state.value.withLock { $0.preparations.append(file) }
      var response = try XCTUnwrap(
        JSONSerialization.jsonObject(with: JSONEncoder().encode(file)) as? [String: Any])
      response["uploadUrl"] = URL(string: "/storage/object", relativeTo: url)?.absoluteString
      response["uploadHeaders"] = [String: String]()
      return ChatHTTPResponse(body: try JSONSerialization.string(withJSONObject: response))
    case ("PUT", "/storage/object"):
      await upload()
      state.value.withLock { $0.uploadBytes.append(chatRequestBody(request)) }
      return ChatHTTPResponse(status: 200, body: "")
    case ("POST", "/api/uploads/complete"):
      let body = try JSONDecoder().decode([String: String].self, from: chatRequestBody(request))
      let file = try XCTUnwrap(
        state.value.withLock { $0.preparations.first { $0.id == body["id"] } })
      return try ChatHTTPResponse(json: file)
    default: throw URLError(.unsupportedURL)
    }
  }

  private static func writeResponse(
    _ request: URLRequest, state: ShareChatFixtureState, failCreationResponse: Bool,
    failFirstSend: Bool, acceptBeforeFailure: Bool
  ) throws -> ChatHTTPResponse {
    switch (request.httpMethod, request.url?.path) {
    case ("POST", "/api/chat-threads"):
      let body = try JSONDecoder().decode(
        [String: MessageJSON].self, from: chatRequestBody(request))
      let id = try XCTUnwrap(body["clientThreadId"]?.string)
      let count = state.value.withLock {
        $0.creations.append(id)
        return $0.creations.count
      }
      if failCreationResponse && count == 1 {
        return ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Response lost"}}"#)
      }
      return ChatHTTPResponse(
        status: 201, body: "{\"id\":\"\(id)\",\"createdAt\":\"2026-12-21T02:00:00Z\"}")
    case ("POST", "/api/chat/events"):
      let message = try JSONDecoder().decode(Message.self, from: chatRequestBody(request))
      guard state.value.withLock({ $0.creations.contains(message.threadId) }) else {
        throw URLError(.badURL)
      }
      let fail = state.value.withLock {
        let fail = failFirstSend && $0.messages.isEmpty
        $0.messages.append(message)
        if (!fail || acceptBeforeFailure)
          && !$0.accepted.contains(where: { $0.clientEventId == message.clientEventId })
        {
          $0.accepted.append(message)
        }
        return fail
      }
      if fail {
        return ChatHTTPResponse(status: 503, body: #"{"error":{"message":"Response lost"}}"#)
      }
      return ChatHTTPResponse(body: "{\"threadId\":\"\(message.threadId)\"}")
    default: throw URLError(.unsupportedURL)
    }
  }

  private static func readResponse(
    _ request: URLRequest, state: ShareChatFixtureState
  ) throws -> ChatHTTPResponse {
    guard let url = request.url else { throw URLError(.badURL) }
    switch (request.httpMethod, url.path) {
    case ("GET", let path) where path.hasSuffix("/event-snapshot"):
      return missingHistorySnapshot()
    case ("GET", let path) where path.hasSuffix("/event-rows"):
      let messages = state.value.withLock {
        $0.historyReads += 1
        return $0.accepted
      }
      let threadID = try XCTUnwrap(path.split(separator: "/").dropLast().last).description
      let bounds = try requireChatEventRowsRequest(request, threadID: threadID) { sequence in
        messages.indices.contains(sequence - 1) ? messages[sequence - 1].clientEventId : nil
      }
      let (after, limit) = bounds
      let end = min(messages.count, after + limit)
      let rows = try (after..<end).map { index in
        let message = messages[index]
        let document = try JSONEncoder().encodeString(message.userMessage)
        return """
          {"id":"\(message.clientEventId)","chatThreadId":"\(threadID)","seqId":\(index + 1),"eventType":"input.prompt","createdAt":"2026-12-21T02:00:00Z","payload":{"userMessage":\(document)}}
          """
      }
      let lastID = messages.prefix(end).last.map { "\"\($0.clientEventId)\"" } ?? "null"
      return ChatHTTPResponse(
        body: """
          {"rows":[\(rows.joined(separator: ","))],"cursor":{"lastEventId":\(lastID),"lastSeqId":\(end)},"hasMore":\(end < messages.count)}
          """)
    case ("GET", let path) where path.hasPrefix("/api/chat-threads/"):
      let id = try XCTUnwrap(path.split(separator: "/").last).description
      return state.value.withLock { $0.creations.contains(id) }
        ? ChatHTTPResponse(body: "{}")
        : ChatHTTPResponse(
          status: 404, body: #"{"error":{"code":"NOT_FOUND","message":"Chat not found"}}"#)
    default: throw URLError(.unsupportedURL)
    }
  }
}

final class ShareChatFixtureState: Sendable {
  let value = Mutex(ShareChatFixture.State())
}
