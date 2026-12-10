import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

final class MailDraftBatchHTTPFixture: Sendable {
  static let threadID = "63010000-0000-4000-8000-000000000002"
  static let ids = [
    "63010000-0000-4000-8000-0000000000aa", "63010000-0000-4000-8000-0000000000bb",
    "63010000-0000-4000-8000-0000000000cc", "63010000-0000-4000-8000-0000000000dd"
  ]
  static let extraIDs = [
    "63010000-0000-4000-8000-0000000000f1", "63010000-0000-4000-8000-0000000000f2"
  ]
  static let outsideID = "63010000-0000-4000-8000-0000000000ee"
  /// The stored batch whose review link most tests open; it holds `ids` by default.
  static let batchID = "63010000-0000-4000-8000-0000000000b1"
  static let otherBatchID = "63010000-0000-4000-8000-0000000000b2"
  /// More standalone drafts than one conversation may read at once.
  static let readBudgetIDs = (1...20).map {
    "63010000-0000-4000-8000-" + String(format: "%012x", 0x100 + $0)
  }
  private static let allIDs = ids + extraIDs + [outsideID] + readBudgetIDs

  struct Draft: Sendable {
    var subject: String
    var to = ["recipient@example.invalid"]
    var cc: [String] = []
    var bcc: [String] = []
    var provider = "gmail"
    var status = "draft"
    var readStatus = 200
    var readErrorCode: String?
    var sendResult = "sent"
    var sendErrorOnce: Int?
    var sendErrorCodeOnce: String?
  }

  struct Batch: Sendable {
    var title = "Batch email"
    var ids: [String]
    var readStatus = 200
  }

  struct State: Sendable {
    var drafts = Dictionary(
      uniqueKeysWithValues: MailDraftBatchHTTPFixture.allIDs.enumerated().map { index, id in
        (id, Draft(subject: "Email \(index + 1)", provider: index == 3 ? "outlook" : "gmail"))
      })
    var batches = [MailDraftBatchHTTPFixture.batchID: Batch(ids: MailDraftBatchHTTPFixture.ids)]
    var requests: [URLRequest] = []
  }

  final class ServerState: Sendable {
    private let value = Mutex(State())
    func withLock<T>(_ action: (inout State) throws -> T) rethrows -> T {
      try value.withLock { try action(&$0) }
    }
  }

  let state: ServerState
  let http: ChatHTTPFixture

  convenience init(
    beforeResponse: @escaping @Sendable (URLRequest, ChatHTTPResponse) async -> Void = { _, _ in }
  ) {
    self.init(onUnhandledRequest: { XCTFail($0) }, beforeResponse: beforeResponse)
  }

  init(
    onUnhandledRequest: @escaping @Sendable (String) -> Void,
    beforeResponse: @escaping @Sendable (URLRequest, ChatHTTPResponse) async -> Void
  ) {
    let state = ServerState()
    self.state = state
    http = ChatHTTPFixture(onUnhandledRequest: onUnhandledRequest) { request in
      let response = try state.withLock { value in
        if let id = Self.requestedBatchID(request) {
          value.requests.append(request)
          return Self.batchResponse(id: id, value)
        }
        guard let path = request.url?.path,
          let id = Self.allIDs.first(where: {
            path == Self.path($0) || path == Self.path($0) + "/send"
          }), var draft = value.drafts[id]
        else { throw URLError(.unsupportedURL) }
        if matchesChatRequest(request, method: "GET", path: Self.path(id)) {
          value.requests.append(request)
          return draft.readStatus == 200
            ? Self.response(id: id, draft: draft)
            : Self.failure(draft.readStatus, code: draft.readErrorCode)
        }
        if matchesChatRequest(request, method: "POST", path: Self.path(id) + "/send") {
          value.requests.append(request)
          if let status = draft.sendErrorOnce {
            let code = draft.sendErrorCodeOnce
            draft.sendErrorOnce = nil
            draft.sendErrorCodeOnce = nil
            value.drafts[id] = draft
            return Self.failure(status, code: code)
          }
          draft.status = draft.sendResult
          value.drafts[id] = draft
          return Self.response(id: id, draft: draft)
        }
        throw URLError(.unsupportedURL)
      }
      await beforeResponse(request, response)
      return response
    }
  }

