import CryptoKit
import Foundation
import Network
import Synchronization

/// Owns the SDK's RFC 6455 connection on loopback only.
final class RealtimeHTTPFixture: Sendable {
  private let listener: NWListener
  private let clientID: String
  private let queue = DispatchQueue(label: "ai.okou.tests.realtime-http")
  private let onProtocol: @Sendable (Int, String) -> Void
  private let onPresenceEnter: @Sendable (String) -> Void
  /// How the fixture answers a transport once its WebSocket upgrade completes.
  private enum Admission: Equatable {
    case accept
    /// Going Away before CONNECTED, as when the service cannot be reached.
    case refuse
    /// A connection ERROR instead of CONNECTED, which the SDK treats as FAILED.
    case fail(statusCode: Int)
  }
  private struct State {
    var closed = false
    var admission = Admission.accept
    var connections: [NWConnection] = []
    var sockets: [NWConnection] = []
    var channels: [String: NWConnection] = [:]
    var startup: CheckedContinuation<UInt16, Error>?
    var errors: [String] = []
    var autoAttach = false
    var resumeAttachments = false
  }
  private let state = Mutex(State())
  var errors: [String] { state.withLock { $0.errors } }

  init(
    clientID: String, onPresenceEnter: @escaping @Sendable (String) -> Void = { _ in },
    onProtocol: @escaping @Sendable (Int, String) -> Void
  ) throws {
    self.clientID = clientID
    self.onProtocol = onProtocol
    self.onPresenceEnter = onPresenceEnter
    let parameters = NWParameters.tcp
    parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
    listener = try NWListener(using: parameters)
    listener.stateUpdateHandler = { [weak self] status in
      guard let self else { return }
      switch status {
      case .ready:
        guard let port = listener.port else { return }
        let continuation = state.withLock { value in
          let pending = value.startup
          value.startup = nil
          return pending
        }
        continuation?.resume(returning: port.rawValue)
      case .failed(let error), .waiting(let error):
        let continuation = state.withLock { value in
          let pending = value.startup
          value.startup = nil
          return pending
        }
        continuation?.resume(throwing: error)
      default: break
      }
    }
    listener.newConnectionHandler = { [weak self] connection in
      guard let self else {
        connection.cancel()
        return
      }
      let accepted = state.withLock { value in
        guard !value.closed else { return false }
        value.connections.append(connection)
        return true
      }
      guard accepted else {
        connection.cancel()
        return
      }
      connection.start(queue: queue)
      receive(connection, buffer: Data(), websocket: false)
    }
  }

  func start() async throws -> UInt16 {
    try await withCheckedThrowingContinuation { continuation in
      state.withLock { $0.startup = continuation }
      listener.start(queue: queue)
    }
  }

  func stop() {
    let resources = state.withLock { value in
      value.closed = true
      let result = (value.connections, value.startup)
      value.connections.removeAll()
      value.sockets.removeAll()
      value.channels.removeAll()
      value.startup = nil
      return result
    }
    resources.1?.resume(throwing: CancellationError())
    listener.cancel()
    for connection in resources.0 { connection.cancel() }
  }

  func attached(_ name: String, resumed: Bool = false) throws {
    try send(["action": 11, "channel": name, "flags": resumed ? 4 : 0], channel: name)
  }

  func notify(_ topic: String, channel: String) throws {
    try send(
      ["action": 15, "channel": channel, "messages": [["name": topic]]], channel: channel)
  }

  func attachAutomatically(resumed: Bool = false) {
    state.withLock {
      $0.autoAttach = true
      $0.resumeAttachments = resumed
    }
  }

  func fail(_ name: String) throws {
    try send(
      [
        "action": 9, "channel": name,
        "error": ["code": 40160, "statusCode": 403, "message": "Fixture channel unavailable"]
      ],
      channel: name)
  }

  func disconnect() throws {
    let sockets = state.withLock { $0.sockets }
    guard !sockets.isEmpty else { throw URLError(.notConnectedToInternet) }
    for connection in sockets { goAway(connection) }
  }

  /// Closes each new transport before CONNECTED, so the SDK waits for its own retry timer.
  func refuseConnections() {
    state.withLock { $0.admission = .refuse }
  }

