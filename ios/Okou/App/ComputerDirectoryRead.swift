import CCState
import ChatData
import Foundation

/// A directory evaluation owns the checks for that exact membership. Only
/// consumers of the computer screen (or a session) need to resolve presence.
@MainActor
final class ComputerDirectoryRead {
  let directory: ChatComputerDirectory
  let mine: [ComputerRead]
  let shared: [ComputerRead]

  private let accessAtReadStart: Int

  init(
    devices: [ChatRemoteDevice], service: ChatRemoteDevices, tasks: LifecycleTasks,
    accessAtReadStart: Int
  ) {
    self.accessAtReadStart = accessAtReadStart
    let directory = ChatComputerDirectory(devices: devices)
    self.directory = directory
    let queue = ComputerCheckQueue(service: service, tasks: tasks)
    mine = directory.mine.map { ComputerRead(computer: $0, queue: queue) }
    shared = directory.shared.map { ComputerRead(computer: $0, queue: queue) }
  }

  func ordered(_ entries: [ComputerRead], recent: [UUID: Int]) -> [ComputerRead] {
    entries.sorted { left, right in
      let a = left.computer.device
      let b = right.computer.device
      // A retained list keeps its local order until its replacement arrives.
      let first = max(recent[a.id] ?? 0, accessAtReadStart)
      let second = max(recent[b.id] ?? 0, accessAtReadStart)
      if first != second { return first > second }
      if a.lastAccessedAt != b.lastAccessedAt {
        return (a.lastAccessedAt ?? .distantPast) > (b.lastAccessedAt ?? .distantPast)
      }
      let names = a.displayName.localizedStandardCompare(b.displayName)
      return names == .orderedSame ? a.id.uuidString < b.id.uuidString : names == .orderedAscending
    }
  }

  func entry(_ id: UUID) -> ComputerRead? {
    mine.first { $0.id == id } ?? shared.first { $0.id == id }
  }
}

@MainActor
final class ComputerRead: Identifiable {
  nonisolated let computer: ChatComputer
  nonisolated var id: UUID { computer.id }
  let value: Computed<Task<ChatComputer, Error>>
  let retry: Command<Void, Void>
  private let revision = CCState.State(0)
  private let queue: ComputerCheckQueue

  fileprivate init(computer: ChatComputer, queue: ComputerCheckQueue) {
    self.computer = computer
    self.queue = queue
    let revision = revision
    retry = Command { context in
      try context.set(revision, update: { $0 + 1 })
    }
    value = Computed { get, options in
      let attempt = try get(revision)
      let signal = options.signal
      let task = Task.immediate { @MainActor in
        try signal.checkCancellation()
        let result = try await queue.check(computer, first: attempt > 0)
        try Task.checkCancellation()
        try signal.checkCancellation()
        return result
      }
      signal.onCancel { task.cancel() }
      queue.tasks.track(task)
      return task
    }
  }

  func prioritize() {
    queue.prioritize(id)
  }
}

/// Four requests at most. A tap promotes a queued check without restarting
/// one that already owns a slot. A cancelled waiter never takes a new slot.
@MainActor
private final class ComputerCheckQueue {
  private final class Waiter {
    let id: UUID
    let ready = AsyncStream<Void>.makeStream()
    init(id: UUID) { self.id = id }
  }

  let tasks: LifecycleTasks
  private let service: ChatRemoteDevices
  private var available = 4
  private var waiting: [Waiter] = []

  init(service: ChatRemoteDevices, tasks: LifecycleTasks) {
    self.service = service
    self.tasks = tasks
  }

  func prioritize(_ id: UUID) {
    guard let index = waiting.firstIndex(where: { $0.id == id }) else { return }
    let next = waiting.remove(at: index)
    waiting.insert(next, at: 0)
  }

  func check(_ computer: ChatComputer, first: Bool) async throws -> ChatComputer {
    try Task.checkCancellation()
    guard !computer.shared, computer.connection != nil else { return computer }
    if available > 0 {
      available -= 1
    } else {
      let waiter = Waiter(id: computer.id)
      if first { waiting.insert(waiter, at: 0) } else { waiting.append(waiter) }
      for await _ in waiter.ready.stream { break }
      // A handoff removes the waiter before waking it. If still queued,
      // cancellation woke us and there is no permit to return.
      if let index = waiting.firstIndex(where: { $0 === waiter }) {
        waiting.remove(at: index)
        throw CancellationError()
      }
    }
    defer {
      if waiting.isEmpty {
        available += 1
      } else {
        waiting.removeFirst().ready.continuation.finish()
      }
    }
    try Task.checkCancellation()
    return try await service.checkComputer(computer)
  }
}

/// Kept separate from ComputerDirectoryRead, which authorizes interactive surfaces.
@MainActor
final class SavedComputerDirectory {
  private let sync: ChatSync
  private let features: WorkspaceFeatureSwitches
  private let switches: Computed<Task<SidebarFeatureSwitches, Error>>
  private let graph: CCState.Store
  private let lifecycleTasks: LifecycleTasks
  private let rows = CCState.State([SavedComputer]())
  private var read: Task<Void, Never>?
  let value: Computed<[SavedComputer]>

  init(
    sync: ChatSync, features: WorkspaceFeatureSwitches,
    switches: Computed<Task<SidebarFeatureSwitches, Error>>, graph: CCState.Store,
    lifecycleTasks: LifecycleTasks
  ) {
    self.sync = sync
    self.features = features
    self.switches = switches
    self.graph = graph
    self.lifecycleTasks = lifecycleTasks
    let rows = rows
    value = Computed { get in
      guard try get(features.confirmedValue).switches?.isEnabled("remoteDeviceLocalSync") == true
      else { return [] }
      return try get(rows)
    }
  }

  func refresh() {
    read?.cancel()
    let task = Task { @MainActor [weak self] in
      guard let self else { return }
      do {
        let enabled = try await features.available(whileRefreshing: graph.get(switches))
        try Task.checkCancellation()
        guard enabled.isEnabled("remoteDeviceLocalSync") else {
          try graph.set(rows, [])
          return
        }
        let saved = try await sync.cachedComputers()
        try Task.checkCancellation()
        try graph.set(rows, saved)
        let current = try await sync.refreshComputers()
        try Task.checkCancellation()
        try graph.set(rows, current)
      } catch {
        guard !Task.isCancelled else { return }
        if let status = (error as? APIClientError)?.statusCode, [401, 403, 404].contains(status) {
          try? graph.set(rows, [])
          try? await sync.forgetComputers()
        }
      }
    }
    read = task
    lifecycleTasks.track(task)
  }

  func close() {
    read?.cancel()
    read = nil
  }
}
