import Foundation

public enum ChatConnectorConfirmationIcon: Sendable {
  case catalog(ChatConnectorIcon)
  case customPNG(Data)
}

/// Only the server resolves the business arguments. Provider flows stay on their own review pages.
public struct ChatActionView: Sendable, Decodable {
  public struct Dialog: Sendable, Decodable {
    public struct Option: Sendable, Decodable {
      public let id: String
      public let durations: [String]?
    }
    public struct DetailItem: Sendable, Decodable {
      public let icon: String?
      public let label: String
      public let description: String?
    }
    public struct DetailGroup: Sendable, Decodable {
      public let icon: String?
      public let title: String
      public let description: String?
      public let items: [DetailItem]
      public let previewCount: Int
    }
    public let groups: [DetailGroup]?
    public let reviewRequired: Bool?
    public let connectorTarget: ChatConnectorTarget?
    public let title: String
    public let description: String
    public let details: [String]
    public let actions: [Option]
  }

  struct Item: Sendable, Decodable {
    let connectorSlug: String?
    let permission: String?
  }

  struct Request: Sendable, Decodable {
    struct Arguments: Sendable, Decodable {
      let draftId: UUID?
      let batchId: UUID?
      let items: [Item]?
    }
    let actionType: String
    let arguments: Arguments?
  }

  public enum MailReview: Sendable {
    case draft(String)
    case batch(String)
  }

  public var mailReview: MailReview? {
    guard request.actionType == "email.review", status == "pending",
      let arguments = request.arguments
    else { return nil }
    switch (arguments.draftId, arguments.batchId) {
    case (.some(let id), nil): return .draft(id.uuidString.lowercased())
    case (nil, .some(let id)): return .batch(id.uuidString.lowercased())
    default: return nil
    }
  }
  let actionId: UUID
  let schemaVersion: Int
  let threadId: UUID?
  let request: Request
  public let dialog: Dialog
  public let status: String
  public let continued: Bool

  public var permissions: [(slug: String, name: String)] {
    guard request.actionType == "connector.permission", let items = request.arguments?.items
    else { return [] }
    return items.compactMap { item in
      guard let slug = item.connectorSlug, let permission = item.permission else { return nil }
      return (slug, permission)
    }
  }

  public var isConnectorAuthorization: Bool { request.actionType == "connector.authorize" }

  public var isSubscriptionReset: Bool { request.actionType == "subscription.reset" }

  public var allowsInlineApproval: Bool {
    approval != nil && dialog.reviewRequired == false && dialog.groups?.isEmpty != false
  }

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
        "/api/chat/actions/\(id.uuidString.lowercased())",
        query: [URLQueryItem(name: "details", value: "grouped")], as: ChatActionView.self))
  }

  public func permissionMetadata(for view: ChatActionView, slug: String) async throws
    -> ChatPermissionMetadata?
  {
    let current = try checked(view)
    guard current.permissions.contains(where: { $0.slug == slug }),
      slug.range(of: "^[a-z0-9][a-z0-9-]*$", options: .regularExpression) != nil
    else { return nil }
    return try await ChatPermissions(client: client).metadata(slug: slug)
  }

  public func confirmationIcon(for view: ChatActionView) async throws
    -> ChatConnectorConfirmationIcon?
  {
    let current = try checked(view)
    guard current.isConnectorAuthorization, current.status == "pending",
      let target = current.dialog.connectorTarget
    else { return nil }
    if target.kind == "builtin", let slug = target.connectorSlug,
      slug.range(of: "^[a-z0-9][a-z0-9-]*$", options: .regularExpression) != nil
    {
      let item = try await ChatComposerAccess(client: client).catalogConnector(slug: slug)
      return item.icon.map(ChatConnectorConfirmationIcon.catalog)
    }
    guard target.kind == "custom", let id = target.customConnectorId, UUID(uuidString: id) != nil
    else { return nil }
    struct Custom: Decodable, Sendable {
      let id: String
      let iconDataUrl: String?
    }
    let connector: Custom = try await client.request("/api/custom-connectors/\(id)")
    // Private logos are bounded PNG data URLs. Never resolve them through the public logo cache.
    let prefix = "data:image/png;base64,"
    guard connector.id.lowercased() == id.lowercased(), let url = connector.iconDataUrl,
      url.hasPrefix(prefix), let data = Data(base64Encoded: String(url.dropFirst(prefix.count))),
      data.count <= 128 * 1024, data.starts(with: [137, 80, 78, 71, 13, 10, 26, 10])
    else { return nil }
    return .customPNG(data)
  }

  public func decide(_ view: ChatActionView, allow: Bool, duration: String?) async throws
    -> ChatActionView
  {
    let current = try checked(view)
    let choice = allow ? "approve" : "deny"
    guard !current.isConnectorAuthorization, current.status == "pending",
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
