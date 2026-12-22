import Foundation
import Observation

/// Main-actor input events and frame acknowledgements share one ordered writer.
/// Only adjacent unsent motion may be combined across a slow network write.
@MainActor @Observable
final class ComputerDesktopInput {
  enum DisplayChange: Sendable {
    case unchanged, paused, start
  }

  private enum Packet {
    case acknowledgement
    case command(Data)
    case release(Data)
    case input(Data)
    case move(Data)
    case scroll(Data, Int, Int)

    var bytes: Data {
      switch self {
      case .acknowledgement: return Data([0])
      case .command(let data), .release(let data), .input(let data), .move(let data): return data
      case .scroll(let position, let dx, let dy):
        var result = Data([5]) + position
        result.appendInteger(Int16(dx))
        result.appendInteger(Int16(dy))
        return result
      }
    }
  }

  private var format: DesktopFormat
  private(set) var displays: ComputerDisplays?
  private var pending: (id: Int, selection: Int)?
  private(set) var hasVideo = false
  var awaitingSelection: Bool { pending != nil }
  var selected: ComputerDisplays.Monitor? {
    guard let pending else { return displays?.current }
    return displays?.displays.first { $0.id == pending.id }
  }

  private let write: @Sendable (Data) async throws -> Void
  private let disconnected: () -> Void
  @ObservationIgnored private var queue: [Packet] = []
  @ObservationIgnored private var sending: Task<Void, Never>?
  private var closed = false
  @ObservationIgnored private var dragging = false
  @ObservationIgnored private var remainder = CGSize.zero
  private(set) var controlling: Bool
  @ObservationIgnored private(set) var position = CGPoint(x: 0.5, y: 0.5)

  init(
    format: DesktopFormat, watching: Bool,
    write: @escaping @Sendable (Data) async throws -> Void, disconnected: @escaping () -> Void
  ) {
    self.format = format
    controlling = !watching
    self.write = write
    self.disconnected = disconnected
  }

  func control(_ enabled: Bool) {
    guard !closed, enabled != controlling else { return }
    if enabled && displays != nil && !hasVideo { return }
    controlling = enabled
    if !enabled {
      // Never replay input from an earlier control period, even on a quick resume.
      queue.removeAll {
        switch $0 {
        case .acknowledgement, .release, .command: false
        default: true
        }
      }
      endDrag()
      remainder = .zero
    }
  }

  private func command(_ kind: UInt8, _ value: Int) {
    var bytes = Data([kind])
    bytes.appendInteger(UInt32(value))
    enqueue(.command(bytes))
  }

  func select(_ id: Int) -> Bool {
    guard let displays, id != selected?.id, displays.displays.contains(where: { $0.id == id })
    else { return false }
    control(false)
    hasVideo = false
    pending = (id, (pending?.selection ?? displays.selection) + 1)
    command(4, id)
    return true
  }

  /// The menu follows the latest request. Only its reply can replace the capture.
  func configure(_ next: ComputerDisplays) throws -> DisplayChange {
    let selection = pending?.selection ?? displays?.selection ?? 0
    guard next.selection <= selection else { throw ComputerConnectionFailure.invalidVideo }
    if next.selection < selection { return .unchanged }
    if let old = displays, old.epoch == next.epoch {
      guard old.active == next.active, old.width == next.width, old.height == next.height,
        old.selection == next.selection
      else { throw ComputerConnectionFailure.invalidVideo }
      displays = next
      return .unchanged
    }
    control(false)
    hasVideo = false
    pending = nil
    displays = next
    guard next.active != 0 else { return .paused }
    position = CGPoint(x: 0.5, y: 0.5)
    format = DesktopFormat(
      width: next.width, height: next.height, codec: format.codec,
      pixelScroll: format.pixelScroll)
    command(6, next.epoch)
    return .start
  }

  func present(control enabled: Bool) -> Bool {
    guard !closed, !hasVideo, pending == nil, displays?.active != 0 else { return false }
    hasVideo = true
    control(enabled)
    return true
  }

  func close() {
    closed = true
    controlling = false
    queue.removeAll()
    sending?.cancel()
    sending = nil
  }

  func acknowledge() { enqueue(.acknowledgement) }

  func flush() async {
    await sending?.value
  }

