import Foundation
import Observation

/// One authorized V3 stream, many persistent host PTYs. Closing this stream is
/// a detach. Only an explicit end request may terminate a shell.
@MainActor @Observable
public final class RemoteTerminal {
  public struct Grid: Equatable, Sendable {
    public let columns: Int
    public let rows: Int
  }

  public enum Display {
    case snapshot(Grid, Data)
    case output(Data)
    case size(Grid)
    case control(Bool)
    case clear
  }

  private struct Event: Decodable {
    let type: String
    let id: String?
    let name: String?
    let bytes: Int?
    let ids: [String]?
    let titles: [String: String]?
    let cols: Int?
    let rows: Int?
    let control: Bool?
    let data: String?

    func grid() throws -> Grid {
      guard let cols, let rows, (2...400).contains(cols), (2...160).contains(rows) else {
        throw ComputerFailure.unsupported
      }
      return Grid(columns: cols, rows: rows)
    }
  }

  private struct Command: Encodable {
    let type: String
    var id: String?
    var name: String?
    var cols: Int?
    var rows: Int?
    var data: String?

    var needsControl: Bool { type == "input" || type == "resize" }
  }

  public let agentName: String?
  public private(set) var ids: [String] = []
  public private(set) var titles: [String: String] = [:]
  public private(set) var current: String?
  public private(set) var controlling = false
  public private(set) var ready = false
  public private(set) var unavailable = false
  public private(set) var busy = false
  public private(set) var finished = false
  public private(set) var recent: [String]
  private let initialSessionId: String?
  private enum SelectionReason { case opening, returning }
  @ObservationIgnored private var nextSelection: SelectionReason? = .opening
  @ObservationIgnored private var requestControl = false
  @ObservationIgnored public var display: ((Display) -> Void)?
  @ObservationIgnored public var synchronize: (@MainActor () async throws -> Void)?
  private let channel: ComputerChannel
  private let disconnected: @Sendable () -> Void
  @ObservationIgnored private var selection: Command?
  @ObservationIgnored private var grid: Grid?
  private static let replayLimit = 8 * 1024 * 1024
  @ObservationIgnored private var replay: Data?
  @ObservationIgnored private var agentReplayBytes: Int?
  @ObservationIgnored private var pending: [(packet: Data, requiresControl: Bool)] = []
  @ObservationIgnored private var sending: Task<Void, Never>?
  @ObservationIgnored private var closed = false

  init(
    channel: ComputerChannel, recent: [String] = [], agentName: String? = nil, sessionId: String? = nil,
    disconnected: @escaping @Sendable () -> Void
  ) {
    self.agentName = agentName
    initialSessionId = sessionId
    self.recent = recent
    self.channel = channel
    self.disconnected = disconnected
  }

  func run() async throws {
    defer { close() }
    if let agentName {
      enqueue(Command(type: "attach", name: agentName))
    } else {
      enqueue(Command(type: "list"))
    }
    while !closed {
      let packet = try await channel.message()
      try Task.checkCancellation()
      try receive(packet)
      try await synchronize?()
    }
  }

  public func close() {
    guard !closed else { return }
    closed = true
    sending?.cancel()
    pending.removeAll()
    clear()
    display = nil
    synchronize = nil
  }

  public func create() {
    guard agentName == nil, ids.count < 16 else { return }
    select(Command(type: "create"), requestControl: true)
  }

  public func attach(_ id: String) {
    attach(id, requestControl: true)
  }

  public func takeControl() {
    guard agentName == nil, let current, !busy, !controlling else { return }
    enqueue(Command(type: "take", id: current))
  }

  public func end(_ id: String) {
    guard agentName == nil, current == id, controlling, !busy else { return }
    revoke()
    busy = true
    enqueue(Command(type: "end", id: id))
  }

  private func attach(_ id: String, requestControl: Bool) {
    guard agentName == nil, ids.contains(id), current != id else { return }
    select(Command(type: "attach", id: id), requestControl: requestControl)
  }

  private func select(_ command: Command, requestControl: Bool) {
    guard !closed, ready, !busy, !finished, nextSelection == nil else { return }
    unavailable = false
    busy = true
    selection = command
    self.requestControl = requestControl
    revoke()
    enqueue(command)
  }

  private func revoke() {
    controlling = false
    pending.removeAll { $0.requiresControl }
    display?(.control(false))
  }

  private func clear() {
    revoke()
    selection = nil
    requestControl = false
    replay = nil
    grid = nil
    current = nil
    busy = false
    display?(.clear)
  }