  /// Fails the current transport and each new one with a connection ERROR. The SDK never
  /// leaves FAILED by itself.
  func failConnections(statusCode: Int) throws {
    let sockets = state.withLock { value in
      value.admission = .fail(statusCode: statusCode)
      return value.sockets
    }
    guard !sockets.isEmpty else { throw URLError(.notConnectedToInternet) }
    for connection in sockets {
      try send(Self.connectionError(statusCode), connection: connection)
    }
  }

  func acceptConnections() {
    state.withLock { $0.admission = .accept }
  }

  /// RFC 6455 Going Away closes this fixture transport, not the SDK client.
  private func goAway(_ connection: NWConnection) {
    connection.send(
      content: Data([0x88, 2, 0x03, 0xE9]),
      completion: .contentProcessed { _ in
        connection.cancel()
      })
  }

  private static func connectionError(_ statusCode: Int) -> [String: Any] {
    [
      "action": 9,
      "error": [
        "code": statusCode * 100, "statusCode": statusCode,
        "message": "Fixture connection failed"
      ]
    ]
  }

  /// Answers an upgraded transport; false means it was closed and needs no further reads.
  private func admit(_ connection: NWConnection) throws -> Bool {
    let admission = state.withLock { value in
      if value.admission == .accept { value.sockets.append(connection) }
      return value.admission
    }
    switch admission {
    case .accept:
      try send(
        [
          "action": 4, "connectionId": "fixture-connection", "connectionKey": "fixture-key",
          "connectionDetails": [
            "clientId": clientID, "connectionStateTtl": 120_000,
            "maxIdleInterval": 120_000, "maxMessageSize": 65_536
          ]
        ], connection: connection)
    case .refuse:
      goAway(connection)
      return false
    case .fail(let statusCode):
      try send(Self.connectionError(statusCode), connection: connection)
    }
    return true
  }

  private func send(_ message: [String: Any], channel: String) throws {
    guard let connection = state.withLock({ $0.channels[channel] }) else {
      throw URLError(.notConnectedToInternet)
    }
    try send(message, connection: connection)
  }

  private func send(_ message: [String: Any], connection: NWConnection) throws {
    let payload = try JSONSerialization.data(withJSONObject: message)
    var frame = Data([0x81])
    if payload.count < 126 {
      frame.append(UInt8(payload.count))
    } else {
      frame.append(126)
      frame.append(UInt8((payload.count >> 8) & 255))
      frame.append(UInt8(payload.count & 255))
    }
    frame.append(payload)
    connection.send(content: frame, completion: .contentProcessed { _ in })
  }

