import Foundation

/// Filters describe the visible directory, not screen sessions or agent permissions.
public struct ComputerDirectory: Sendable {
  public enum Filter: String, CaseIterable, Sendable {
    case all = "Total"
    case online = "Online"
    case offline = "Offline"
    case shared = "Shared"
    case unknown = "Unknown"
  }

  public let computers: [RemoteComputer]
  private let presence: [String: ComputerPresence]

  public init(_ computers: [RemoteComputer], presence: [String: ComputerPresence], query: String) {
    let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
    self.computers = computers.filter {
      term.isEmpty || $0.name.localizedCaseInsensitiveContains(term)
    }
    self.presence = presence
  }

  public func status(of computer: RemoteComputer) -> Filter {
    if computer.shared { return .shared }
    let id = computer.connection.id
    guard let state = presence[id], state.id == id else { return .unknown }
    switch state.status {
    case .online: return .online
    case .offline: return .offline
    default: return .unknown
    }
  }

  public func matching(_ filter: Filter) -> [RemoteComputer] {
    filter == .all ? computers : computers.filter { status(of: $0) == filter }
  }

  public func selected(_ id: String?) -> RemoteComputer? {
    computers.first { $0.id == id } ?? computers.first { !$0.shared } ?? computers.first
  }
}
