import ChatDomain
import Foundation

/// An immutable submission. A retry must keep the exact document, destination and identities.
public struct ChatFirstInput: Codable, Equatable, Sendable {
  public let threadID: String
  public let eventID: String
  let body: Data
  let selection: ThreadModelSelection
  /// Restore the same thread projection for attempts saved by earlier versions.
  let access: ChatComputerAccess?

  /// Mirrors isFreshProjectOperation. An expired identity can still be observed.
  public func canReplay(at date: Date = .now) -> Bool {
    guard let uuid = UUID(uuidString: threadID), uuid.uuid.6 >> 4 == 7, uuid.uuid.8 >> 6 == 2,
      let issued = Int64(threadID.prefix(13).filter { $0 != "-" }, radix: 16)
    else {
      return false
    }
    let age = Int64(date.timeIntervalSince1970 * 1000) - issued
    return age >= -300_000 && age < 604_500_000
  }

  private func thread(at date: Date) -> ChatThread {
    ChatThread(
      id: threadID, title: "", selectedModel: selection.model,
      createdAt: date, updatedAt: date, sortAt: date,
      modelSettings: selection.model.flatMap { model in
        selection.reasoningEffort.map { [model: ThreadModelSetting(effort: $0)] }
      } ?? [:], serviceTier: selection.serviceTier,
      computerUseHostId: access?.computerUseHostId,
      cloudBrowserEnabled: access?.cloudBrowserEnabled ?? false)
  }

  fileprivate func send(using client: APIClient) async throws -> ChatThread {
    struct Receipt: Decodable {
      let threadId: String
      let createdAt: Date?
    }
    let receipt: Receipt = try await client.request("/api/chat/events", method: "POST", body: body)
    guard receipt.threadId == threadID else { throw APIClientError.incompatibleData }
    return thread(at: receipt.createdAt ?? .now)
  }

  fileprivate func observe(using client: APIClient) async throws -> ChatThread? {
    struct Observation: Decodable {
      let threadId: String
      let eventId: String
      let status: String
      let input: Coordinate?
      let replacement: Coordinate?
    }
    struct Coordinate: Decodable {
      let createdAt: Date
    }
    let result: Observation
    do {
      result = try await client.request("/api/chat-threads/\(threadID)/inputs/\(eventID)/status")
    } catch APIClientError.http(404, _, _, _) {
      return nil
    }
    guard result.threadId == threadID, result.eventId == eventID else {
      throw APIClientError.incompatibleData
    }
    switch result.status {
    case "unavailable": return nil
    case "queued", "consumed", "completed", "failed", "cancelled", "rejected", "revoked":
      // Even a rejected or cancelled run means the input was published. Show its history.
      guard let coordinate = result.input ?? result.replacement else {
        throw APIClientError.incompatibleData
      }
      return thread(at: coordinate.createdAt)
    default: throw APIClientError.incompatibleData
    }
  }
}

extension ChatCommands {
  /// The first-input variant extends the same message envelope used by existing chats.
  private struct FirstBody: Encodable {
    let message: SendBody
    let threadID: String
    let selection: ThreadModelSelection
    private enum Keys: String, CodingKey {
      case clientThreadId, chatThreadEventId, destination, model, runOptions
    }
    func encode(to encoder: Encoder) throws {
      try message.encode(to: encoder)
      var fields = encoder.container(keyedBy: Keys.self)
      try fields.encode(threadID, forKey: .clientThreadId)
      try fields.encode(UUID().uuidString.lowercased(), forKey: .chatThreadEventId)
      try fields.encode(["kind": "outside"], forKey: .destination)
      try fields.encode(selection.model, forKey: .model)
      var options: [String: String] = [:]
      options["reasoningEffort"] = selection.reasoningEffort
      if selection.serviceTier == "priority" { options["codexServiceTier"] = "fast" }
      if !options.isEmpty { try fields.encode(options, forKey: .runOptions) }
    }
  }

  public func prepareFirstInput(
    text: String, attachments: [ChatAttachment] = [], document: ChatDraftDocument? = nil,
    clientEventID: String,
    modelSelection: ChatModelSelection? = nil, reasoningEffort: String? = nil
  ) async throws -> ChatFirstInput {
    let message = try messageBody(
      text: text, attachments: attachments, document: document,
      clientEventID: clientEventID, computerAccess: nil)
    let selection = try await newThreadSelection(modelSelection, reasoningEffort: reasoningEffort)
    try Task.checkCancellation()
    let id = ChatProjects.operationID()
    let body = FirstBody(message: message, threadID: id, selection: selection)
    return try ChatFirstInput(
      threadID: id, eventID: clientEventID, body: JSONEncoder().encode(body),
      selection: selection, access: nil)
  }

  public func sendFirstInput(_ input: ChatFirstInput) async throws -> ChatThread {
    try await input.send(using: client)
  }

  public func observeFirstInput(_ input: ChatFirstInput) async throws -> ChatThread? {
    try await input.observe(using: client)
  }
}
