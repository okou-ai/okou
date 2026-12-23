import Foundation
import Observation

/// An explicit transfer, never a background mirror. A separate mux stream is
/// bound to a live desktop grant and lives only while the viewer has control.
@MainActor @Observable
public final class ViewerClipboard {
  public enum Item: Equatable, Sendable {
    case text(String)
    case image(Data)

    public init?(text: String) {
      guard !text.isEmpty, text.utf8.count <= 1 << 20 else { return nil }
      self = .text(text)
    }

    public init?(png: Data) {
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

  public enum Status { case connecting, ready, sending, sent, failed, unavailable }

  public private(set) var remote: Item?
  public private(set) var status = Status.unavailable
  public var ready: Bool { status == .ready || status == .failed || status == .sent }

  private let connect: @Sendable () async throws -> ComputerChannel
  @ObservationIgnored private var channel: ComputerChannel?
  @ObservationIgnored private var reader: Task<Void, Never>?
  @ObservationIgnored private var writer: Task<Void, Never>?

  init(path: String, desktop: String) {
    connect = {
      let channel = try await ComputerChannel.connect(path: path)
      try await channel.openClipboard(desktop: desktop)
      return channel
    }
  }

  func start() {
    guard reader == nil else { return }
    status = .connecting
    reader = Task { [weak self, connect] in
      do {
        let channel = try await ComputerMux.setup(abort: {}) { try await connect() }
        try Task.checkCancellation()
        self?.channel = channel
        while !Task.isCancelled {
          let (kind, body) = try await channel.clipboardMessage()
          try Task.checkCancellation()
          try self?.receive(kind, body)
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

  public func clearReceipt() {
    if status == .sent || status == .failed { status = .ready }
  }

  public func send(_ item: Item) {
    guard ready, let channel else { return }
    switch item {
    case .text(let text): guard Item(text: text) != nil else { return }
    case .image(let png): guard Item(png: png) != nil else { return }
    }
    status = .sending
    writer = Task { [weak self] in
      do {
        try await channel.send(item.packet)
        try await Task.sleep(for: .seconds(20))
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
        throw ComputerFailure.unsupported
      }
      remote = item
    case 2:
      guard let item = Item(png: data) else { throw ComputerFailure.unsupported }
      remote = item
    case 3, 8:
      remote = nil
      if status == .sent { status = .ready }
    case 6, 7:
      // Locking can suspend the stream before the host rejects an in-flight copy.
      // Keep listening for the next unlock without resurrecting the old item.
      if status == .unavailable && kind == 7 { return }
      guard status == .sending else { throw ComputerFailure.unsupported }
      writer?.cancel()
      writer = nil
      status = kind == 6 ? .sent : .failed
      if kind == 6 { remote = nil }
    case 9, 11: status = .ready
    case 10, 12:
      remote = nil
      status = .unavailable
      writer?.cancel()
      writer = nil
    default: throw ComputerFailure.unsupported
    }
  }
}

extension ComputerChannel {
  func clipboardMessage() async throws -> (UInt8, Data) {
    let header = try await read(5)
    let size = header.dropFirst().reduce(0) { $0 << 8 | Int($1) }
    let limit: ClosedRange<Int>
    switch header[0] {
    case 1: limit = 1...(1 << 20)
    case 2: limit = 8...(16 << 20)
    case 3: limit = 9...263
    case 6: limit = 4...4
    case 7...12: limit = 0...0
    default: throw ComputerFailure.unsupported
    }
    guard limit.contains(size) else { throw ComputerFailure.unsupported }
    return (header[0], size > 0 ? try await read(size) : Data())
  }
}
