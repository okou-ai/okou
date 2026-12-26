#if DEBUG || STAGING
  import Foundation

  extension ComputerPicturePreview {
    // Both simulated monitors carry the same locally encoded 112 × 64 stream.
    static func displays(id: Int, selection: Int, epoch: Int = 1) throws -> ComputerDisplays {
      var data = Data()
      for value in [epoch, selection, id] {
        data.append(contentsOf: withUnsafeBytes(of: UInt32(value).bigEndian) { Array($0) })
      }
      data.append(contentsOf: [0, 112, 0, 64])
      data.append(contentsOf: [0, 0, 0, 1, 7, 128, 4, 56, 1])
      data.append(contentsOf: [0, 0, 0, 2, 10, 0, 5, 160, 0])
      return try ComputerDisplays(data)
    }

    static func resources(
      receive: @escaping @MainActor @Sendable (ComputerResources, ComputerPath?) -> Void
    ) async throws {
      var parser = ResourceStream()
      _ = try parser.consume(
        Data("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n".utf8))
      var index = 0
      while !Task.isCancelled {
        // Exercise fractional capacities and a three-digit disk label in the compact layout.
        let body = """
          data: {"os":"macOS","cores":8,"load":1,"cpuIdle":\(70 + index % 8),"memoryTotal":51539607552,"memoryAvailable":24803016704,"diskTotal":994714845184,"diskAvailable":309559558144,"tx":\(134000 + index % 5 * 33000),"rx":\(461000 + index % 4 * 54000)}
          """
        for value in try parser.consume(Data((body + "\n\n").utf8)) {
          receive(value, ComputerPath(direct: true, milliseconds: 22))
        }
        index += 1
        try await Task.sleep(for: .seconds(1))
      }
    }
  }

  /// A local peer for explicit clipboard transfers, restricted to --computer-pip.
  actor ComputerClipboardPreview {
    private let messages = AsyncStream<Data>.makeStream()

    nonisolated var pipe: ComputerClipboard.Pipe {
      let channel = ComputerChannel(
        read: { count in
          for await bytes in self.messages.stream {
            guard bytes.count == count else { throw ComputerConnectionFailure.unsupported }
            return bytes
          }
          throw CancellationError()
        },
        write: { packet in try await self.receive(packet) })
      return ComputerClipboard.Pipe(
        channel: channel, authorize: { await self.open() },
        stop: { self.messages.continuation.finish() })
    }

    private func open() {
      messages.continuation.yield(Data([9, 0, 0, 0, 0]))
      let text = Data("Preview Mac".utf8)
      messages.continuation.yield(Data([1, 0, 0, 0, UInt8(text.count)]))
      messages.continuation.yield(text)
    }

    private func receive(_ packet: Data) throws {
      guard packet.count > 5, packet.first == 1 || packet.first == 2,
        packet.dropFirst().prefix(4).reduce(0, { $0 << 8 | Int($1) }) == packet.count - 5
      else { throw ComputerConnectionFailure.unsupported }
      messages.continuation.yield(Data([6, 0, 0, 0, 4]))
      messages.continuation.yield(Data([0, 0, 0, 1]))
    }
  }
#endif
