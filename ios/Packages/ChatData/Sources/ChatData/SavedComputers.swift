import Foundation

/// A saved title has no session, policy or live host information.
public struct SavedComputer: Codable, Identifiable, Equatable, Sendable {
  public let id: UUID
  public let displayName: String
  public let osVersion: String
  public let hostKind: ChatRemoteDevice.Connection.Kind?
}

struct ComputerCheckpoint: Codable, Sendable {
  struct Page: Decodable, Sendable {
    let userId: String
    let orgId: String
    let reset: Bool
    let more: Bool
    let throughSeq: Int64
    let upserts: [SavedComputer]
    let deletes: [UUID]
    let live: ComputerLiveDirectory?
  }

  let userId: String
  let orgId: String
  let throughSeq: Int64
  let rows: [UUID: SavedComputer]

  var computers: [SavedComputer] {
    rows.values.sorted {
      let names = $0.displayName.localizedStandardCompare($1.displayName)
      if names == .orderedSame { return $0.id.uuidString < $1.id.uuidString }
      return names == .orderedAscending
    }
  }

  func belongs(to member: WorkspaceMemberID) -> Bool {
    userId == member.userID && orgId == member.workspaceID && throughSeq >= 0
  }

  static func applying(_ page: Page, to previous: Self?, for member: WorkspaceMemberID) throws
    -> Self
  {
    guard page.userId == member.userID, page.orgId == member.workspaceID, page.throughSeq >= 0,
      previous?.belongs(to: member) != false, !(page.more && page.reset)
    else { throw APIClientError.invalidResponse }
    if !page.reset {
      guard let previous, page.throughSeq >= previous.throughSeq else {
        throw APIClientError.invalidResponse
      }
      if page.throughSeq == previous.throughSeq {
        guard !page.more, page.upserts.isEmpty, page.deletes.isEmpty else {
          throw APIClientError.invalidResponse
        }
        return previous
      }
    }
    var rows = page.reset ? [:] : previous?.rows ?? [:]
    for id in page.deletes { rows[id] = nil }
    for row in page.upserts { rows[row.id] = row }
    return Self(userId: page.userId, orgId: page.orgId, throughSeq: page.throughSeq, rows: rows)
  }
}

/// Deliberately Decodable only. A checkpoint cannot carry a connection or a grant.
struct ComputerLiveDirectory: Decodable, Sendable {
  struct Owned: Decodable, Sendable {
    struct Connection: Decodable, Sendable {
      let id: UUID
      let kind: ChatRemoteDevice.Connection.Kind
      let lastSeenAt: Date?
      let supportsTerminal: Bool?
      let supportsRemoteDesktop: Bool?
    }

    let id: UUID
    let connections: [Connection]
    let services: [ChatRemoteDevice.Grant]?
    let resourcePolicy: ChatRemoteDevice.Grant?
    let accessDurations: [String]?
    let software: ChatRemoteDevice.Software?
    let lastAccessedAt: Date?
    let sharing: ChatRemoteDevice.Sharing?
    let supportsTunnelV3: Bool?
    let supportsResources: Bool?
    let serviceSessions: Bool?

    func device(named title: String) -> ChatRemoteDevice {
      ChatRemoteDevice(
        id: id, displayName: title,
        connections: connections.map {
          .init(
            id: $0.id, kind: $0.kind, hostKind: nil, displayName: title,
            lastSeenAt: $0.lastSeenAt, supportsTerminal: $0.supportsTerminal,
            supportsRemoteDesktop: $0.supportsRemoteDesktop)
        },
        services: services, resourcePolicy: resourcePolicy, accessDurations: accessDurations,
        software: software, sharedWithMe: false, lastAccessedAt: lastAccessedAt,
        sharing: sharing, supportsTunnelV3: supportsTunnelV3,
        supportsResources: supportsResources, serviceSessions: serviceSessions)
    }
  }

  let owned: [Owned]
  let shared: [ChatRemoteDevice]

  func devices(for rows: [UUID: SavedComputer]) -> [ChatRemoteDevice] {
    let personal = owned.compactMap { device in
      rows[device.id].map { device.device(named: $0.displayName) }
    }
    return (personal + shared).sorted { a, b in
      let names = a.displayName.localizedStandardCompare(b.displayName)
      return names == .orderedSame ? a.id.uuidString < b.id.uuidString : names == .orderedAscending
    }
  }
}

extension ChatSync {
  public func refreshComputers(
    publish: @MainActor @Sendable ([SavedComputer]) throws -> Void
  ) async throws -> [ChatRemoteDevice]? {
    let frontier = pendingDevicesFrontier
    pendingDevicesFrontier = nil
    guard let member = client.member else { return nil }
    let saved = try await cache?.loadComputers()
    var checkpoint = saved?.belongs(to: member) == true ? saved : nil
    try Task.checkCancellation()
    try await publish(checkpoint?.computers ?? [])
    if frontier?.action == .upToDate, let checkpoint, checkpoint.rows.isEmpty {
      // The cursor covers only owned devices. The caller still needs live shares.
      return nil
    }
    while true {
      try Task.checkCancellation()
      var query = [URLQueryItem(name: "live", value: "1")]
      if let checkpoint {
        query.append(URLQueryItem(name: "since", value: String(checkpoint.throughSeq)))
      }
      let page: ComputerCheckpoint.Page = try await client.request(
        "/api/remote-devices/sync", query: query)
      try Task.checkCancellation()
      let next = try ComputerCheckpoint.applying(page, to: checkpoint, for: member)
      if !page.more {
        guard let live = page.live else { throw APIClientError.invalidResponse }
        if page.reset || saved?.throughSeq != next.throughSeq {
          try await cache?.saveComputers(next)
          try Task.checkCancellation()
          try await publish(next.computers)
        }
        return live.devices(for: next.rows)
      }
      checkpoint = next
    }
  }

  public func forgetComputers() async throws {
    try await cache?.saveComputers(nil)
  }
}
