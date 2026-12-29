import Foundation
import IrohLib

/// Own a fresh endpoint for each viewer. Closing a viewer must also wake a pending
/// Rust read on an idle stream, without affecting any other connection.
struct ComputerTunnel: Sendable {
  let offer: ComputerOffer
  let version: String
  let authorize: @Sendable (UUID) async throws -> Data
  let viewer: Viewer
  let quality: DesktopQuality
  let controller: DesktopController
  let confirm: @MainActor @Sendable (DesktopController) async -> Bool

  enum Viewer: Sendable {
    case desktop(
      display: @Sendable (DesktopFormat, Data, Bool) async throws -> Void,
      connected:
        @Sendable (DesktopFormat, ComputerChannel, DesktopLink) async throws -> ComputerDesktopInput,
      configure: @Sendable (ComputerDisplays) async throws -> ComputerDesktopInput.DisplayChange)
    case terminal(@Sendable (ComputerChannel) async throws -> Void)

    var operation: ComputerChannel.Operation {
      switch self {
      case .desktop: .desktop
      case .terminal: .terminal
      }
    }
  }

  func run() async throws {
    try await Self.withConnection(offer) { connection, close in
      try await view(connection, close: close)
    }
  }

  static func withConnection<Value: Sendable>(
    _ offer: ComputerOffer,
    perform:
      @escaping @Sendable (IrohLib.Connection, @escaping @Sendable () -> Void) async throws -> Value
  ) async throws -> Value {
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
    let result: Value
    do {
      let connection = try await Self.handshake(
        abort: { try? await endpoint.close() },
        perform: { try await endpoint.connect(addr: address, alpn: Data("okou/tunnel/3".utf8)) })
      let close: @Sendable () -> Void = { try? connection.close(errorCode: 0, reason: Data()) }
      defer { close() }
      guard connection.remoteId().toBytes() == peer.toBytes() else {
        throw ComputerConnectionFailure.denied
      }
      result = try await withTaskCancellationHandler {
        try await perform(connection, close)
      } onCancel: {
        close()
      }
    } catch {
      try? await endpoint.close()
      throw error
    }
    try await endpoint.close()
    return result
  }

  private func view(_ connection: IrohLib.Connection, close: @escaping @Sendable () -> Void)
    async throws
  {
    let (control, welcome) = try await Self.handshake(abort: close) {
      let control = try await ComputerChannel(connection.openBi())
      return try await (control, control.hello(offer, version: version))
    }
    // Dropping either half of stream zero ends the host's entire session.
    defer { withExtendedLifetime(control) {} }
    try Task.checkCancellation()
    let grant = try await authorize(welcome.sessionId)
    try Task.checkCancellation()
    let switching = welcome.screenFeatures?.contains("displaySwitch") == true
    let handoff = switching && welcome.screenFeatures?.contains("desktopHandoff") == true
    let (channel, grantID) = try await Self.handshake(abort: close) {
      let channel = try await ComputerChannel(connection.openBi())
      let id = try await channel.open(
        grant, operation: viewer.operation, displaySwitch: switching, quality: quality,
        controller: handoff ? controller : nil)
      return (channel, id)
    }
    switch viewer {
    case .terminal(let connected):
      try await connected(channel)
    case .desktop(let display, let connected, let configure):
      let inherited =
        handoff
        ? try await Self.handshake(seconds: 65, abort: close) {
          try await channel.claimDesktop(confirm: confirm)
        } : nil
      let format = try await startVideo(channel, welcome: welcome, close: close)
      let privacy = switching && welcome.screenFeatures?.contains("privacyScreen") == true
      let link = DesktopLink(
        connection: connection, grant: grantID, privacy: privacy, inherited: inherited,
        clipboard: welcome.screenFeatures?.contains("clipboard") == true)
      let desktop = try await connected(format, channel, link)
      var needsCatalog = switching
      var first = true
      while true {
        let read: @Sendable () async throws -> ComputerDisplays? = { [first, needsCatalog] in
          try await channel.receivePicture(
            first: first, displaySwitch: switching, quality: privacy ? .ultraHD : quality,
            privacy: { try await desktop.receivePrivacy($0) },
            display: { bytes, key in
              guard !needsCatalog else { throw ComputerConnectionFailure.invalidVideo }
              try await display(format, bytes, key)
            },
            acknowledge: { await desktop.acknowledge() })
        }
        // Bound setup and the first picture. A missing monitor can stay paused indefinitely.
        let next: ComputerDisplays?
        if first {
          next = try await Self.handshake(abort: close, perform: read)
        } else {
          next = try await read()
        }
        if let next {
          needsCatalog = false
          switch try await configure(next) {
          case .unchanged: break
          case .paused: first = false
          case .start: first = true
          }
        } else {
          first = false
        }
      }
    }
  }

