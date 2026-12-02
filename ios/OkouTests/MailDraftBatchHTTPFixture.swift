import ChatDataTestSupport
import Foundation
import Synchronization

final class MailDraftBatchHTTPFixture: Sendable {
  static let threadID = "63010000-0000-4000-8000-000000000002"
  static let ids = [
    "63010000-0000-4000-8000-0000000000aa", "63010000-0000-4000-8000-0000000000bb",
    "63010000-0000-4000-8000-0000000000cc", "63010000-0000-4000-8000-0000000000dd"
  ]
  static let outsideID = "63010000-0000-4000-8000-0000000000ee"

  struct Draft: Sendable {
    var subject: String
    var to = ["recipient@example.invalid"]
    var cc: [String] = []
    var bcc: [String] = []
    var provider = "gmail"
    var status = "draft"
    var readStatus = 200
    var sendResult = "sent"
    var sendErrorOnce: Int?
  }

  struct State: Sendable {
    var drafts = Dictionary(
      uniqueKeysWithValues: (MailDraftBatchHTTPFixture.ids + [MailDraftBatchHTTPFixture.outsideID])
        .enumerated().map { index, id in
          (id, Draft(subject: "Email \(index + 1)", provider: index == 3 ? "outlook" : "gmail"))
        })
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

  init(
    beforeResponse: @escaping @Sendable (URLRequest, ChatHTTPResponse) async -> Void = { _, _ in }
  ) {
    let state = ServerState()
    self.state = state
    http = ChatHTTPFixture { request in
      let response = try state.withLock { value in
        value.requests.append(request)
        guard let path = request.url?.path,
          let id = (Self.ids + [Self.outsideID]).first(where: {
            path == Self.path($0) || path == Self.path($0) + "/send"
          }), var draft = value.drafts[id]
        else { throw URLError(.unsupportedURL) }
        if request.httpMethod == "GET", path == Self.path(id) {
          return draft.readStatus == 200
            ? Self.response(id: id, draft: draft) : Self.failure(draft.readStatus)
        }
        if request.httpMethod == "POST", path == Self.path(id) + "/send" {
          if let status = draft.sendErrorOnce {
            draft.sendErrorOnce = nil
            value.drafts[id] = draft
            return Self.failure(status)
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

  static func path(_ id: String) -> String { "/api/mail/drafts/" + id }

  static func link(ids: [String] = MailDraftBatchHTTPFixture.ids, title: String? = nil) -> String {
    var components = URLComponents()
    components.path = "/mail/drafts/batch"
    components.queryItems = [URLQueryItem(name: "ids", value: ids.joined(separator: ","))]
    if let title { components.queryItems?.append(URLQueryItem(name: "title", value: title)) }
    return components.string!
  }

  private static func failure(_ status: Int) -> ChatHTTPResponse {
    ChatHTTPResponse(status: status, body: "{\"error\":{\"message\":\"Isolated mail failure\"}}")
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
