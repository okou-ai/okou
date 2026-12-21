import ChatData
import SwiftUI

extension EnvironmentValues {
  @Entry var computerOrientation: ComputerOrientation?
}

/// SwiftUI can install a forwarding scene delegate. Share the actual app
/// delegate's orientation policy with the presented viewer through SwiftUI.
@MainActor
final class ComputerOrientation {
  private weak var landscapeView: UIView?
  private weak var activeWindow: UIWindow?

  func supportedOrientations(for window: UIWindow?) -> UIInterfaceOrientationMask {
    guard landscapeView != nil, let activeWindow,
      window == nil || window === activeWindow
    else { return .portrait }
    return .landscape
  }

  func rotate(_ view: UIView, landscape: Bool, failed: @escaping @MainActor () -> Void) {
    let window = view.window ?? (landscapeView === view ? activeWindow : nil)
    guard let window, let scene = window.windowScene else {
      failed()
      return
    }
    landscapeView = landscape ? view : nil
    activeWindow = landscape ? window : nil
    var controller = window.rootViewController
    while let current = controller {
      current.setNeedsUpdateOfSupportedInterfaceOrientations()
      controller = current.presentedViewController
    }
    let mask: UIInterfaceOrientationMask = landscape ? .landscape : .portrait
    let geometry = UIWindowScene.GeometryPreferences.iOS(interfaceOrientations: mask)
    scene.requestGeometryUpdate(geometry) { [weak self, weak window] _ in
      self?.landscapeView = nil
      self?.activeWindow = nil
      window?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
      failed()
    }
  }

  func release(_ view: UIView) {
    if landscapeView === view { rotate(view, landscape: false) {} }
  }
}

/// The keyboard, accessory buttons and trackpad share the mounted viewer.
@MainActor
final class ComputerInput {
  weak var view: UIView?
  weak var orientation: ComputerOrientation?
  weak var stream: ComputerStream?

  func rotate(landscape: Bool, failed: @escaping @MainActor () -> Void) {
    guard let view, let orientation else {
      failed()
      return
    }
    orientation.rotate(view, landscape: landscape, failed: failed)
  }

  func send(_ action: String, _ value: String = "", delta: CGSize = .zero) {
    stream?.send(action, value: value, delta: delta)
  }
}

struct ComputerFrame: Equatable {
  var phase = "connecting"
  var ids: [String] = []
  var titles: [String: String] = [:]
  var current = ""
  var control = false

  var canType: Bool { phase == "controlling" || (phase == "ready" && control && !current.isEmpty) }

  var failure: String? {
    switch phase {
    case "connecting", "watching", "controlling", "ready": nil
    case "offline": computerText("This computer is offline.")
    case "denied": computerText("Access was denied. Verify your account and try again.")
    case "unsupported": computerText("Update Okou on this computer to connect.")
    case "nativeUnavailable":
      computerText(
        "Couldn’t display the desktop. Check screen recording permissions on the computer.")
    case "expired": computerText("The session expired.")
    case "unavailable": computerText("This terminal is unavailable.")
    case "disconnected": computerText("The connection closed.")
    default: computerText("Couldn’t connect to this computer.")
    }
  }

  func title(_ id: String) -> String {
    if let name = titles[id], !name.isEmpty { return name }
    guard let index = ids.firstIndex(of: id) else { return computerText("Terminal") }
    return computerText("Terminal") + " \(index + 1)"
  }
}

/// SwiftUI owns the mounting container. The desktop owns the real renderer
/// across removal of the Settings cover and restoration from system PiP.
struct ComputerSurface: UIViewRepresentable {
  @Environment(\.computerOrientation) private var orientation
  let stream: ComputerStream

  func makeCoordinator() -> ComputerStream { stream }

  func makeUIView(context: Context) -> UIView {
    let surface = stream.attach(orientation: orientation)
    guard stream.mode == .desktop else { return surface }
    // Constrain the disposable mount, never the video source. The source must
    // retain its size while AVKit plays it outside the original view hierarchy.
    let container = UIView()
    surface.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(surface)
    let keyboard = container.keyboardLayoutGuide
    keyboard.usesBottomSafeArea = false
    NSLayoutConstraint.activate([
      surface.topAnchor.constraint(equalTo: container.topAnchor),
      surface.leadingAnchor.constraint(equalTo: container.leadingAnchor),
      surface.trailingAnchor.constraint(equalTo: container.trailingAnchor),
      surface.bottomAnchor.constraint(equalTo: keyboard.topAnchor)
    ])
    return container
  }

