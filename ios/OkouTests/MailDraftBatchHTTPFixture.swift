import ChatData
import ChatDataTestSupport
import Foundation
import Synchronization
import XCTest

final class MailDraftBatchHTTPFixture: Sendable {
  static let actionID = "63010000-0000-4000-8000-0000000000a0"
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

  struct Bounce: Sendable {
    var recipient: String
    var reason = "address_not_found"
    var bouncedAt = "2026-12-18T00:00:00Z"
  }

  struct Draft: Sendable {
    var subject: String
    var to = ["recipient@example.invalid"]
    var cc: [String] = []
    var bcc: [String] = []
    var provider = "gmail"
    var status = "draft"
    var readStatus = 200
    var sendResult = "sent"
    var gmailMessageID: String?
    var gmailReview: String?
    var gmailAttachmentMetadata: [[String: String]]?
    var approvals: [String] = []
    var dropSendResponseOnce = false
    var sendErrorOnce: Int?
    var sendErrorCodeOnce: String?
    var batchSendOutcomeOnce: String?
    var batchSendMessageOnce: String?
    var reviewFailedOnce = false
    var bounces: [Bounce] = []
  }

  struct ReviewedRequest: Decodable, Equatable, Sendable {
    struct Answer: Decodable, Equatable, Sendable {
      let requestId: String
      let choice: String
    }
    let messageId: String
    let answer: Answer?
  }

  struct Batch: Sendable {
    var title = "Batch email"
    var ids: [String]
    var readStatus = 200
    var reviewStatus = 200
  }