  var postedIDs: [String] {
    state.withLock { value in
      value.requests.filter { $0.httpMethod == "POST" }.compactMap {
        $0.url?.deletingLastPathComponent().lastPathComponent
      }
    }
  }

  func readCount(_ id: String) -> Int {
    state.withLock { value in
      value.requests.filter { $0.httpMethod == "GET" && $0.url?.path == Self.path(id) }.count
    }
  }

  func batchReadCount(_ id: String = MailDraftBatchHTTPFixture.batchID) -> Int {
    state.withLock { value in
      value.requests.filter { Self.requestedBatchID($0) == id.lowercased() }.count
    }
  }

  private static func requestedBatchID(_ request: URLRequest) -> String? {
    guard let id = request.url?.lastPathComponent, isAPIUUID(id),
      matchesChatRequest(request, method: "GET", path: batchPath(id))
    else { return nil }
    return id.lowercased()
  }

  static func path(_ id: String) -> String { "/api/mail/drafts/" + id }

  static func batchPath(_ id: String) -> String { "/api/mail/batches/" + id }

  static func link(batch: String = MailDraftBatchHTTPFixture.batchID) -> String {
    "/mail/drafts/batch?batch=" + batch
  }

  /// A stored batch as the API returns it, for tests that begin after the card read it.
  static func batch(
    ids: [String] = MailDraftBatchHTTPFixture.ids, title: String = "Batch email"
  ) throws -> ChatMailDraftBatch {
    let drafts = ids.map { ["mailDraftId": $0, "provider": "gmail", "status": "draft"] }
    let data = try JSONSerialization.data(withJSONObject: ["title": title, "drafts": drafts])
    return try JSONDecoder().decode(ChatMailDraftBatch.self, from: data)
  }

  private static func batchResponse(id: String, _ state: State) -> ChatHTTPResponse {
    guard let batch = state.batches[id] else { return failure(404) }
    guard batch.readStatus == 200 else { return failure(batch.readStatus) }
    let drafts = batch.ids.map { draftID -> [String: Any] in
      // Like the API, a member whose draft no longer exists has no provider or status.
      guard let draft = state.drafts[draftID] else {
        return ["mailDraftId": draftID, "provider": NSNull(), "status": NSNull()]
      }
      return ["mailDraftId": draftID, "provider": draft.provider, "status": draft.status]
    }
    let data = try! JSONSerialization.data(withJSONObject: [
      "title": batch.title, "drafts": drafts
    ])
    return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
  }

  private static func failure(_ status: Int, code: String? = nil) -> ChatHTTPResponse {
    var error: [String: String] = ["message": "Isolated mail failure"]
    if let code { error["code"] = code }
    let data = try! JSONSerialization.data(withJSONObject: ["error": error])
    return ChatHTTPResponse(status: status, body: String(data: data, encoding: .utf8)!)
  }

  private static func response(id: String, draft: Draft) -> ChatHTTPResponse {
    var mail: [String: Any] = [
      "version": 3, "provider": draft.provider, "from": "sender@example.invalid",
      "to": draft.to, "cc": draft.cc, "bcc": draft.bcc, "references": [],
      "subject": draft.subject, "body": "Fixture only; no live email is sent.",
      "status": draft.status, "detailAvailable": true, "accessStatus": "ready", "attachments": [],
      "createdAt": "2026-11-11T00:00:00Z", "updatedAt": "2026-11-11T00:00:00Z"
    ]
    if draft.provider == "outlook" {
      mail["outlookMessageId"] = "provider-" + id
      mail["outlookConversationId"] = "thread-" + id
      mail["outlookWebLink"] = "https://outlook.office.com/mail/deeplink/compose/" + id
    } else {
      mail["gmailDraftId"] = "provider-" + id
      mail["gmailMessageId"] = "message-" + id
      mail["gmailThreadId"] = "thread-" + id
    }
    let data = try! JSONSerialization.data(withJSONObject: [
      "mailDraftId": id, "mailDraftUrl": "https://app.example.invalid/mail/drafts/" + id,
      "mailDraft": mail
    ])
    return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
  }
}