  func updateUIView(_ view: UIView, context: Context) {}

  static func dismantleUIView(_ view: UIView, coordinator: ComputerStream) {
    coordinator.detach(view)
  }
}

@MainActor @Observable
final class ComputerStream: Identifiable {
  let id = UUID()
  let selection: ComputerSelection
  let input = ComputerInput()
  let pip = ComputerPictureInPicture()
  private(set) weak var resources: RemoteDeviceResources?
  private(set) var frame = ComputerFrame()
  private(set) var viewport: ComputerViewport?
  private(set) var hasVideo = false
  var zoomed = false
  private let decoder = ComputerVideoDecoder()
  private let resume: String
  private let watching: Bool
  private var terminal: ComputerTerminal?
  private var desktop: ComputerDesktopInput?
  private var closed = false
  private var opening: Task<Void, Never>?

  var mode: ChatComputer.Mode { selection.mode }
  var session: ChatComputer.Session? { selection.computer.session(mode) }

  init(
    resources: RemoteDeviceResources, selection: ComputerSelection,
    watching: Bool = false, resume: String = ""
  ) {
    self.resources = resources
    self.selection = selection
    self.watching = watching
    self.resume = resume
  }

  func attach(orientation: ComputerOrientation?) -> UIView {
    let container = UIView()
    guard !closed, let resources else { return container }
    resources.viewer.mount(self)
    input.orientation = orientation
    input.stream = self
    let view: UIView
    switch mode {
    case .desktop:
      let surface = viewport ?? ComputerViewport(stream: self)
      viewport = surface
      view = surface
    case .terminal:
      let client = terminal ?? ComputerTerminal(stream: self, resume: resume)
      terminal = client
      view = client.view
    }
    input.view = view
    view.frame = container.bounds
    view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    container.addSubview(view)
    return container
  }

  func detach(_ container: UIView) {
    guard let view = input.view, view.isDescendant(of: container) else { return }
    input.orientation?.release(view)
    view.removeFromSuperview()
    if !pip.retainsViewer { close() }
  }

  func suspend() {
    if !pip.isFloating { update(ComputerFrame(phase: "disconnected")) }
  }

  func update(_ value: ComputerFrame) {
    guard !closed else { return }
    frame = value
    if value.failure != nil { close() }
  }

  func isActive(_ view: UIView) -> Bool {
    !closed && view === input.view && resources?.viewer.current === self
      && view.window?.windowScene?.activationState == .foregroundActive
  }

  // SwiftUI can mount a new viewer as the scene leaves the foreground.
  // Only the active viewer may request or receive a ticket.
  func authorize(
    in view: UIView, request: RemoteDeviceResources.Authorization
  ) async throws -> Data {
    try Task.checkCancellation()
    // The first direct dial can present the iOS Local Network permission sheet.
    // A relay can connect while the sheet is up. Wait for the same scene to
    // become active before asking for the single-use stream ticket.
    if mode == .desktop, case .stream = request, let scene = view.window?.windowScene,
      scene.activationState == .foregroundInactive
    {
      let events = NotificationCenter.default.notifications(
        named: UIScene.didActivateNotification, object: scene)
      for await _ in events.map({ _ in () }) { break }
      try Task.checkCancellation()
    }
    guard isActive(view), let resources, let session else { throw CancellationError() }
    let data = try await resources.authorize(session, request: request)
    try Task.checkCancellation()
    guard isActive(view) else { throw CancellationError() }
    return data
  }

  func startDesktop(_ view: ComputerViewport) {
    guard mode == .desktop, opening == nil, !closed, let session else { return }
    opening = Task { [weak self, weak view] in
      guard let self, let view else { return }
      do {
        #if DEBUG || STAGING
          if ComputerPicturePreview.enabled || ComputerPicturePreview.workspaceClient != nil {
            try await preview()
            return
          }
        #endif
        let data = try await authorize(in: view, request: .connect)
        let tunnel = ComputerDesktopTunnel(
          offer: try DesktopOffer.parse(data, host: session.connectionID),
          version: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString")
            as? String ?? "ios",
          authorize: { id in
            try await self.authorize(in: view, request: .stream(sessionID: id))
          },
          display: { format, data, key in
            try await self.display(format, data: data, key: key)
          },
          connected: { format, channel in
            try await self.receive(format, channel: channel)
          })
        try await tunnel.run()
        throw DesktopFailure.disconnected
      } catch {
        guard !Task.isCancelled, !closed else { return }
        fail(error)
      }
    }
  }