  func receive(_ data: Data) throws {
    guard !closed else { return }
    let event = try JSONDecoder().decode(Event.self, from: data)
    if let agentName {
      try receiveAgent(event, name: agentName)
      return
    }
    switch event.type {
    case "list":
      guard let list = event.ids, Set(list).count == list.count,
        list.allSatisfy({ UUID(uuidString: $0) != nil })
      else { throw ComputerFailure.unsupported }
      ids = ids.filter(list.contains) + list.filter { !ids.contains($0) }
      titles = event.titles ?? [:]
      ready = true
      recent.removeAll { !list.contains($0) }
      // Lists are also pushed for title changes. Only opening or losing the
      // attached shell should cause a selection, never a background update.
      if let reason = nextSelection {
        nextSelection = nil
        if reason == .opening, let initialSessionId {
          // The requested shell may have ended while the native window opened.
          guard ids.contains(initialSessionId) else {
            unavailable = true
            return
          }
          attach(initialSessionId)
        } else if let id = recent.last ?? ids.first {
          // After shell exit or output lag, respect the host's current controller.
          attach(id, requestControl: reason == .opening)
        } else if reason == .opening {
          create()
        } else {
          finished = true
        }
      }
    case "snapshot":
      guard let id = event.id, UUID(uuidString: id) != nil else {
        throw ComputerFailure.unsupported
      }
      // A refresh for the previous PTY can race an attach.
      if let selection {
        if selection.type == "attach" && selection.id != id { return }
        if selection.type == "create" && current == id { return }
      } else if id != current || (busy && replay == nil) {
        return
      }
      if selection != nil {
        if !ids.contains(id) { ids.append(id) }
        recent.removeAll { $0 == id }
        recent.append(id)
      }
      revoke()
      selection = nil
      current = id
      busy = true
      grid = try event.grid()
      replay = Data()
    case "output":
      guard selection == nil, current != nil else { return }
      try output(event)
    case "control":
      guard selection == nil, current != nil, let grid else { return }
      guard let control = event.control else { throw ComputerFailure.unsupported }
      if let replay {
        display?(.snapshot(grid, replay))
        self.replay = nil
        busy = false
      }
      guard !busy else { return }
      // Ask once after replay. Later revocations belong to another viewer.
      let shouldTake = requestControl
      requestControl = false
      if control {
        controlling = true
        display?(.control(true))
      } else {
        revoke()
        display?(.size(grid))
        if shouldTake { takeControl() }
      }
    case "size":
      guard selection == nil, current != nil else { return }
      let size = try event.grid()
      grid = size
      if !controlling { display?(.size(size)) }
    case "detached", "ended", "unavailable":
      if event.type != "unavailable" {
        guard selection == nil, let current, event.type == "detached" || event.id == current
        else { return }
        nextSelection = .returning
      }
      unavailable = event.type == "unavailable"
      clear()
      ready = false
      enqueue(Command(type: "list"))
    default: throw ComputerFailure.unsupported
    }
  }

  // An Agent stream has a single named session and a shared writer. A new
  // snapshot replaces the viewer ID, including when leaving the alternate screen.
  private func receiveAgent(_ event: Event, name: String) throws {
    switch event.type {
    case "snapshot":
      guard event.name == name, let id = event.id, UUID(uuidString: id) != nil,
        let bytes = event.bytes, (0...Self.replayLimit).contains(bytes)
      else { throw ComputerFailure.unsupported }
      revoke()
      current = id
      grid = try event.grid()
      replay = Data()
      agentReplayBytes = bytes
      busy = true
    case "output":
      guard current != nil else { throw ComputerFailure.unsupported }
      try output(event)
    case "size":
      guard controlling else { throw ComputerFailure.unsupported }
      let size = try event.grid()
      if size != grid {
        grid = size
        display?(.size(size))
      }
    case "unavailable", "detached":
      throw ComputerFailure.agentUnavailable
    default: throw ComputerFailure.unsupported
    }
    // Unlike a shell there is no control frame to mark the end of replay.
    if let replay, let grid, let agentReplayBytes {
      guard replay.count <= agentReplayBytes else { throw ComputerFailure.unsupported }
      guard replay.count == agentReplayBytes else { return }
      self.replay = nil
      self.agentReplayBytes = nil
      display?(.snapshot(grid, replay))
      ready = true
      busy = false
      controlling = true
      display?(.control(true))
    }
  }

  private func output(_ event: Event) throws {
    guard let value = event.data, let bytes = Data(base64Encoded: value) else {
      throw ComputerFailure.unsupported
    }
    if let count = replay?.count {
      guard count + bytes.count <= Self.replayLimit else { throw ComputerFailure.unsupported }
      replay?.append(bytes)
    } else if !busy {
      display?(.output(bytes))
    }
  }

  public func resize(columns: Int, rows: Int) {
    guard controlling, let current, columns > 0, rows > 0 else { return }
    let next = Grid(columns: min(400, max(2, columns)), rows: min(160, max(2, rows)))
    guard next != grid else { return }
    grid = next
    enqueue(Command(type: "resize", id: current, cols: next.columns, rows: next.rows))
  }

  public func input(_ data: Data) {
    guard controlling, let current, let text = String(data: data, encoding: .utf8) else { return }
    // Even six-byte JSON escapes must fit inside a 64 KiB frame.
    var part = ""
    for scalar in text.unicodeScalars {
      if part.utf8.count + scalar.utf8.count > 8192 {
        enqueue(Command(type: "input", id: current, data: part))
        if closed { return }
        part = ""
      }
      part.unicodeScalars.append(scalar)
    }
    if !part.isEmpty { enqueue(Command(type: "input", id: current, data: part)) }
  }

  private func enqueue(_ request: Command) {
    guard !closed else { return }
    guard let packet = try? ComputerChannel.packet(request), pending.count < 512,
      pending.reduce(packet.count, { $0 + $1.packet.count }) <= 1_048_576
    else {
      close()
      disconnected()
      return
    }
    pending.append((packet, request.needsControl))
    guard sending == nil else { return }
    sending = Task { [weak self] in await self?.drain() }
  }

  func flush() async { await sending?.value }

  private func drain() async {
    defer { sending = nil }
    do {
      while !closed, !pending.isEmpty {
        try await channel.send(pending.removeFirst().packet)
      }
    } catch {
      if !closed {
        close()
        disconnected()
      }
    }
  }
}