  private func receive(_ connection: NWConnection, buffer: Data, websocket: Bool) {
    connection.receive(
      minimumIncompleteLength: 1, maximumLength: 65_536
    ) { [weak self] data, _, complete, error in
      guard let self, !state.withLock({ $0.closed }) else {
        connection.cancel()
        return
      }
      var bytes = buffer
      if let data { bytes.append(data) }
      do {
        if websocket {
          while let frame = Self.frame(bytes) {
            bytes.removeFirst(frame.consumed)
            // Ably's JSON encoder sends NSData, which SocketRocket frames as binary.
            if frame.opcode == 1 || frame.opcode == 2 {
              try protocolMessage(frame.payload, connection: connection)
            } else if frame.opcode == 8 {
              connection.cancel()
              return
            } else if frame.opcode == 9 {
              var pong = Data([0x8A, UInt8(frame.payload.count)])
              pong.append(frame.payload)
              connection.send(content: pong, completion: .contentProcessed { _ in })
            }
          }
        } else if let end = bytes.range(of: Data("\r\n\r\n".utf8)) {
          guard let header = String(data: bytes[..<end.upperBound], encoding: .utf8) else {
            throw URLError(.cannotDecodeContentData)
          }
          if let key = Self.webSocketKey(in: header) {
            let hash = Insecure.SHA1.hash(
              data: Data((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").utf8))
            let accept = Data(hash).base64EncodedString()
            let response =
              "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: \(accept)\r\n\r\n"
            connection.send(content: Data(response.utf8), completion: .contentProcessed { _ in })
            if try admit(connection) {
              receive(connection, buffer: Data(bytes[end.upperBound...]), websocket: true)
            }
            return
          }
          let lines = header.components(separatedBy: "\r\n")
          let parts = lines[0].split(separator: " ")
          let method = parts.prefix(1).joined(separator: "")
          let target = parts.dropFirst().prefix(1).joined(separator: "")
          let hostHeaders = lines.filter { $0.lowercased().hasPrefix("host:") }
          let hosts = hostHeaders.map { $0.dropFirst(5).trimmingCharacters(in: .whitespaces) }
          let url = "http://\(hosts.joined(separator: ","))\(target)"
          throw URLError(
            .unsupportedURL,
            userInfo: [
              NSLocalizedDescriptionKey: "Unhandled realtime HTTP request: \(method) \(url)"
            ])
        }
        if complete || error != nil {
          connection.cancel()
          return
        }
        receive(connection, buffer: bytes, websocket: websocket)
      } catch {
        state.withLock { $0.errors.append(String(describing: error)) }
        connection.cancel()
      }
    }
  }

  /// The real SDK upgrades GET / on this listener before any connection or channel is admitted.
  static func webSocketKey(in header: String) -> String? {
    let lines = header.components(separatedBy: "\r\n")
    let request = lines[0].split(separator: " ")
    guard request.count == 3, request[0] == "GET", request[2] == "HTTP/1.1",
      let target = URLComponents(string: String(request[1])), target.host == nil, target.path == "/"
    else { return nil }
    var fields: [String: String] = [:]
    for line in lines.dropFirst() where !line.isEmpty {
      guard let colon = line.firstIndex(of: ":") else { return nil }
      let key = line[..<colon].lowercased()
      let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
      guard fields.updateValue(value, forKey: key) == nil else { return nil }
    }
    let connection = fields["connection"]?.lowercased().split(separator: ",")
    guard fields["upgrade"]?.lowercased() == "websocket",
      connection?.contains(where: { $0.trimmingCharacters(in: .whitespaces) == "upgrade" }) == true,
      fields["sec-websocket-version"] == "13", let key = fields["sec-websocket-key"],
      Data(base64Encoded: key)?.count == 16
    else { return nil }
    return key
  }

  private func protocolMessage(_ data: Data, connection: NWConnection) throws {
    let decoded = try JSONSerialization.jsonObject(with: data)
    let messages = (decoded as? [[String: Any]]) ?? (decoded as? [String: Any]).map { [$0] } ?? []
    for message in messages {
      let action = message["action"] as? Int ?? -1
      let channel = message["channel"] as? String ?? ""
      if action == 10 {
        let automatic = state.withLock { value in
          value.channels[channel] = connection
          return (enabled: value.autoAttach, resumed: value.resumeAttachments)
        }
        if automatic.enabled || channel.hasPrefix("user-org-foreground:") {
          try send(
            ["action": 11, "channel": channel, "flags": automatic.resumed ? 4 : 0],
            connection: connection)
        }
        onProtocol(action, channel)
      } else if action == 12 {
        try send(["action": 13, "channel": channel], connection: connection)
        onProtocol(action, channel)
      } else if action == 0 {
        try send(["action": 0], connection: connection)
      } else if action == 7 {
        try send(["action": 8], connection: connection)
      } else if action == 14 {
        try send(
          ["action": 1, "msgSerial": message["msgSerial"] ?? 0, "count": 1], connection: connection)
        if let members = message["presence"] as? [[String: Any]],
          members.contains(where: { member in
            // ENTER is 2 on the Ably wire. An omitted clientId uses the authenticated identity.
            (member["action"] as? Int) == 2
              && (member["clientId"] == nil || member["clientId"] as? String == clientID)
          })
        {
          onPresenceEnter(channel)
        }
        onProtocol(action, channel)
      }
    }
  }

  private struct Frame {
    let consumed: Int
    let opcode: UInt8
    let payload: Data
  }

  private static func frame(_ data: Data) -> Frame? {
    let bytes = [UInt8](data)
    guard bytes.count >= 2 else { return nil }
    let opcode = bytes[0] & 15
    let masked = bytes[1] & 128 != 0
    var length = Int(bytes[1] & 127)
    var offset = 2
    if length == 126 {
      guard bytes.count >= 4 else { return nil }
      length = Int(bytes[2]) * 256 + Int(bytes[3])
      offset = 4
    } else if length == 127 {
      return nil
    }
    let maskOffset = offset
    if masked { offset += 4 }
    guard bytes.count >= offset + length else { return nil }
    let payload = (0..<length).map { index in
      bytes[offset + index] ^ (masked ? bytes[maskOffset + index % 4] : 0)
    }
    return Frame(consumed: offset + length, opcode: opcode, payload: Data(payload))
  }
}