  private func startVideo(
    _ channel: ComputerChannel, welcome: ComputerChannel.Welcome,
    close: @escaping @Sendable () -> Void
  ) async throws -> DesktopFormat {
    // Linux can show a system screen-sharing consent dialog during capture setup.
    let format: DesktopFormat
    do {
      format = try await Self.handshake(seconds: 90, abort: close) {
        try await channel.negotiate(
          pixelScroll: welcome.screenFeatures?.contains("pixelScroll") == true)
      }
    } catch {
      try Task.checkCancellation()
      throw ComputerConnectionFailure.invalidVideo
    }
    try Task.checkCancellation()
    guard quality.accepts(width: format.width, height: format.height) else {
      throw ComputerConnectionFailure.invalidVideo
    }
    return format
  }

  /// UniFFI reads do not observe Swift cancellation. Close the transport before the
  /// task group waits for a blocked operation, including when the parent is cancelled.
  static func handshake<Value: Sendable>(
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
  init(_ stream: BiStream) {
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

struct ComputerPath: Sendable {
  let direct: Bool
  let milliseconds: UInt64

  static func current(_ connection: IrohLib.Connection) -> Self? {
    guard let path = connection.paths().first(where: \.isSelected), path.isIp || path.isRelay else {
      return nil
    }
    return Self(direct: path.isIp, milliseconds: path.rttMs)
  }
}

struct DesktopLink: Sendable {
  let privacy: Bool
  let inherited: ComputerPrivacy.Style?
  let path: @Sendable () -> ComputerPath?
  let clipboard: (@Sendable () async throws -> ComputerClipboard.Pipe)?

  init(
    connection: IrohLib.Connection, grant: UUID, privacy: Bool, inherited: ComputerPrivacy.Style?,
    clipboard: Bool
  ) {
    self.inherited = inherited
    self.privacy = privacy
    path = { ComputerPath.current(connection) }
    guard clipboard else {
      self.clipboard = nil
      return
    }
    self.clipboard = {
      try Task.checkCancellation()
      let stream = try await connection.openBi()
      let channel = ComputerChannel(stream)
      return ComputerClipboard.Pipe(
        channel: channel,
        authorize: { try await channel.openClipboard(desktop: grant) },
        stop: {
          try? await stream.send().reset(errorCode: 0)
          try? await stream.recv().stop(errorCode: 0)
        })
    }
  }
}

extension ComputerTunnel {
  static func monitor(
    _ offer: ComputerOffer, version: String,
    receive: @escaping @MainActor @Sendable (ComputerResources, ComputerPath?) -> Void
  ) async throws {
    try await withConnection(offer) { connection, close in
      let (control, receiver) = try await handshake(abort: close) {
        let control = try await ComputerChannel(connection.openBi())
        _ = try await control.hello(offer, version: version, interactive: false)
        let stream = try await connection.openBi()
        try await ComputerChannel(stream).openResources()
        try await stream.send().finish()
        return (control, stream.recv())
      }
      defer { withExtendedLifetime(control) {} }
      var parser = ResourceStream()
      while !Task.isCancelled {
        let chunk = try await handshake(abort: close) { try await receiver.read(sizeLimit: 65_536) }
        guard !chunk.isEmpty else { throw ComputerConnectionFailure.disconnected }
        for sample in try parser.consume(chunk) {
          try Task.checkCancellation()
          await receive(sample, ComputerPath.current(connection))
        }
      }
    }
  }
}
