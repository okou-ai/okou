import Foundation
import IrohLib

/// Own a fresh endpoint for each desktop. Closing a viewer must also wake a pending
/// Rust read on a completely idle screen, without affecting any other connection.
struct ComputerDesktopTunnel: Sendable {
  let offer: DesktopOffer
  let version: String
  let authorize: @Sendable (UUID) async throws -> Data
  let display: @Sendable (DesktopFormat, Data, Bool) async throws -> Void
  let connected: @Sendable (DesktopFormat, DesktopChannel) async throws -> Void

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
      guard connection.remoteId().toBytes() == peer.toBytes() else { throw DesktopFailure.denied }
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
      let control = try await DesktopChannel(connection.openBi())
      return try await (control, control.hello(offer, version: version))
    }
    // Dropping either half of stream zero ends the host's entire session.
    defer { withExtendedLifetime(control) {} }
    try Task.checkCancellation()
    let grant = try await authorize(welcome.sessionId)
    try Task.checkCancellation()
    let channel = try await handshake(abort: close) {
      let channel = try await DesktopChannel(connection.openBi())
      try await channel.open(grant)
      return channel
    }
    try await startVideo(channel, welcome: welcome, close: close)
  }

  private func startVideo(
    _ channel: DesktopChannel, welcome: DesktopChannel.Welcome,
    close: @escaping @Sendable () -> Void
  ) async throws {
    // Linux can show a system screen-sharing consent dialog during capture setup.
    let format: DesktopFormat
    do {
      format = try await handshake(seconds: 90, abort: close) {
        try await channel.negotiate(
          pixelScroll: welcome.screenFeatures?.contains("pixelScroll") == true)
      }
      try await handshake(abort: close) {
        try await channel.receivePicture(
          first: true,
          display: { try await display(format, $0, $1) },
          acknowledge: { try await channel.write(Data([0])) })
      }
    } catch {
      try Task.checkCancellation()
      throw DesktopFailure.invalidVideo
    }
    try Task.checkCancellation()
    try await connected(format, channel)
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
        throw DesktopFailure.disconnected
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

extension DesktopChannel {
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
