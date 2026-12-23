import CCState
import ChatData
import Foundation

/// The two project sources have separate lifetimes from the computer directory.
@MainActor
final class ComposerMentionSearch {
  struct Request: Equatable, Sendable {
    let project: ChatProject
    let threadID: String?
    let query: String
  }

  struct Matches: Sendable {
    let request: Request?
    let values: [ComposerMentionSuggestion]
  }

  private let store: CCState.Store
  private let input = CCState.State<Request?>(nil)
  private let catalog: ChatArtifacts
  private let devices: ChatRemoteDevices
  private var closed = false
  private var artifactTask: Task<Matches, Error>?
  private var fileTask: Task<Matches, Error>?

  init(store: CCState.Store, commands: ChatCommands) {
    self.store = store
    catalog = commands.artifacts
    devices = commands.remoteDevices
  }

  lazy var artifacts = makeResults(files: false)
  lazy var files = makeResults(files: true)

  private func makeResults(files: Bool) -> Computed<Task<Matches, Error>> {
    Computed { [weak self] get, options in
      guard let self, !closed else { throw CancellationError() }
      let request = try get(input)
      let signal = options.signal
      let task = Task<Matches, Error> { [catalog, devices] in
        guard let request else { return Matches(request: nil, values: []) }
        let values: [ComposerMentionSuggestion]
        if files {
          values = try await Self.paths(for: request, devices: devices)
        } else {
          values = try await Self.results(for: request, catalog: catalog)
        }
        try Task.checkCancellation()
        try signal.checkCancellation()
        return Matches(request: request, values: values)
      }
      if files { fileTask = task } else { artifactTask = task }
      signal.onCancel { task.cancel() }
      return task
    }
  }

  private static func results(for request: Request, catalog: ChatArtifacts) async throws
    -> [ComposerMentionSuggestion]
  {
    guard let threadID = request.threadID else { return [] }
    if !request.query.isEmpty { try await Task.sleep(for: .milliseconds(120)) }
    try Task.checkCancellation()
    let results = try await catalog.mentions(
      threadID: threadID, projectID: request.project.id, keyword: request.query)
    try Task.checkCancellation()
    return results.map {
      ComposerMentionSuggestion(
        referenceID: $0.id, title: $0.title, kind: .artifact, detail: $0.sourceChatThread.title)
    }
  }

  private static func paths(for request: Request, devices: ChatRemoteDevices) async throws
    -> [ComposerMentionSuggestion]
  {
    guard request.project.connectionId != nil, request.project.path?.isEmpty == false else {
      return []
    }
    // Don't dial a computer for transient input while the user is typing.
    try await Task.sleep(for: .milliseconds(180))
    try Task.checkCancellation()
    let entries = try await ComputerFileSearch.search(
      request.project, query: request.query, devices: devices)
    try Task.checkCancellation()
    return entries.map {
      ComposerMentionSuggestion(
        referenceID: request.project.id, title: $0.path,
        kind: $0.kind == .directory ? .directory : .file)
    }
  }

  func update(_ request: Request?) {
    guard !closed else { return }
    do {
      guard try store.get(input) != request else { return }
      artifactTask?.cancel()
      fileTask?.cancel()
      try store.set(input, request)
    } catch {
      preconditionFailure("Cannot update the local mention request: \(error)")
    }
  }

  func close() {
    update(nil)
    closed = true
  }

  isolated deinit {
    artifactTask?.cancel()
    fileTask?.cancel()
  }
}
