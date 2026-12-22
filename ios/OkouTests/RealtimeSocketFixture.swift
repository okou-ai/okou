import Foundation
import Synchronization

/// Each Ably connection attempt owns a distinct endpoint, including reconnects.
protocol RealtimeSocketPeer: AnyObject, Sendable {
  func deliver(_ data: Data)
  func goAway()
}

/// The server side of the SDK's JSON protocol. No listener, proxy lookup or system socket.
final class RealtimeSocketFixture: Sendable {
  private let clientID: String
  let workspaceChannel: String
  let memberChannel: String
  private let foregroundChannel: String
  private let onSubscriptions: @Sendable () -> Void
  private let onPresenceEnter: @Sendable () -> Void

  private struct State {
    var stopped = false
    weak var peer: RealtimeSocketPeer?
    var channels: Set<String> = []
    var reportedSubscriptions = false
    var autoAttach = false
    var failureStatus: Int?
  }
  private let state = Mutex(State())

  init(
    clientID: String, workspaceID: String, onSubscriptions: @escaping @Sendable () -> Void,
    onPresenceEnter: @escaping @Sendable () -> Void
  ) {
    self.clientID = clientID
    workspaceChannel = "user-org:\(clientID):\(workspaceID)"
    memberChannel = workspaceChannel + ":member"
    foregroundChannel = "user-org-foreground:\(clientID):\(workspaceID)"
    self.onSubscriptions = onSubscriptions
    self.onPresenceEnter = onPresenceEnter
  }

  // Validate the URLRequest built by ARTWebSocketTransport, before SocketRocket would add headers.
  func accepts(_ request: URLRequest) -> Bool {
    guard request.httpMethod == "GET", let url = request.url,
      let parts = URLComponents(url: url, resolvingAgainstBaseURL: true),
      parts.scheme == "wss", parts.host == "realtime.invalid", parts.path == "/",
      parts.port == 443, parts.user == nil, parts.password == nil, parts.fragment == nil,
      let items = parts.queryItems, Set(items.map(\.name)).count == items.count
    else { return false }
    return items.contains(URLQueryItem(name: "format", value: "json"))
      && items.contains(URLQueryItem(name: "clientId", value: clientID))
      && items.contains(URLQueryItem(name: "accessToken", value: "fixture.jwt.token"))
      && !items.contains { $0.name == "key" }
  }

  func open(_ peer: RealtimeSocketPeer, request: URLRequest) throws {
    guard accepts(request) else { throw URLError(.unsupportedURL) }
    let status = try state.withLock { value -> Int? in
      guard !value.stopped else { throw CancellationError() }
      value.peer = peer
      value.channels.removeAll()
      return value.failureStatus
    }
    if let status {
      try send(Self.connectionError(status), to: peer)
    } else {
      try send(
        [
          "action": 4, "connectionId": "fixture-connection", "connectionKey": "fixture-key",
          "connectionDetails": [
            "clientId": clientID, "connectionStateTtl": 120_000,
            "maxIdleInterval": 120_000, "maxMessageSize": 65_536
          ]
        ], to: peer)
    }
  }

  func close(_ peer: RealtimeSocketPeer) {
    state.withLock { value in
      guard value.peer === peer else { return }
      value.peer = nil
      value.channels.removeAll()
    }
  }

  func stop() {
    state.withLock { value in
      value.stopped = true
      value.peer = nil
      value.channels.removeAll()
    }
  }

  func attached(_ name: String) throws {
    try send(["action": 11, "channel": name, "flags": 0], to: try subscriber(name))
  }

  func notify(_ topic: String, channel: String, data: [String: Any]? = nil) throws {
    var message: [String: Any] = ["name": topic]
    message["data"] = data
    try send(
      ["action": 15, "channel": channel, "messages": [message]], to: try subscriber(channel)
    )
  }

  func attachAutomatically() {
    state.withLock { $0.autoAttach = true }
  }

  func fail(_ name: String) throws {
    try send(
      [
        "action": 9, "channel": name,
        "error": ["code": 40160, "statusCode": 403, "message": "Fixture channel unavailable"]
      ], to: try subscriber(name))
  }

  func disconnect() throws {
    guard let peer = state.withLock({ $0.peer }) else { throw URLError(.notConnectedToInternet) }
    peer.goAway()
  }

  func failConnections(statusCode: Int) throws {
    let peer = state.withLock { value in
      value.failureStatus = statusCode
      return value.peer
    }
    guard let peer else { throw URLError(.notConnectedToInternet) }
    try send(Self.connectionError(statusCode), to: peer)
  }

  func acceptConnections() {
    state.withLock { $0.failureStatus = nil }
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

  private func subscriber(_ name: String) throws -> RealtimeSocketPeer {
    guard let peer = state.withLock({ $0.channels.contains(name) ? $0.peer : nil })
    else { throw URLError(.notConnectedToInternet) }
    return peer
  }

  private func send(_ message: [String: Any], to peer: RealtimeSocketPeer) throws {
    peer.deliver(try JSONSerialization.data(withJSONObject: message))
  }

  func receive(_ data: Data, from peer: RealtimeSocketPeer) throws {
    let decoded = try JSONSerialization.jsonObject(with: data)
    guard let messages = (decoded as? [[String: Any]]) ?? (decoded as? [String: Any]).map({ [$0] }),
      !messages.isEmpty
    else { throw URLError(.cannotDecodeContentData) }
    for message in messages {
      guard state.withLock({ $0.peer === peer }) else { return }
      let channel = message["channel"] as? String
      switch message["action"] as? Int {
      case 10:
        guard let channel, [workspaceChannel, memberChannel, foregroundChannel].contains(channel)
        else { throw URLError(.unsupportedURL) }
        try register(channel, on: peer)
      case 12:
        guard let channel else { throw URLError(.cannotDecodeContentData) }
        state.withLock { value in
          if value.peer === peer { value.channels.remove(channel) }
        }
        try send(["action": 13, "channel": channel], to: peer)
      case 0:
        try send(["action": 0], to: peer)
      case 7:
        try send(["action": 8], to: peer)
      case 14:
        guard channel == foregroundChannel, let serial = message["msgSerial"] as? Int,
          let members = message["presence"] as? [[String: Any]]
        else { throw URLError(.cannotDecodeContentData) }
        try send(["action": 1, "msgSerial": serial, "count": 1], to: peer)
        if members.contains(where: { member in
          // ENTER is 2 on the Ably wire. An omitted clientId uses the authenticated identity.
          (member["action"] as? Int) == 2
            && (member["clientId"] == nil || member["clientId"] as? String == clientID)
        }) {
          onPresenceEnter()
        }
      default:
        throw URLError(.cannotDecodeContentData)
      }
    }
  }

  private func register(_ channel: String, on peer: RealtimeSocketPeer) throws {
    let result = state.withLock { value -> (reply: Bool, ready: Bool) in
      guard value.peer === peer else { return (false, false) }
      value.channels.insert(channel)
      let ready =
        !value.reportedSubscriptions && value.channels.contains(workspaceChannel)
        && value.channels.contains(memberChannel)
      if ready { value.reportedSubscriptions = true }
      return (value.autoAttach || channel == foregroundChannel, ready)
    }
    if result.reply {
      try send(["action": 11, "channel": channel, "flags": 0], to: peer)
    }
    if result.ready { onSubscriptions() }
  }
}
