import Foundation

/// A single authorized V3 terminal stream can switch between multiple persistent PTYs.
/// Only a control message from the host enables input, including terminal query replies.
@MainActor
final class ComputerTerminalSession {
  struct Grid: Equatable, Sendable {
    let columns: Int
    let rows: Int
  }

  enum Display {
    case snapshot(Grid, Data)
    case output(Data)
    case size(Grid)
    case control(Bool)
    case clear
  }

  private struct Event: Decodable {
    let type: String
    let id: String?
    let ids: [String]?
    let titles: [String: String]?
    let cols: Int?
    let rows: Int?
    let control: Bool?
    let data: String?

    func grid() throws -> Grid {
      guard let cols, let rows, (2...400).contains(cols), (2...160).contains(rows) else {
        throw ComputerConnectionFailure.unsupported
      }
      return Grid(columns: cols, rows: rows)
    }
  }

  private struct Command: Encodable {
    let type: String
    var id: String?
    var cols: Int?
    var rows: Int?
    var data: String?
  }

  private let write: @Sendable (Data) async throws -> Void
  private let update: (ComputerFrame) -> Void
  private let display: (Display) -> Void
  private var frame = ComputerFrame()
  private var firstList = true
  private let resume: String
  private var selection: Command?
  private var snapshot: Grid?
  private var replay = Data()
  private var grid: Grid?
  private var pending: [(packet: Data, requiresControl: Bool)] = []
  private var sending: Task<Void, Never>?
  private var closed = false

  init(
    resume: String, write: @escaping @Sendable (Data) async throws -> Void,
    update: @escaping (ComputerFrame) -> Void,
    display: @escaping (Display) -> Void
  ) {
    self.resume = resume
    self.write = write
    self.update = update
    self.display = display
  }

  func start() { enqueue(Command(type: "list")) }

  func close() {
    closed = true
    sending?.cancel()
    sending = nil
    pending.removeAll()
    replay = Data()
    display(.clear)
  }

  func send(_ action: String, _ id: String) {
    guard !closed, selection == nil, snapshot == nil else { return }
    switch action {
    case "create": select(Command(type: action))
    case "attach" where frame.ids.contains(id):
      select(Command(type: action, id: id))
    case "take", "end":
      guard !id.isEmpty, id == frame.current else { return }
      enqueue(Command(type: action, id: id))
    case "list": start()
    default: break
    }
  }

  private func select(_ request: Command) {
    selection = request
    revoke()
    update(frame)
    enqueue(request)
  }

  private func revoke() {
    frame.control = false
    pending.removeAll { $0.requiresControl }
    display(.control(false))
  }

  func receive(_ data: Data) throws {
    guard !closed else { return }
    let event = try JSONDecoder().decode(Event.self, from: data)
    switch event.type {
    case "list":
      try list(event)
    case "snapshot":
      try beginSnapshot(event)
    case "output":
      try appendOutput(event)
      return
    case "size":
      guard selection == nil, !frame.current.isEmpty else { return }
      let size = try event.grid()
      grid = size
      if !frame.control { display(.size(size)) }
      return
    case "control":
      try applyControl(event)
    case "detached":
      guard selection == nil else { return }
      revoke()
      snapshot = nil
      replay = Data()
      frame.current = ""
      frame.phase = "ready"
      display(.clear)
      start()
    case "ended": start()
    case "unavailable": frame.phase = "unavailable"
    default: throw ComputerConnectionFailure.unsupported
    }
    if !closed { update(frame) }
  }

  private func beginSnapshot(_ event: Event) throws {
    guard let id = event.id, UUID(uuidString: id) != nil else {
      throw ComputerConnectionFailure.unsupported
    }
    // A refresh of the previous shell may already be in flight during a switch.
    if let selection {
      if selection.type == "attach" && selection.id != id { return }
      if selection.type == "create" && frame.current == id { return }
    }
    selection = nil
    revoke()
    frame.current = id
    snapshot = try event.grid()
    grid = snapshot
    replay = Data()
  }

