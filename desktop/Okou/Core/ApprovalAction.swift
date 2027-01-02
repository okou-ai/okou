import Foundation

public struct DesktopApprovalGroupItem: Decodable, Equatable, Sendable, Identifiable {
  public let label: String
  public let icon: String?
  public let description: String?

  public var id: String { "\(label)|\(description ?? "")" }

  public init(label: String, icon: String? = nil, description: String? = nil) {
    self.label = label
    self.icon = icon
    self.description = description
  }
}

public struct DesktopApprovalGroup: Decodable, Equatable, Sendable, Identifiable {
  public let type: String
  public let icon: String?
  public let title: String
  public let description: String?
  public let items: [DesktopApprovalGroupItem]
  public let previewCount: Int

  public var id: String { "\(title)|\(items.count)" }

  public init(
    type: String = "group", icon: String? = nil, title: String, description: String? = nil,
    items: [DesktopApprovalGroupItem], previewCount: Int = 0
  ) {
    self.type = type
    self.icon = icon
    self.title = title
    self.description = description
    self.items = items
    self.previewCount = previewCount
  }
}

public struct DesktopApprovalActionOption: Decodable, Equatable, Sendable {
  public let id: String
  public let durations: [String]

  private enum CodingKeys: String, CodingKey {
    case id, durations
  }

  public init(id: String, durations: [String] = []) {
    self.id = id
    self.durations = durations
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    id = try container.decode(String.self, forKey: .id)
    durations = try container.decodeIfPresent([String].self, forKey: .durations) ?? []
  }
}

public struct DesktopApprovalDialog: Decodable, Equatable, Sendable {
  public let title: String
  public let description: String
  public let details: [String]
  public let groups: [DesktopApprovalGroup]
  public let reviewRequired: Bool
  public let actions: [DesktopApprovalActionOption]

  private enum CodingKeys: String, CodingKey {
    case title, description, details, groups, reviewRequired, actions
  }

  public init(
    title: String, description: String, details: [String] = [],
    groups: [DesktopApprovalGroup] = [], reviewRequired: Bool = false,
    actions: [DesktopApprovalActionOption] = []
  ) {
    self.title = title
    self.description = description
    self.details = details
    self.groups = groups
    self.reviewRequired = reviewRequired
    self.actions = actions
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    title = try container.decode(String.self, forKey: .title)
    description = try container.decode(String.self, forKey: .description)
    details = try container.decodeIfPresent([String].self, forKey: .details) ?? []
    groups = try container.decodeIfPresent([DesktopApprovalGroup].self, forKey: .groups) ?? []
    reviewRequired = try container.decodeIfPresent(Bool.self, forKey: .reviewRequired) ?? false
    actions = try container.decodeIfPresent([DesktopApprovalActionOption].self, forKey: .actions) ?? []
  }
}

public struct DesktopApprovalView: Decodable, Equatable, Sendable {
  private struct RequestSummary: Decodable {
    let actionType: String
  }

  public let actionId: String
  public let threadId: String?
  public let actionType: String
  public let status: String
  public let expiresAt: String
  public let continued: Bool
  public let dialog: DesktopApprovalDialog

  private enum CodingKeys: String, CodingKey {
    case actionId, threadId, request, status, expiresAt, continued, dialog
  }

  public init(
    actionId: String, threadId: String?, actionType: String, status: String,
    expiresAt: String, continued: Bool, dialog: DesktopApprovalDialog
  ) {
    self.actionId = actionId
    self.threadId = threadId
    self.actionType = actionType
    self.status = status
    self.expiresAt = expiresAt
    self.continued = continued
    self.dialog = dialog
  }