  private func enqueue(_ packet: Packet) {
    guard !closed else { return }
    switch (queue.last, packet) {
    case (.move, .move):
      queue[queue.count - 1] = packet
      return
    case (.scroll(_, let x, let y), .scroll(let location, let dx, let dy))
    where Int16(exactly: x + dx) != nil && Int16(exactly: y + dy) != nil:
      queue[queue.count - 1] = .scroll(location, x + dx, y + dy)
      return
    default: break
    }
    guard queue.count < 128 else {
      close()
      disconnected()
      return
    }
    queue.append(packet)
    guard sending == nil else { return }
    sending = Task { [weak self] in await self?.drain() }
  }

  private func drain() async {
    defer { sending = nil }
    do {
      while !queue.isEmpty {
        let packet = queue.removeFirst()
        try await write(packet.bytes)
        try Task.checkCancellation()
      }
    } catch {
      if !closed { disconnected() }
    }
  }

  private var pixels: Data {
    var data = Data()
    data.appendInteger(UInt16(min(format.width - 1, Int(position.x * CGFloat(format.width)))))
    data.appendInteger(UInt16(min(format.height - 1, Int(position.y * CGFloat(format.height)))))
    return data
  }

  private func pointer(_ mask: UInt8) -> Data { Data([3, mask]) + pixels }

  func move(to point: CGPoint) {
    guard point.x.isFinite, point.y.isFinite else { return }
    position = CGPoint(x: min(1, max(0, point.x)), y: min(1, max(0, point.y)))
    if controlling { enqueue(.move(pointer(dragging ? 1 : 0))) }
  }

  func beginDrag(at point: CGPoint) {
    guard controlling else { return }
    move(to: point)
    dragging = true
    enqueue(.input(pointer(1)))
  }

  func endDrag() {
    guard dragging else { return }
    dragging = false
    enqueue(.release(pointer(0)))
  }

  func click(secondary: Bool) {
    pulse(secondary ? 4 : 1)
  }

  private func pulse(_ mask: UInt8) {
    guard controlling, !dragging else { return }
    enqueue(.input(pointer(mask) + pointer(0)))
  }

  func scroll(_ delta: CGSize) {
    guard controlling, !dragging, delta.width.isFinite, delta.height.isFinite else { return }
    let x = max(-32767, min(32767, delta.width + remainder.width))
    let y = max(-32767, min(32767, delta.height + remainder.height))
    let dx = Int(x)
    let dy = Int(y)
    remainder = CGSize(width: x - CGFloat(dx), height: y - CGFloat(dy))
    guard dx != 0 || dy != 0 else { return }
    if format.pixelScroll {
      enqueue(.scroll(pixels, dx, dy))
    } else {
      let vertical: UInt8 = dy < 0 ? 8 : (dy > 0 ? 16 : 0)
      let horizontal: UInt8 = dx < 0 ? 32 : (dx > 0 ? 64 : 0)
      pulse(vertical | horizontal)
    }
  }

  func key(_ name: String) {
    let symbols: [String: UInt32] = [
      "Backspace": 0xff08, "Tab": 0xff09, "Enter": 0xff0d, "Escape": 0xff1b,
      "ArrowLeft": 0xff51, "ArrowUp": 0xff52, "ArrowRight": 0xff53, "ArrowDown": 0xff54
    ]
    guard controlling, let symbol = symbols[name] else { return }
    var data = Data()
    data.appendStroke(symbol)
    enqueue(.input(data))
  }

  func text(_ text: String) {
    guard controlling else { return }
    var batch = Data()
    for scalar in text.unicodeScalars {
      let code = scalar.value
      switch code {
      case 8, 127: batch.appendStroke(0xff08)
      case 9: batch.appendStroke(0xff09)
      case 10, 13: batch.appendStroke(0xff0d)
      case 27: batch.appendStroke(0xff1b)
      case 0...255: batch.appendStroke(code)
      default: batch.appendStroke(0x0100_0000 | code)
      }
      if batch.count >= 256 * 12 {
        enqueue(.input(batch))
        if closed { return }
        batch = Data()
      }
    }
    if !batch.isEmpty { enqueue(.input(batch)) }
  }
}

extension Data {
  fileprivate mutating func appendInteger(_ value: some FixedWidthInteger) {
    Swift.withUnsafeBytes(of: value.bigEndian) { append(contentsOf: $0) }
  }

  fileprivate mutating func appendStroke(_ symbol: UInt32) {
    for down: UInt8 in [1, 0] {
      append(contentsOf: [2, down])
      appendInteger(symbol)
    }
  }
}
