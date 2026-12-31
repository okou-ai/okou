import ChatDomain
import Foundation

public struct ChatPermissionBatchSnapshot: Sendable {
  public struct Group: Identifiable, Sendable {
    public let connectorSlug: String
    public let items: [ChatPermissionBatchAction.Item]
    public let metadata: ChatPermissionMetadata?
    public let grants: [ChatPermissionRule]
    public var id: String { connectorSlug }

    public func allows(_ item: ChatPermissionBatchAction.Item) -> Bool {
      metadata?.contains(item.permission) == true
        && metadata?.policy(for: item.permission, grants: grants, at: .now) == .allow
    }

    public func grant(for item: ChatPermissionBatchAction.Item) -> ChatPermissionRule? {
      grants.last {
        $0.permission == item.permission && $0.action == .allow && $0.isActive(at: .now)
      }
    }
  }

  public let groups: [Group]
  // Pin the exact connector/permission pairs when the review is built. A temporary
  // grant expiring while the sheet is open cannot enlarge the user's selection.
  fileprivate let requested: Set<ChatPermissionBatchAction.Item>

  init(groups: [Group]) {
    self.groups = groups
    requested = Set(groups.flatMap { group in group.items.filter { !group.allows($0) } })
  }

  public var complete: Bool {
    !groups.isEmpty
      && groups.allSatisfy { group in
        group.items.allSatisfy { group.metadata?.contains($0.permission) == true }
      }
  }
  public var allowedCount: Int {
    groups.reduce(0) { $0 + $1.items.filter($1.allows).count }
  }
  public var allAllowed: Bool {
    complete && allowedCount == groups.reduce(0) { $0 + $1.items.count }
  }
}

/// Reviews and applies the member's permission rules for the requested connectors.
public struct ChatBatchPermissions: Sendable {
  private let permissions: ChatPermissions
  public init(client: APIClient, sync: ChatSync? = nil) {
    permissions = ChatPermissions(client: client, sync: sync)
  }

  public func load(
    _ action: ChatPermissionBatchAction, forDisplay access: ChatComposerAccess? = nil
  ) async throws -> ChatPermissionBatchSnapshot {
    try permissions.validateMember(action.member)
    let directory =
      access?.client.member == action.member ? try await access?.localConnectors() : nil
    return try await ChatPermissionBatchSnapshot(groups: loadGroups(action, directory: directory))
  }

  private func loadGroups(
    _ action: ChatPermissionBatchAction, reviewing reviewed: ChatPermissionBatchSnapshot? = nil,
    directory: MemberConnectorDirectory? = nil
  ) async throws -> [ChatPermissionBatchSnapshot.Group] {
    let slugs = Set(action.items.map(\.connectorSlug))
    return try await withThrowingTaskGroup(
      of: ChatPermissionBatchSnapshot.Group.self
    ) { tasks in
      for slug in slugs {
        tasks.addTask {
          async let rules = permissions.connectorGrants(slug: slug, directory: directory)
          let metadata: ChatPermissionMetadata?
          if let reviewed {
            metadata = reviewed.groups.first { $0.connectorSlug == slug }?.metadata
          } else {
            metadata = try await permissions.metadata(slug: slug)
          }
          return try await ChatPermissionBatchSnapshot.Group(
            connectorSlug: slug, items: action.items.filter { $0.connectorSlug == slug },
            metadata: metadata, grants: rules)
        }
      }
      var result: [ChatPermissionBatchSnapshot.Group] = []
      for try await group in tasks { result.append(group) }
      return result.sorted { $0.connectorSlug < $1.connectorSlug }
    }
  }

  public func validateContext(_ action: ChatPermissionBatchAction) async throws {
    try await permissions.validateContext(
      member: action.member, callbackThreadID: action.callbackPrompt == nil ? nil : action.threadID)
  }

  public func apply(
    _ action: ChatPermissionBatchAction, duration: ChatPermissionAction.Duration,
    reviewing reviewed: ChatPermissionBatchSnapshot
  ) async throws -> ChatPermissionBatchSnapshot {
    try await validateContext(action)
    // Fresh rules preserve existing expirations. The write endpoint validates its current catalog.
    let current = try await ChatPermissionBatchSnapshot(
      groups: loadGroups(action, reviewing: reviewed))
    guard reviewed.complete, current.complete else {
      throw ChatError.invalidContract("These permissions are no longer available.")
    }
    // Validate the entire batch before the first write, including later connectors.
    guard current.requested.isSubset(of: reviewed.requested) else {
      throw ChatError.invalidContract("Some permissions are no longer allowed. Review again.")
    }
    try Task.checkCancellation()
    if current.allAllowed { return current }
    var groups: [ChatPermissionBatchSnapshot.Group] = []
    // A write can partially succeed across connectors. The owner reads back on failure.
    for group in current.groups {
      let missing = group.items.filter { current.requested.contains($0) }
      if missing.isEmpty {
        groups.append(group)
        continue
      }
      try Task.checkCancellation()
      let saved = try await permissions.applyConnectorPermissions(
        slug: group.connectorSlug,
        edits: missing.map {
          ChatPermissionEdit(
            permission: $0.permission, action: "allow", expiresIn: duration.rawValue)
        })
      guard
        missing.allSatisfy({ requested in
          saved.contains {
            $0.permission == requested.permission && $0.action == .allow && $0.isActive(at: .now)
          }
        })
      else { throw APIClientError.invalidResponse }
      groups.append(
        ChatPermissionBatchSnapshot.Group(
          connectorSlug: group.connectorSlug, items: group.items, metadata: group.metadata,
          grants: saved))
    }
    try Task.checkCancellation()
    let updated = ChatPermissionBatchSnapshot(groups: groups)
    guard updated.allAllowed else { throw APIClientError.invalidResponse }
    return updated
  }
}
