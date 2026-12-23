import AVFoundation
import AppKit
import OkouCore
import SwiftUI

@MainActor
final class ViewerWindow: NSWindowController, NSWindowDelegate {
  let session: ViewerSession
  var onClose: (() -> Void)?

  init(computer: RemoteComputer, client: ComputerClient, control: Bool, mode: ViewerSession.Mode) {
    session = ViewerSession(computer: computer, client: client)
    let window = NSWindow(
      contentRect: NSRect(x: 0, y: 0, width: 1120, height: 690),
      styleMask: [.titled, .resizable, .closable, .miniaturizable],
      backing: .buffered, defer: false)
    super.init(window: window)
    window.title = computer.name
    window.isReleasedWhenClosed = false
    window.isRestorable = false
    window.acceptsMouseMovedEvents = true
    window.delegate = self
    window.contentView = NSHostingView(
      rootView: ViewerView(session: session) { [weak window] in window?.toggleFullScreen(nil) })
    window.contentMinSize = NSSize(width: 720, height: 420)
    window.center()
    session.start(mode, control: control)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError() }

  func windowDidBecomeKey(_ notification: Notification) {
    session.surface?.focus()
    session.console?.focus()
  }
  func windowDidResignKey(_ notification: Notification) { session.surface?.suspend() }
  func windowWillClose(_ notification: Notification) {
    session.stop()
    onClose?()
  }
}

@MainActor @Observable
final class ViewerSession {
  enum Mode { case desktop, terminal }
  private(set) var mode = Mode.desktop
  private(set) var quality = DesktopQuality.fullHD
  private(set) var terminal: RemoteTerminal?
  private(set) var console: TerminalConsole?
  let performance = ViewerPerformance()
  var viewport = DesktopViewport()
  var hand = false
  let computer: RemoteComputer
  private let client: ComputerClient
  private(set) var input: ComputerInput?
  var error: String?
  var captureUnavailable = false
  @ObservationIgnored weak var surface: RemoteSurface?
  @ObservationIgnored weak var preview: VideoSurface?
  @ObservationIgnored private var task: Task<Void, Never>?
  @ObservationIgnored private var decoder = ComputerVideoDecoder()
  @ObservationIgnored private(set) var last: ComputerVideoDecoder.Picture?

  init(computer: RemoteComputer, client: ComputerClient) {
    self.computer = computer
    self.client = client
  }

  func chooseQuality(_ value: DesktopQuality) {
    guard value != quality else { return }
    quality = value
    start(.desktop)
  }

  func start(_ mode: Mode, control: Bool = false) {
    stop()
    self.mode = mode
    error = nil
    let network: @MainActor @Sendable (ComputerNetwork) -> Void = { [weak self] sample in
      guard let self, !Task.isCancelled else { return }
      self.performance.record(sample, video: self.input?.hasVideo == true)
    }
    task = Task { [weak self, client, computer, quality] in
      do {
        if mode == .terminal {
          try await client.terminal(computer, network: network) { [weak self] terminal in
            try Task.checkCancellation()
            self?.console = TerminalConsole(terminal: terminal)
            self?.terminal = terminal
          }
          return
        }
        try await client.view(
          computer, control: control, quality: quality, network: network,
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
    try preview?.show(image)
  }

  func stop() {
    task?.cancel()
    task = nil
    surface?.suspend()
    input?.close()
    input = nil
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
    preview?.clear()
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

struct VideoPreview: NSViewRepresentable {
  let session: ViewerSession
  func makeNSView(context: Context) -> VideoSurface {
    let view = VideoSurface(frame: .zero)
    session.preview = view
    if let picture = session.last { _ = try? view.show(picture) }
    return view
  }
  func updateNSView(_ nsView: VideoSurface, context: Context) {}
}

struct RemoteCanvas: NSViewRepresentable {
  let session: ViewerSession
  let controlling: Bool
  let shortcuts: ViewerShortcutRouting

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
    view.updateCapture(controlling: controlling, hand: session.hand, shortcuts: shortcuts)
  }

  static func dismantleNSView(_ view: RemoteSurface, coordinator: ()) { view.suspend() }
}