  private func display(_ format: DesktopFormat, data: Data, key: Bool) async throws {
    let picture = try await decoder.decode(data, codec: format.codec, key: key)
    try Task.checkCancellation()
    guard !closed, let viewport, resources?.viewer.current === self else {
      throw CancellationError()
    }
    try viewport.display(picture, paused: pip.paused)
  }

  private func enable(
    _ format: DesktopFormat, write: @escaping @Sendable (Data) async throws -> Void
  ) throws -> ComputerDesktopInput {
    try Task.checkCancellation()
    guard let viewport, isActive(viewport) else { throw CancellationError() }
    let desktop = ComputerDesktopInput(
      format: format, watching: watching, write: write,
      disconnected: { [weak self] in self?.update(ComputerFrame(phase: "disconnected")) })
    self.desktop = desktop
    viewport.input = desktop
    hasVideo = true
    update(ComputerFrame(phase: watching ? "watching" : "controlling"))
    return desktop
  }

  private func receive(_ format: DesktopFormat, channel: DesktopChannel) async throws {
    let desktop = try enable(format, write: channel.write)
    while !closed {
      try await channel.receivePicture(
        first: false,
        display: { data, key in try await self.display(format, data: data, key: key) },
        acknowledge: { await desktop.acknowledge() })
    }
  }

  #if DEBUG || STAGING
    private func preview() async throws {
      let format = DesktopFormat(width: 112, height: 64, codec: 1, pixelScroll: true)
      while !closed {
        for frame in ComputerPicturePreview.frames {
          try Task.checkCancellation()
          guard let bytes = Data(base64Encoded: frame) else { throw DesktopFailure.invalidVideo }
          try await display(format, data: bytes, key: true)
          if desktop == nil { _ = try enable(format, write: { _ in }) }
          try await Task.sleep(for: .milliseconds(700))
        }
      }
    }
  #endif

  func watch() async {
    guard let desktop else { return }
    desktop.control(false)
    viewport?.fit()
    update(ComputerFrame(phase: "watching"))
    await desktop.flush()
  }

  fileprivate func send(_ action: String, value: String, delta: CGSize) {
    guard !closed, let view = input.view, isActive(view), !pip.starting, !pip.retainsViewer else {
      return
    }
    if let terminal {
      terminal.send(action, value)
      return
    }
    guard let desktop else { return }
    switch action {
    case "control":
      desktop.control(!desktop.controlling)
      viewport?.fit()
      update(ComputerFrame(phase: desktop.controlling ? "controlling" : "watching"))
    case "zoom": viewport?.toggleZoom()
    case "move": viewport?.move(delta)
    case "click": desktop.click(secondary: value == "right")
    case "key": desktop.key(value)
    case "text": desktop.text(value)
    default: break
    }
  }

  func fail(_ error: Error? = nil) {
    guard !closed else { return }
    let api = error as? APIClientError
    let phase: String
    switch error as? DesktopFailure {
    case .denied: phase = "denied"
    case .unsupported: phase = "unsupported"
    case .invalidVideo: phase = "nativeUnavailable"
    case .disconnected: phase = "disconnected"
    case nil:
      switch api?.serverCode {
      case "HOST_OFFLINE": phase = "offline"
      case "HOST_UNSUPPORTED": phase = "unsupported"
      default:
        if api?.statusCode == 403 {
          phase = "denied"
        } else if error is ComputerVideoDecoder.Failure {
          phase = "nativeUnavailable"
        } else {
          phase = hasVideo ? "disconnected" : "connectionFailed"
        }
      }
    }
    update(ComputerFrame(phase: phase))
  }

  func close() {
    guard !closed else { return }
    closed = true
    opening?.cancel()
    opening = nil
    pip.close()
    desktop?.close()
    desktop = nil
    viewport?.clear()
    if let view = input.view { input.orientation?.release(view) }
    input.view = nil
    input.stream = nil
    input.orientation = nil
    terminal?.close()
    terminal = nil
    viewport = nil
    if frame.failure == nil { frame = ComputerFrame(phase: "disconnected") }
    if resources?.viewer.current === self { resources?.viewer.current = nil }
  }
}