  public init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    actionId = try container.decode(String.self, forKey: .actionId)
    threadId = try container.decodeIfPresent(String.self, forKey: .threadId)
    actionType = try container.decode(RequestSummary.self, forKey: .request).actionType
    status = try container.decode(String.self, forKey: .status)
    expiresAt = try container.decode(String.self, forKey: .expiresAt)
    continued = try container.decodeIfPresent(Bool.self, forKey: .continued) ?? false
    dialog = try container.decode(DesktopApprovalDialog.self, forKey: .dialog)
  }

  public var approveOption: DesktopApprovalActionOption? {
    dialog.actions.first { $0.id == "approve" }
  }

  public var canDeny: Bool {
    dialog.actions.contains { $0.id == "deny" }
  }

  /// True when this request can be decided directly in the native macOS panel.
  public var supportsDirectDecision: Bool {
    status == "pending" && approveOption != nil
  }
}

public enum DesktopApprovalDurationLabel {
  public static func buttonTitle(for duration: String) -> String {
    switch duration {
    case "15m": return "Allow for 15 min"
    case "1h": return "Allow for 1 hour"
    case "24h": return "Allow for 24 hours"
    case "7d": return "Allow for 7 days"
    case "30d": return "Allow for 30 days"
    case "always": return "Always allow"
    default: return "Allow (\(duration))"
    }
  }

  public static func menuTitle(for duration: String) -> String {
    switch duration {
    case "15m": return "15 minutes"
    case "1h": return "1 hour"
    case "24h": return "24 hours"
    case "7d": return "7 days"
    case "30d": return "30 days"
    case "always": return "Always"
    default: return duration
    }
  }
}

public enum DesktopApprovalLoadResult: Equatable, Sendable {
  case loaded(DesktopApprovalView)
  case expired
  case failed(String)
}

public enum DesktopApprovalDecisionResult: Equatable, Sendable {
  case decided(DesktopApprovalView)
  case reverificationRequired
  case changed
  case expired
  case failed(String)
}

public struct DesktopApprovalClient: Sendable {
  private let api: APIClient
  private let tokenProvider: @Sendable (Bool) async throws -> String

  public init(
    api: APIClient,
    tokenProvider: @escaping @Sendable (Bool) async throws -> String
  ) {
    self.api = api
    self.tokenProvider = tokenProvider
  }

  public func load(actionId: String) async throws -> DesktopApprovalLoadResult {
    let id = actionId.lowercased()
    guard UUID(uuidString: id) != nil else { return .expired }
    let route = ApiRoute(method: "GET", path: "/api/chat/actions/\(id)?details=grouped")
    let response = try await api.authenticatedRequest(
      route, timeout: 15, tokenProvider: tokenProvider)
    switch response.status {
    case 200:
      let view = try response.decode(DesktopApprovalView.self)
      guard view.actionId.lowercased() == id else { return .failed("Mismatched approval") }
      return .loaded(view)
    case 404:
      return .expired
    default:
      return .failed("Unable to load this request.")
    }
  }

  public func decide(
    actionId: String, allow: Bool, duration: String? = nil, reviewedPolicy: String? = nil
  ) async throws -> DesktopApprovalDecisionResult {
    let id = actionId.lowercased()
    guard UUID(uuidString: id) != nil else { return .expired }
    var payload: [String: JSONValue] = ["choice": .string(allow ? "approve" : "deny")]
    if allow, let duration {
      payload["duration"] = .string(duration)
    }
    if allow, let reviewedPolicy {
      payload["reviewedPolicy"] = .string(reviewedPolicy)
    }
    let route = ApiRoute(method: "POST", path: "/api/chat/actions/\(id)/decision")
    let response = try await api.authenticatedRequest(
      route, body: .object(payload), timeout: 15, tokenProvider: tokenProvider)
    switch response.status {
    case 200:
      let view = try response.decode(DesktopApprovalView.self)
      guard view.actionId.lowercased() == id else { return .failed("Mismatched approval") }
      return .decided(view)
    case 403:
      if response.body["error"]["code"].string == "REVERIFICATION_REQUIRED" {
        return .reverificationRequired
      }
      return .failed(response.body["error"]["message"].string ?? "Permission denied.")
    case 404:
      return .expired
    case 409:
      return .changed
    default:
      return .failed("Decision unconfirmed. Check the request status.")
    }
  }
}
