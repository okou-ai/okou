import Foundation
import Observation

/// An explicit transfer, never a background mirror. A separate QUIC stream is
/// bound to a live desktop grant and lives only while the viewer has control.
@MainActor @Observable
final class ComputerClipboard {
  enum Item: Equatable, Sendable {
    case text(String)
    case image(Data)

    init?(text: String) {
      guard !text.isEmpty, text.utf8.count <= 1 << 20 else { return nil }
      self = .text(text)
    }

    init?(png: Data) {
      guard png.count <= 16 << 20, png.starts(with: [137, 80, 78, 71, 13, 10, 26, 10]) else {
        return nil
      }
      self = .image(png)
    }

    fileprivate var packet: Data {
      let kind: UInt8
      let body: Data
      switch self {
      case .text(let text):
        kind = 1
        body = Data(text.utf8)
      case .image(let png):
        kind = 2
        body = png
      }
      return Data([kind]) + withUnsafeBytes(of: UInt32(body.count).bigEndian) { Data($0) } + body
    }
  }

  enum Status { case connecting, ready, sending, sent, failed, unavailable }

  private(set) var remote: Item?
  private(set) var status = Status.unavailable
  var ready: Bool { status == .ready || status == .failed || status == .sent }

  struct Pipe: Sendable {
    let channel: ComputerChannel
    let authorize: @Sendable () async throws -> Void
    let stop: @Sendable () async -> Void
  }

  private let connect: @Sendable () async throws -> Pipe
  @ObservationIgnored private var channel: ComputerChannel?
  @ObservationIgnored private var reader: Task<Void, Never>?
  @ObservationIgnored private var writer: Task<Void, Never>?

  init(connect: @escaping @Sendable () async throws -> Pipe) {
    self.connect = connect
  }

  func start() {
    guard reader == nil else { return }
    status = .connecting
    reader = Task { [weak self, connect] in
      do {
        let pipe = try await connect()
        try await withTaskCancellationHandler {
          try await ComputerTunnel.handshake(abort: pipe.stop, perform: pipe.authorize)
          try Task.checkCancellation()
          self?.channel = pipe.channel
          while !Task.isCancelled {
            let (kind, body) = try await pipe.channel.clipboardMessage()
            try Task.checkCancellation()
            try self?.receive(kind, body)
          }
        } onCancel: {
          // Interrupt the sibling stream only. Video must keep playing.
          Task { await pipe.stop() }
        }
      } catch {
        if !Task.isCancelled { self?.close() }
      }
    }
  }

  func close() {
    reader?.cancel()
    reader = nil
    writer?.cancel()
    writer = nil
    channel = nil
    remote = nil
    status = .unavailable
  }

  func clearReceipt() {
    if status == .sent || status == .failed { status = .ready }
  }

  func send(_ item: Item) {
    guard ready, let channel else { return }
    switch item {
    case .text(let text): guard Item(text: text) != nil else { return }
    case .image(let png): guard Item(png: png) != nil else { return }
    }
    writer?.cancel()
    status = .sending
    writer = Task { [weak self] in
      do {
        try Task.checkCancellation()
        try await channel.write(item.packet)
        try await Task.sleep(for: .seconds(20))
        try Task.checkCancellation()
        // A lost acknowledgement has unknown outcome. Never replay.
        self?.close()
      } catch {
        if !Task.isCancelled { self?.close() }
      }
    }
  }

  func receive(_ kind: UInt8, _ data: Data) throws {
    switch kind {
    case 1:
      guard let text = String(data: data, encoding: .utf8), let item = Item(text: text) else {
        throw ComputerConnectionFailure.unsupported
      }
      remote = item
    case 2:
      guard let item = Item(png: data) else { throw ComputerConnectionFailure.unsupported }
      remote = item
    case 3, 8:
      remote = nil
      if status == .sent { status = .ready }
    case 6, 7:
      // Locking can suspend the stream before the host rejects an in-flight copy.
      // Keep listening for the next unlock without resurrecting the old item.
      if status == .unavailable && kind == 7 { return }
      guard status == .sending else { throw ComputerConnectionFailure.unsupported }
      writer?.cancel()
      writer = nil
      status = kind == 6 ? .sent : .failed
      if kind == 6 { remote = nil }
    case 9, 11:
      if status == .connecting || status == .unavailable { status = .ready }
    case 10, 12:
      remote = nil
      status = .unavailable
      writer?.cancel()
      writer = nil
    default: throw ComputerConnectionFailure.unsupported
    }
  }
}

extension ComputerChannel {
  func clipboardMessage() async throws -> (UInt8, Data) {
    let header = try await read(5)
    guard header.count == 5 else { throw ComputerConnectionFailure.unsupported }
    let size = header.dropFirst().reduce(0) { $0 << 8 | Int($1) }
    let limit: ClosedRange<Int>
    switch header[0] {
    case 1: limit = 1...(1 << 20)
    case 2: limit = 8...(16 << 20)
    case 3: limit = 9...263
    case 6: limit = 4...4
    case 7...12: limit = 0...0
    default: throw ComputerConnectionFailure.unsupported
    }
    guard limit.contains(size) else { throw ComputerConnectionFailure.unsupported }
    return (header[0], size > 0 ? try await read(size) : Data())
  }
}
