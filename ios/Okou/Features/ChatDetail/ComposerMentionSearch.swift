import CCState
import ChatData
import ChatDomain
import Foundation

@MainActor
final class ComposerMentionSearch {
  typealias Request = ComposerMentionSource.Request

  struct Matches: Sendable {
    let request: Request?
    let values: [ComposerMentionSuggestion]
  }

  struct ArtifactRequest: Equatable, Sendable {
    let keyword: String
    let threads: [ChatThread]
    let directory: WorkspaceArtifactDirectory
  }

  struct ArtifactMatches: Sendable {
    let request: ArtifactRequest?
    let values: [ComposerMentionSuggestion]
  }

  private let artifactInput = CCState.State<ArtifactRequest?>(nil)
  private let catalog: ChatArtifacts
  private var artifactTask: Task<ArtifactMatches, Error>?
  private let store: CCState.Store
  private let input = CCState.State<Request?>(nil)
  private let devices: ChatRemoteDevices
  private var closed = false
  private var fileTask: Task<Matches, Error>?

  init(store: CCState.Store, commands: ChatCommands) {
    self.store = store
    devices = commands.remoteDevices
    catalog = commands.artifacts
  }

  lazy var artifacts = Computed<Task<ArtifactMatches, Error>> { [weak self] get, options in
    guard let self, !closed else { throw CancellationError() }
    let request = try get(artifactInput)
    let directory = try request.map { try get($0.directory.value) }
    let signal = options.signal
    let task = Task<ArtifactMatches, Error> { @MainActor [catalog] in
      guard let request, let directory else { return ArtifactMatches(request: nil, values: []) }
      let local = try await directory.value
      try Task.checkCancellation()
      let values = try await Self.searchArtifacts(request, local: local, catalog: catalog)
      try Task.checkCancellation()
      try signal.checkCancellation()
      return ArtifactMatches(request: request, values: values)
    }
    artifactTask = task
    signal.onCancel { task.cancel() }
    return task
  }

  private static func searchArtifacts(
    _ request: ArtifactRequest, local: ArtifactIndex?, catalog: ChatArtifacts
  ) async throws -> [ComposerMentionSuggestion] {
    let results: [ChatArtifacts.Mention]
    if let local {
      var visible: [String: String] = [:]
      for thread in request.threads where !thread.isHidden {
        visible[thread.id] = thread.title
      }
      results = local.mentions(keyword: request.keyword, visibleThreads: visible)
    } else {
      try await Task.sleep(for: .milliseconds(180))
      try Task.checkCancellation()
      results = try await catalog.mentions(keyword: request.keyword)
      try Task.checkCancellation()
    }
    return results.map {
      ComposerMentionSuggestion(
        referenceID: $0.id, title: $0.title, kind: .artifact, detail: $0.sourceChatThread.title)
    }
  }

  lazy var files = Computed<Task<Matches, Error>> { [weak self] get, options in
    guard let self, !closed else { throw CancellationError() }
    let request = try get(input)
    let signal = options.signal
    let task = Task<Matches, Error> { @MainActor [devices] in
      guard let request else { return Matches(request: nil, values: []) }
      let values = try await Self.paths(for: request, devices: devices)
      try Task.checkCancellation()
      try signal.checkCancellation()
      return Matches(request: request, values: values)
    }
    fileTask = task
    signal.onCancel { task.cancel() }
    return task
  }

  private static func paths(for request: Request, devices: ChatRemoteDevices) async throws
    -> [ComposerMentionSuggestion]
  {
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

  func updateArtifacts(_ request: ArtifactRequest?) {
    guard !closed else { return }
    do {
      guard try store.get(artifactInput) != request else { return }
      artifactTask?.cancel()
      try store.set(artifactInput, request)
    } catch {
      preconditionFailure("Cannot update the artifact keyword: \(error)")
    }
  }

  func updateFiles(_ request: Request?) {
    guard !closed else { return }
    do {
      guard try store.get(input) != request else { return }
      fileTask?.cancel()
      try store.set(input, request)
    } catch {
      preconditionFailure("Cannot update the local mention request: \(error)")
    }
  }

  func close() {
    closed = true
    artifactTask?.cancel()
    artifactTask = nil
    fileTask?.cancel()
    fileTask = nil
  }

  isolated deinit {
    artifactTask?.cancel()
    fileTask?.cancel()
  }
}
