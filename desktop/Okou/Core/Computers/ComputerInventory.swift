import Foundation
import Observation

/// Owns the two independent reads on the Computers tab. Viewer sessions outlive this inventory.
@MainActor @Observable
public final class ComputerInventory {
  public private(set) var computers: [RemoteComputer] = []
  public private(set) var presence: [String: ComputerPresence] = [:]
  public private(set) var failed = false
  public var selection: String? {
    didSet { updateChecks() }
  }
  public var loading: Bool { reading || checking }

  private var reading = false
  private var checking = false
  private var query = ""
  private var filter: ComputerDirectory.Filter = .all
  private var rows: Set<String> = []
  private var localHost: String?
  private var client: ComputerClient?
  private var directoryTask: Task<Void, Never>?
  private var presenceTask: Task<Void, Never>?
  private var targetIDs: Set<String> = []
  private var nextCheck: [String: ContinuousClock.Instant] = [:]
  private var accessSequence = 0
  private var recent: [String: Int] = [:]
  private var desktopQualities: [String: DesktopQuality] = [:]
  private var pending = false
  private var ready = false

  public init() {}

  public func desktopQuality(for computer: RemoteComputer) -> DesktopQuality {
    desktopQualities[computer.id] ?? .fullHD
  }

  public func rememberDesktopQuality(_ quality: DesktopQuality, for computer: RemoteComputer) {
    desktopQualities[computer.id] = quality == .fullHD ? nil : quality
  }

  public func start(_ client: ComputerClient, excluding host: String?) {
    stop()
    if let host { localHost = host }
    self.client = client
    reload()
  }

  public func stop() {
    directoryTask?.cancel()
    directoryTask = nil
    presenceTask?.cancel()
    presenceTask = nil
    client = nil
    pending = false
    ready = false
    reading = false
    checking = false
    targetIDs = []
    nextCheck = [:]
    presence = [:]
  }

  /// A successful interactive grant takes effect before the next directory read.
  public func recordAccess(to id: String) {
    accessSequence += 1
    recent[id] = accessSequence
    computers = ordered(computers)
  }

  private func ordered(_ list: [RemoteComputer]) -> [RemoteComputer] {
    let recent = recent
    return list.sorted { left, right in
      if left.shared != right.shared { return !left.shared }
      let first = recent[left.id] ?? 0
      let second = recent[right.id] ?? 0
      if first != second { return first > second }
      if left.lastAccessedAt != right.lastAccessedAt {
        return (left.lastAccessedAt ?? .distantPast) > (right.lastAccessedAt ?? .distantPast)
      }
      let names = left.name.localizedStandardCompare(right.name)
      return names == .orderedSame ? left.id < right.id : names == .orderedAscending
    }
  }

  /// Serialize notifications with the initial snapshot, including any arriving during HTTP.
  public func reload() {
    guard let client else { return }
    if reading {
      pending = true
      return
    }
    reading = true
    directoryTask = Task {
      repeat {
        pending = false
        do {
          let accessAtStart = accessSequence
          let devices = try await client.computers(excluding: localHost)
          guard !Task.isCancelled else { return }
          // The response can only supersede grants that preceded this request.
          recent = recent.filter { $0.value > accessAtStart }
          let list = ordered(devices)
          failed = false
          computers = list
          if !list.contains(where: { $0.id == selection }) {
            selection = ComputerDirectory(list, presence: presence, query: "").selected(nil)?.id
          }
          let owned = Set(list.filter { !$0.shared }.map { $0.connection.id })
          presence = presence.filter { owned.contains($0.key) }
          nextCheck = nextCheck.filter { owned.contains($0.key) }
          ready = true
          updateChecks()
        } catch {
          guard !Task.isCancelled else { return }
          failed = true
        }
      } while pending
      reading = false
    }
  }

  public func display(query: String, filter: ComputerDirectory.Filter, rows: Set<String>) {
    self.query = query
    self.filter = filter
    self.rows = rows
    updateChecks()
  }

  private func updateChecks() {
    guard ready, let client else { return }
    // Status filters need every search match, including those outside the viewport.
    // The selected computer stays active even if a filter or search hides its row.
    let targets: Set<String>
    switch filter {
    case .all: targets = rows
    case .shared: targets = []
    case .online, .offline, .unknown:
      let matches = ComputerDirectory(computers, presence: presence, query: query)
      targets = Set(matches.computers.map(\.id))
    }
    let requested = computers.filter {
      !$0.shared && ($0.id == selection || targets.contains($0.id))
    }
    let ids = Set(requested.map { $0.connection.id })
    guard ids != targetIDs else { return }
    targetIDs = ids
    presenceTask?.cancel()
    checking = ids.contains { nextCheck[$0] == nil }
    guard !ids.isEmpty else { return }
    presenceTask = Task {
      // A search edit or scroll can expose several rows in the same layout pass.
      do { try await Task.sleep(for: .milliseconds(150)) } catch { return }
      while !Task.isCancelled {
        let now = ContinuousClock.now
        let due = requested.filter { (nextCheck[$0.connection.id] ?? now) <= now }
        if !due.isEmpty {
          checking = true
          await check(due, client: client)
          guard !Task.isCancelled else { return }
        }
        checking = false
        guard let next = ids.compactMap({ nextCheck[$0] }).min() else { return }
        do { try await Task.sleep(until: next) } catch { return }
      }
    }
  }

  private func check(_ due: [RemoteComputer], client: ComputerClient) async {
    await withTaskGroup(of: (String, ComputerPresence?).self) { group in
      var remaining = due.makeIterator()
      func checkNext() {
        guard !Task.isCancelled, let computer = remaining.next() else { return }
        group.addTask { (computer.connection.id, try? await client.presence(computer)) }
      }
      for _ in 0..<4 { checkNext() }
      for await (id, state) in group {
        guard !Task.isCancelled else { return }
        presence[id] = state
        nextCheck[id] = .now.advanced(by: .seconds(45))
        checkNext()
      }
    }
  }
}
