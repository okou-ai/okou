import Foundation

@testable import Okou

/// Exact-length reads and observable bytes at the remote endpoint.
actor DesktopPeer {
  private var input: Data
  private(set) var received = Data()

  init(_ input: Data = Data()) { self.input = input }

  nonisolated var channel: ComputerChannel {
    ComputerChannel(
      read: { try await self.read($0) },
      write: { await self.receive($0) })
  }

  private func read(_ size: Int) throws -> Data {
    guard input.count >= size else { throw ComputerConnectionFailure.disconnected }
    defer { input.removeFirst(size) }
    return Data(input.prefix(size))
  }

  func receive(_ bytes: Data) {
    received.append(bytes)
  }
}
