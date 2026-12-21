#if DEBUG || STAGING
  import Foundation

  /// A local echo peer for --computer-pip. Drive the same framing, viewer,
  /// keyboard and control transitions as a host without executing any input.
  actor ComputerTerminalPreview {
    private struct Request: Decodable {
      let type: String
      let id: String?
      let data: String?
    }

    private let messages = AsyncStream<Data>.makeStream()
    private var ids: [String]

    init(resume: String) {
      ids = [resume.isEmpty ? UUID().uuidString : resume]
    }

    nonisolated var channel: ComputerChannel {
      ComputerChannel(
        read: { count in
          for await bytes in self.messages.stream {
            guard bytes.count == count else { throw ComputerConnectionFailure.unsupported }
            return bytes
          }
          throw CancellationError()
        },
        write: { packet in try await self.receive(packet) })
    }

    private func receive(_ packet: Data) throws {
      let request = try JSONDecoder().decode(Request.self, from: packet.dropFirst(4))
      switch request.type {
      case "list":
        try send(["type": "list", "ids": ids])
      case "attach", "create":
        let id = request.id ?? UUID().uuidString
        if !ids.contains(id) { ids.append(id) }
        try send(["type": "snapshot", "id": id, "cols": 60, "rows": 24])
        try output("\u{1B}[36mPreview Mac · 终端\u{1B}[0m\r\nLocal echo only\r\n$ ")
        // Exercise the last cell of a remote grid before the phone can resize it.
        if request.type == "attach" { try output("\u{1B}[24;56H60x24\u{1B}[3;3H") }
        try send(["type": "control", "control": request.type == "create"])
      case "take":
        try send(["type": "control", "control": true])
        try output("\u{1B}[2J\u{1B}[H" + (1...90).map { "Line \($0)\r\n" }.joined() + "$ ")
      case "input":
        let text = request.data ?? ""
        let keys = ["\u{3}": "^C\r\n$ ", "\r": "\r\n$ ", "\u{7f}": "\u{08} \u{08}"]
        try output(keys[text] ?? text)
      case "end":
        ids.removeAll { $0 == request.id }
        try send(["type": "ended", "id": request.id ?? ""])
        try send(["type": "detached"])
      default: break
      }
    }

    private func output(_ text: String) throws {
      try send(["type": "output", "data": Data(text.utf8).base64EncodedString()])
    }

    private func send(_ event: [String: Any]) throws {
      let data = try JSONSerialization.data(withJSONObject: event)
      messages.continuation.yield(withUnsafeBytes(of: UInt32(data.count).bigEndian) { Data($0) })
      messages.continuation.yield(data)
    }
  }
#endif
