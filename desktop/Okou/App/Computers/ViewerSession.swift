import AVFoundation
import AppKit
import OkouCore
import SwiftUI

@MainActor @Observable
final class ViewerSession {
  enum Mode: Equatable {
    case desktop, terminal, agent(String)

    var title: String {
      switch self {
      case .desktop: "Remote Desktop"
      case .terminal: "Terminal"
      case .agent(let name): "Agent — \(name)"
      }
    }

    func supported(by computer: RemoteComputer) -> Bool {
      switch self {
      case .desktop: computer.supportsDesktop
      case .terminal: computer.supportsTerminal
      case .agent: computer.supportsAgent
      }
    }
  }

  let mode: Mode
  private(set) var recent: [String]
  private var requestedSession: String?
  var quality: DesktopQuality {
    didSet {
      guard oldValue != quality else { return }
      if let input, input.privacyScreen != nil {
        input.changeQuality(quality)
      } else {
        start()
      }
    }
  }
  private(set) var terminal: RemoteTerminal?
  private(set) var console: TerminalConsole?
  let performance = ViewerPerformance()
  var viewport = DesktopViewport()
  var hand = false
  var canPan = false
  let computer: RemoteComputer
  private let client: ComputerClient
  private(set) var input: ComputerInput?
  private(set) var error: String?
  enum ShortcutStatus { case paused, local, remote, partial }
  var shortcutStatus: ShortcutStatus = .paused
  var limitedShortcuts = false
  @ObservationIgnored weak var surface: RemoteSurface?
  @ObservationIgnored private var task: Task<Void, Never>?
  @ObservationIgnored private var decoder = ComputerVideoDecoder()
  @ObservationIgnored private(set) var last: ComputerVideoDecoder.Picture?

  init(
    computer: RemoteComputer, client: ComputerClient, mode: Mode, recent: [String],
    quality: DesktopQuality, sessionId: String? = nil
  ) {
    self.mode = mode
    requestedSession = sessionId
    self.recent = recent
    self.quality = quality
    self.computer = computer
    self.client = client
  }

  struct Handoff {
    let device: String
    let answer: AsyncStream<Bool>.Continuation
  }

  private(set) var handoff: Handoff?

  private func confirm(_ device: String) async -> Bool {
    guard !Task.isCancelled else { return false }
    let (stream, answer) = AsyncStream.makeStream(of: Bool.self)
    handoff = Handoff(device: device, answer: answer)
    defer {
      answer.finish()
      if !Task.isCancelled { handoff = nil }
    }
    for await decision in stream { return decision }
    return false
  }

  func start() {
    stop()
    error = nil
    let network: @MainActor @Sendable (ComputerNetwork) -> Void = { [weak self] sample in
      guard let self, !Task.isCancelled else { return }
      self.performance.record(sample, video: self.input?.hasVideo == true)
    }
    let sessionId = requestedSession
    task = Task { [weak self, client, computer, mode, recent, quality] in
      do {
        if mode != .desktop {
          let name: String? = if case .agent(let name) = mode { name } else { nil }
          try await client.terminal(
            computer, recent: recent, agentName: name, sessionId: sessionId, network: network
          ) {
            [weak self] terminal in
            try Task.checkCancellation()
            self?.console = TerminalConsole(terminal: terminal)
            self?.terminal = terminal
          }
          return
        }
        try await client.view(
          computer, quality: quality, network: network,
          confirm: { [weak self] in await self?.confirm($0) ?? false },
          connected: { [weak self] input in
            try Task.checkCancellation()
            self?.input = input
          },
          resetVideo: { [weak self] in
            if !Task.isCancelled { self?.clearVideo() }
          },
          decode: { [weak self] data, codec, key in
            guard let self else { throw CancellationError() }
            try await self.display(data, codec: codec, key: key)
          })
      } catch {
        guard let self, !Task.isCancelled else { return }
        self.stop()
        if error is CancellationError {
          self.error = "Connection cancelled."
        } else {
          self.error = (error as? ComputerFailure ?? .disconnected).errorDescription
        }
      }
    }
  }

  private func display(_ data: Data, codec: Int, key: Bool) async throws {
    try Task.checkCancellation()
    guard let input, !input.selecting else { return }
    let image: ComputerVideoDecoder.Picture
    do {
      image = try await decoder.decode(data, codec: codec, key: key)
    } catch {
      throw ComputerFailure.invalidVideo
    }
    try Task.checkCancellation()
    guard !input.selecting else { return }
    last = image
    if try surface?.video.show(image) == true { performance.presented() }
  }

  func resumeInput() {
    guard input?.controlling == true, NSApp.isActive, let surface,
      let window = surface.window, window.attachedSheet == nil
    else { return }
    hand = false
    // A popover can still be the key window when its action dismisses it.
    if !window.isKeyWindow { window.makeKey() }
    surface.focus()
  }

  func stop() {
    handoff?.answer.finish()
    handoff = nil
    task?.cancel()
    task = nil
    surface?.suspend()
    shortcutStatus = .paused
    input?.close()
    input = nil
    if let terminal {
      recent = terminal.recent
      if requestedSession != nil, let selected = terminal.current { requestedSession = selected }
    }
    terminal?.close()
    terminal = nil
    console = nil
    performance.reset()
    clearVideo()
  }

  private func clearVideo() {
    last = nil
    decoder = ComputerVideoDecoder()
    viewport = DesktopViewport()
    hand = false
    surface?.video.clear()
  }
}

class VideoSurface: NSView {
  private let video = AVSampleBufferDisplayLayer()
  override func makeBackingLayer() -> CALayer { video }

  override init(frame: NSRect) {
    super.init(frame: frame)
    video.videoGravity = .resizeAspect
    video.backgroundColor = NSColor.black.cgColor
    wantsLayer = true
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError() }

  @discardableResult
  func show(_ picture: ComputerVideoDecoder.Picture) throws -> Bool {
    let renderer = video.sampleBufferRenderer
    if renderer.requiresFlushToResumeDecoding { renderer.flush() }
    guard renderer.isReadyForMoreMediaData else { return false }
    renderer.enqueue(try picture.sample())
    return true
  }

  func clear() { video.sampleBufferRenderer.flush(removingDisplayedImage: true) }
}

struct RemoteCanvas: NSViewRepresentable {
  let session: ViewerSession
  let controlling: Bool
  let target: ViewerShortcutTarget

  func makeNSView(context: Context) -> RemoteSurface {
    let view = RemoteSurface(frame: .zero)
    view.session = session
    session.surface = view
    if let picture = session.last { _ = try? view.video.show(picture) }
    return view
  }

  func updateNSView(_ view: RemoteSurface, context: Context) {
    view.viewport = session.viewport
    view.needsLayout = true
    view.updateCapture(controlling: controlling, hand: session.hand, target: target)
  }

  static func dismantleNSView(_ view: RemoteSurface, coordinator: ()) { view.suspend() }
}
