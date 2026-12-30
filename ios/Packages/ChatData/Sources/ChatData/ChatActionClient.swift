import Foundation

/// Only the server resolves the business arguments. Provider flows stay on their own review pages.
public struct ChatActionView: Sendable, Decodable {
  public struct Dialog: Sendable, Decodable {
    public struct Option: Sendable, Decodable {
      public let id: String
      public let durations: [String]?
    }
    public let title: String
    public let description: String
    public let details: [String]
    public let actions: [Option]
  }

  struct Request: Sendable, Decodable { let actionType: String }
  let actionId: UUID
  let schemaVersion: Int
  let threadId: UUID?
  let request: Request
  public let dialog: Dialog
  public let status: String
  public let continued: Bool

  public var approval: Dialog.Option? {
    status == "pending" ? dialog.actions.first { $0.id == "approve" } : nil
  }
}

public struct ChatActionClient: Sendable {
  private struct Decision: Encodable {
    let choice: String
    let duration: String?
    let reviewedPolicy: String?
  }
  private let client: APIClient
  private let id: UUID
  private let threadID: String

  public init(client: APIClient, id: UUID, threadID: String) {
    self.client = client
    self.id = id
    self.threadID = threadID
  }

  private func checked(_ value: ChatActionView) throws -> ChatActionView {
    guard value.actionId == id, value.schemaVersion == 1,
      value.threadId == nil || value.threadId == UUID(uuidString: threadID)
    else { throw APIClientError.incompatibleData }
    return value
  }

  public func read() async throws -> ChatActionView {
    try checked(
      await client.request(
        "/api/chat/actions/\(id.uuidString.lowercased())", as: ChatActionView.self))
  }

  public func decide(_ view: ChatActionView, allow: Bool, duration: String?) async throws
    -> ChatActionView
  {
    let current = try checked(view)
    let choice = allow ? "approve" : "deny"
    guard current.status == "pending",
      let option = current.dialog.actions.first(where: { $0.id == choice }),
      duration.map({ option.durations?.contains($0) == true }) ?? (option.durations ?? []).isEmpty
    else { throw APIClientError.incompatibleData }
    if allow
      && ["remote.access", "connector.account", "connector.permission"].contains(
        current.request.actionType)
    {
      try await client.reverify()
    }
    let response = try await client.request(
      "/api/chat/actions/\(id.uuidString.lowercased())/decision", method: "POST",
      body: JSONEncoder().encode(
        Decision(
          choice: choice, duration: duration,
          reviewedPolicy: allow && current.request.actionType == "remote.access"
            ? option.durations?.joined(separator: ",") : nil)), as: ChatActionView.self)
    return try checked(response)
  }
}
