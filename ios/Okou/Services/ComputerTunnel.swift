import Foundation
import IrohLib

/// Own a fresh endpoint for each viewer. Closing a viewer must also wake a pending
/// Rust read on an idle stream, without affecting any other connection.
struct ComputerTunnel: Sendable {
  let offer: ComputerOffer
  let version: String
  let authorize: @Sendable (UUID) async throws -> Data
  let viewer: Viewer

  enum Viewer: Sendable {
    case desktop(
      display: @Sendable (DesktopFormat, Data, Bool) async throws -> Void,
      connected: @Sendable (DesktopFormat, ComputerChannel) async throws -> ComputerDesktopInput,
      configure: @Sendable (ComputerDisplays) async throws -> Bool)
    case terminal(@Sendable (ComputerChannel) async throws -> Void)

    var operation: ComputerChannel.Operation {
      switch self {
      case .desktop: .desktop
      case .terminal: .terminal
      }
    }
  }

  func run() async throws {
    let target = offer.target
    let peer = try EndpointId.fromString(s: target.endpointId)
    let relays = RelayMap.empty()
    for url in target.relayUrls {
      try relays.insert(config: RelayConfig(url: url, authToken: target.relayToken))
    }
    let address = EndpointAddr(
      id: peer, relayUrl: target.relayUrls.first, addresses: target.directAddrs)
    // Only use the workspace's routes. The default preset also enables public discovery.
    let options = EndpointOptions(
      preset: presetMinimal(),
      relayMode: target.relayUrls.isEmpty ? .disabled() : .custom(map: relays))
    try Task.checkCancellation()
    let endpoint = try await Endpoint.bind(options: options)
    do {
      let connection = try await handshake(
        abort: { try? await endpoint.close() },
        perform: { try await endpoint.connect(addr: address, alpn: Data("okou/tunnel/3".utf8)) })
      let close: @Sendable () -> Void = { try? connection.close(errorCode: 0, reason: Data()) }
      defer { close() }
      guard connection.remoteId().toBytes() == peer.toBytes() else {
        throw ComputerConnectionFailure.denied
      }
      try await withTaskCancellationHandler {
        try await view(connection, close: close)
      } onCancel: {
        close()
      }
    } catch {
      try? await endpoint.close()
      throw error
    }
    try await endpoint.close()
  }

  private func view(_ connection: IrohLib.Connection, close: @escaping @Sendable () -> Void)
    async throws
  {
    let (control, welcome) = try await handshake(abort: close) {
      let control = try await ComputerChannel(connection.openBi())
      return try await (control, control.hello(offer, version: version))
    }
    // Dropping either half of stream zero ends the host's entire session.
    defer { withExtendedLifetime(control) {} }
    try Task.checkCancellation()
    let grant = try await authorize(welcome.sessionId)
    try Task.checkCancellation()
    let switching = welcome.screenFeatures?.contains("displaySwitchV1") == true
    let channel = try await handshake(abort: close) {
      let channel = try await ComputerChannel(connection.openBi())
      try await channel.open(grant, operation: viewer.operation, displaySwitch: switching)
      return channel
    }
    switch viewer {
    case .terminal(let connected):
      try await connected(channel)
    case .desktop(let display, let connected, let configure):
      try await video(
        channel, welcome: welcome, switching: switching, close: close,
        display: display, connected: connected, configure: configure)
    }
  }

  private func video(
    _ channel: ComputerChannel, welcome: ComputerChannel.Welcome, switching: Bool,
    close: @escaping @Sendable () -> Void,
    display: @escaping @Sendable (DesktopFormat, Data, Bool) async throws -> Void,
    connected: @escaping @Sendable (DesktopFormat, ComputerChannel) async throws -> ComputerDesktopInput,
    configure: @escaping @Sendable (ComputerDisplays) async throws -> Bool
  ) async throws {
    // Linux can show a system screen-sharing consent dialog during capture setup.
    let format: DesktopFormat
    do {
      format = try await handshake(seconds: 90, abort: close) {
        try await channel.negotiate(
          pixelScroll: welcome.screenFeatures?.contains("pixelScroll") == true)
      }
    } catch {
      try Task.checkCancellation()
      throw ComputerConnectionFailure.invalidVideo
    }
    try Task.checkCancellation()
    let desktop = try await connected(format, channel)
    var first = true
    var epoch: Int?
    while true {
      let keyRequired = first
      let needsCatalog = switching && epoch == nil
      let read: @Sendable () async throws -> ComputerDisplays? = {
        try await channel.receivePicture(
          first: keyRequired, displaySwitch: switching,
          display: { bytes, key in
            guard !needsCatalog else { throw ComputerConnectionFailure.invalidVideo }
            try await display(format, bytes, key)
          },
          acknowledge: { await desktop.acknowledge() })
      }
      // A disconnected display may remain paused indefinitely. Bound setup
      // and the wait for the first keyframe after each ready packet.
      let next: ComputerDisplays?
      if first {
        next = try await handshake(abort: close, perform: read)
      } else {
        next = try await read()
      }
      if let next {
        let ready = try await configure(next)
        if next.epoch != epoch {
          first = ready
          epoch = next.epoch
        }
      } else {
        first = false
      }
    }
  }

  /// UniFFI reads do not observe Swift cancellation. Close the transport before the
  /// task group waits for a blocked operation, including when the parent is cancelled.
  private func handshake<Value: Sendable>(
    seconds: Int = 20, abort: @escaping @Sendable () async -> Void,
    perform: @escaping @Sendable () async throws -> Value
  ) async throws -> Value {
    try Task.checkCancellation()
    return try await withThrowingTaskGroup(of: Value.self) { group in
      group.addTask(operation: perform)
      group.addTask {
        try await Task.sleep(for: .seconds(seconds))
        throw ComputerConnectionFailure.disconnected
      }
      defer { group.cancelAll() }
      do {
        guard let value = try await group.next() else { throw CancellationError() }
        return value
      } catch {
        await abort()
        throw error
      }
    }
  }
}

extension ComputerChannel {
  fileprivate init(_ stream: BiStream) {
    let receiver = stream.recv()
    let sender = stream.send()
    self.init(
      read: { size in
        try Task.checkCancellation()
        return try await receiver.readExact(size: UInt32(size))
      },
      write: { data in
        try Task.checkCancellation()
        try await sender.writeAll(buf: data)
      })
  }
}