  struct State: Sendable {
    var drafts = Dictionary(
      uniqueKeysWithValues: MailDraftBatchHTTPFixture.allIDs.enumerated().map { index, id in
        (id, Draft(subject: "Email \(index + 1)", provider: index == 3 ? "outlook" : "gmail"))
      })
    var batches = [MailDraftBatchHTTPFixture.batchID: Batch(ids: MailDraftBatchHTTPFixture.ids)]
    var batchSendErrorOnce: Int?
    var dropBatchSendResponseOnce = false
    var batchSendPayloads: [[String]] = []
    var reviewed: [ReviewedRequest] = []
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
        for slug in ["gmail", "outlook-mail"]
        where matchesChatRequest(request, method: "GET", path: "/api/connector-catalog/\(slug)") {
          value.requests.append(request)
          return ChatHTTPResponse(
            body: """
              {"connector":{"slug":"\(slug)","label":"Mail","description":"Email","category":"email",
              "generation":[],"tags":[],"authMethods":[],"singleAuthCodeAuthMethodId":null,
              "connectNotice":null,"permissionSummary":{"hasPermissions":true,
                "permissionCount":1,"hasCategories":false,"hasDefaultPolicyOverrides":false},
              "icon":{"url":"https://icons.example.invalid/\(slug).svg","invertInDarkMode":false}}}
              """)
        }
        if matchesChatRequest(
          request, method: "GET", path: "/api/chat/actions/\(Self.actionID)",
          query: ["details": "grouped"])
        {
          value.requests.append(request)
          return Self.actionResponse()
        }
        if let id = Self.requestedBatchReviewID(request) {
          value.requests.append(request)
          return try Self.batchReviewResponse(id: id, &value)
        }
        if let id = Self.requestedBatchID(request) {
          value.requests.append(request)
          return try Self.batchResponse(id: id, value)
        }
        if matchesChatRequest(request, method: "POST", path: Self.batchSendPath) {
          value.requests.append(request)
          return try Self.batchSendResponse(request: request, state: &value)
        }
        guard let path = request.url?.path,
          let id = Self.allIDs.first(where: {
            path == Self.path($0) || path == Self.path($0) + "/send"
              || path == Self.path($0) + "/send-reviewed"
              || path == Self.path($0) + "/trash-reviewed"
              || path == Self.path($0) + "/read-reviewed"
          }), var draft = value.drafts[id]
        else { throw URLError(.unsupportedURL) }
        if let response = try Self.readOrDiscard(request, id: id, draft: draft, state: &value) {
          return response
        }
        let trash = matchesChatRequest(
          request, method: "POST", path: Self.path(id) + "/trash-reviewed")
        let read = matchesChatRequest(
          request, method: "POST", path: Self.path(id) + "/read-reviewed")
        let reviewed =
          trash || read
          || matchesChatRequest(
            request, method: "POST", path: Self.path(id) + "/send-reviewed")
        if reviewed || matchesChatRequest(request, method: "POST", path: Self.path(id) + "/send") {
          value.requests.append(request)
          if reviewed {
            let body = try JSONDecoder().decode(
              ReviewedRequest.self, from: chatRequestBody(request))
            value.reviewed.append(body)
            if body.answer?.choice == "DENY_ONCE" { return ChatHTTPResponse(status: 204, body: "") }
            if !draft.approvals.isEmpty {
              let challenge = draft.approvals.removeFirst()
              value.drafts[id] = draft
              return Self.approval(id: challenge)
            }
          }
          if draft.dropSendResponseOnce {
            draft.dropSendResponseOnce = false
            value.drafts[id] = draft
            throw URLError(.networkConnectionLost)
          }
          if let status = draft.sendErrorOnce {
            let code = draft.sendErrorCodeOnce
            draft.sendErrorOnce = nil
            draft.sendErrorCodeOnce = nil
            value.drafts[id] = draft
            return try Self.failure(status, code: code)
          }
          if trash {
            draft.status = "deleted"
            draft.gmailReview = "trashed"
          } else if read {
            draft.gmailReview = "ready"
          } else {
            draft.status = draft.sendResult
          }
          value.drafts[id] = draft
          return Self.response(id: id, draft: draft)
        }
        throw URLError(.unsupportedURL)
      }
      await beforeResponse(request, response)
      return response
    }
  }

  private static func actionResponse() -> ChatHTTPResponse {
    ChatHTTPResponse(
      body: """
        {"schemaVersion":1,"actionId":"\(Self.actionID)","threadId":"\(Self.threadID)",
         "request":{"actionType":"email.review","arguments":{"batchId":"\(Self.batchID)"}},
         "status":"pending","continued":false,"expiresAt":"2099-01-01T00:00:00Z",
         "dialog":{"title":"Review email drafts","reviewRequired":true,
         "description":"Review the recipients","details":[],"actions":[]}}
        """)
  }

  private static func readOrDiscard(
    _ request: URLRequest, id: String, draft: Draft, state: inout State
  ) throws -> ChatHTTPResponse? {
    if matchesChatRequest(request, method: "GET", path: Self.path(id)) {
      state.requests.append(request)
      return draft.readStatus == 200
        ? Self.response(id: id, draft: draft)
        : try Self.failure(
          draft.readStatus, code: draft.readStatus == 409 ? "GMAIL_DRAFT_READ_TIMEOUT" : nil)
    }
    if draft.provider == "outlook",
      matchesChatRequest(request, method: "DELETE", path: Self.path(id))
    {
      guard draft.status == "draft", chatRequestBody(request).isEmpty else {
        throw URLError(.unsupportedURL)
      }
      state.requests.append(request)
      var draft = draft
      draft.status = "deleted"
      state.drafts[id] = draft
      return ChatHTTPResponse(status: 204, body: "")
    }
    return nil
  }

  var postedIDs: [String] {
    state.withLock { value in
      value.requests.filter {
        $0.httpMethod == "POST" && $0.url?.path != Self.batchSendPath
      }.compactMap {
        $0.url?.deletingLastPathComponent().lastPathComponent
      }
    }
  }

  var batchSendPayloads: [[String]] {
    state.withLock { $0.batchSendPayloads }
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

  func batchReviewCount(_ id: String = MailDraftBatchHTTPFixture.batchID) -> Int {
    state.withLock { value in
      value.requests.filter { Self.requestedBatchReviewID($0) == id.lowercased() }.count
    }
  }

  private static func requestedBatchID(_ request: URLRequest) -> String? {
    guard let id = request.url?.lastPathComponent, isAPIUUID(id),
      matchesChatRequest(request, method: "GET", path: batchPath(id))
    else { return nil }
    return id.lowercased()
  }

  private static func requestedBatchReviewID(_ request: URLRequest) -> String? {
    guard request.httpMethod == "GET", let url = request.url,
      url.lastPathComponent == "review"
    else { return nil }
    let id = url.deletingLastPathComponent().lastPathComponent
    guard isAPIUUID(id), matchesChatRequest(request, method: "GET", path: batchReviewPath(id))
    else { return nil }
    return id.lowercased()
  }

  static let batchSendPath = "/api/mail/drafts/send"

  static func path(_ id: String) -> String { "/api/mail/drafts/" + id }

  static func batchPath(_ id: String) -> String { "/api/mail/batches/" + id }

  static func batchReviewPath(_ id: String) -> String { "/api/mail/batches/" + id + "/review" }

  static func link() -> String {
    "/actions/" + actionID
  }

  /// A stored batch as the API returns it, for tests that begin after the card read it.
  static func batch(
    ids: [String] = MailDraftBatchHTTPFixture.ids, title: String = "Batch email"
  ) throws -> ChatMailDraftBatch {
    let drafts = ids.map { ["mailDraftId": $0, "provider": "gmail", "status": "draft"] }
    let data = try JSONSerialization.data(withJSONObject: ["title": title, "drafts": drafts])
    return try JSONDecoder().decode(ChatMailDraftBatch.self, from: data)
  }

  private static func batchResponse(id: String, _ state: State) throws -> ChatHTTPResponse {
    guard let batch = state.batches[id] else { return try failure(404) }
    guard batch.readStatus == 200 else { return try failure(batch.readStatus) }
    let drafts = batch.ids.map { draftID -> [String: Any] in
      // Like the API, a member whose draft no longer exists has no provider or status.
      guard let draft = state.drafts[draftID] else {
        return ["mailDraftId": draftID, "provider": NSNull(), "status": NSNull()]
      }
      var row: [String: Any] = [
        "mailDraftId": draftID, "provider": draft.provider, "status": draft.status
      ]
      if !draft.bounces.isEmpty { row["bounced"] = true }
      return row
    }
    let data = try! JSONSerialization.data(withJSONObject: [
      "title": batch.title, "drafts": drafts
    ])
    return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
  }

  private static func batchReviewResponse(id: String, _ state: inout State) throws
    -> ChatHTTPResponse
  {
    guard let batch = state.batches[id] else { return try failure(404) }
    guard batch.reviewStatus == 200 else { return try failure(batch.reviewStatus) }
    var lines: [String] = []
    for draftID in batch.ids {
      var item: [String: Any] = ["mailDraftId": draftID]
      if var draft = state.drafts[draftID] {
        if draft.reviewFailedOnce {
          draft.reviewFailedOnce = false
          state.drafts[draftID] = draft
          item["draft"] = NSNull()
          item["failed"] = true
        } else {
          var summary: [String: Any] = [
            "provider": draft.provider, "to": draft.to, "cc": draft.cc, "bcc": draft.bcc,
            "subject": draft.subject, "accessStatus": "ready", "status": draft.status,
            "detailAvailable": true
          ]
          if !draft.bounces.isEmpty {
            summary["bounces"] = draft.bounces.map {
              ["recipient": $0.recipient, "reason": $0.reason, "bouncedAt": $0.bouncedAt]
            }
          }
          item["draft"] = summary
        }
      } else {
        item["draft"] = NSNull()
      }
      let data = try! JSONSerialization.data(withJSONObject: item)
      lines.append(String(data: data, encoding: .utf8)!)
    }
    return ChatHTTPResponse(
      body: lines.joined(separator: "\n") + "\n",
      headers: ["Content-Type": "application/x-ndjson"])
  }

  private static func batchSendResponse(
    request: URLRequest, state: inout State
  ) throws -> ChatHTTPResponse {
    struct Payload: Decodable { let mailDraftIds: [String] }
    let payload = try JSONDecoder().decode(Payload.self, from: chatRequestBody(request))
    state.batchSendPayloads.append(payload.mailDraftIds)
    if state.dropBatchSendResponseOnce {
      state.dropBatchSendResponseOnce = false
      throw URLError(.networkConnectionLost)
    }
    if let status = state.batchSendErrorOnce {
      state.batchSendErrorOnce = nil
      return try failure(status)
    }
    var sentImmediateGmail = false
    var results: [[String: Any]] = []
    for rawID in payload.mailDraftIds {
      let id = rawID.lowercased()
      guard var draft = state.drafts[id], draft.status == "draft" else {
        results.append(["mailDraftId": id, "outcome": "skipped"])
        continue
      }
      if let forced = draft.batchSendOutcomeOnce {
        let message = draft.batchSendMessageOnce
        draft.batchSendOutcomeOnce = nil
        draft.batchSendMessageOnce = nil
        if forced == "sent" || forced == "queued" || forced == "sending" || forced == "deleted" {
          draft.status = forced
        }
        state.drafts[id] = draft
        var item: [String: Any] = ["mailDraftId": id, "outcome": forced]
        if let message { item["message"] = message }
        if forced == "sent" || forced == "sending" || forced == "deleted" {
          item["mailDraft"] = mailObject(id: id, draft: draft)
        }
        results.append(item)
        continue
      }
      if draft.provider == "outlook" {
        draft.status = draft.sendResult
        state.drafts[id] = draft
        results.append([
          "mailDraftId": id, "outcome": draft.status,
          "mailDraft": mailObject(id: id, draft: draft)
        ])
      } else if !sentImmediateGmail {
        sentImmediateGmail = true
        draft.status = draft.sendResult
        state.drafts[id] = draft
        results.append([
          "mailDraftId": id, "outcome": draft.status,
          "mailDraft": mailObject(id: id, draft: draft)
        ])
      } else {
        draft.status = "queued"
        state.drafts[id] = draft
        results.append(["mailDraftId": id, "outcome": "queued"])
      }
    }
    let data = try! JSONSerialization.data(withJSONObject: ["results": results])
    return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
  }

  private static func failure(_ status: Int, code: String? = nil) throws -> ChatHTTPResponse {
    let message = "Isolated mail failure"
    if let code { return ChatHTTPResponse(status: status, errorCode: code, message: message) }
    if status == 400 {
      return ChatHTTPResponse(status: status, errorCode: "BAD_REQUEST", message: message)
    }
    return try ChatHTTPResponse.accessFailure(status, message: message)
  }

  private static func mailObject(id: String, draft: Draft) -> [String: Any] {
    var mail: [String: Any] = [
      "version": 3, "provider": draft.provider, "from": "sender@example.invalid",
      "to": draft.to, "cc": draft.cc, "bcc": draft.bcc, "references": [],
      "subject": draft.subject, "body": "Fixture only; no live email is sent.",
      "status": draft.status, "detailAvailable": true, "accessStatus": "ready", "attachments": [],
      "createdAt": "2026-11-11T00:00:00Z", "updatedAt": "2026-11-11T00:00:00Z"
    ]
    if !draft.bounces.isEmpty {
      mail["bounces"] = draft.bounces.map {
        ["recipient": $0.recipient, "reason": $0.reason, "bouncedAt": $0.bouncedAt]
      }
    }
    if draft.provider == "outlook" {
      mail["outlookMessageId"] = "provider-" + id
      mail["outlookConversationId"] = "thread-" + id
      mail["outlookWebLink"] = "https://outlook.office.com/mail/deeplink/compose/" + id
    } else {
      if let review = draft.gmailReview {
        mail["gmailReview"] = review
        mail["detailAvailable"] = review == "ready"
      }
      mail["gmailAttachmentMetadata"] = draft.gmailAttachmentMetadata
      mail["gmailDraftId"] = "provider-" + id
      mail["gmailMessageId"] = draft.gmailMessageID ?? "message-" + id
      mail["gmailThreadId"] = "thread-" + id
    }
    return mail
  }

  private static func approval(id: String) -> ChatHTTPResponse {
    ChatHTTPResponse(
      status: 202,
      body: """
        {"requestId":"\(id)","payload":{"v":1,"source":"gmail","message":"Send email?",
          "requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string",
            "title":"Gmail access","description":"Permission to send",
            "enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","DENY_ONCE"],
            "enumNames":["Allow once","Always allow for this resource","Deny"]}},
            "required":["approval_choice"]}}}
        """)
  }

  private static func response(id: String, draft: Draft) -> ChatHTTPResponse {
    let data = try! JSONSerialization.data(withJSONObject: [
      "mailDraftId": id, "mailDraftUrl": "https://app.example.invalid/mail/drafts/" + id,
      "mailDraft": mailObject(id: id, draft: draft)
    ])
    return ChatHTTPResponse(body: String(data: data, encoding: .utf8)!)
  }
}