  private func appendOutput(_ event: Event) throws {
    guard selection == nil, !frame.current.isEmpty else { return }
    guard let value = event.data, let bytes = Data(base64Encoded: value) else {
      throw ComputerConnectionFailure.unsupported
    }
    if snapshot != nil {
      // A 400 x 160 grid can contain individually styled, multi-byte cells.
      guard replay.count + bytes.count <= 8 * 1024 * 1024 else {
        throw ComputerConnectionFailure.unsupported
      }
      replay.append(bytes)
    } else {
      display(.output(bytes))
    }
  }

  private func applyControl(_ event: Event) throws {
    guard selection == nil, !frame.current.isEmpty else { return }
    guard let control = event.control else { throw ComputerConnectionFailure.unsupported }
    if let snapshot {
      display(.snapshot(snapshot, replay))
      replay = Data()
      self.snapshot = nil
      frame.phase = "ready"
      if !frame.ids.contains(frame.current) { start() }
    }
    if control {
      frame.control = true
      display(.control(true))
    } else {
      revoke()
      if let grid { display(.size(grid)) }
    }
  }

  private func list(_ event: Event) throws {
    guard let ids = event.ids, ids.allSatisfy({ UUID(uuidString: $0) != nil }) else {
      throw ComputerConnectionFailure.unsupported
    }
    frame.ids = frame.ids.filter(ids.contains) + ids.filter { !frame.ids.contains($0) }
    frame.titles = event.titles ?? [:]
    guard firstList else { return }
    firstList = false
    frame.phase = "ready"
    if ids.contains(resume) {
      send("attach", resume)
    } else if ids.isEmpty {
      send("create", "")
    } else if ids.count == 1, let id = ids.first {
      send("attach", id)
    }
  }

  func resize(columns: Int, rows: Int) {
    guard frame.canType, !closed, columns > 0, rows > 0 else { return }
    let next = Grid(columns: min(400, max(2, columns)), rows: min(160, max(2, rows)))
    guard next != grid else { return }
    grid = next
    enqueue(Command(type: "resize", id: frame.current, cols: next.columns, rows: next.rows))
  }

  func input(_ data: Data) {
    guard frame.canType, !closed, let text = String(data: data, encoding: .utf8) else { return }
    // Split on scalar boundaries. Even six-byte JSON escapes fit the 64 KiB frame.
    var part = ""
    for scalar in text.unicodeScalars {
      if part.utf8.count + scalar.utf8.count > 8192 {
        enqueue(Command(type: "input", id: frame.current, data: part))
        if closed { return }
        part = ""
      }
      part.unicodeScalars.append(scalar)
    }
    if !part.isEmpty { enqueue(Command(type: "input", id: frame.current, data: part)) }
  }

  private func enqueue(_ request: Command) {
    guard !closed else { return }
    guard let packet = try? ComputerChannel.packet(request),
      pending.count < 512, pending.reduce(packet.count, { $0 + $1.packet.count }) <= 1_048_576
    else {
      disconnect()
      return
    }
    pending.append((packet, request.type == "input" || request.type == "resize"))
    guard sending == nil else { return }
    sending = Task { [weak self] in await self?.drain() }
  }

  func flush() async { await sending?.value }

  private func drain() async {
    defer { sending = nil }
    do {
      while !closed, !pending.isEmpty {
        let next = pending.removeFirst()
        try await write(next.packet)
      }
    } catch {
      if !closed { disconnect() }
    }
  }

  private func disconnect() {
    close()
    update(ComputerFrame(phase: "disconnected"))
  }
}

/// A surface reports its proposed size immediately. Only the IO callback
/// confirms that Ghostty has actually reflowed the grid that parses output.
@MainActor
final class ComputerTerminalGrid {
  typealias Size = ComputerTerminalSession.Grid
  private(set) var applied: Size?
  private let reports = AsyncStream<Size>.makeStream(bufferingPolicy: .bufferingNewest(1))

  func confirm(_ size: Size) {
    applied = size
    reports.continuation.yield(size)
  }

  func finish() { reports.continuation.finish() }

  func wait(for size: Size) async throws {
    guard applied != size else { return }
    let stream = reports.stream
    try await withThrowingTaskGroup(of: Void.self) { group in
      group.addTask {
        for await reported in stream where reported == size { return }
        throw CancellationError()
      }
      group.addTask {
        try await Task.sleep(for: .seconds(5))
        throw ComputerConnectionFailure.disconnected
      }
      defer { group.cancelAll() }
      _ = try await group.next()
    }
  }
}
