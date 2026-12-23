import Foundation

extension ComputerClient {
  /// The owner of the task must cancel it when closing the window or changing accounts.
  public func view(
    _ computer: RemoteComputer, control: Bool,
    connected: @escaping @MainActor @Sendable (ComputerInput) throws -> Void,
    resetVideo: @escaping @MainActor @Sendable () -> Void,
    decode: @escaping @Sendable (Data, Int, Bool) async throws -> Void
  ) async throws {
    let offer = try await offer(for: computer)
    try await ComputerMux(helper: helper, target: offer.target).run { path, stop in
      let (controlChannel, welcome) = try await ComputerMux.setup(abort: stop) {
        let channel = try await ComputerChannel.connect(path: path)
        return try await (channel, channel.hello(offer, version: version))
      }
      // Losing either half of stream zero ends the entire session.
      defer { withExtendedLifetime(controlChannel) {} }
      guard welcome.streamGrants == true else { throw ComputerFailure.unsupported }
      let grant = try await authorize(host: welcome.nodeId, session: welcome.sessionId)
      let switching = welcome.screenFeatures?.contains("displaySwitch") == true
      let screen = try await ComputerMux.setup(abort: stop) {
        let channel = try await ComputerChannel.connect(path: path)
        try await channel.open(grant, displaySwitch: switching)
        return channel
      }
      // Linux may wait for the owner to approve screen sharing.
      let format = try await ComputerMux.setup(seconds: 90, abort: stop) {
        try await screen.negotiate(
          pixelScroll: welcome.screenFeatures?.contains("pixelScroll") == true)
      }
      try Task.checkCancellation()
      let input = await ComputerInput(
        format: format, control: control, write: screen.write, disconnected: stop)
      try await connected(input)
      var needsCatalog = switching
      var first = true
      while true {
        let read: @Sendable () async throws -> ComputerDisplays? = { [first, needsCatalog] in
          try await screen.receivePicture(
            first: first, displaySwitch: switching,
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
