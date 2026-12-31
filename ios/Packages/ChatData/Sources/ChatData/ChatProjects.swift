import Foundation

public struct ChatProject: Codable, Equatable, Identifiable, Sendable {
  public let id: String
  public let name: String
  public let createdAt: Date
  public let updatedAt: Date
  public let sortOrder: String?
  public let deviceId: UUID?
  public let path: String?
  let archived: Bool?
  public let lastArchivedAt: Date?
  public var isArchived: Bool { archived ?? false }

  init(
    id: String, name: String, createdAt: Date, updatedAt: Date, sortOrder: String? = nil,
    archived: Bool? = nil, lastArchivedAt: Date? = nil, deviceId: UUID? = nil,
    path: String? = nil
  ) {
    self.id = id
    self.name = name
    self.createdAt = createdAt
    self.updatedAt = updatedAt
    self.sortOrder = sortOrder
    self.deviceId = deviceId
    self.path = path
    self.archived = archived
    self.lastArchivedAt = lastArchivedAt
  }

  // Remove after old archive writers retire and cached project snapshots
  // have been migrated or expired (#56083).
  private enum PreviousKeys: String, CodingKey { case deviceId = "connectionId" }

  public init(from decoder: Decoder) throws {
    let fields = try decoder.container(keyedBy: CodingKeys.self)
    let previous = try decoder.container(keyedBy: PreviousKeys.self)
    try self.init(
      id: fields.decode(String.self, forKey: .id),
      name: fields.decode(String.self, forKey: .name),
      createdAt: fields.decode(Date.self, forKey: .createdAt),
      updatedAt: fields.decode(Date.self, forKey: .updatedAt),
      sortOrder: fields.decodeIfPresent(String.self, forKey: .sortOrder),
      archived: fields.decodeIfPresent(Bool.self, forKey: .archived),
      lastArchivedAt: fields.decodeIfPresent(Date.self, forKey: .lastArchivedAt),
      deviceId: fields.decodeIfPresent(UUID.self, forKey: .deviceId)
        ?? previous.decodeIfPresent(UUID.self, forKey: .deviceId),
      path: fields.decodeIfPresent(String.self, forKey: .path))
  }

  /// Match the server's byte ordering, including unranked historical snapshots.
  public static func isOrderedBefore(_ lhs: ChatProject, _ rhs: ChatProject) -> Bool {
    let left = lhs.effectiveSortOrder
    let right = rhs.effectiveSortOrder
    return left.utf8.elementsEqual(right.utf8)
      ? lhs.id.utf8.lexicographicallyPrecedes(rhs.id.utf8)
      : left.utf8.lexicographicallyPrecedes(right.utf8)
  }

  private var effectiveSortOrder: String {
    if let sortOrder { return sortOrder }
    let milliseconds = String(Int64((createdAt.timeIntervalSince1970 * 1000).rounded(.down)))
    return "a0" + String(repeating: "0", count: max(0, 17 - milliseconds.count)) + milliseconds
      + "1"
  }
}

/// The exact computer response is also part of the idempotent creation intent.
public struct ChatProjectFolder: Sendable, Equatable {
  public let deviceID: UUID
  public let path: String

  public init?(deviceID: UUID, path: String) {
    guard ProjectFolderPath.canBind(path) else { return nil }
    self.deviceID = deviceID
    self.path = path
  }

  public static func == (lhs: Self, rhs: Self) -> Bool {
    lhs.deviceID == rhs.deviceID && ProjectFolderPath.equal(lhs.path, rhs.path)
  }
}

/// Canonical Project operations share the authenticated workspace transport.
public struct ChatProjects: Sendable {
  static let deviceFields = ["X-Okou-Device-Fields": "1"]
  private let client: APIClient

  public init(client: APIClient) { self.client = client }

  public func create(
    name: String, eventID: String, fromThreadID: String? = nil, folder: ChatProjectFolder? = nil
  ) async throws
    -> ChatProject
  {
    try await client.request(
      "/api/projects", method: "POST",
      body: JSONEncoder().encode(
        CreateProject(
          id: eventID, eventId: eventID, name: name, fromThreadId: fromThreadID,
          deviceId: folder?.deviceID.uuidString.lowercased(), path: folder?.path)),
      headers: Self.deviceFields)
  }

  public func rename(_ id: String, name: String, eventID: String) async throws -> ChatProject {
    try await client.request(
      "/api/projects/\(id)", method: "PATCH",
      body: JSONEncoder().encode(RenameProject(eventId: eventID, name: name)),
      headers: Self.deviceFields)
  }

  public func setArchived(
    _ id: String, archived: Bool, eventID: String
  ) async throws -> ChatProject {
    try await client.request(
      "/api/projects/\(id)", method: "PATCH",
      body: JSONEncoder().encode(ArchiveProject(eventId: eventID, archived: archived)),
      headers: Self.deviceFields)
  }

  private struct ArchiveProject: Encodable {
    let eventId: String
    let archived: Bool
  }

  public func delete(_ id: String, eventID: String) async throws {
    try await client.data(
      "/api/projects/\(id)", method: "DELETE",
      body: JSONEncoder().encode(["eventId": eventID]))
  }

  public func move(threadID: String, projectID: String?, eventID: String) async throws {
    try await client.data(
      "/api/chat-threads/\(threadID)/project", method: "PUT",
      body: JSONEncoder().encode(Membership(eventId: eventID, projectId: projectID)))
  }

  /// The API requires time-bound UUIDv7 operation identities for explicit retries.
  public static func operationID(now: Date = .now) -> String {
    let milliseconds = UInt64(now.timeIntervalSince1970 * 1000)
    let time = String(format: "%012llx", milliseconds)
    let random = UUID().uuidString.lowercased()
    return
      "\(time.prefix(8))-\(time.suffix(4))-7\(random.dropFirst(15).prefix(3))-\(random.dropFirst(19))"
  }

  private struct CreateProject: Encodable {
    let id: String
    let eventId: String
    let name: String
    let fromThreadId: String?
    let deviceId: String?
    let path: String?
  }
  private struct RenameProject: Encodable {
    let eventId: String
    let name: String
  }
  private struct Membership: Encodable {
    let eventId: String
    let projectId: String?

    enum CodingKeys: CodingKey { case eventId, projectId }

    func encode(to encoder: Encoder) throws {
      var container = encoder.container(keyedBy: CodingKeys.self)
      try container.encode(eventId, forKey: .eventId)
      try container.encode(projectId, forKey: .projectId)
    }
  }
}
