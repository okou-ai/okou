import AVFoundation
import AppKit
import OkouCore
import SwiftUI

@MainActor
final class ViewerWindow: NSWindowController, NSWindowDelegate {
  let session: ViewerSession
  var onClose: (() -> Void)?

  init(computer: RemoteComputer, client: ComputerClient, control: Bool) {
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
      rootView: ViewerView(session: session) { [weak self] in
        self?.close()
      })
    window.contentMinSize = NSSize(width: 720, height: 420)
    window.center()
    session.start(control: control)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError() }

  func windowDidBecomeKey(_ notification: Notification) { session.surface?.focus() }
  func windowDidResignKey(_ notification: Notification) { session.surface?.suspend() }
  func windowWillClose(_ notification: Notification) {
    session.stop()
    onClose?()
  }
}

@MainActor @Observable
final class ViewerSession {
  let computer: RemoteComputer
  private let client: ComputerClient
  private(set) var input: ComputerInput?
  private(set) var error: String?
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

  func start(control: Bool) {
    stop()
    error = nil
    task = Task { [weak self, client, computer] in
      do {
        try await client.view(
          computer, control: control,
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
    try surface?.show(image)
    try preview?.show(image)
  }

  func stop() {
    task?.cancel()
    task = nil
    surface?.suspend()
    input?.close()
    input = nil
    clearVideo()
  }

  private func clearVideo() {
    last = nil
    decoder = ComputerVideoDecoder()
    surface?.clear()
    preview?.clear()
  }
}

private struct ViewerView: View {
  let session: ViewerSession
  let disconnect: () -> Void
  @AppStorage("viewer.sendAppSwitch") private var sendTab = true
  @AppStorage("viewer.sendSpotlight") private var sendSpace = true
  @State private var settings = false

  var body: some View {
    let input = session.input
    let controlling = input?.controlling == true
    VStack(spacing: 0) {
      HStack(spacing: 12) {
        Button(controlling ? "Stop control" : "Take control") {
          input?.control(!controlling)
          session.surface?.focus()
        }.disabled(input?.hasVideo != true)
        Divider().frame(height: 16)
        Button("⌘ Tab") { input?.shortcut(.switchApp) }
          .disabled(!controlling).help("Switch apps on the remote computer")
        Button("⌘ Space") { input?.shortcut(.spotlight) }
          .disabled(!controlling).help("Send Command-Space to the remote computer")
        Button {
          settings.toggle()
        } label: {
          Image(systemName: "keyboard")
        }.help("System shortcuts").popover(isPresented: $settings) { ShortcutSettings() }
        Spacer()
        if let displays = input?.displays, displays.showChoices {
          Menu("Displays") {
            ForEach(Array(displays.displays.enumerated()), id: \.element.id) { index, monitor in
              Button {
                input?.select(monitor.id)
              } label: {
                let label = "Display \(index + 1) · \(monitor.width) × \(monitor.height)"
                if monitor.id == displays.active {
                  Label(label, systemImage: "checkmark")
                } else {
                  Text(label)
                }
              }
            }
          }.fixedSize().disabled(input?.selecting == true)
        }
        Button("Disconnect", action: disconnect)
      }.padding(12)
      ZStack {
        Color.black
        RemoteCanvas(
          session: session, controlling: controlling,
          sendTab: sendTab && !settings, sendSpace: sendSpace && !settings)
        if let error = session.error {
          VStack(spacing: 16) {
            Text(error)
            Button("Reconnect in view-only mode") { session.start(control: false) }
          }.foregroundStyle(.white)
        } else if input?.displays?.active == 0, input?.selecting != true {
          Text("Display unavailable. Select another display.").foregroundStyle(.white)
        } else if input?.hasVideo != true {
          ProgressView(input == nil ? "Connecting…" : "Waiting for screen…")
            .colorScheme(.dark)
        }
      }
      HStack {
        if input?.hasVideo == true {
          Label(
            controlling ? "Controlling" : "View only",
            systemImage: controlling ? "cursorarrow" : "eye")
          Spacer()
          if session.captureUnavailable && controlling {
            Text("System shortcuts are local. Use the buttons above to send them.")
          } else if controlling {
            Text("Press Esc to stop control")
          }
        } else {
          Text(session.computer.name).lineLimit(1)
        }
      }.font(.caption).foregroundStyle(.secondary).padding(.horizontal, 14).frame(height: 30)
    }
  }
}

struct ShortcutSettings: View {
  @AppStorage("viewer.sendAppSwitch") private var sendTab = true
  @AppStorage("viewer.sendSpotlight") private var sendSpace = true

  var body: some View {
    VStack(alignment: .leading, spacing: 12) {
      Text("Send to the remote computer").font(.headline)
      Toggle("⌘ Tab · Switch apps", isOn: $sendTab)
      Toggle("⌘ Space · Spotlight", isOn: $sendSpace)
      Text(
        "Applies while controlling a focused screen. Turn a shortcut off to keep it on this Mac. ⌘W and ⌘Q always stay local."
      )
      .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
    }.padding(16).frame(width: 290)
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

  func show(_ picture: ComputerVideoDecoder.Picture) throws {
    let renderer = video.sampleBufferRenderer
    if renderer.requiresFlushToResumeDecoding { renderer.flush() }
    if renderer.isReadyForMoreMediaData { renderer.enqueue(try picture.sample()) }
  }

  func clear() { video.sampleBufferRenderer.flush(removingDisplayedImage: true) }
}

struct VideoPreview: NSViewRepresentable {
  let session: ViewerSession
  func makeNSView(context: Context) -> VideoSurface {
    let view = VideoSurface(frame: .zero)
    session.preview = view
    if let picture = session.last { try? view.show(picture) }
    return view
  }
  func updateNSView(_ nsView: VideoSurface, context: Context) {}
}

private struct RemoteCanvas: NSViewRepresentable {
  let session: ViewerSession
  let controlling: Bool
  let sendTab: Bool
  let sendSpace: Bool

  func makeNSView(context: Context) -> RemoteSurface {
    let view = RemoteSurface(frame: .zero)
    view.session = session
    session.surface = view
    if let picture = session.last { try? view.show(picture) }
    return view
  }

  func updateNSView(_ view: RemoteSurface, context: Context) {
    view.updateCapture(controlling: controlling, tab: sendTab, space: sendSpace)
  }

  static func dismantleNSView(_ view: RemoteSurface, coordinator: ()) { view.suspend() }
}
