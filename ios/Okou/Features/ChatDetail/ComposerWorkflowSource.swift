import ChatData
import Foundation

/// This object belongs to one immutable account/workspace scope.
@MainActor
final class ComposerWorkflowSource {
  let id = UUID()
  private let client: APIClient
  private(set) var isClosed = false
  private let didFail: @MainActor (Error) -> Void

  init(client: APIClient, didFail: @escaping @MainActor (Error) -> Void) {
    self.client = client
    self.didFail = didFail
  }

  enum List: Equatable, Sendable {
    case workflows
    case skills(String)
  }

  struct Catalog: Sendable {
    var values: [ComposerSlashCandidate] = []
    var unavailable: List?
  }

  func load(projectID: String?) async throws -> Catalog {
    guard !isClosed else { throw CancellationError() }
    guard let projectID else { return Catalog(values: try await fetch(.workflows).get()) }
    async let workflows = fetch(.workflows)
    async let skills = fetch(.skills(projectID))
    let result = try await (workflows, skills)
    try Task.checkCancellation()
    guard !isClosed else { throw CancellationError() }
    switch result {
    case (.success(let workflows), .success(let skills)):
      return Catalog(values: workflows + skills)
    case (.success(let workflows), .failure):
      return Catalog(values: workflows, unavailable: .skills(projectID))
    case (.failure, .success(let skills)):
      return Catalog(values: skills, unavailable: .workflows)
    case (.failure(let error), .failure): throw error
    }
  }

  private func fetch(_ list: List) async throws -> Result<[ComposerSlashCandidate], Error> {
    do {
      let values: [ComposerSlashCandidate]
      switch list {
      case .workflows:
        values = try await client.composerWorkflows().map(ComposerSlashCandidate.workflow)
      case .skills(let projectID):
        values = try await client.composerSkills(projectID: projectID).map {
          .skill($0, projectID: projectID)
        }
      }
      try Task.checkCancellation()
      guard !isClosed else { throw CancellationError() }
      return .success(values)
    } catch {
      try Task.checkCancellation()
      guard !isClosed else { throw CancellationError() }
      // A project whose Desktop binding was removed has no skill catalog.
      if case .skills = list, (error as? APIClientError)?.statusCode == 404 { return .success([]) }
      didFail(error)
      if (error as? APIClientError)?.statusCode == 426 { throw error }
      return .failure(error)
    }
  }

  func close() {
    isClosed = true
  }
}

enum ComposerWorkflowSearch {
  static func activeRange(in text: String, selection: NSRange) -> NSRange? {
    let value = text as NSString
    guard selection.length == 0, selection.location >= 0, selection.location <= value.length else {
      return nil
    }
    let before = value.substring(to: selection.location)
    guard
      let range = before.range(
        of: #"(?:^|\s)/[\p{L}\p{M}\p{N}_.-]*$"#, options: .regularExpression),
      let slash = before[range].lastIndex(of: "/")
    else { return nil }
    return NSRange(slash..<before.endIndex, in: before)
  }

  static func matches(_ workflows: [ComposerSlashCandidate], query: String)
    -> [ComposerSlashCandidate]
  {
    let query = query.lowercased()
    let ranks = workflows.compactMap { workflow -> (ComposerSlashCandidate, Int)? in
      let name = workflow.name.lowercased()
      if let range = name.range(of: query, options: .literal) {
        return (workflow, name == query ? 0 : range.lowerBound == name.startIndex ? 1 : 2)
      }
      if query.isEmpty { return (workflow, 1) }
      if query.utf16.count >= 3, subsequence(query, in: name) { return (workflow, 3) }
      if workflow.description?.lowercased().contains(query) == true { return (workflow, 3) }
      return nil
    }
    let locale = Locale(identifier: "en")
    return ranks.sorted { left, right in
      if left.1 != right.1 { return left.1 < right.1 }
      let names = left.0.name.compare(right.0.name, options: [], locale: locale)
      if names != .orderedSame { return names == .orderedAscending }
      return left.0.id.compare(right.0.id, options: [], locale: locale) == .orderedAscending
    }.map(\.0)
  }

  private static func subsequence(_ query: String, in name: String) -> Bool {
    // PWA keeps numeric identifiers contiguous while letters may skip ahead.
    let parts = query.ranges(of: /[0-9]+|[^0-9]/).map { String(query[$0]) }
    var remainder = name[...]
    for part in parts {
      guard let range = remainder.range(of: part, options: .literal) else { return false }
      remainder = remainder[range.upperBound...]
    }
    return true
  }
}
