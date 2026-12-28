import Foundation

/// A member link identifies the request. Only the authenticated owner receives the answer token.
public enum ChatMemberConfirmation: Equatable, Sendable {
  case pending(Pending)
  case saved(Callback)
  case unavailable

  public struct Pending: Equatable, Sendable {
    public let form: ChatElicitation
    fileprivate let token: String

    public func googleApproval(remediation: Bool) -> ChatGmailApproval? {
      guard form.grant == nil, form.toolContext != nil, let source = form.source,
        source == "google-gmail-mcp"
          || (remediation
            && source.wholeMatch(
              of:
                #/gmail|google-(?:workspace|drive|drive-slides-mcp|calendar|contacts|docs|sheets|forms|meet|slides|tasks|chat|people)/#
            ) != nil)
      else { return nil }
      return ChatGmailApproval(
        requestID: form.requestID, message: form.message, fields: form.fields)
    }
  }

  public struct Callback: Decodable, Equatable, Sendable {
    public let message: String
    public let refused: Bool
  }

  private struct Envelope: Decodable {
    let payload: [String: ChatElicitation.Value]
    let token: String?
    let source: String?
    let callback: Callback?
  }

  fileprivate init(reference: ChatElicitation, response: Data) throws {
    let envelope = try JSONDecoder().decode(Envelope.self, from: response)
    let form = try ChatElicitation(
      reference: reference, response: response, payload: envelope.payload)
    if let callback = envelope.callback {
      guard envelope.token == nil, envelope.source == nil, !callback.message.formTrimmed.isEmpty
      else { throw APIClientError.incompatibleData }
      self = .saved(callback)
      return
    }
    guard let token = envelope.token, UUID(uuidString: token) != nil,
      envelope.source == (reference.grant == nil ? "provider" : "okou")
    else { throw APIClientError.incompatibleData }
    if form.grant != nil {
      guard form.fields.count == 1, let field = form.fields.first, field.id == "duration",
        field.required, case .single(let options) = field.kind,
        Set(options.map(\.value)) == Set(ChatPermissionAction.Duration.allCases.map(\.rawValue)),
        form.initialValues["duration"] == .string(ChatPermissionAction.Duration.hour.rawValue)
      else { throw APIClientError.incompatibleData }
    }
    self = .pending(Pending(form: form, token: token))
  }
}

extension APIClient {
  public func memberConfirmation(_ reference: ChatElicitation) async throws
    -> ChatMemberConfirmation
  {
    guard reference.requiresMemberConfirmation else { throw APIClientError.invalidResponse }
    let result: APIResponse
    do {
      result = try await data(
        "/api/mcp-connectors/tools/form",
        query: [
          URLQueryItem(name: "threadId", value: reference.threadID),
          URLQueryItem(name: "requestId", value: reference.requestID)
        ])
    } catch let error as APIClientError where error.statusCode == 404 {
      return .unavailable
    }
    try Task.checkCancellation()
    do {
      return try ChatMemberConfirmation(reference: reference, response: result.data)
    } catch {
      return .unavailable
    }
  }

  public func verifyGrant(_ pending: ChatMemberConfirmation.Pending) async throws {
    if pending.form.grant != nil { try await reverify() }
  }

  public func answerMemberConfirmation(
    _ pending: ChatMemberConfirmation.Pending, action: ChatElicitation.Action,
    values: [String: ChatElicitation.Input]
  ) async throws -> ChatMemberConfirmation.Callback {
    struct Answer: Encodable {
      let action: String
      let content: [String: ChatElicitation.Value]?
    }
    struct Body: Encodable {
      let requestId: String
      let threadId: String
      let token: String
      let grant: ChatElicitation.Grant?
      let answer: Answer
    }
    let form = pending.form
    let content: [String: ChatElicitation.Value]?
    if action == .accept {
      let validated = form.validate(values)
      guard validated.issues.isEmpty else { throw ChatElicitation.Issue.invalid }
      content = validated.content
    } else {
      content = nil
    }
    let body = Body(
      requestId: form.requestID, threadId: form.threadID, token: pending.token, grant: form.grant,
      answer: Answer(action: action.rawValue, content: content))
    let callback: ChatMemberConfirmation.Callback = try await request(
      "/api/mcp-connectors/tools/answer", method: "POST", body: JSONEncoder().encode(body))
    guard !callback.message.formTrimmed.isEmpty else { throw APIClientError.invalidResponse }
    return callback
  }
}
