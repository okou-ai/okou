import Foundation

extension ComputerClient {
  typealias NetworkUpdate = @MainActor @Sendable (ComputerNetwork) -> Void

  private func interactive(
    _ computer: RemoteComputer, operation: ComputerChannel.Operation,
    quality: DesktopQuality = .fullHD, network: @escaping NetworkUpdate,
    use:
      @escaping @Sendable (
        ComputerChannel, [String], String, String, @escaping @Sendable () -> Void
      ) async throws -> Void
  ) async throws {
    let offer = try await offer(
      for: computer, purpose: operation == .desktop ? .desktop : .terminal)
    try await ComputerMux(helper: helper, target: offer.target).run(network: network) {
      path, stop in
      let (controlChannel, welcome) = try await ComputerMux.setup(abort: stop) {
        let channel = try await ComputerChannel.connect(path: path)
        return try await (channel, channel.hello(offer, version: version))
      }
      defer { withExtendedLifetime(controlChannel) {} }
      guard welcome.streamGrants == true else { throw ComputerFailure.unsupported }
      let grant = try await authorize(
        host: welcome.nodeId, session: welcome.sessionId, operation: operation)
      await onAccess(computer.id)
      let features = welcome.screenFeatures ?? []
      let stream = try await ComputerMux.setup(abort: stop) {
        let channel = try await ComputerChannel.connect(path: path)
        try await channel.open(
          grant, operation: operation, displaySwitch: features.contains("displaySwitch"),
          quality: quality, controller: features.contains("desktopHandoff") ? .mac : nil)
        return channel
      }
      try Task.checkCancellation()
      try await use(stream, features, path, grant.id, stop)
    }
  }

  public func terminal(
    _ computer: RemoteComputer, recent: [String] = [], agentName: String? = nil,
    sessionId: String? = nil,
    network: @escaping @MainActor @Sendable (ComputerNetwork) -> Void,
    connected: @escaping @MainActor @Sendable (RemoteTerminal) throws -> Void
  ) async throws {
    if agentName != nil && !computer.supportsAgent { throw ComputerFailure.unsupported }
    let operation: ComputerChannel.Operation = agentName == nil ? .terminal : .agent
    try await interactive(computer, operation: operation, network: network) {
      channel, _, _, _, stop in
      let terminal = await RemoteTerminal(
        channel: channel, recent: recent, agentName: agentName, sessionId: sessionId,
        disconnected: stop)
      try await connected(terminal)
      try await terminal.run()
    }
  }

  /// The owner of the task must cancel it when closing the window or changing accounts.
  public func view(
    _ computer: RemoteComputer, control: Bool = false, quality: DesktopQuality = .fullHD,
    network: @escaping @MainActor @Sendable (ComputerNetwork) -> Void = { _ in },
    confirm: @escaping @MainActor @Sendable (String) async -> Bool = { _ in false },
    connected: @escaping @MainActor @Sendable (ComputerInput) throws -> Void,
    resetVideo: @escaping @MainActor @Sendable () -> Void,
    decode: @escaping @Sendable (Data, Int, Bool) async throws -> Void
  ) async throws {
    try await interactive(computer, operation: .desktop, quality: quality, network: network) {
      screen, features, path, grantID, stop in
      let switching = features.contains("displaySwitch")
      let privacy = switching && features.contains("privacyScreen")
      let inherited =
        switching && features.contains("desktopHandoff")
        ? try await ComputerMux.setup(seconds: 65, abort: stop) {
          try await screen.claimDesktop { await confirm($0.name) }
        } : nil
      // Linux may wait for the owner to approve screen sharing.
      let format = try await ComputerMux.setup(seconds: 90, abort: stop) {
        try await screen.negotiate(
          pixelScroll: features.contains("pixelScroll"))
      }
      try Task.checkCancellation()
      guard quality.accepts(width: format.width, height: format.height) else {
        throw ComputerFailure.invalidVideo
      }
      let clipboard =
        features.contains("clipboard")
        ? await ViewerClipboard(path: path, desktop: grantID) : nil
      let input = await ComputerInput(
        format: format, control: control, clipboard: clipboard, quality: quality,
        privacyHost: privacy ? computer.id : nil, inherited: inherited, write: screen.write,
        disconnected: stop)
      try await connected(input)
      var needsCatalog = switching
      var first = true
      while true {
        let read: @Sendable () async throws -> ComputerDisplays? = { [first, needsCatalog] in
          try await screen.receivePicture(
            // A quality change can arrive during this read. configure checks the
            // selected ceiling after it has discarded superseded catalogs.
            first: first, displaySwitch: switching, quality: privacy ? .ultraHD : quality,
            privacy: { try await input.receivePrivacy($0) },
            cursor: { await input.receiveCursor($0) },
            display: { data, key in
              guard !needsCatalog else { throw ComputerFailure.invalidVideo }
              try await decode(data, format.codec, key)
              await input.present()
            },
            acknowledge: { await input.acknowledge() })
        }
        let next: ComputerDisplays?
        if first {
          next = try await ComputerMux.setup(abort: stop, read)
        } else {
          next = try await read()
        }
        if let next {
          needsCatalog = false
          switch try await input.configure(next) {
          case .unchanged: continue
          case .paused: first = false
          case .start: first = true
          }
          await resetVideo()
        } else {
          first = false
        }
      }
    }
  }
}
