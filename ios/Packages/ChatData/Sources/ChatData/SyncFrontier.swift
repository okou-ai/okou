import Foundation

/// Per-stream sync decision returned by `GET /api/sync/frontier`.
public struct SyncFrontierStream: Decodable, Equatable, Sendable {
  public enum Action: String, Decodable, Equatable, Sendable {
    case upToDate
    case delta
    case snapshot
  }

  public let action: Action
  public let headSeq: Int64
  public let url: URL?
  public let throughSeq: Int64?
  public let latestEventId: String?
  public let hasTail: Bool?
}

/// Consolidated startup and reconnect frontier across all member event-sourcing streams.
public struct SyncFrontierResponse: Decodable, Equatable, Sendable {
  public let userId: String
  public let orgId: String
  public let chatThreads: SyncFrontierStream
  public let projects: SyncFrontierStream
  public let artifacts: SyncFrontierStream
  public let artifactFavorites: SyncFrontierStream
  public let connectorAccounts: SyncFrontierStream
  public let connectorPermissions: SyncFrontierStream
  public let devices: SyncFrontierStream
}

extension ChatSync {
  /// Read all cached local cursors and fetch one consolidated sync frontier decision.
  @discardableResult
  public func refreshSyncFrontier() async throws -> SyncFrontierResponse? {
    guard let member = client.member else { return nil }
    var query: [URLQueryItem] = []

    if let storedThreads = try? await cache?.loadThreadList() {
      let seq = storedThreads.events.last?.seqID ?? storedThreads.snapshotCursor.seqID
      query.append(URLQueryItem(name: "chatThreads", value: String(seq)))
    }
    if let storedProjects = await cachedProjectSnapshot() {
      query.append(URLQueryItem(name: "projects", value: String(storedProjects.latestSeqId)))
    }
    if let storedArtifacts = try? await storedArtifactDirectory() {
      query.append(URLQueryItem(name: "artifacts", value: String(storedArtifacts.throughSeq)))
      if let favorites = storedArtifacts.favorites {
        query.append(URLQueryItem(name: "artifactFavorites", value: String(favorites.throughSeq)))
      }
    }
    if let storedConnectors = try? await storedConnectors() {
      query.append(
        URLQueryItem(
          name: "connectorAccounts", value: String(storedConnectors.accounts.throughSeq)))
      query.append(
        URLQueryItem(
          name: "connectorPermissions", value: String(storedConnectors.permissions.throughSeq)))
    }
    if let storedDevices = try? await cache?.loadComputers(), storedDevices.belongs(to: member) {
      query.append(URLQueryItem(name: "devices", value: String(storedDevices.throughSeq)))
    }

    try Task.checkCancellation()
    let response: SyncFrontierResponse = try await client.request(
      "/api/sync/frontier", query: query)
    try Task.checkCancellation()
    guard response.userId == member.userID, response.orgId == member.workspaceID else {
      throw APIClientError.invalidResponse
    }

    pendingChatThreadsFrontier = response.chatThreads
    pendingProjectsFrontier = response.projects
    pendingArtifactsFrontier = (response.artifacts, response.artifactFavorites)
    pendingConnectorsFrontier = (response.connectorAccounts, response.connectorPermissions)
    pendingDevicesFrontier = response.devices
    return response
  }
}
